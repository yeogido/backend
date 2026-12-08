#!/usr/bin/env bash
set -Eeuo pipefail

: "${DEPLOY_IMAGE:?Set DEPLOY_IMAGE to the published image digest}"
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

health() {
    curl --noproxy '*' -fsS --max-time 3 "http://127.0.0.1:$1/actuator/health" |
        jq -e '.status == "UP"' >/dev/null
}

proxy_routes_to() {
    local headers
    headers=$(curl --noproxy '*' -fsS --max-time 3 -D - -o /dev/null \
        http://127.0.0.1:18080/actuator/health) || return 1
    tr -d '\r' <<< "$headers" | awk -v expected="127.0.0.1:$1" '
        tolower($1) == "x-yeogido-upstream:" && $2 == expected { found = 1 }
        END { exit !found }
    '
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
        if ! set_route "$active_port" || ! wait_until 20 proxy_routes_to "$active_port"; then
            echo "Nginx rollback could not be verified. Both app slots were kept running." >&2
            exit "$status"
        fi
        wait_until 90 workers_exited "$previous_workers" || exit "$status"
    fi
    if [[ $candidate_started == true ]]; then
        "${compose[@]}" stop "$next" || true
    fi
    exit "$status"
}
trap rollback EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# 이전 배포 중단 시 예약 작업 중복 방지를 위한 구버전 정리
if [[ $active != app ]]; then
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
wait_until 90 workers_exited "$previous_workers" || fail "Old Nginx workers did not drain."
proxy_routes_to "$next_port" || fail "Candidate failed after the Nginx switch."

# 요청 전환 완료 후 구버전 정리 실패 시에도 새 경로 유지
trap - EXIT
"${compose[@]}" stop "$active"
activate_scheduler "$next"
echo "Deployment complete. $next is serving traffic on $next_port."
