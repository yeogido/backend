#!/usr/bin/env bash
set -Eeuo pipefail

: "${DEPLOY_IMAGE:?Set DEPLOY_IMAGE to the published image digest}"
: "${HEALTH_CHECK_URL:?Set HEALTH_CHECK_URL to the public API HTTPS health check URL}"
[[ $DEPLOY_IMAGE =~ @sha256:[0-9a-f]{64}$ ]] || {
    echo "DEPLOY_IMAGE must be pinned to a SHA-256 digest." >&2
    exit 1
}
export DEPLOY_IMAGE

state_dir=.deploy
upstream_file=/etc/nginx/yeogido-upstream.conf
compose=(docker compose -f docker-compose.prod.yml)
mkdir -p "$state_dir"
exec 9>"$state_dir/lock"
flock -n 9 || { echo "A deployment is already running." >&2; exit 1; }

route() {
    printf 'proxy_pass http://127.0.0.1:%s;\n' "$1"
}

fail() {
    echo "$*" >&2
    exit 1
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

proxy_routes_to() {
    local headers
    # Nginx는 업스트림이 오류를 반환해도 응답 헤더에 실제 연결 대상을 기록한다.
    headers=$(curl --disable --noproxy '*' -sS --max-time 3 -D - -o /dev/null \
        http://127.0.0.1:18080/actuator/health) || return 1
    tr -d '\r' <<< "$headers" | awk -v expected="127.0.0.1:$1" '
        tolower($1) == "x-yeogido-upstream:" && $2 == expected { found = 1 }
        END { exit !found }
    '
}

api_slot() {
    local nonce headers
    printf -v nonce '%04x%04x%04x%04x' "$RANDOM" "$RANDOM" "$RANDOM" "$RANDOM"
    headers=$(curl --disable --noproxy '*' -sS --max-time 3 -D - -o /dev/null -w '\n%{http_code}' \
        -- "$1?deploymentProbe=$nonce") || return 1
    case "${headers##*$'\n'}" in
        200) ;;
        502|503|504) return "$api_unavailable" ;;
        *) return 1 ;;
    esac
    tr -d '\r' <<< "$headers" | awk -v nonce="$nonce" '
        /^HTTP\// { markers = 0; invalid = 0; slot = "" }
        tolower($1) == "x-yeogido-deployment-probe:" {
            if (++markers != 1 || NF != 2 || split($2, marker, ":") != 2 ||
                marker[1] !~ /^app-(blue|green)$/ || marker[2] != nonce) {
                invalid = 1
            }
            slot = marker[1]
        }
        END { if (invalid) exit 1; print slot }
    ' || return 1
}

public_api_routes_to() {
    local slot
    slot=$(api_slot "$public_api_url") && [[ $slot == "$1" ]]
}

set_route() {
    route "$1" | sudo -n tee "$upstream_file" >/dev/null &&
        sudo -n nginx -t &&
        sudo -n nginx -s reload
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

activate_scheduler() {
    local marker
    marker=$(mktemp "$state_dir/active-slot.XXXXXX")
    printf '%s\n' "$1" > "$marker"
    chmod 644 "$marker"
    mv -f "$marker" "$state_dir/active-slot"
}

sudo -n nginx -T | awk -v include_path="$upstream_file;" '
    $1 == "include" && $2 == include_path { includes++ }
    END { exit !(includes >= 2) }
' || fail "Include $upstream_file in the API and loopback health locations."
case "$(cat "$upstream_file")" in
    "$(route 8080)") active=app; active_port=8080; next=app-blue; next_port=8081 ;;
    "$(route 8081)") active=app-blue; active_port=8081; next=app-green; next_port=8082 ;;
    "$(route 8082)") active=app-green; active_port=8082; next=app-blue; next_port=8081 ;;
    *) fail "Unexpected Nginx upstream in $upstream_file." ;;
esac
proxy_routes_to "$active_port" || fail "Nginx is not serving the configured upstream."
wait_until 90 workers_drained || fail "Previous Nginx workers are still draining."
recovery=false
active_api_slot=
if public_slot=$(api_slot "$public_api_url"); then
    active_api_slot=$(api_slot "http://127.0.0.1:$active_port$api_path") ||
        fail "The active slot did not return a valid API probe response."
    if [[ -z $active_api_slot ]]; then
        # 마커 도입 이전 버전은 다른 API 컨테이너가 실행 중이면 공개 응답의 출처를 구분할 수 없다.
        running_apps=$("${compose[@]}" --profile blue-green ps --services app app-blue app-green)
        [[ $running_apps == "$active" ]] ||
            fail "Cannot verify the public API without a slot marker while another app may be serving."
    else
        [[ $active_api_slot == "$active" ]] || fail "The active port returned an unexpected API slot."
    fi
    [[ $public_slot == "$active_api_slot" ]] || fail "The public API is not serving the active slot."
elif [[ $? == "$api_unavailable" ]]; then
    running_candidate=$("${compose[@]}" --profile blue-green ps --services "$next")
    [[ -z $running_candidate ]] || fail "Cannot recreate a running candidate without verifying public API routing."
    recovery=true
    echo "The public API is unavailable. Starting a recovery deployment."
else
    fail "The public API is not serving the active slot."
fi
redis=$("${compose[@]}" ps -q redis)
[[ -n $redis && $(docker inspect -f '{{.State.Health.Status}}' "$redis") == healthy ]] ||
    fail "The existing Compose Redis must be healthy."

switch_started=false
candidate_started=false
rollback() {
    local status=$?
    trap - EXIT
    if [[ $switch_started == true ]]; then
        local previous_workers
        previous_workers=$(worker_pids)
        if ! set_route "$active_port" || ! wait_until 20 proxy_routes_to "$active_port" ||
            ! wait_until 20 public_api_routes_to "$active_api_slot" ||
            ! wait_until 90 workers_exited "$previous_workers" ||
            ! public_api_routes_to "$active_api_slot"; then
            echo "Nginx rollback could not be verified. Both app slots were kept running." >&2
            exit "$status"
        fi
        if [[ -z $active_api_slot ]]; then
            echo "The previous app has no public API slot marker. Both app slots were kept running." >&2
            exit "$status"
        fi
    fi
    if [[ $candidate_started == true ]]; then
        "${compose[@]}" stop "$next" || true
    fi
    exit "$status"
}
trap rollback EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# 공개 경로를 검증한 경우에만 이전 배포 컨테이너를 정리한다.
if [[ $recovery == false && $active != app ]]; then
    "${compose[@]}" stop app "$next"
    activate_scheduler "$active"
fi
"${compose[@]}" pull "$next"
candidate_started=true
"${compose[@]}" up -d --no-deps --force-recreate --pull never "$next"
wait_until 180 health "$next_port" || fail "Candidate failed its health check."

# 전환 전 요청을 처리 중인 Nginx 워커의 종료 확인을 위한 PID 기록
previous_workers=$(worker_pids)
[[ -n $previous_workers ]] || fail "Nginx worker processes were not found."
switch_started=true
set_route "$next_port"
wait_until 20 proxy_routes_to "$next_port" || fail "Nginx did not switch to the candidate."
wait_until 20 public_api_routes_to "$next" || fail "The public API did not switch to the candidate."
wait_until 90 workers_exited "$previous_workers" || fail "Old Nginx workers did not drain."
if ! proxy_routes_to "$next_port" || ! health "$next_port"; then
    fail "Candidate failed after the Nginx switch."
fi
public_api_routes_to "$next" || fail "The public API stopped serving the candidate after the Nginx switch."

# 요청 전환 완료 후 구버전 정리 실패 시에도 새 경로 유지
trap - EXIT
previous_apps=("$active")
if [[ $recovery == true && $active != app ]]; then
    previous_apps+=(app)
fi
"${compose[@]}" stop "${previous_apps[@]}"
activate_scheduler "$next"
echo "Deployment complete. $next is serving traffic on $next_port."
