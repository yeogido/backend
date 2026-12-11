#!/usr/bin/env bash
# ShellCheck 0.11의 동적 재시도 함수와 EXIT 트랩 호출 그래프 관련 SC2218 오탐
# shellcheck disable=SC2218
set -Eeuo pipefail

: "${DEPLOY_IMAGE:?Set DEPLOY_IMAGE to the published image digest}"
: "${HEALTH_CHECK_URL:?Set HEALTH_CHECK_URL to the public API HTTPS health check URL}"
image_pattern='^[^[:space:]@]+@sha256:[0-9a-f]{64}$'
[[ $DEPLOY_IMAGE =~ $image_pattern ]] || {
    echo "DEPLOY_IMAGE must be pinned to a SHA-256 digest." >&2
    exit 1
}
export DEPLOY_IMAGE

phase=preflight
log() {
    printf '[deploy] phase=%s %s\n' "$phase" "$*" >&2
}

fail() {
    log "result=failed $*"
    exit 1
}

replace_pending=false
if (( $# > 0 )); then
    [[ $# == 1 && $1 == --replace-pending ]] || fail "Usage: bash deploy/blue-green.sh [--replace-pending]"
    replace_pending=true
fi

state_dir=.deploy
pending_file=$state_dir/pending-switch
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

reserve_mib=${DEPLOY_MIN_AVAILABLE_MIB:-140}
candidate_mib=${DEPLOY_CANDIDATE_BUDGET_MIB:-448}
stabilization_seconds=${DEPLOY_STABILIZATION_SECONDS:-30}
retry_interval=${DEPLOY_RETRY_INTERVAL_SECONDS:-2}
probe_window=${DEPLOY_PROBE_WINDOW_SECONDS:-20}
for setting in reserve_mib candidate_mib stabilization_seconds retry_interval probe_window; do
    [[ ${!setting} =~ ^(0|[1-9][0-9]{0,4})$ ]] || fail "Invalid deployment setting: $setting"
done
(( reserve_mib > 0 && candidate_mib > 0 )) || fail "Memory budget and reserve must both be positive."

probe_request() {
    local check=$1 url=$2 response metrics status=0
    shift 2
    response=$(curl --disable --noproxy '*' -s --connect-timeout 1 --max-time 5 "$@" \
        -w '\nprobe_metrics http=%{http_code} dns=%{time_namelookup} connect=%{time_connect} tls=%{time_appconnect} ttfb=%{time_starttransfer} total=%{time_total}' \
        -- "$url") || status=$?
    metrics=${response##*$'\n'}
    if [[ $metrics =~ ^probe_metrics\ http=([0-9]{3})\  ]]; then
        probe_http=${BASH_REMATCH[1]}
        probe_payload=${response%$'\n'*}
        log "check=$check curl_exit=$status ${metrics#probe_metrics }"
    else
        log "check=$check curl_exit=$status result=missing_curl_metrics"
        return 1
    fi
    (( status == 0 ))
}

health() {
    local port=$1
    probe_request "health:$port" "http://127.0.0.1:$port/actuator/health" || return 1
    if [[ $probe_http != 200 ]] || ! jq -e '.status == "UP"' >/dev/null 2>&1 <<< "$probe_payload"; then
        log "check=health:$port result=unhealthy http=$probe_http"
        return 1
    fi
    log "check=health:$port result=up"
}

header_proof() {
    local mode=$1 nonce=${2:-}
    awk -v mode="$mode" -v nonce="$nonce" '
        {
            sub(/\r$/, "")
        }
        /^HTTP\/[0-9.]+[ \t]+[0-9][0-9][0-9]([ \t]|$)/ {
            reading = 1
            api = legacy = upstream = 0
            slot = port = reason = ""
            next
        }
        /^$/ { reading = 0; next }
        reading {
            colon = index($0, ":")
            if (!colon) next
            name = tolower(substr($0, 1, colon - 1))
            value = substr($0, colon + 1)
            sub(/^[ \t]+/, "", value)
            sub(/[ \t]+$/, "", value)
            if (mode == "upstream" && name == "x-yeogido-upstream") {
                if (++upstream > 1) reason = "duplicate_upstream_header"
                else if (value !~ /^127\.0\.0\.1:(8080|8081|8082)$/) reason = "invalid_upstream_header"
                else port = substr(value, 11)
            } else if (mode != "upstream" && name == "x-yeogido-deployment-probe") {
                if (++api > 1) reason = "duplicate_slot_marker"
                else if (split(value, marker, ":") != 2 || marker[1] !~ /^app-(blue|green)$/)
                    reason = "invalid_slot_marker"
                else if (value != marker[1] ":" nonce) reason = "slot_nonce_mismatch"
                else slot = marker[1]
            } else if (mode != "upstream" && name == "x-yeogido-legacy-deployment-probe") {
                if (++legacy > 1) reason = "duplicate_legacy_marker"
                else if (mode != "public" || value !~ /^app:/) reason = "invalid_legacy_marker"
                else if (value != "app:" nonce) reason = "legacy_nonce_mismatch"
            }
        }
        END {
            if (reason == "" && api && legacy) reason = "conflicting_markers"
            if (reason == "" && mode == "upstream" && !upstream) reason = "missing_upstream_header"
            if (reason == "" && mode != "upstream" && !api && !legacy) reason = "missing_slot_marker"
            if (reason != "") { print reason; exit 1 }
            if (mode == "upstream") print port
            else print (legacy ? "app" : slot)
        }
    ' <<< "$probe_payload"
}

proxy_port() {
    local port required_http=${1:-}
    # 업스트림 오류 응답에서도 연결된 포트 식별
    probe_request nginx_route http://127.0.0.1:18080/actuator/health -D - -o /dev/null || return 1
    if ! port=$(header_proof upstream); then
        log "check=nginx_route result=$port http=$probe_http"
        return 1
    fi
    if [[ $required_http == unavailable ]]; then
        case "$probe_http" in
            502|503|504) ;;
            *)
                log "check=nginx_route result=unexpected_http port=$port expected_http=unavailable http=$probe_http"
                return 1
                ;;
        esac
    elif [[ -n $required_http && $probe_http != "$required_http" ]]; then
        log "check=nginx_route result=unexpected_http port=$port expected_http=$required_http http=$probe_http"
        return 1
    fi
    log "check=nginx_route result=observed port=$port http=$probe_http"
    printf '%s\n' "$port"
}

proxy_routes_to() {
    local expected=$1 port
    port=$(proxy_port "${2:-}") || return 1
    if [[ $port != "$expected" ]]; then
        log "check=nginx_route result=wrong_port expected=$expected observed=$port"
        return 1
    fi
}

api_slot() {
    local url=$1 mode=$2 nonce slot
    printf -v nonce '%04x%04x%04x%04x' "$RANDOM" "$RANDOM" "$RANDOM" "$RANDOM"
    probe_request "terms:$mode" "$url?deploymentProbe=$nonce" -D - -o /dev/null || return 1
    case "$probe_http" in
        200) ;;
        502|503|504)
            log "check=terms:$mode result=unavailable http=$probe_http"
            return "$api_unavailable"
            ;;
        *)
            log "check=terms:$mode result=unexpected_http http=$probe_http"
            return 1
            ;;
    esac
    if ! slot=$(header_proof "$mode" "$nonce"); then
        log "check=terms:$mode result=$slot http=$probe_http"
        return 1
    fi
    printf '%s\n' "$slot"
}

api_routes_to() {
    local expected=$1 url=$2 mode=$3 slot
    log "check=terms:$mode expected_slot=$expected"
    slot=$(api_slot "$url" "$mode") || return "$?"
    if [[ $slot != "$expected" ]]; then
        log "check=terms:$mode result=wrong_slot expected=$expected observed=$slot"
        return 1
    fi
    log "check=terms:$mode result=verified slot=$slot"
}

public_api_routes_to() {
    api_routes_to "$1" "$public_api_url" public
}

direct_api_ready() {
    local port=$1 slot=$2 url="http://127.0.0.1:$1$api_path"
    if [[ $slot != app ]]; then
        api_routes_to "$slot" "$url" direct
        return "$?"
    fi
    # 레거시 앱 식별 기준은 직접 호출 시 루프백 포트, 공개 호출 시 Nginx 슬롯 헤더
    probe_request "terms:direct:$port" "$url" -o /dev/null || return 1
    [[ $probe_http == 200 ]]
}

write_route() {
    local staged=$upstream_file.next
    route "$1" | sudo -n tee "$staged" >/dev/null &&
        sudo -n chmod -- 0644 "$staged" &&
        sudo -n mv -fT -- "$staged" "$upstream_file"
}

set_route() {
    log "check=nginx_config operation=write port=$1"
    write_route "$1" || { log "check=nginx_config result=write_failed"; return 1; }
    sudo -n nginx -t || { log "check=nginx_config result=test_failed"; return 1; }
    sudo -n nginx -s reload || { log "check=nginx_config result=reload_failed"; return 1; }
    log "check=nginx_config result=reload_requested port=$1"
}

wait_for_retry() {
    local remaining=$(( $1 - SECONDS )) delay=$retry_interval
    (( remaining > 0 )) || return 1
    if (( delay > remaining )); then delay=$remaining; fi
    sleep "$delay"
    (( SECONDS < $1 ))
}

wait_until() {
    local timeout=$1 attempt=1
    shift
    local deadline=$((SECONDS + timeout))
    while :; do
        log "check=$1 attempt=$attempt window_seconds=$timeout"
        if "$@"; then
            return 0
        fi
        if ! wait_for_retry "$deadline"; then
            log "check=$1 result=deadline_exceeded attempts=$attempt"
            return 1
        fi
        attempt=$((attempt + 1))
    done
}

memory_preflight() {
    local operation=$1 available_kib required_mib=$((reserve_mib + candidate_mib))
    available_kib=$(awk '$1 == "MemAvailable:" && $3 == "kB" {print $2}' <<< "$(cat /proc/meminfo)")
    [[ $available_kib =~ ^[0-9]+$ ]] || fail "Could not read MemAvailable in kB."
    log "check=memory operation=$operation available_kib=$available_kib required_mib=$required_mib reserve_mib=$reserve_mib candidate_mib=$candidate_mib"
    (( available_kib >= required_mib * 1024 )) ||
        fail "Insufficient MemAvailable before $operation."
}

collect_host_diagnostics() {
    local resource
    log "check=resources previous=${active:-unknown} candidate=${next:-unknown} image=$DEPLOY_IMAGE begin"
    awk '/^(MemTotal|MemAvailable|SwapTotal|SwapFree|SwapCached):/' <<< "$(cat /proc/meminfo)" || true
    awk '/^(pswpin|pswpout|pgmajfault|oom_kill) /' /proc/vmstat || true
    for resource in memory io; do
        if [[ -r /proc/pressure/$resource ]]; then
            printf 'psi_%s\n' "$resource"
            cat "/proc/pressure/$resource" || true
        fi
    done
} >&2

collect_container_diagnostics() {
    local ids id
    timeout 4s docker stats --no-stream --format '{{.Name}} {{.MemUsage}} {{.CPUPerc}} {{.BlockIO}} {{.PIDs}}' || true
    ids=$(timeout 3s "${compose[@]}" --profile blue-green ps --all -q app app-blue app-green) || ids=
    if [[ -n $ids ]]; then
        local containers=()
        while IFS= read -r id; do containers+=("$id"); done <<< "$ids"
        timeout 3s docker inspect --format '{{.Name}} state={{.State.Status}} oom={{.State.OOMKilled}} exit={{.State.ExitCode}} restarts={{.RestartCount}} pid={{.State.Pid}} image={{.Image}} memory_limit={{.HostConfig.Memory}} memory_swap_limit={{.HostConfig.MemorySwap}}' "${containers[@]}" || true
    fi
    log "check=resources end"
} >&2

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
    local allow_recovery=$1 running_candidate status=0
    public_api_routes_to "$active" || status=$?
    if (( status == 0 )); then
        direct_api_ready "$active_port" "$active" || fail "The active slot did not pass its direct API check."
        [[ $active == app ]] || active_api_slot=$active
    elif (( status == api_unavailable )) && [[ $allow_recovery == true ]]; then
        running_candidate=$("${compose[@]}" --profile blue-green ps --services "$next")
        [[ -z $running_candidate ]] || fail "Cannot recreate a running candidate without verifying public API routing."
        recovery=true
        log "check=public_api result=unavailable action=recovery_deploy"
    else
        fail "Unable to prove public API routing to $active. Check the response marker and Nginx configuration."
    fi
}

verify_pending_previous() {
    local status=0
    if wait_until "$probe_window" health "$active_port"; then
        proxy_routes_to "$active_port" 200 &&
            public_api_routes_to "$active" && direct_api_ready "$active_port" "$active" || return 1
        [[ $active == app ]] || active_api_slot=$active
        return 0
    fi
    # 공개 API와 루프백 양쪽의 업스트림 장애 확인
    public_api_routes_to "$active" || status=$?
    (( status == api_unavailable )) || return 1
    proxy_routes_to "$active_port" unavailable || return 1
    return "$api_unavailable"
}

candidate_live() {
    proxy_routes_to "$next_port" 200 && health "$next_port" && public_api_routes_to "$next"
}

stabilize_candidate() {
    local deadline=$((SECONDS + stabilization_seconds + probe_window))
    local stable_since=-1 consecutive=0 attempt=0
    while :; do
        attempt=$((attempt + 1))
        if candidate_live; then
            if (( consecutive == 0 )); then stable_since=$SECONDS; fi
            consecutive=$((consecutive + 1))
            log "check=candidate_stability attempt=$attempt consecutive=$consecutive stable_seconds=$((SECONDS - stable_since))"
            if (( consecutive >= 3 && SECONDS - stable_since >= stabilization_seconds )); then
                return 0
            fi
        else
            log "check=candidate_stability attempt=$attempt result=reset"
            consecutive=0
        fi
        wait_for_retry "$deadline" || return 1
    done
}

verify_after_stop() {
    local attempt
    for attempt in 1 2 3; do
        log "check=candidate_live attempt=$attempt max_attempts=3"
        if candidate_live; then
            return 0
        fi
        if (( attempt < 3 )); then sleep "$retry_interval"; fi
    done
    return 1
}

rollback() {
    local previous_workers
    [[ -f $pending_file ]] || return 1
    if [[ $switch_started == true ]]; then
        if ! health "$active_port"; then
            log "check=previous_slot action=start slot=$active"
            if ! "${compose[@]}" --profile blue-green start "$active" ||
                ! wait_until 180 health "$active_port"; then
                log "check=previous_slot result=unavailable"
                return 1
            fi
        fi
        if ! wait_until "$probe_window" direct_api_ready "$active_port" "$active"; then
            log "check=previous_slot result=direct_api_failed"
            return 1
        fi
        previous_workers=$(worker_pids) || return 1
        if [[ -z $previous_workers ]]; then
            log "check=nginx_workers result=not_found"
            return 1
        fi
        if ! set_route "$active_port" || ! wait_until "$probe_window" proxy_routes_to "$active_port" 200 ||
            ! wait_until "$probe_window" public_api_routes_to "$active" ||
            ! wait_until 90 workers_exited "$previous_workers" ||
            ! wait_until "$probe_window" public_api_routes_to "$active"; then
            return 1
        fi
    elif ! workers_drained || ! proxy_routes_to "$active_port" || ! public_api_routes_to "$active"; then
        return 1
    fi
    if [[ $candidate_started == true ]]; then
        log "check=rollback action=stop_candidate slot=$next"
        "${compose[@]}" --profile blue-green stop "$next" || return 1
    fi
    rm -f -- "$pending_file" || return 1
    log "check=rollback result=verified slot=$active"
}

finish() {
    local status=$? diagnostics_pid
    trap - EXIT
    (( status != 0 )) || return 0
    log "check=deployment result=failed exit=$status"
    collect_host_diagnostics
    collect_container_diagnostics &
    diagnostics_pid=$!
    if [[ $rollback_armed == true ]]; then
        phase=rollback
        if ! rollback; then
            log "check=rollback result=unverified action=retain_pending_and_slots"
        fi
    fi
    wait "$diagnostics_pid" || true
    exit "$status"
}

rollback_armed=false
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

deploy_image() {
    local recorded_slot recorded_image extra previous_status redis candidate candidate_scheduler previous_workers
    local replacing resuming recovery
    local previous_apps
    phase=preflight
    wait_until 90 workers_drained || fail "Previous Nginx workers are still draining."
    live_port=$(proxy_port) || fail "Could not identify the live Nginx upstream."
    active_port=$live_port
    active_api_slot=
    resuming=false
    recovery=false
    replacing=false
    candidate=
    candidate_started=false
    switch_started=false

    if [[ -f $pending_file ]]; then
        read -r active_port recorded_slot recorded_image extra < "$pending_file" ||
            fail "Could not read the pending deployment."
        [[ -z $extra && $recorded_image =~ $image_pattern && ${recorded_image%@*} == "${DEPLOY_IMAGE%@*}" ]] ||
            fail "Invalid pending deployment."
        resuming=true
    fi
    case "$active_port" in
        8080) active=app; next=app-blue; next_port=8081 ;;
        8081) active=app-blue; next=app-green; next_port=8082 ;;
        8082) active=app-green; next=app-blue; next_port=8081 ;;
        *) fail "Unexpected previous upstream port $active_port." ;;
    esac
    log "check=deployment previous=$active previous_port=$active_port candidate=$next candidate_port=$next_port live_port=$live_port image=$DEPLOY_IMAGE"

    if [[ $resuming == true ]]; then
        [[ $recorded_slot == - || ( $active != app && $recorded_slot == "$active" ) ]] ||
            fail "Invalid previous API slot in the pending deployment."
        [[ $live_port == "$active_port" || $live_port == "$next_port" ]] ||
            fail "The live upstream does not match the pending deployment."
    fi
    if [[ $replace_pending == true ]]; then
        [[ $resuming == true ]] || fail "There is no pending deployment to replace."
        [[ $DEPLOY_IMAGE != "$recorded_image" ]] || fail "Set DEPLOY_IMAGE to a different digest to replace the pending deployment."
        [[ $live_port == "$active_port" ]] || fail "Nginx is routing to the candidate. The pending deployment was kept."
    fi

    if [[ $resuming == true ]]; then
        candidate=$("${compose[@]}" --profile blue-green ps -q "$next")
        if [[ -n $candidate ]]; then
            [[ $(docker inspect -f '{{.Config.Image}}' "$candidate") == "$recorded_image" ]] ||
                fail "The running candidate does not match the pending image."
            [[ $(docker inspect -f '{{.State.Status}}' "$candidate") == running ]] ||
                fail "The pending candidate is not running. The pending deployment was kept."
        fi

        previous_status=0
        if [[ $live_port == "$active_port" ]]; then
            verify_pending_previous || previous_status=$?
            if (( previous_status == api_unavailable )); then
                [[ $replace_pending == false ]] || fail "The previous slot is unavailable. The pending deployment was kept."
                recovery=true
                log "check=pending_switch action=recover_unavailable_previous"
            elif (( previous_status != 0 )); then
                fail "Unable to prove public API routing to $active. The pending deployment was kept."
            fi
        else
            switch_started=true
        fi

        if [[ $DEPLOY_IMAGE != "$recorded_image" && $switch_started == false && $recovery == false &&
            ( -z $candidate || $replace_pending == true ) ]]; then
            resuming=false
            replacing=true
            candidate=
            log "check=pending_switch action=replace recorded_image=$recorded_image"
        else
            if [[ $DEPLOY_IMAGE != "$recorded_image" ]]; then
                log "check=pending_switch action=resume_before_requested recorded_image=$recorded_image requested_image=$DEPLOY_IMAGE"
                DEPLOY_IMAGE=$recorded_image
            fi
            if [[ -n $candidate ]]; then
                candidate_started=true
            elif [[ $switch_started == true ]]; then
                log "check=pending_switch action=recover_stopped_candidate slot=$next"
            fi
            log "check=pending_switch action=resume"
        fi
    else
        prepare_deployment true
    fi

    redis=$("${compose[@]}" ps -q redis)
    [[ -n $redis && $(docker inspect -f '{{.State.Health.Status}}' "$redis") == healthy ]] ||
        fail "The existing Compose Redis must be healthy."

    if [[ $resuming == true && $switch_started == true ]]; then
        rollback_armed=true
    fi

    if [[ -z $candidate ]]; then
        memory_preflight candidate_pull
    fi
    reconcile_route
    if [[ -z $candidate ]]; then
        phase=candidate_pull
        "${compose[@]}" pull "$next" || fail "Could not pull the candidate image."
        candidate_scheduler=$(docker image inspect -f "$scheduler_label" "$DEPLOY_IMAGE")
    else
        candidate_scheduler=$(docker inspect -f "$scheduler_label" "$candidate")
    fi
    [[ $candidate_scheduler == mysql-shedlock ]] || fail "The candidate image must support MySQL ShedLock."

    if [[ $resuming == false ]]; then
        if [[ $replacing == true ]]; then
            if ! workers_drained || ! verify_pending_previous; then
                fail "The previous slot can no longer be verified. The pending deployment was kept."
            fi
        fi
        if [[ $recovery == false && $active != app ]]; then
            "${compose[@]}" --profile blue-green stop app "$next" || fail "Could not clean up inactive app slots."
        fi
    fi
    if [[ -z $candidate ]]; then
        phase=candidate_start
        memory_preflight candidate_start
        if [[ $resuming == false ]]; then record_deployment; fi
        rollback_armed=true
        candidate_started=true
        "${compose[@]}" up -d --no-deps --force-recreate --pull never "$next" || fail "Could not start the candidate."
    else
        rollback_armed=true
    fi

    phase=candidate_ready
    wait_until 180 health "$next_port" || fail "Candidate failed its health check."
    wait_until "$probe_window" direct_api_ready "$next_port" "$next" || fail "Candidate failed its direct API check."

    phase=switch
    if [[ $switch_started == false ]]; then
        previous_workers=$(worker_pids)
        [[ -n $previous_workers ]] || fail "Nginx worker processes were not found."
        switch_started=true
        set_route "$next_port" || fail "Could not reload Nginx for the candidate."
        wait_until "$probe_window" proxy_routes_to "$next_port" 200 || fail "Nginx did not switch to a healthy candidate."
        wait_until "$probe_window" public_api_routes_to "$next" || fail "The public API did not switch to the candidate."
        wait_until 90 workers_exited "$previous_workers" || fail "Old Nginx workers did not drain."
    fi

    phase=stabilize
    stabilize_candidate || fail "Candidate did not stabilize. The previous slot has not been stopped by this deployment."

    phase=stop_previous
    previous_apps=("$active")
    if [[ $active != app && ( $resuming == true || $recovery == true ) ]]; then
        previous_apps+=(app)
    fi
    if [[ ! -f $shared_scheduler_file ]]; then
        # 최초 전환 시 공유 스케줄링 활성화 전 후보 이외 앱 종료
        previous_apps=(app app-green)
        if [[ $next == app-green ]]; then
            previous_apps=(app app-blue)
        fi
    fi
    log "check=previous_slot action=stop slots=${previous_apps[*]}"
    "${compose[@]}" --profile blue-green stop "${previous_apps[@]}" || fail "Could not stop the previous app containers."

    phase=post_stop
    verify_after_stop || fail "Candidate failed its bounded checks after stopping the previous app containers."
    if [[ -f $shared_scheduler_file ]]; then
        rm -f -- "$pending_file"
    else
        # 최초 배포 기록 정리와 공유 스케줄링 활성화의 원자적 처리
        mv -fT -- "$pending_file" "$shared_scheduler_file"
    fi
    rollback_armed=false
    phase=complete
    log "check=deployment result=success slot=$next port=$next_port"
}

requested_image=$DEPLOY_IMAGE
deploy_image
if [[ $DEPLOY_IMAGE != "$requested_image" ]]; then
    DEPLOY_IMAGE=$requested_image
    deploy_image
fi

if ! docker image prune --all --force --filter 'label=com.yeogido.backend.release=true'; then
    echo "Deployment succeeded, but unused release images could not be pruned." >&2
fi
