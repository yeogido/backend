#!/usr/bin/env bash
set -Eeuo pipefail

: "${DEPLOY_IMAGE:?Set DEPLOY_IMAGE to the published image digest}"
: "${HEALTH_CHECK_URL:?Set HEALTH_CHECK_URL to the public API HTTPS health check URL}"
image_pattern='^[^[:space:]@]+@sha256:[0-9a-f]{64}$'
[[ $DEPLOY_IMAGE =~ $image_pattern ]] || {
    echo "DEPLOY_IMAGE must be pinned to a SHA-256 digest." >&2
    exit 1
}
export DEPLOY_IMAGE

fail() {
    echo "$*" >&2
    exit 1
}

replace_pending=false
if (( $# > 0 )); then
    [[ $# == 1 && $1 == --replace-pending ]] || fail "Usage: bash deploy/blue-green.sh [--replace-pending]"
    replace_pending=true
fi

state_dir=.deploy
pending_file=$state_dir/pending-switch
scheduler_file=$state_dir/active-slot
shared_scheduler_file=$state_dir/scheduling-shared
scheduler_label='{{ if .Config.Labels }}{{ index .Config.Labels "com.yeogido.backend.scheduler" }}{{ end }}'
upstream_file=/etc/nginx/yeogido-upstream.conf
compose=(docker compose -f docker-compose.prod.yml)
mkdir -p "$state_dir"
exec 9>"$state_dir/lock"
flock -n 9 || { echo "A deployment is already running." >&2; exit 1; }

route() {
    printf 'proxy_pass http://127.0.0.1:%s;\n' "$1"
}

[[ $HEALTH_CHECK_URL =~ ^(https://[[:alnum:].-]+(:[0-9]{1,5})?)(/[^[:space:]]*)?$ ]] ||
    fail "HEALTH_CHECK_URL must use the public API HTTPS origin."
api_path=/api/v1/terms
public_api_url="${BASH_REMATCH[1]}$api_path"
api_unavailable=2

health() {
    curl --noproxy '*' -fsS --max-time 3 "http://127.0.0.1:$1/actuator/health" |
        jq -e '.status == "UP"' >/dev/null
}

proxy_port() {
    local headers
    # 업스트림 오류 응답에서도 활성 포트 식별
    headers=$(curl --disable --noproxy '*' -sS --max-time 3 -D - -o /dev/null \
        http://127.0.0.1:18080/actuator/health) || return 1
    tr -d '\r' <<< "$headers" | awk '
        tolower($1) == "x-yeogido-upstream:" {
            if (++found != 1 || NF != 2 || $2 !~ /^127\.0\.0\.1:(8080|8081|8082)$/) {
                exit 1
            }
            split($2, upstream, ":")
        }
        END { if (found != 1 || !upstream[2]) exit 1; print upstream[2] }
    '
}

proxy_routes_to() {
    local port
    port=$(proxy_port) && [[ $port == "$1" ]]
}

api_slot() {
    local nonce headers allow_legacy=false
    if [[ $1 == "$public_api_url" ]]; then
        allow_legacy=true
    fi
    printf -v nonce '%04x%04x%04x%04x' "$RANDOM" "$RANDOM" "$RANDOM" "$RANDOM"
    headers=$(curl --disable --noproxy '*' -sS --max-time 3 -D - -o /dev/null -w '\n%{http_code}' \
        -- "$1?deploymentProbe=$nonce") || return 1
    case "${headers##*$'\n'}" in
        200) ;;
        502|503|504) return "$api_unavailable" ;;
        *) return 1 ;;
    esac
    tr -d '\r' <<< "$headers" | awk -v nonce="$nonce" -v allow_legacy="$allow_legacy" '
        /^HTTP\// { markers = legacy = invalid = 0; slot = ""; reading_headers = 1; next }
        !NF { reading_headers = 0; next }
        reading_headers && tolower($1) == "x-yeogido-deployment-probe:" {
            if (++markers != 1 || NF != 2 || split($2, marker, ":") != 2 ||
                marker[1] !~ /^app-(blue|green)$/ || marker[2] != nonce) {
                invalid = 1
            }
            slot = marker[1]
        }
        reading_headers && allow_legacy == "true" && tolower($1) == "x-yeogido-legacy-deployment-probe:" {
            if (++legacy != 1 || NF != 2 || $2 != "app:" nonce) invalid = 1
        }
        END {
            if (invalid || (markers && legacy)) exit 1
            print legacy ? "app" : slot
        }
    ' || return 1
}

public_api_routes_to() {
    local slot
    slot=$(api_slot "$public_api_url") && [[ $slot == "$1" ]]
}

public_api_routes_to_previous() {
    if [[ $active == app ]]; then
        public_api_routes_to app
    else
        [[ $active_api_slot == "$active" ]] && public_api_routes_to "$active_api_slot"
    fi
}

write_route() {
    local staged=$upstream_file.next
    # ShellCheck 0.11의 재시도 루프 함수 정의 오탐 방지
    # shellcheck disable=SC2218
    route "$1" | sudo -n tee "$staged" >/dev/null &&
        sudo -n chmod -- 0644 "$staged" &&
        sudo -n mv -fT -- "$staged" "$upstream_file"
}

set_route() {
    write_route "$1" && sudo -n nginx -t && sudo -n nginx -s reload
}

wait_until() {
    local timeout=$1
    shift
    local deadline=$((SECONDS + timeout))
    until "$@"; do
        (( SECONDS < deadline )) || return 1
        sleep 2
    done
}

worker_pids() {
    ps -eo pid=,args= | awk '$2 == "nginx:" && $3 == "worker" && $4 == "process" { print $1 }'
}

workers_exited() {
    local pid
    for pid in $1; do
        if ps -p "$pid" -o args= | grep -q '^nginx: worker process'; then
            return 1
        fi
    done
}

workers_drained() {
    ps -eo args | awk '/^nginx: worker process is shutting down/ { draining = 1 }
        END { exit draining }'
}

scheduler_slot() {
    if [[ -e $scheduler_file || -L $scheduler_file ]]; then
        [[ -f $scheduler_file ]] && cat -- "$scheduler_file"
    fi
}

scheduler_owns_slot() {
    local marker=$1 slot=$2
    # 첫 블루그린 인계 전에는 마커 없이 레거시 app이 스케줄 작업을 실행
    [[ $marker == "$slot" || ( $slot == app && ! -e $scheduler_file && ! -L $scheduler_file ) ]]
}

stage_scheduler_marker() {
    local marker
    marker=$(mktemp "$scheduler_file.XXXXXX") || return 1
    if ! printf '%s\n' "$1" > "$marker" || ! chmod 644 "$marker"; then
        rm -f -- "$marker"
        return 1
    fi
    printf '%s\n' "$marker"
}

activate_scheduler() {
    local current marker
    current=$(scheduler_slot) || return 1
    [[ $current != "$1" ]] || return 0
    marker=$(stage_scheduler_marker "$1") || return 1
    if ! mv -fT -- "$marker" "$scheduler_file"; then
        rm -f -- "$marker"
        return 1
    fi
}

restore_scheduler() {
    local status=$? current
    trap - EXIT
    if [[ -n $previous_scheduler ]] && current=$(scheduler_slot) && [[ $current == "$current_scheduler" ]]; then
        if "${compose[@]}" --profile blue-green start "$previous_scheduler"; then
            echo "Restarted the previous scheduler container $previous_scheduler." >&2
        else
            echo "Could not restart the previous scheduler container $previous_scheduler." >&2
        fi
    fi
    if [[ -n $scheduler_marker ]]; then
        rm -f -- "$scheduler_marker" || true
    fi
    echo "Scheduler handoff failed. The public route and pending deployment were kept." >&2
    exit "$status"
}

reconcile_route() {
    local configured_route
    configured_route=$(cat "$upstream_file")
    if [[ $configured_route != "$(route "$live_port")" ]]; then
        case "$configured_route" in
            "$(route 8080)"|"$(route 8081)"|"$(route 8082)"|'') ;;
            *) fail "Unexpected Nginx upstream in $upstream_file." ;;
        esac
        echo "Restoring the upstream file to the live Nginx port $live_port."
        write_route "$live_port"
    fi
    sudo -n nginx -T | awk -v include_path="$upstream_file;" '
        $1 == "include" && $2 == include_path { includes++ }
        END { exit !(includes >= 2) }
    ' || fail "Include $upstream_file in the API and loopback health locations."
}

record_deployment() {
    local marker
    marker=$(mktemp "$state_dir/pending-switch.XXXXXX")
    printf '%s %s %s\n' "$active_port" "${active_api_slot:--}" "$DEPLOY_IMAGE" > "$marker"
    mv -f "$marker" "$pending_file"
}

prepare_deployment() {
    local public_slot running_apps running_candidate
    if public_slot=$(api_slot "$public_api_url"); then
        active_api_slot=$(api_slot "http://127.0.0.1:$active_port$api_path") ||
            fail "The active slot did not return a valid API probe response."
        if [[ $active == app && -z $active_api_slot && $public_slot == app ]]; then
            return 0
        fi
        if [[ -z $active_api_slot ]]; then
            # 슬롯 마커 미지원 버전의 공개 API 응답 출처 확인
            running_apps=$("${compose[@]}" --profile blue-green ps --all --format '{{.Service}} {{.State}}' \
                app app-blue app-green | awk '$2 != "created" && $2 != "exited"')
            [[ $running_apps == "$active running" ]] ||
                fail "Cannot verify the public API without a slot marker while another app may be serving."
        else
            [[ $active_api_slot == "$active" ]] || fail "The active port returned an unexpected API slot."
        fi
        [[ $public_slot == "$active_api_slot" ]] || fail "The public API is not serving the active slot."
    elif [[ $? == "$api_unavailable" && $replace_pending == false ]]; then
        running_candidate=$("${compose[@]}" --profile blue-green ps --services "$next")
        [[ -z $running_candidate ]] || fail "Cannot recreate a running candidate without verifying public API routing."
        recovery=true
        echo "The public API is unavailable. Starting a recovery deployment."
    else
        fail "The public API is not serving the active slot."
    fi
}

rollback() {
    local status=$? current_scheduler
    trap - EXIT
    [[ -f $pending_file ]] || exit "$status"
    if [[ $shared_scheduling == false ]]; then
        if ! current_scheduler=$(scheduler_slot); then
            echo "Could not read the scheduler slot. The pending deployment was kept." >&2
            exit "$status"
        fi
        if [[ $current_scheduler == "$next" ]]; then
            echo "The candidate owns scheduling. The pending deployment was kept." >&2
            exit "$status"
        fi
    fi
    if [[ $switch_started == true ]]; then
        local previous_workers
        if ! health "$active_port"; then
            if { [[ $shared_scheduling == false && $retiring_legacy == false ]] &&
                { [[ $resuming != true ]] || ! scheduler_owns_slot "$current_scheduler" "$active"; }; } ||
                ! "${compose[@]}" --profile blue-green start "$active" ||
                ! wait_until 180 health "$active_port"; then
                echo "The previous slot is unavailable. The pending deployment was kept." >&2
                exit "$status"
            fi
        fi
        if [[ -z $active_api_slot && $active != app ]]; then
            if ! active_api_slot=$(api_slot "http://127.0.0.1:$active_port$api_path") ||
                [[ $active_api_slot != "$active" ]]; then
                echo "The previous slot did not return a valid API probe response. The pending deployment was kept." >&2
                exit "$status"
            fi
        fi
        previous_workers=$(worker_pids)
        if ! set_route "$active_port" || ! wait_until 20 proxy_routes_to "$active_port" ||
            ! wait_until 20 public_api_routes_to_previous ||
            ! wait_until 90 workers_exited "$previous_workers" ||
            ! public_api_routes_to_previous; then
            echo "Nginx rollback could not be verified. Both app slots were kept running." >&2
            exit "$status"
        fi
    fi
    if [[ $switch_started == false && ( $resuming == true || $replace_pending == true ) ]] &&
        { ! workers_drained || ! proxy_routes_to "$active_port" || ! public_api_routes_to_previous; }; then
        echo "The public API route could not be verified. The pending deployment was kept." >&2
        exit "$status"
    fi
    if [[ $candidate_started == true ]]; then
        "${compose[@]}" stop "$next" || exit "$status"
    fi
    rm -f -- "$pending_file"
    exit "$status"
}

trap 'exit 130' INT
trap 'exit 143' TERM
requested_image=$DEPLOY_IMAGE

# ShellCheck 0.11의 재시도 루프 함수 정의 오탐 방지
# shellcheck disable=SC2218
while :; do
    wait_until 90 workers_drained || fail "Previous Nginx workers are still draining."
    live_port=$(proxy_port) || fail "Could not identify the live Nginx upstream."
    active_port=$live_port
    active_api_slot=
    resuming=false
    recovery=false
    candidate_started=false
    switch_started=false
    retiring_legacy=false
    shared_scheduling=false
    if [[ -f $shared_scheduler_file ]]; then
        shared_scheduling=true
    fi

    if [[ -f $pending_file ]]; then
        read -r active_port recorded_slot recorded_image extra < "$pending_file" ||
            fail "Could not read the pending deployment."
        [[ -z $extra && $recorded_image =~ $image_pattern ]] || fail "Invalid pending deployment."
        resuming=true
        export DEPLOY_IMAGE=$recorded_image
    fi
    case "$active_port" in
        8080) active=app; next=app-blue; next_port=8081 ;;
        8081) active=app-blue; next=app-green; next_port=8082 ;;
        8082) active=app-green; next=app-blue; next_port=8081 ;;
        *) fail "Unexpected previous upstream port $active_port." ;;
    esac
    if [[ $resuming == true ]]; then
        [[ $recorded_slot == - || ( $active != app && $recorded_slot == "$active" ) ]] ||
            fail "Invalid previous API slot in the pending deployment."
        [[ $live_port == "$active_port" || $live_port == "$next_port" ]] ||
            fail "The live upstream does not match the pending deployment."
        active_api_slot=${recorded_slot#-}
    fi
    if [[ $replace_pending == true ]]; then
        [[ $resuming == true ]] || fail "There is no pending deployment to replace."
        [[ $requested_image != "$DEPLOY_IMAGE" ]] || fail "Set DEPLOY_IMAGE to a different digest to replace the pending deployment."
        [[ $live_port == "$active_port" ]] || fail "Nginx is routing to the candidate. The pending deployment was kept."
        if [[ $shared_scheduling == false ]]; then
            current_scheduler=$(scheduler_slot) || fail "Could not read the scheduler slot. The pending deployment was kept."
            [[ -z $current_scheduler || $current_scheduler == "$active" ]] ||
                fail "The previous slot does not own scheduling. The pending deployment was kept."
        fi
        health "$active_port" || fail "The previous slot is unavailable. The pending deployment was kept."
        prepare_deployment
        resuming=false
        export DEPLOY_IMAGE=$requested_image
        echo "Replacing the pending deployment with the requested digest."
    elif [[ $resuming == false ]]; then
        prepare_deployment
    else
        echo "Resuming pending deployment from $active to $next."
    fi
    reconcile_route
    redis=$("${compose[@]}" ps -q redis)
    [[ -n $redis && $(docker inspect -f '{{.State.Health.Status}}' "$redis") == healthy ]] ||
        fail "The existing Compose Redis must be healthy."

    candidate=
    if [[ $resuming == true ]]; then
        candidate=$("${compose[@]}" --profile blue-green ps -q "$next")
        if [[ -n $candidate ]]; then
            [[ $(docker inspect -f '{{.Config.Image}}' "$candidate") == "$DEPLOY_IMAGE" ]] ||
                fail "The running candidate does not match the pending image."
            candidate_started=true
        fi
        if [[ $live_port == "$next_port" ]]; then
            switch_started=true
        fi
        trap rollback EXIT
    fi

    if [[ -z $candidate ]]; then
        "${compose[@]}" pull "$next"
        candidate_scheduler=$(docker image inspect -f "$scheduler_label" "$DEPLOY_IMAGE")
    else
        candidate_scheduler=$(docker inspect -f "$scheduler_label" "$candidate")
    fi
    if [[ $shared_scheduling == true && $candidate_scheduler != mysql-shedlock ]]; then
        fail "Shared scheduling requires an image with MySQL ShedLock support."
    fi
    if [[ $shared_scheduling == false && $candidate_scheduler == mysql-shedlock ]]; then
        retiring_legacy=true
    fi
    if [[ $resuming == false ]]; then
        # 이미지와 공개 API 경로 검증 후 이전 배포 컨테이너 사전 정리
        if [[ $replace_pending == true ]]; then
            if ! workers_drained || ! proxy_routes_to "$active_port" || ! health "$active_port"; then
                fail "The previous slot can no longer be verified. The pending deployment was kept."
            fi
            prepare_deployment
        fi
        if [[ $recovery == false && $active != app ]]; then
            "${compose[@]}" stop app "$next"
            if [[ $shared_scheduling == false ]]; then
                activate_scheduler "$active"
            fi
        fi
        record_deployment
        trap rollback EXIT
    fi
    if [[ -z $candidate ]]; then
        candidate_started=true
        "${compose[@]}" up -d --no-deps --force-recreate --pull never "$next"
    fi
    wait_until 180 health "$next_port" || fail "Candidate failed its health check."

    if [[ $switch_started == false ]]; then
        previous_workers=$(worker_pids)
        [[ -n $previous_workers ]] || fail "Nginx worker processes were not found."
        switch_started=true
        set_route "$next_port"
        wait_until 20 proxy_routes_to "$next_port" || fail "Nginx did not switch to the candidate."
        wait_until 20 public_api_routes_to "$next" || fail "The public API did not switch to the candidate."
        wait_until 90 workers_exited "$previous_workers" || fail "Old Nginx workers did not drain."
    fi
    if ! proxy_routes_to "$next_port" || ! health "$next_port"; then
        fail "Candidate failed after the Nginx switch."
    fi
    wait_until 20 public_api_routes_to "$next" || fail "The public API is not serving the candidate after the switch."

    previous_apps=("$active")
    if [[ $active != app && ( $resuming == true || $recovery == true ) ]]; then
        previous_apps+=(app)
    fi
    if [[ $retiring_legacy == true ]]; then
        # 레거시 app과 다른 블루그린 슬롯이 모두 내려간 후에만 공유 실행을 허용
        previous_apps=(app app-green)
        if [[ $next == app-green ]]; then
            previous_apps=(app app-blue)
        fi
        "${compose[@]}" stop "${previous_apps[@]}"
        if ! health "$next_port" || ! public_api_routes_to "$next"; then
            fail "Candidate failed after stopping legacy app containers."
        fi
        # 배포 기록을 원자적으로 옮겨 재시도가 구버전을 다시 시작하는 구간을 제거
        mv -fT -- "$pending_file" "$shared_scheduler_file"
    elif [[ $shared_scheduling == true ]]; then
        "${compose[@]}" stop "${previous_apps[@]}"
        if ! health "$next_port" || ! public_api_routes_to "$next"; then
            fail "Candidate failed after stopping the previous slot."
        fi
        rm -f -- "$pending_file"
    else
        # 전환 전에 남아 있던 구버전 대기 배포를 마무리
        trap - EXIT
        current_scheduler=$(scheduler_slot) || fail "Could not read the scheduler slot in $scheduler_file."
        if [[ $current_scheduler == "$next" ]]; then
            "${compose[@]}" stop "${previous_apps[@]}"
        else
            previous_scheduler=
            if [[ $resuming == true ]] && scheduler_owns_slot "$current_scheduler" "$active"; then
                previous_scheduler=$active
            else
                running_previous=$("${compose[@]}" --profile blue-green ps --status running --services "${previous_apps[@]}")
                if [[ $current_scheduler == "$active" && $'\n'$running_previous$'\n' == *$'\n'"$active"$'\n'* ]]; then
                    previous_scheduler=$active
                elif [[ $'\n'$running_previous$'\n' == *$'\n'app$'\n'* ]]; then
                    previous_scheduler=app
                fi
            fi
            scheduler_marker=
            trap restore_scheduler EXIT
            scheduler_marker=$(stage_scheduler_marker "$next") ||
                fail "Could not prepare the scheduler marker. The pending deployment was kept."
            "${compose[@]}" stop "${previous_apps[@]}"
            mv -fT -- "$scheduler_marker" "$scheduler_file"
        fi
        trap - EXIT
        rm -f -- "$pending_file"
    fi
    trap - EXIT
    echo "Deployment complete. $next is serving traffic on $next_port."

    [[ $DEPLOY_IMAGE != "$requested_image" ]] || break
    export DEPLOY_IMAGE=$requested_image
done

if ! docker image prune --all --force --filter 'label=com.yeogido.backend.release=true'; then
    echo "Deployment succeeded, but unused release images could not be pruned." >&2
fi
