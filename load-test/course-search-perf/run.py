#!/usr/bin/env python3
"""일회용 루프백 환경에서 #461 성능 측정"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import time
from contextlib import ExitStack, contextmanager
from urllib.parse import urlencode
from urllib.request import urlopen
from zipfile import ZipFile

from fixture import FIRST_ID, FULL_QUERY, TERM, mock_ai, seed


HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
SCENARIO = REPO / "load-test/scenarios/course-search-perf.js"
SCHEMA = "search_bench"
ENDPOINT = "/api/v1/courses"
DELAYS = dict(generation_ms=30, query_ms=15, batch_ms=20)
EMBEDDING_COLUMNS = "course_id, model, dimensions, source_hash, vector_json, indexed_at"


def command(args, **kwargs):
    return subprocess.run([str(arg) for arg in args], check=True, text=True, **kwargs)


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


@contextmanager
def service(args, logfile, work, env=None):
    with logfile.open("w") as log:
        process = subprocess.Popen([str(arg) for arg in args], cwd=work, env=env,
                                   stdout=log, stderr=subprocess.STDOUT)
        try:
            yield process
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=12)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def wait_for(process, probe, log, seconds=60):
    deadline = time.monotonic() + seconds
    while process.poll() is None and time.monotonic() < deadline:
        try:
            return probe()
        except (OSError, subprocess.CalledProcessError):
            time.sleep(0.3)
    raise RuntimeError(f"Service {process.pid} failed or timed out. See {log}")


def fetch(url, timeout=5):
    with urlopen(url, timeout=timeout) as response:
        return json.load(response)


def diff(before, after):
    return {key: after[key] - before[key] for key in before}


def isolated_env():
    # 운영체제와 도구의 환경 변수만 전달하고 앱 설정은 테스트 인자로 지정
    allowed = ("PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL", "TMPDIR", "SYSTEMROOT")
    return {key: os.environ[key] for key in allowed if key in os.environ}


def prepare(jar, work):
    with ZipFile(jar) as archive:
        for path in archive.namelist():
            if path.startswith(("BOOT-INF/lib/", "BOOT-INF/classes/")):
                archive.extract(path, work)
    app_path = f"{work}/BOOT-INF/classes{os.pathsep}{work}/BOOT-INF/lib/*"
    compiled = work / "harness"
    compiled.mkdir()
    command(["javac", "-cp", app_path, "-d", compiled, HERE / "PerfAgent.java", HERE / "PerfHarness.java"])
    manifest = work / "agent.mf"
    manifest.write_text("Premain-Class: perf.PerfAgent\n")
    agent = work / "perf-agent.jar"
    command(["jar", "cfm", agent, manifest, "-C", compiled, "."])
    return agent, f"{compiled}{os.pathsep}{app_path}"


@contextmanager
def database(work):
    data = work / "mysql"
    data.mkdir()
    logfile = work / "mysql.log"
    mysql_port = port()
    mysql_socket = work / "mysql.sock"
    with (work / "mysql-init.log").open("w") as log:
        command(["mysqld", "--no-defaults", "--initialize-insecure", f"--datadir={data}"],
                cwd=work, stdout=log, stderr=subprocess.STDOUT)
    args = ["mysqld", "--no-defaults", f"--datadir={data}", f"--port={mysql_port}", "--bind-address=127.0.0.1",
            f"--socket={mysql_socket}", "--mysqlx=OFF", "--innodb-buffer-pool-size=128M",
            "--skip-log-bin", "--local-infile=0"]
    mysql = ["mysql", "--no-defaults", f"--socket={mysql_socket}", "-uroot", "--batch", "--skip-column-names",
             "--default-character-set=utf8mb4"]
    with service(args, logfile, work) as process:
        wait_for(process, lambda: command(mysql, input="select 1", capture_output=True), logfile)
        command(mysql, input=f"create database {SCHEMA} character set utf8mb4 collate utf8mb4_unicode_ci;")
        def sql(statement):
            return command([*mysql, SCHEMA], input=statement, capture_output=True).stdout
        yield mysql_port, sql


@contextmanager
def redis(work):
    redis_port = port()
    logfile = work / "redis.log"
    with service(["redis-server", "--bind", "127.0.0.1", "--port", redis_port, "--save", "",
                  "--appendonly", "no", "--dir", work], logfile, work) as process:
        wait_for(process, lambda: command(["redis-cli", "-p", redis_port, "ping"], capture_output=True), logfile)
        yield redis_port


@contextmanager
def app(work, name, artifacts, mysql_port, redis_port, mock, ai, embedding, batch=20):
    agent, classpath = artifacts
    app_port = port()
    base = f"http://127.0.0.1:{app_port}"
    logfile = work / f"{name}.log"
    args = [
        "java", "-Xms512m", "-Xmx512m", "-XX:+UseG1GC", f"-Xlog:gc:file={work}/{name}-gc.log",
        f"-javaagent:{agent}", "-cp", classpath, "perf.PerfHarness",
        f"--server.port={app_port}", "--server.address=127.0.0.1",
        f"--spring.datasource.url=jdbc:mysql://127.0.0.1:{mysql_port}/{SCHEMA}?sslMode=DISABLED&allowPublicKeyRetrieval=true",
        "--spring.datasource.username=root", "--spring.datasource.password=",
        "--spring.datasource.hikari.maximum-pool-size=10", "--spring.datasource.hikari.minimum-idle=2",
        f"--spring.data.redis.port={redis_port}", "--spring.data.redis.host=127.0.0.1",
        "--app.tour-api.sync-enabled=false", "--app.place-overview.pending.enabled=false",
        "--app.place-overview.retry.enabled=false", "--app.course-search.embedding.initial-delay-ms=86400000",
        "--app.course-search.embedding.session-ttl-seconds=120", f"--app.course-search.enabled={str(ai).lower()}",
        f"--app.course-search.embedding.enabled={str(embedding).lower()}",
        f"--app.course-search.embedding.index-batch-size={batch}", f"--app.gemini.base-url={mock.base_url}",
        "--app.gemini.api-key=loopback", "--cloud.aws.credentials.access-key=loopback",
        "--cloud.aws.credentials.secret-key=loopback", "--cloud.aws.region.static=ap-northeast-2",
        "--cloud.aws.cloudfront.domain=example.invalid", "--app.s3.bucket=loopback",
        "--logging.level.org.hibernate.SQL=WARN", "--logging.level.org.hibernate.orm.jdbc.bind=WARN",
    ]
    with service(args, logfile, work, env=isolated_env()) as process:
        wait_for(process, lambda: fetch(f"{base}/__perf/resources"), logfile)
        yield base, process.pid


def index_pass(base, mock):
    before = mock.snapshot()
    started = time.monotonic()
    result = fetch(f"{base}/__perf/index", timeout=300)
    result["elapsedMs"] = (time.monotonic() - started) * 1000
    result["mock"] = diff(before, mock.snapshot())
    return result


def index_digest(sql):
    return hashlib.sha256(sql("select course_id, model, dimensions, source_hash, vector_json "
                              "from course_embedding order by course_id").encode()).hexdigest()


def jar_digest(jar):
    digest = hashlib.sha256()
    with jar.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run_index(base, sql, size, mock, repeats, batch, baseline):
    rows = []
    for repeat in range(1, repeats + 1):
        # 캐시 예열 순서의 영향을 줄이기 위해 짝수 회차에서 전체·선별 갱신 순서 반전
        strategies = (["full-5pct", "selected-5pct", "selected-0pct"] if repeat % 2
                      else ["selected-0pct", "selected-5pct", "full-5pct"])
        if batch == 1:
            strategies = ["selected-5pct"]
        for strategy in strategies:
            changed = strategy != "selected-0pct"
            sql("update course set description=replace(description, ' 검증변경', ''); "
                "delete from course_embedding; "
                f"insert into course_embedding ({EMBEDDING_COLUMNS}) "
                f"select {EMBEDDING_COLUMNS} from bench_base;")
            if changed:
                sql(f"update course set description=concat(description, ' 검증변경') "
                    f"where mod(id - {FIRST_ID}, 20)=0;")
            if strategy.startswith("full"):
                sql("update course_embedding set source_hash=repeat('0',64);")
            result = index_pass(base, mock)
            expected = size if strategy.startswith("full") else (size + 19) // 20 if changed else 0
            assert result["saved"] == result["mock"]["documents"] == expected, result
            if not changed:
                expected_calls = 0
            elif strategy.startswith("full") or batch == 1:
                expected_calls = (expected + batch - 1) // batch
            else:
                # 변경 코스를 균등 배치한 조건에서 코스 100건당 갱신 대상 최대 5건
                expected_calls = (size + 99) // 100
            assert result["mock"]["batchEmbedContents"] == expected_calls, result
            assert not result["mock"]["errors"], result
            signature = index_digest(sql)
            key = "changed" if changed else "original"
            baseline.setdefault(key, signature)
            assert signature == baseline[key], (strategy, signature, baseline[key])
            assert not changed or signature != baseline["original"]
            rows.append(dict(result, size=size, batch=batch, strategy=strategy, trial=repeat, digest=signature))
            print(f"index {size} {strategy} batch={batch} trial={repeat}: {result['elapsedMs']:.1f} ms", flush=True)
    return rows


def verify_path(base, case, size):
    semantic = case == "semantic"
    query = dict(keyword=TERM if case == "keyword" else FULL_QUERY, sort="LATEST", courseType="OFFICIAL", size=10)
    first = fetch(f"{base}{ENDPOINT}?{urlencode(query)}")["result"]
    chosen = [FIRST_ID + offset for offset in range(size) if (offset % 2 == 1) == semantic][::-1]
    assert [row["courseId"] for row in first["items"]] == chosen[:10], first
    pages = [chosen[:10]]
    if semantic:
        query.update(cursorId=first["cursorId"], cursorValue=first["cursorValue"])
        second = fetch(f"{base}{ENDPOINT}?{urlencode(query)}")["result"]
        assert [row["courseId"] for row in second["items"]] == chosen[10:20], second
        pages.append(chosen[10:20])
    return {"case": case, "size": size, "expectedPages": pages}


def verify_vector_stages(stages, requests, vector_count, read_path):
    expected = {"vector_read": requests, "cosine": requests * vector_count}
    if read_path == "baseline":
        expected.update(vector_query=requests, vector_parse=requests * vector_count,
                        vector_metadata_query=0, vector_payload_query=0)
    else:
        expected.update(vector_query=0, vector_parse=0, vector_metadata_query=requests, vector_payload_query=0)
    for stage, count in expected.items():
        actual = stages.get(stage, {}).get("calls", 0)
        assert actual == count, (stage, count, actual, stages)


def run_k6(base, pid, case, size, vus, seconds, trial, mock, work, read_path, warmup=False):
    name = f"{size}-{case}-{vus}-{'warm' if warmup else trial}"
    summary = work / f"{name}.summary.json"
    logfile = work / f"{name}.log"
    env = dict(isolated_env(), BASE_URL=base, CASE=case, VUS=str(vus), DURATION=f"{seconds}s",
               OUTPUT=str(summary), VERBOSE="true")
    args = ["k6", "run", "--quiet", "--no-usage-report", "--no-color", SCENARIO]
    fetch(f"{base}/__perf/stages")
    before = mock.snapshot()
    samples = []
    started = time.monotonic()
    with service(args, logfile, work, env=env) as process:
        while process.poll() is None:
            if not warmup:
                sample = fetch(f"{base}/__perf/resources")
                sample["seconds"] = time.monotonic() - started
                sample["rssKiB"] = int(command(["ps", "-o", "rss=", "-p", pid], capture_output=True).stdout.strip())
                samples.append(sample)
            time.sleep(1 if not warmup else 0.25)
        if process.returncode:
            raise RuntimeError(f"k6 failed for {name}. See {logfile}")
    stages = fetch(f"{base}/__perf/stages", timeout=45)
    stats = json.loads(summary.read_text())
    assert stages["requests"] == stats["requests"], (stages["requests"], stats)
    if warmup:
        return None
    calls = diff(before, mock.snapshot())
    if case in ("page", "replay"):
        calls["generateContent"] -= 1
        calls["embedContent"] -= 1
    expected_generation = stats["requests"] if case in ("natural", "semantic", "replay") else 0
    expected_query = stats["requests"] if case in ("semantic", "replay") else 0
    assert calls == dict(generateContent=expected_generation, embedContent=expected_query, batchEmbedContents=0,
                         documents=0, errors=0), calls
    result = dict(stats, size=size, trial=trial, mock=calls, resources=samples,
                  stages={stage: {"calls": count, "msPerRequest": ms / stats["requests"]}
                          for stage, (count, ms) in stages["stages"].items()})
    verify_vector_stages(result["stages"], expected_query, size, read_path)
    print(f"k6 {name}: n={stats['requests']} p95={stats['responseMs']['p(95)']:.2f} ms", flush=True)
    return result


def run(args):
    output = args.output.resolve()
    output.mkdir(parents=True)
    jar = args.jar.resolve()
    artifacts = prepare(jar, output)
    results = dict(commit=command(["git", "rev-parse", "HEAD"], cwd=REPO, capture_output=True).stdout.strip(),
                   jarSha256=jar_digest(jar), vectorReadPath=args.vector_read_path,
                   delays=DELAYS, trials=args.repeats, warmupSeconds=args.warmup, load=[], index=[], correctness=[])
    for size in args.sizes:
        work = output / str(size)
        work.mkdir()
        with ExitStack() as stack:
            mysql_port, sql = stack.enter_context(database(work))
            redis_port = stack.enter_context(redis(work))
            mock = stack.enter_context(mock_ai(**DELAYS))
            def start(name, ai, embedding, batch=20):
                return app(work, name, artifacts, mysql_port, redis_port, mock, ai, embedding, batch)

            def measure(base, pid, cases):
                for vus in args.vus:
                    for case in cases:
                        run_k6(base, pid, case, size, vus, args.warmup, 0, mock, work, args.vector_read_path, warmup=True)
                    for trial in range(1, args.repeats + 1):
                        ordered = cases if trial % 2 else cases[::-1]
                        for case in ordered:
                            result = run_k6(base, pid, case, size, vus, args.duration, trial, mock, work,
                                            args.vector_read_path)
                            results["load"].append(result)
                            save()

            def save():
                (output / "results.json").write_text(json.dumps(results, indent=2, ensure_ascii=False) + "\n")

            seeded = False

            def seed_once():
                nonlocal seeded
                if not seeded:
                    seed(sql, size)
                    seeded = True

            semantic_cases = [case for case in ("semantic", "page", "replay") if case in args.cases]
            if semantic_cases:
                with start("semantic", True, True) as (base, pid):
                    seed_once()
                    initial = index_pass(base, mock)
                    assert initial["saved"] == initial["mock"]["documents"] == size, initial
                    assert "index_batch" in initial["stages"], initial
                    # 의미 검색 워밍업 전 변경 없는 인덱싱 실행
                    index_pass(base, mock)
                    if not args.skip_index_comparison:
                        sql(f"create table bench_base as select {EMBEDDING_COLUMNS} from course_embedding;")
                        baseline = {"original": index_digest(sql)}
                        results["index"].extend(run_index(base, sql, size, mock, args.repeats, 20, baseline))
                    results["correctness"].append(verify_path(base, "semantic", size))
                    save()
                    measure(base, pid, semantic_cases)
                if not args.skip_index_comparison:
                    with start("single", True, True, batch=1) as (base, _):
                        run_index(base, sql, size, mock, 1, 1, baseline)
                        results["index"].extend(run_index(base, sql, size, mock, args.repeats, 1, baseline))
                        save()
            for case in ("keyword", "natural"):
                if case not in args.cases:
                    continue
                with start(case, case == "natural", False) as (base, pid):
                    seed_once()
                    results["correctness"].append(verify_path(base, case, size))
                    measure(base, pid, [case])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=REPO / "build/libs/backend-0.0.1-SNAPSHOT.jar")
    parser.add_argument("--output", type=Path, required=True, help="new directory for disposable processes and data")
    parser.add_argument("--sizes", nargs="+", type=int, default=[100, 1000])
    parser.add_argument("--vus", nargs="+", type=int, default=[1, 16])
    parser.add_argument("--warmup", type=int, default=12)
    parser.add_argument("--duration", type=int, default=10)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--vector-read-path", choices=("baseline", "cache"), default="cache",
                        help="expected vector query path in the benchmark JAR")
    parser.add_argument("--skip-index-comparison", action="store_true",
                        help="build the initial index and skip separate index-vs-index timings")
    cases = ["keyword", "natural", "semantic", "page", "replay"]
    parser.add_argument("--cases", nargs="+", choices=cases, default=cases)
    run(parser.parse_args())
