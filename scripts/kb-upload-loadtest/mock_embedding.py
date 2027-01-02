#!/usr/bin/env python3
"""知识库上传压测用可控 Embedding 模拟服务（DashScope 兼容 HTTP 接口）。

仅监听本机；实现 POST /api/v1/services/embeddings/text-embedding/text-embedding，
返回 1024 维确定性向量（字符 trigram 哈希 + 唯一标记加权），并提供控制接口：
  POST /__control/config   {"delay_ms": 0, "rules": [{"id","match","mode","times","delay_ms"}]}
  POST /__control/release  {"id": "rule-id"}
  GET  /__control/state
  POST /__control/reset
规则 mode: delay / hold / fail429；times=-1 表示持续生效。全部状态在内存中。
"""
import hashlib
import json
import math
import re
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DIM = 1024
CC = threading.Condition()
CONFIG = {"delay_ms": 0, "rules": []}
RULES = []
HOLDS = {}
REQUESTS = []
STATS = {"total": 0, "ok": 0, "err429": 0}
MARKER_RE = re.compile(r"[A-Z][A-Z0-9]*(?:-[A-Z0-9]+)+")


def embed_vector(text):
    vec = [0.0] * DIM
    s = text or ""
    grams = [s] if len(s) < 3 else [s[i:i + 3] for i in range(len(s) - 2)]
    for g in grams[:4000]:
        h = int.from_bytes(hashlib.md5(g.encode("utf-8")).digest()[:4], "big") % DIM
        vec[h] += 1.0
    for marker in sorted(set(MARKER_RE.findall(s))):
        h = int.from_bytes(hashlib.md5(("MARKER:" + marker).encode("utf-8")).digest()[:4], "big") % DIM
        vec[h] += 25.0
    norm = math.sqrt(sum(x * x for x in vec))
    if norm > 0:
        vec = [round(x / norm, 6) for x in vec]
    return vec


def reset_state(keep_config=False):
    with CC:
        REQUESTS.clear()
        HOLDS.clear()
        STATS.update({"total": 0, "ok": 0, "err429": 0})
        if not keep_config:
            CONFIG["delay_ms"] = 0
            CONFIG["rules"] = []
            RULES.clear()


def configure(payload):
    with CC:
        CONFIG["delay_ms"] = int(payload.get("delay_ms", 0) or 0)
        CONFIG["rules"] = list(payload.get("rules", []) or [])
        RULES.clear()
        for raw in CONFIG["rules"]:
            rule = dict(raw)
            rule.setdefault("times", -1)
            RULES.append(rule)
        HOLDS.clear()
        if payload.get("reset_log", True):
            REQUESTS.clear()
            STATS.update({"total": 0, "ok": 0, "err429": 0})


def pick_action(joined):
    with CC:
        STATS["total"] += 1
        delay_ms = CONFIG["delay_ms"]
        for rule in RULES:
            if rule.get("match") and rule["match"] in joined:
                times = int(rule.get("times", -1))
                if times == 0:
                    continue
                if times > 0:
                    rule["times"] = times - 1
                return rule, delay_ms
        return None, delay_ms


def handle_held(rule):
    rid = rule.get("id") or rule.get("match")
    with CC:
        hold = HOLDS.get(rid)
        if hold is None:
            hold = {"id": rid, "event": threading.Event(), "arrived_at": None, "released_at": None}
            HOLDS[rid] = hold
        hold["arrived_at"] = time.time()
        arr = hold["arrived_at"]
    hold["event"].wait(timeout=180)
    with CC:
        if hold["released_at"] is None:
            hold["released_at"] = time.time()
        rel = hold["released_at"]
    return rid, arr, rel


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        return

    def _json(self, status, body, headers=None):
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        for key, value in (headers or {}).items():
            self.send_header(key, str(value))
        self.end_headers()
        self.wfile.write(data)

    def _body(self):
        if "chunked" in (self.headers.get("Transfer-Encoding", "") or "").lower():
            chunks = []
            while True:
                line = self.rfile.readline().strip()
                if not line:
                    continue
                size = int(line.split(b";", 1)[0], 16)
                if size == 0:
                    self.rfile.readline()
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            raw = b"".join(chunks)
        else:
            length = int(self.headers.get("Content-Length", "0") or 0)
            raw = self.rfile.read(length) if length else b"{}"
        return json.loads(raw.decode("utf-8") or "{}")

    def do_GET(self):
        if self.path == "/__control/health":
            return self._json(200, {"ok": True})
        if self.path == "/__control/state":
            with CC:
                holds = {k: {"id": v["id"], "arrived_at": v["arrived_at"], "released_at": v["released_at"]}
                         for k, v in HOLDS.items()}
                body = {"config": CONFIG, "rules": [dict(r) for r in RULES], "holds": holds,
                        "requests": list(REQUESTS), "stats": dict(STATS)}
            return self._json(200, body)
        self._json(404, {"error": "not found"})

    def do_POST(self):
        try:
            if self.path == "/__control/config":
                configure(self._body())
                return self._json(200, {"ok": True})
            if self.path == "/__control/reset":
                self._body()
                reset_state(False)
                return self._json(200, {"ok": True})
            if self.path == "/__control/release":
                payload = self._body()
                rid = payload.get("id")
                with CC:
                    hold = HOLDS.get(rid)
                    if hold is None:
                        hold = {"id": rid, "event": threading.Event(), "arrived_at": None, "released_at": time.time()}
                        HOLDS[rid] = hold
                    hold["event"].set()
                    hold["released_at"] = time.time()
                return self._json(200, {"ok": True, "id": rid})
            if self.path == "/api/v1/services/embeddings/text-embedding/text-embedding":
                return self._embeddings()
            self._json(404, {"error": "not found"})
        except Exception as exc:  # noqa: BLE001
            self._json(500, {"error": str(exc)})

    def _embeddings(self):
        body = self._body()
        texts = list((body.get("input") or {}).get("texts") or [])
        if not texts:
            with CC:
                REQUESTS.append({"t": time.time(), "empty_texts": True, "raw": json.dumps(body, ensure_ascii=False)[:800]})
        joined = "\n".join(str(t) for t in texts)
        markers = sorted(set(MARKER_RE.findall(joined)))
        rule, delay_ms = pick_action(joined)
        started = time.time()
        record = {"t": started, "n": len(texts), "markers": markers, "rule": rule.get("id") if rule else None,
                  "status": 200}
        mode = (rule or {}).get("mode")
        hold_info = None
        if rule and int(rule.get("delay_ms", 0) or 0) > 0:
            time.sleep(rule["delay_ms"] / 1000.0)
        if delay_ms > 0 and mode not in ("fail429",):
            time.sleep(delay_ms / 1000.0)
        if mode == "hold":
            hold_info = handle_held(rule)
        elif mode == "fail429":
            retry_after = rule.get("retry_after")
            with CC:
                STATS["err429"] += 1
                record["status"] = 429
                record["retry_after"] = retry_after
                REQUESTS.append(record)
            headers = {"Retry-After": str(retry_after)} if retry_after is not None else None
            return self._json(429, {"code": "Throttling", "message": "Requests rate limit exceeded"}, headers)
        embeddings = []
        for i, text in enumerate(texts):
            embeddings.append({"text_index": i, "embedding": embed_vector(str(text))})
        record["done_t"] = time.time()
        if hold_info:
            record["hold"] = {"id": hold_info[0], "arrived_at": hold_info[1], "released_at": hold_info[2]}
        with CC:
            STATS["ok"] += 1
            REQUESTS.append(record)
        self._json(200, {
            "request_id": str(uuid.uuid4()),
            "output": {"embeddings": embeddings},
            "usage": {"total_tokens": max(1, len(joined) // 4)},
        })


def main():
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18990)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    server.daemon_threads = True
    print(f"mock-embedding listening 127.0.0.1:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
