#!/usr/bin/env python3
"""일회용 MySQL과 Redis를 공유하는 두 앱의 캐시 갱신 및 커서 일관성 검증"""

import argparse
import json
from contextlib import ExitStack
from pathlib import Path
from urllib.parse import urlencode
from urllib.request import Request, urlopen

from fixture import DIMENSIONS, FIRST_ID, FULL_QUERY, mock_ai, seed
from run import DELAYS, EMBEDDING_COLUMNS, ENDPOINT, REPO, app, database, fetch, index_pass, prepare, redis


def search(base, cursor=None, measure=False):
    query = dict(keyword=FULL_QUERY, sort="LATEST", courseType="OFFICIAL", size=10)
    if cursor is not None:
        query.update(cursorId=cursor["cursorId"], cursorValue=cursor["cursorValue"])
    headers = {"X-Perf-Measure": "true"} if measure else {}
    with urlopen(Request(f"{base}{ENDPOINT}?{urlencode(query)}", headers=headers), timeout=15) as response:
        body = json.load(response)
    assert body["isSuccess"], body
    return body["result"]


def expect_page(page, ids, has_next=True):
    assert [item["courseId"] for item in page["items"]] == ids, page
    assert page["cursorId"] == ids[-1] and page["hasNext"] == has_next, page


def expect_stages(base, metadata, payload, parses, checkouts):
    measurement = fetch(f"{base}/__perf/stages")
    assert measurement["requests"] == 1, measurement
    expected = dict(vector_metadata_query=metadata, vector_payload_query=payload, vector_parse=parses,
                    vector_parse_with_db_hold=0, db_checkout=checkouts, db_hold=checkouts)
    for stage, count in expected.items():
        assert measurement["stages"].get(stage, [0])[0] == count, measurement
    return measurement["stages"]


def verify_backfill(sql, size):
    sql("create table legacy_embedding like course_embedding; "
        "alter table legacy_embedding drop index idx_course_embedding_vector_version, drop column vector_digest; "
        f"insert into legacy_embedding ({EMBEDDING_COLUMNS}) select {EMBEDDING_COLUMNS} from course_embedding;")
    migration = REPO / "src/main/resources/db/migration/V57__add_course_embedding_vector_digest.sql"
    sql(migration.read_text().replace("ALTER TABLE course_embedding", "ALTER TABLE legacy_embedding", 1))
    backfilled = sql("select count(*) from legacy_embedding where vector_digest = sha2(vector_json, 256)")
    assert int(backfilled) == size, backfilled


def verify(output, jar, size):
    output.mkdir(parents=True)
    artifacts = prepare(jar, output)
    stages = {}
    with ExitStack() as stack:
        mysql_port, sql = stack.enter_context(database(output))
        redis_port = stack.enter_context(redis(output))
        mock = stack.enter_context(mock_ai(**DELAYS))
        primary, _ = stack.enter_context(app(output, "primary", artifacts, mysql_port, redis_port, mock, True, True))
        seed(sql, size)
        assert index_pass(primary, mock)["saved"] == size
        verify_backfill(sql, size)
        vector_bytes, digest_bytes = map(int, sql("select sum(octet_length(vector_json)), "
                                                "sum(octet_length(vector_digest) + 8) from course_embedding").split())
        peer, _ = stack.enter_context(app(output, "peer", artifacts, mysql_port, redis_port, mock, True, True))

        ids = list(range(FIRST_ID + 1, FIRST_ID + size, 2))[::-1]
        victim = ids[12]
        affected = [course_id for course_id in ids if course_id != victim]
        for name, base in (("primary", primary), ("peer", peer)):
            expect_page(search(base, measure=True), ids[:10])
            stages[f"{name}Cold"] = expect_stages(base, 2, (size + 499) // 500, size, 3)
        cursor = search(primary, measure=True)
        expect_page(cursor, ids[:10])
        stages["warm"] = expect_stages(primary, 1, 0, 0, 2)
        calls_before_paging = mock.snapshot()
        page = cursor
        for offset in range(10, len(ids), 10):
            base = peer if offset % 20 == 10 else primary
            page = search(base, page)
            expect_page(page, ids[offset:offset + 10], offset + 10 < len(ids))
        assert mock.snapshot() == calls_before_paging

        where = f"where course_id = {victim}"
        version = f"select vector_digest, source_hash, indexed_at from course_embedding {where}"
        original_version = sql(version)
        model, encoded = sql(f"select model, hex(vector_json) from course_embedding {where}").strip().split("\t")
        corrupt = f"update course_embedding set vector_json = '[0]' {where};"
        sql(f"start transaction; {corrupt} rollback;")
        assert sql(version) == original_version
        expect_page(search(peer, search(primary)), ids[10:20])

        sql(corrupt)
        changed_version = sql(version).strip().split("\t")
        assert changed_version[0] != original_version.strip().split("\t")[0]
        assert changed_version[1:] == original_version.strip().split("\t")[1:]
        assert sql(f"select vector_digest = sha2(vector_json, 256) from course_embedding {where}").strip() == "1"
        for name, base in (("primary", primary), ("peer", peer)):
            fresh = search(base, measure=True)
            expect_page(fresh, affected[:10])
            expect_page(search(base, fresh), affected[10:20])
            stages[f"{name}Changed"] = expect_stages(base, 2, 1, 1, 3)
            expect_page(search(base, cursor), ids[10:20])

        sql(f"update course_embedding set vector_json = unhex('{encoded}') {where};")
        assert sql(version) == original_version
        expect_page(search(peer, search(primary)), ids[10:20])
        sql(f"update course set deleted_at = current_timestamp where id = {victim};")
        expect_page(search(peer, search(peer)), affected[10:20])
        expect_page(search(primary, cursor), affected[10:20])

        plan = sql("explain select e.course_id, e.vector_digest from course_embedding e "
                   "join course c on c.id = e.course_id where c.deleted_at is null "
                   f"and e.model = '{model}' and e.dimensions = {DIMENSIONS} order by e.course_id;")
        result = {"courses": size, "updatedCourse": victim, "stages": stages, "metadataExplain": plan,
                  "vectorJsonBytes": vector_bytes, "idAndDigestBytes": digest_bytes,
                  "checks": ["backfill", "cold", "warm", "rollback", "direct-update",
                             "shared-cursor-through-last-page", "restore", "soft-delete"]}
        (output / "correctness.json").write_text(json.dumps(result, indent=2) + "\n")
        print(json.dumps(result, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=REPO / "build/libs/backend-0.0.1-SNAPSHOT.jar")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--size", type=int, default=1000)
    args = parser.parse_args()
    if args.size < 44:
        parser.error("--size must be at least 44")
    verify(args.output.resolve(), args.jar.resolve(), args.size)
