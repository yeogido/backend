"""#461 성능 측정용 합성 코스 데이터와 루프백 Gemini 모의 서버"""

import hashlib
import json
import socket
import time
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Lock, Thread


FIRST_ID = 900001
FULL_QUERY = "바다 산책을 즐기는 여행"
TERM = "해안"
SEMANTIC_MARKER = "바닷가 산책"
DIMENSIONS = 768


def seed(mysql_execute, count):
    """앱의 마이그레이션을 마친 빈 스키마에 테스트 데이터 삽입"""
    if not isinstance(count, int) or count < 40:
        raise ValueError("At least 40 courses are needed for two pages in each search path")

    date = "'2026-01-01 00:00:00'"
    courses = []
    items = []
    for offset in range(count):
        course_id = FIRST_ID + offset
        lexical = offset % 2 == 0
        title = f"{'해안 전망' if lexical else '푸른 수평선'} 코스 {course_id}"
        description = "전망대에서 사진 찍기" if lexical else SEMANTIC_MARKER
        courses.append(
            f"({course_id}, {FIRST_ID}, '{title}', '{description}', 'OFFICIAL', "
            f"'DAY_TRIP', 'WALK', 'FRIEND', 1, {date}, {date})"
        )
        items.extend([
            f"({course_id}, {FIRST_ID}, 'PLACE', 1, 1, {date}, {date})",
            f"({course_id}, {FIRST_ID + 1}, 'PLACE', 1, 2, {date}, {date})",
        ])

    course_rows = ",\n".join(courses)
    item_rows = ",\n".join(items)
    mysql_execute(f"""
        SET NAMES utf8mb4;
        START TRANSACTION;
        INSERT INTO region (id, name, full_name, type, latitude, longitude, created_at, updated_at)
        VALUES ({FIRST_ID}, '실험시', '실험시', 'REGION', 37.1, 129.1, {date}, {date});
        INSERT INTO place (id, region_id, external_place_id, source, name, latitude, longitude,
                           overview, overview_status, created_at, updated_at)
        VALUES ({FIRST_ID}, {FIRST_ID}, 'perf-461-1', 'KAKAO', '전망대', 37.1, 129.1,
                '언덕에서 경치를 볼 수 있는 곳', 'COMPLETED', {date}, {date}),
               ({FIRST_ID + 1}, {FIRST_ID}, 'perf-461-2', 'KAKAO', '산책로', 37.2, 129.2,
                '도보로 둘러볼 수 있는 길', 'COMPLETED', {date}, {date});
        INSERT INTO course (id, region_id, title, description, course_type, duration_type,
                            transport_type, companion_type, total_days, created_at, updated_at)
        VALUES {course_rows};
        INSERT INTO course_item (course_id, place_id, item_type, day_no, order_no, created_at, updated_at)
        VALUES {item_rows};
        COMMIT;
    """)


def embedding(text, semantic_match):
    # 거의 직교하는 두 군집으로 후보 집합을 재현하고 군집 내 밀집 벡터에 문서 변경 반영
    digest = hashlib.shake_256(text.encode()).digest(DIMENSIONS - 2)
    values = [1.0, 0.0] if semantic_match else [0.0, 1.0]
    values.extend((component - 127.5) / 5000 for component in digest)
    return {"values": values}


def embedding_text(payload, task_type):
    if payload["taskType"] != task_type or payload["outputDimensionality"] != DIMENSIONS:
        raise ValueError("unexpected embedding task or dimensions")
    return payload["content"]["parts"][0]["text"]


class MockAI(ThreadingHTTPServer):
    request_queue_size = 128

    def __init__(self, delays):
        self.delays = {operation: delay / 1000 for operation, delay in delays.items()}
        self.counts = dict.fromkeys([*delays, "documents", "errors"], 0)
        self.count_lock = Lock()
        super().__init__(("127.0.0.1", 0), MockAIHandler)

    @property
    def base_url(self):
        return f"http://127.0.0.1:{self.server_port}/v1beta"

    def snapshot(self):
        with self.count_lock:
            return self.counts.copy()

    def record(self, operation, document_count=0):
        with self.count_lock:
            self.counts[operation] += 1
            self.counts["documents"] += document_count


class MockAIHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    def do_POST(self):
        prefix, separator, operation = self.path.rpartition(":")
        if not separator or not prefix.startswith("/v1beta/models/") or operation not in self.server.delays:
            self.server.record("errors")
            self.respond(404, {"error": "unknown mock endpoint"})
            return
        try:
            payload = json.loads(self.read_body())
            response, document_count = self.build_response(operation, payload)
        except (KeyError, ValueError, IndexError, TypeError) as failure:
            self.server.record("errors")
            self.respond(400, {"error": str(failure)})
            return

        self.server.record(operation, document_count)
        time.sleep(self.server.delays[operation])
        self.respond(200, response)

    def read_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers["Content-Length"]))
        body = bytearray()
        while True:
            size = int(self.rfile.readline().split(b";", 1)[0].strip(), 16)
            if size == 0:
                while self.rfile.readline() not in (b"\r\n", b""):
                    pass
                return body
            body.extend(self.rfile.read(size))
            if self.rfile.read(2) != b"\r\n":
                raise ValueError("invalid chunk boundary")

    def build_response(self, operation, payload):
        if operation == "generateContent":
            query = json.loads(payload["contents"][0]["parts"][0]["text"])["query"]
            if query != FULL_QUERY:
                raise ValueError("unexpected generation query")
            interpreted = {
                "supported": True,
                "region": None,
                "durationType": None,
                "transportType": None,
                "companionType": None,
                "terms": [TERM],
                "totalDays": None,
            }
            return {"candidates": [{"finishReason": "STOP", "content": {
                "parts": [{"text": json.dumps(interpreted, ensure_ascii=False)}],
            }}]}, 0
        if operation == "embedContent":
            text = embedding_text(payload, "RETRIEVAL_QUERY")
            if text != TERM:
                raise ValueError("unexpected query embedding text")
            return {"embedding": embedding(text, True)}, 0
        texts = [embedding_text(request, "RETRIEVAL_DOCUMENT") for request in payload["requests"]]
        return {"embeddings": [embedding(text, SEMANTIC_MARKER in text) for text in texts]}, len(texts)

    def respond(self, status, payload):
        body = json.dumps(payload, separators=(",", ":"), ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, message, *args):
        # 부하 측정에서 요청별 로깅 비용을 제거하기 위한 로그 생략
        pass


@contextmanager
def mock_ai(generation_ms=30, query_ms=15, batch_ms=20):
    """운영체제가 할당한 루프백 포트에서 결정적 Gemini 모의 서버 실행"""
    delays = {"generateContent": generation_ms, "embedContent": query_ms, "batchEmbedContents": batch_ms}
    with MockAI(delays) as mock:
        thread = Thread(target=mock.serve_forever, daemon=True)
        thread.start()
        try:
            yield mock
        finally:
            mock.shutdown()
            thread.join()
