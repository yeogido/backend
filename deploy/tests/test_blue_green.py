"""Run with python3 -m unittest discover -s deploy/tests -v."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "blue-green.sh"
IMAGE = "example/backend@sha256:" + "a" * 64
OLD_IMAGE = "example/backend@sha256:" + "b" * 64

# 프로세스마다 셸 명령 하나를 모의 실행하고 이후 명령에 필요한 상태만 기록
MOCK = r'''
import json
import os
from pathlib import Path
import re
import sys
from urllib.parse import parse_qs, urlsplit

root = Path(os.environ["FIXTURE"])
state_file = root / "state.json"
state = json.loads(state_file.read_text())
cmd, *args = sys.argv
cmd = Path(cmd).name
slots = {"app": 8080, "app-blue": 8081, "app-green": 8082}
upstream_file = "/etc/nginx/yeogido-upstream.conf"


def record(*event):
    state["events"].append(event)
    state_file.write_text(json.dumps(state))


def option(name, default):
    return args[args.index(name) + 1] if name in args else default


def write(destination, value):
    if destination == "-":
        sys.stdout.write(value)
    elif destination != "/dev/null":
        Path(destination).write_text(value)


def curl():
    url = urlsplit(args[-1])
    scope = "public"
    port = state["upstream"]
    if url.hostname == "127.0.0.1":
        port = url.port
        scope = "direct"
        if port == 18080:
            port = state["upstream"]
            scope = "proxy"
    slot = next(name for name, number in slots.items() if number == port)
    phase = "preflight"
    if state["upstream"] != 8080:
        phase = "post_stop" if state["old_stopped"] else "switched"
    elif state["reloads"]:
        phase = "rollback"
    label = (scope, phase, slot, url.path)

    code, exit_code = 200, 0
    scenario = state["scenario"]
    if not state["running"][slot]:
        code, exit_code = (502, 0) if scope == "proxy" else (0, 7)
    if (
        scenario == "nginx_unhealthy_after_stop"
        and label == ("proxy", "post_stop", "app-blue", "/actuator/health")
    ):
        code = 503
    if (
        scenario == "stabilize_reset"
        and label == ("public", "switched", "app-blue", "/api/v1/terms")
        and sum(event[:5] == ["curl", *label] for event in state["events"]) == 2
    ):
        code, exit_code = 0, 28
    if (
        scenario == "transient"
        and (
            label == ("proxy", "switched", "app-blue", "/actuator/health")
            or label == ("direct", "post_stop", "app-blue", "/actuator/health")
        )
        and not any(event[:5] == ["curl", *label] for event in state["events"])
    ):
        code, exit_code = 0, 28

    headers = []
    nonce = parse_qs(url.query).get("deploymentProbe", [""])[0]
    wrong_nonce = ("0" if nonce.startswith("f") else "f") + nonce[1:]
    if scope == "proxy":
        headers.append(f"X-Yeogido-Upstream: 127.0.0.1:{port}")
    if url.path == "/api/v1/terms" and nonce:
        if slot != "app":
            marker = f"X-Yeogido-Deployment-Probe: {slot}:{nonce}"
            headers.append(marker)
            if scope == "public":
                if scenario == "wrong_nonce":
                    headers[-1] = f"X-Yeogido-Deployment-Probe: {slot}:{wrong_nonce}"
                if scenario == "wrong_slot":
                    headers[-1] = f"X-Yeogido-Deployment-Probe: app-green:{nonce}"
                if scenario == "numeric_nonce_alias":
                    headers[-1] = f"X-Yeogido-Deployment-Probe: {slot}:{nonce.lstrip('0')}"
                if scenario == "rollback_unverified" and phase == "post_stop":
                    headers.clear()
                if scenario == "informational":
                    headers[-1] = f"x-YEOGIDO-deployment-probe:\t{slot}:{nonce} "
        elif scope == "public":
            marker = f"X-Yeogido-Legacy-Deployment-Probe: app:{nonce}"
            if not (scenario == "legacy_missing" or
                    (scenario == "rollback_unverified" and phase == "rollback")):
                headers.append(marker)
            if scenario == "legacy_wrong_nonce":
                headers[-1] = f"X-Yeogido-Legacy-Deployment-Probe: app:{wrong_nonce}"
            if scenario == "legacy_duplicate":
                headers.append(marker)
            if scenario == "legacy_ambiguous":
                headers.append(f"X-Yeogido-Deployment-Probe: app-blue:{nonce}")

    if code:
        response = "\r\n".join([f"HTTP/2 {code}", *headers, "", ""])
        if scenario == "informational":
            response = (
                f"HTTP/1.1 103 Early Hints\r\n"
                f"X-Yeogido-Deployment-Probe: app-green:{wrong_nonce}\r\n\r\n"
                + response
            )
        write(option("-D", "/dev/null"), response)
        body = '{"status":"UP"}' if url.path == "/actuator/health" else "{}"
        write(option("-o", "-"), body)
    metrics = option("-w", "").replace(r"\n", "\n")
    metrics = re.sub(
        r"%\{([^}]+)\}",
        lambda match: f"{code:03}" if match[1] in ("http_code", "response_code") else "0.010",
        metrics,
    )
    sys.stdout.write(metrics)
    record("curl", *label, code, exit_code, len(headers))
    return exit_code


def docker():
    if args[0] == "compose":
        action = next(item for item in args if item in ("ps", "pull", "up", "start", "stop"))
        services = [service for service in [*slots, "redis"] if service in args]
        if action == "ps":
            if "--format" in args:
                if "{{.State}}" in option("--format", ""):
                    for service in services:
                        print(service, "running" if state["running"].get(service) else "exited")
                return
            for service in services:
                if state["running"].get(service):
                    print(service if "--services" in args else f"container-{service}")
            return
        if action in ("up", "start", "stop"):
            for service in services:
                state["running"][service] = action != "stop"
                if action == "up":
                    state["images"][service] = os.environ["DEPLOY_IMAGE"]
                if service == "app" and action == "stop":
                    state["old_stopped"] = True
        record("docker", action, services, os.environ["DEPLOY_IMAGE"])
        return
    if "inspect" in args:
        template = option("-f", option("--format", ""))
        if ".State.Health.Status" in template:
            print("healthy")
        elif ".State.Status" in template:
            slot = args[-1].removeprefix("container-")
            print("running" if state["running"].get(slot) else "exited")
        elif ".Config.Image" in template:
            print(state["images"][args[-1].removeprefix("container-")])
        elif "scheduler" in template:
            print("mysql-shedlock")
        else:
            print("fixture Docker inspection")
        return
    if "prune" in args or args[0] in ("stats", "ps"):
        record("docker", "prune" if "prune" in args else args[0])
        return
    raise RuntimeError(f"unexpected Docker arguments: {args}")


def sudo():
    _, action, *rest = args
    staged = root / "upstream.conf.next"
    current = root / "upstream.conf"
    if action == "tee":
        staged.write_text(sys.stdin.read())
    elif action == "chmod":
        pass
    elif action == "mv":
        staged.replace(current)
    elif action == "nginx" and rest == ["-T"]:
        print(f"include {upstream_file};\n" * 2)
    elif action == "nginx" and rest == ["-t"]:
        pass
    elif action == "nginx" and rest == ["-s", "reload"]:
        state["upstream"] = int(re.search(r":(\d+);", current.read_text())[1])
        state["reloads"] += 1
        record("nginx", "reload", state["upstream"])
    else:
        raise RuntimeError(f"unexpected sudo arguments: {args}")


if cmd == "curl":
    sys.exit(curl())
if cmd == "docker":
    docker()
elif cmd == "sudo":
    sudo()
elif cmd == "cat":
    if args == [upstream_file]:
        print((root / "upstream.conf").read_text(), end="")
    elif args == ["/proc/meminfo"]:
        available = state["mem_available"]
        if state["scenario"] == "memory_drops_on_pull" and any(
            event[:2] == ["docker", "pull"] for event in state["events"]
        ):
            available = 150000
        print(f"MemTotal: 930816 kB\nMemAvailable: {available} kB\nSwapTotal: 2096128 kB\nSwapFree: 1096128 kB")
    elif all(arg.startswith("/proc/") for arg in args):
        print("fixture /proc")
    else:
        os.execv("/bin/cat", ["/bin/cat", *args])
elif cmd == "ps":
    worker = str(43100 + state["reloads"])
    if args == ["-eo", "pid=,args="]:
        print(f"{worker} nginx: worker process")
    elif args == ["-eo", "args"]:
        print("nginx: worker process")
    elif args == ["-p", worker, "-o", "args="]:
        print("nginx: worker process")
elif cmd == "mv":
    Path(args[-2]).replace(args[-1])
elif cmd == "timeout":
    os.execvp(args[1], args[1:])
elif cmd == "awk":
    if args[-1] == "/proc/vmstat":
        print("pswpin 100\npswpout 200\npgmajfault 20\noom_kill 0")
    else:
        os.execv("/usr/bin/awk", ["/usr/bin/awk", *args])
elif cmd in ("free", "vmstat", "swapon"):
    print(f"fixture {cmd}")
elif cmd != "flock":
    raise RuntimeError(f"unexpected fixture command: {cmd}")
'''


class BlueGreenDeploymentTest(unittest.TestCase):
    def deploy(
        self,
        scenario="ok",
        *,
        pending=None,
        upstream=8080,
        blue_running=False,
        blue_image=None,
        legacy_running=True,
        shared_scheduling=False,
        mem_available=700000,
        options=(),
    ):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        tools = root / "bin"
        tools.mkdir()
        mock = tools / "mock"
        mock.write_text(f"#!{sys.executable}\n" + MOCK)
        mock.chmod(0o755)
        for command in (
            "awk", "cat", "curl", "docker", "flock", "free", "mv", "ps", "sudo", "swapon",
            "timeout", "vmstat",
        ):
            (tools / command).symlink_to(mock)
        (root / "upstream.conf").write_text(f"proxy_pass http://127.0.0.1:{upstream};\n")
        state_file = root / "state.json"
        state_file.write_text(json.dumps({
            "scenario": scenario,
            "upstream": upstream,
            "running": {"app": legacy_running, "app-blue": blue_running, "app-green": False, "redis": True},
            "images": {"app": OLD_IMAGE, "app-blue": blue_image or pending or IMAGE},
            "events": [],
            "reloads": 0,
            "old_stopped": False,
            "mem_available": mem_available,
        }))
        state_dir = root / ".deploy"
        state_dir.mkdir()
        pending_file = state_dir / "pending-switch"
        if pending:
            pending_file.write_text(f"8080 - {pending}\n")
        if shared_scheduling:
            (state_dir / "scheduling-shared").write_text("established\n")
        env = {
            "PATH": f"{tools}{os.pathsep}{os.environ['PATH']}",
            "HOME": str(root),
            "LC_ALL": "C",
            "DEPLOY_IMAGE": IMAGE,
            "HEALTH_CHECK_URL": "https://backend.example.test/actuator/health",
            "FIXTURE": str(root),
            "DEPLOY_STABILIZATION_SECONDS": "0",
            "DEPLOY_RETRY_INTERVAL_SECONDS": "0",
            "DEPLOY_PROBE_WINDOW_SECONDS": {
                "wrong_slot": "0",
                "wrong_nonce": "0",
                "numeric_nonce_alias": "0",
                "rollback_unverified": "2",
            }.get(scenario, "0" if scenario.startswith("legacy_") else "4"),
        }
        if scenario == "numeric_nonce_alias":
            # 문자열 일치 검증을 위한 숫자로만 구성된 nonce 지정
            bash_env = root / "fixed-nonce.sh"
            bash_env.write_text(
                "printf() {\n"
                '    if [[ ${1:-} == -v && ${2:-} == nonce ]]; then\n'
                "        builtin printf -v nonce '%s' 0000123400005678\n"
                "    else\n"
                '        builtin printf "$@"\n'
                "    fi\n"
                "}\n"
            )
            env["BASH_ENV"] = str(bash_env)
        result = subprocess.run(
            [shutil.which("bash"), str(SCRIPT), *options],
            cwd=root,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=20,
        )
        return result, json.loads(state_file.read_text()), state_dir

    def assert_success(self, result, state, state_dir):
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(state["upstream"], 8081)
        self.assertTrue(state["running"]["app-blue"])
        self.assertFalse(state["running"]["app"])
        self.assertFalse((state_dir / "pending-switch").exists())
        self.assertTrue((state_dir / "scheduling-shared").exists())

    def assert_no_deploy_mutation(self, state):
        self.assertEqual(state["upstream"], 8080)
        self.assertTrue(state["running"]["app"])
        self.assertFalse(state["running"]["app-blue"])
        self.assert_no_mutating_commands(state["events"])

    def assert_no_mutating_commands(self, events):
        self.assertFalse(
            any(event[:1] == ["nginx"] or event[:2] in (
                ["docker", "pull"], ["docker", "up"], ["docker", "stop"], ["docker", "start"]
            ) for event in events),
            events,
        )

    def test_normal_deploy_stabilizes_candidate_before_stopping_legacy(self):
        result, state, state_dir = self.deploy()
        self.assert_success(result, state, state_dir)
        events = state["events"]
        old_stop = next(i for i, event in enumerate(events) if event[:2] == ["docker", "stop"])
        public_blue = ["curl", "public", "switched", "app-blue", "/api/v1/terms", 200]
        self.assertGreaterEqual(sum(event[:6] == public_blue for event in events[:old_stop]), 4)

    def test_subsequent_deployment_preserves_shared_scheduling(self):
        result, state, state_dir = self.deploy(
            upstream=8081, blue_running=True, legacy_running=False, shared_scheduling=True
        )
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(state["upstream"], 8082)
        self.assertTrue(state["running"]["app-green"])
        self.assertFalse(state["running"]["app-blue"])
        self.assertFalse((state_dir / "pending-switch").exists())
        self.assertEqual((state_dir / "scheduling-shared").read_text(), "established\n")

    def test_transient_switch_and_post_stop_timeouts_are_retried(self):
        result, state, state_dir = self.deploy("transient")
        self.assert_success(result, state, state_dir)
        events = state["events"]
        for probe in (
            ["curl", "proxy", "switched", "app-blue", "/actuator/health"],
            ["curl", "direct", "post_stop", "app-blue", "/actuator/health"],
        ):
            self.assertEqual(
                [event[6] for event in events if event[:5] == probe][:2], [28, 0], result.stdout
            )

    def test_stability_window_requires_fresh_consecutive_successes_after_timeout(self):
        result, state, state_dir = self.deploy("stabilize_reset")
        self.assert_success(result, state, state_dir)
        probe = ["curl", "public", "switched", "app-blue", "/api/v1/terms"]
        exit_codes = [event[6] for event in state["events"] if event[:5] == probe]
        self.assertEqual(exit_codes[:3], [0, 0, 28], result.stdout)
        self.assertGreaterEqual(len(exit_codes[3:]), 3, result.stdout)
        self.assertEqual(set(exit_codes[3:]), {0}, result.stdout)

    def test_nginx_health_503_with_right_upstream_rolls_back_after_three_attempts(self):
        result, state, state_dir = self.deploy("nginx_unhealthy_after_stop")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(
            "phase=post_stop check=nginx_route result=unexpected_http port=8081 expected_http=200 http=503",
            result.stdout,
        )
        self.assertIn("phase=post_stop check=candidate_live attempt=3", result.stdout)
        self.assertIn("phase=rollback check=rollback result=verified", result.stdout)
        proxy = ["curl", "proxy", "post_stop", "app-blue", "/actuator/health"]
        self.assertEqual(
            [event[5:] for event in state["events"] if event[:5] == proxy],
            [[503, 0, 1]] * 3,
        )
        self.assertEqual(state["upstream"], 8080)
        self.assertTrue(state["running"]["app"])
        self.assertFalse(state["running"]["app-blue"])
        self.assertFalse((state_dir / "pending-switch").exists())

    def test_legacy_http_200_requires_one_matching_nonce_header(self):
        for scenario, reason in (
            ("legacy_missing", "missing_slot_marker"),
            ("legacy_wrong_nonce", "legacy_nonce_mismatch"),
            ("legacy_duplicate", "duplicate_legacy_marker"),
            ("legacy_ambiguous", "conflicting_markers"),
        ):
            with self.subTest(scenario=scenario):
                result, state, state_dir = self.deploy(
                    scenario, pending=OLD_IMAGE, options=("--replace-pending",)
                )
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn(f"result={reason} http=200", result.stdout)
                self.assert_no_deploy_mutation(state)
                self.assertEqual((state_dir / "pending-switch").read_text(), f"8080 - {OLD_IMAGE}\n")
                self.assertTrue(any(
                    event[:6] == ["curl", "public", "preflight", "app", "/api/v1/terms", 200]
                    for event in state["events"]
                ))

    def test_candidate_http_200_with_wrong_slot_or_nonce_rolls_back(self):
        for scenario in ("wrong_slot", "wrong_nonce", "numeric_nonce_alias"):
            with self.subTest(scenario=scenario):
                result, state, state_dir = self.deploy(scenario)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertEqual(state["upstream"], 8080)
                self.assertTrue(state["running"]["app"])
                self.assertFalse(state["running"]["app-blue"])
                self.assertFalse(state["old_stopped"])
                self.assertFalse((state_dir / "pending-switch").exists())
                self.assertTrue(any(
                    event[:6] == ["curl", "public", "switched", "app-blue", "/api/v1/terms", 200]
                    for event in state["events"]
                ))

    def test_final_header_block_and_ows_are_parsed(self):
        self.assert_success(*self.deploy("informational"))

    def test_failed_rollback_proof_keeps_both_slots_and_pending(self):
        result, state, state_dir = self.deploy("rollback_unverified")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertTrue(state["old_stopped"])
        self.assertIn("phase=post_stop check=resources", result.stdout)
        self.assertIn("phase=rollback check=rollback result=unverified", result.stdout)
        self.assertEqual(state["upstream"], 8080)
        self.assertTrue(state["running"]["app"])
        self.assertTrue(state["running"]["app-blue"])
        self.assertTrue((state_dir / "pending-switch").exists())
        self.assertFalse((state_dir / "scheduling-shared").exists())
        self.assertTrue(any(
            event[:7] == ["curl", "public", "rollback", "app", "/api/v1/terms", 200, 0]
            for event in state["events"]
        ))

    def test_resume_matching_pending_with_legacy_serving_and_blue_stopped(self):
        self.assert_success(*self.deploy(pending=IMAGE))

    def test_replace_pending_requires_explicit_different_digest(self):
        result, state, state_dir = self.deploy(pending=OLD_IMAGE)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assert_no_deploy_mutation(state)
        self.assertEqual((state_dir / "pending-switch").read_text(), f"8080 - {OLD_IMAGE}\n")
        result, state, state_dir = self.deploy(pending=OLD_IMAGE, options=("--replace-pending",))
        self.assert_success(result, state, state_dir)
        self.assertEqual(state["images"]["app-blue"], IMAGE)

    def test_replace_pending_refuses_nginx_route_to_candidate(self):
        for blue_running in (False, True):
            with self.subTest(blue_running=blue_running):
                result, state, state_dir = self.deploy(
                    pending=OLD_IMAGE, upstream=8081, blue_running=blue_running,
                    blue_image=IMAGE, options=("--replace-pending",),
                )
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn("Nginx is routing to the candidate", result.stdout)
                self.assertEqual(state["upstream"], 8081)
                self.assertEqual(state["running"]["app-blue"], blue_running)
                self.assert_no_mutating_commands(state["events"])
                self.assertEqual((state_dir / "pending-switch").read_text(), f"8080 - {OLD_IMAGE}\n")

    def test_resume_after_switch_reuses_the_running_candidate(self):
        result, state, state_dir = self.deploy(pending=IMAGE, upstream=8081, blue_running=True)
        self.assert_success(result, state, state_dir)
        self.assertFalse(any(event[:2] in (["docker", "up"], ["nginx", "reload"])
                             for event in state["events"]))

    def test_low_memory_blocks_image_pull_and_preserves_pending(self):
        result, state, state_dir = self.deploy(
            pending=OLD_IMAGE, options=("--replace-pending",), mem_available=150000
        )
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assert_no_deploy_mutation(state)
        self.assertIn("check=resources end", result.stdout)
        self.assertEqual((state_dir / "pending-switch").read_text(), f"8080 - {OLD_IMAGE}\n")

    def test_memory_drop_during_pull_blocks_candidate_start(self):
        result, state, state_dir = self.deploy("memory_drops_on_pull")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertTrue(any(event[:2] == ["docker", "pull"] for event in state["events"]))
        self.assertFalse(any(event[:2] == ["docker", "up"] for event in state["events"]))
        self.assertEqual(state["upstream"], 8080)
        self.assertTrue(state["running"]["app"])
        self.assertFalse((state_dir / "pending-switch").exists())


if __name__ == "__main__":
    unittest.main()
