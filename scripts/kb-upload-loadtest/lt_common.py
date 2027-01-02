#!/usr/bin/env python3
"""知识库上传双实例压测/故障恢复验收的公共工具。"""
import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

import requests

ROOT = Path("D:/IDEA-project/policy-tong")
SCRIPT_DIR = ROOT / "scripts" / "kb-upload-loadtest"
OUT = ROOT / "verification" / "kb-upload-loadtest-20270102"
OUT.mkdir(parents=True, exist_ok=True)
sys.path.insert(0, str(SCRIPT_DIR))
import mock_embedding  # noqa: E402

DB = "policy_kb_loadtest_0102"
BUCKET = "policy-kb-loadtest-0102"
MOCK_PORT = 18990
PORT_A = 18231
PORT_B = 18232
BASE_A = f"http://127.0.0.1:{PORT_A}/api"
BASE_B = f"http://127.0.0.1:{PORT_B}/api"
MOCK = f"http://127.0.0.1:{MOCK_PORT}"
PG_CONTAINER = "bo-policy-local-postgres-1"
PROFILE_ID = "dashscope-v4-1024-title-v1"
USER = "lt_load_0102"
PASSWORD = "LtLoad#0102abc"
HEADERS = {"X-Policy-Request": "1"}

_pg_password = None
_bash = shutil.which("bash") or "bash"


def pg_password():
    global _pg_password
    if _pg_password is None:
        out = subprocess.check_output(
            ["docker", "inspect", PG_CONTAINER, "--format", "{{range .Config.Env}}{{println .}}{{end}}"], text=True)
        for line in out.splitlines():
            if line.startswith("POSTGRES_PASSWORD="):
                _pg_password = line.split("=", 1)[1]
        if not _pg_password:
            raise RuntimeError("无法读取本机测试 PostgreSQL 密码")
    return _pg_password


def psql(sql, db=DB):
    env = os.environ.copy()
    env["PGPASSWORD"] = pg_password()
    proc = subprocess.run(
        ["docker", "exec", "-i", "-e", "PGPASSWORD", PG_CONTAINER, "psql", "-U", "policy_dev", "-d", db,
         "-v", "ON_ERROR_STOP=1", "-At", "-F", "\t"],
        input=sql, text=True, capture_output=True, encoding="utf-8", env=env)
    if proc.returncode != 0:
        raise RuntimeError(f"psql failed: {proc.stderr[:500]}")
    return proc.stdout.strip()


def pg_json(sql):
    out = psql(f"SELECT COALESCE(json_agg(t), '[]'::json) FROM ({sql}) t;")
    return json.loads(out or "[]")


def create_fresh_db():
    psql(f'DROP DATABASE IF EXISTS "{DB}" WITH (FORCE);', db="postgres")
    psql(f'CREATE DATABASE "{DB}";', db="postgres")


def drop_db():
    try:
        psql(f'DROP DATABASE IF EXISTS "{DB}" WITH (FORCE);', db="postgres")
    except Exception as exc:  # noqa: BLE001
        print("drop db failed", exc, flush=True)


def port_pid(port):
    proc = subprocess.run(["netstat", "-ano"], capture_output=True, text=True, encoding="utf-8", errors="ignore")
    for line in proc.stdout.splitlines():
        parts = line.split()
        if len(parts) >= 5 and parts[1].endswith(f":{port}") and parts[3] == "LISTENING":
            try:
                return int(parts[4])
            except ValueError:
                return None
    return None


def kill_port(port):
    pid = port_pid(port)
    if pid:
        subprocess.run(["powershell.exe", "-NoProfile", "-Command", f"Stop-Process -Id {pid} -Force"],
                       capture_output=True)
    for _ in range(30):
        if not port_pid(port):
            break
        time.sleep(0.2)


def wait_health(port, timeout=75):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            r = requests.get(f"http://127.0.0.1:{port}/api/ai/auth/me", timeout=2)
            if r.status_code == 200:
                return True
        except Exception:  # noqa: BLE001
            pass
        time.sleep(0.5)
    raise RuntimeError(f"instance on {port} not healthy in {timeout}s")


class Instance:
    def __init__(self, name, port, log_name):
        self.name = name
        self.port = port
        self.base = f"http://127.0.0.1:{port}/api"
        self.log = OUT / log_name
        self.proc = None

    def start(self, worker=True, lease=30, interval=3000, hook=None, real_embedding=False, extra_env=None):
        self.log.write_text("", encoding="utf-8")
        env = os.environ.copy()
        env.update({
            "LT_DB": DB, "LT_BUCKET": BUCKET, "LT_DASHSCOPE_URL": MOCK,
            "LT_WORKER_ENABLED": "true" if worker else "false",
            "LT_INTERVAL_MS": str(interval), "LT_LEASE_SECONDS": str(lease),
            "LT_INITIAL_DELAY_MS": "1000", "LT_RETRY_MAX_ATTEMPTS": "1",
            "LT_REAL_EMBEDDING": "true" if real_embedding else "false",
        })
        if hook:
            env["POLICY_UPLOAD_TEST_HOOK"] = hook
        elif "POLICY_UPLOAD_TEST_HOOK" in env:
            del env["POLICY_UPLOAD_TEST_HOOK"]
        if extra_env:
            env.update(extra_env)
        self.proc = subprocess.Popen([_bash, str(SCRIPT_DIR / "run_instance.sh"), str(self.port), str(self.log)],
                                     env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        wait_health(self.port, timeout=90)
        self.pid = port_pid(self.port)
        self.owner = parse_worker_owner(self.log)
        return self

    def stop(self):
        kill_port(self.port)

    def log_offset(self):
        return self.log.stat().st_size if self.log.exists() else 0


def start_mock():
    kill_port(MOCK_PORT)
    log = OUT / "mock.log"
    env = os.environ.copy()
    with open(log, "w", encoding="utf-8") as fh:
        subprocess.Popen([sys.executable, str(SCRIPT_DIR / "mock_embedding.py"), "--port", str(MOCK_PORT)],
                         stdout=fh, stderr=subprocess.STDOUT, env=env)
    for _ in range(40):
        try:
            if requests.get(f"{MOCK}/__control/health", timeout=2).status_code == 200:
                return
        except Exception:  # noqa: BLE001
            pass
        time.sleep(0.2)
    raise RuntimeError("mock embedding server did not start")


def mock_reset():
    requests.post(f"{MOCK}/__control/reset", json={}, timeout=5)


def mock_config(delay_ms=0, rules=None):
    r = requests.post(f"{MOCK}/__control/config", json={"delay_ms": delay_ms, "rules": rules or []}, timeout=5)
    r.raise_for_status()


def mock_release(rule_id):
    r = requests.post(f"{MOCK}/__control/release", json={"id": rule_id}, timeout=5)
    r.raise_for_status()


def mock_state():
    return requests.get(f"{MOCK}/__control/state", timeout=5).json()


def login(base=BASE_A):
    session = requests.Session()
    r = session.post(f"{base}/ai/auth/login", json={"username": USER, "password": PASSWORD}, headers=HEADERS)
    if r.status_code != 200:
        r = session.post(f"{base}/ai/auth/register", json={"username": USER, "password": PASSWORD}, headers=HEADERS)
        if r.status_code not in (200, 201):
            raise RuntimeError(f"auth failed: {r.status_code} {r.text[:200]}")
    return session


def create_kb(session, name, base=BASE_A):
    r = session.post(f"{base}/ai/kbs", json={"name": name, "description": "知识库上传压测/故障验收（合成数据）",
                                              "visibility": "PRIVATE"}, headers=HEADERS, timeout=15)
    r.raise_for_status()
    return r.json()["id"]


def upload_doc(session, base, kb_id, filename, content, title=None, timeout=30):
    data = {"title": title} if title else {}
    files = {"file": (filename, content if isinstance(content, bytes) else content.encode("utf-8"),
                      "text/markdown" if filename.endswith(".md") else "text/plain")}
    start = time.time()
    r = session.post(f"{session_base_fix(base)}/ai/kbs/{kb_id}/documents", files=files, data=data,
                     headers=HEADERS, timeout=timeout)
    end = time.time()
    body = None
    try:
        body = r.json()
    except Exception:  # noqa: BLE001
        body = {"text": r.text[:300]}
    return {"status": r.status_code, "body": body, "clientStart": start, "clientEnd": end,
            "acceptMs": (end - start) * 1000.0}


def session_base_fix(base):
    return base.rstrip("/")


def get_doc(session, base, kb_id, doc_id):
    r = session.get(f"{base}/ai/kbs/{kb_id}/documents/{doc_id}", timeout=10)
    if r.status_code != 200:
        return {"status": r.status_code, "body": r.text[:200]}
    return r.json()


def cancel_doc(session, base, kb_id, doc_id):
    r = session.post(f"{base}/ai/kbs/{kb_id}/documents/{doc_id}/cancel", headers=HEADERS, timeout=10)
    try:
        body = r.json()
    except Exception:  # noqa: BLE001
        body = {"text": r.text[:200]}
    return {"status": r.status_code, "body": body}


def wait_doc_terminal(session, base, kb_id, doc_id, timeout=60, interval=0.5):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = get_doc(session, base, kb_id, doc_id)
        if isinstance(last, dict) and last.get("status") in ("COMPLETED", "FAILED", "CANCELLED"):
            return last
        time.sleep(interval)
    return last or {}


def wait_task_status(task_id, statuses, timeout=90, interval=0.3):
    deadline = time.time() + timeout
    row = None
    while time.time() < deadline:
        rows = pg_json(f"SELECT id, status, attempts, lease_owner, lease_until, document_id FROM policy_corpus.t_kb_document_task WHERE id='{task_id}'")
        row = rows[0] if rows else None
        if row and row["status"] in statuses:
            return row
        time.sleep(interval)
    return row or {}


def wait_file(path, timeout=60, interval=0.15):
    p = Path(path)
    deadline = time.time() + timeout
    while time.time() < deadline:
        if p.exists():
            return p.read_text(encoding="utf-8", errors="ignore")
        time.sleep(interval)
    raise RuntimeError(f"signal file not found: {path}")


def task_row(task_id):
    rows = pg_json(f"""
        SELECT t.id AS task_id, t.kb_id, t.document_id, t.task_type, t.status AS task_status, t.attempts,
               t.max_attempts, COALESCE(t.lease_owner,'') AS lease_owner, t.lease_until::text AS lease_until,
               t.error_message, t.finished_at::text AS finished_at,
               (EXTRACT(EPOCH FROM t.created_at) * 1000)::bigint AS created_ms,
               (EXTRACT(EPOCH FROM t.updated_at) * 1000)::bigint AS updated_ms,
               d.status AS doc_status, d.title, d.error_message AS doc_error,
               (SELECT di.version_id::text FROM policy_corpus.t_document_index di
                 WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}') AS version_id,
               (SELECT di.published_task_id::text FROM policy_corpus.t_document_index di
                 WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}') AS index_published_task_id,
               (SELECT di.published_attempt FROM policy_corpus.t_document_index di
                 WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}') AS index_published_attempt,
               t.published_version_id::text AS task_published_version,
               t.published_attempt AS task_published_attempt,
               t.next_attempt_at::text AS next_attempt_at,
               t.payload->>'rawPath' AS raw_path,
               (SELECT di.observed_at::text FROM policy_corpus.t_document_index di
                 WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}') AS observed_text,
               (EXTRACT(EPOCH FROM (SELECT di.observed_at FROM policy_corpus.t_document_index di
                 WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}')) * 1000)::bigint AS observed_ms,
               (SELECT count(*) FROM policy_corpus.t_policy_chunk c
                 WHERE c.version_id=(SELECT di.version_id FROM policy_corpus.t_document_index di
                   WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}')) AS chunk_count,
               (SELECT count(DISTINCT c.id) FROM policy_corpus.t_policy_chunk c
                 WHERE c.version_id=(SELECT di.version_id FROM policy_corpus.t_document_index di
                   WHERE di.document_id=t.document_id AND di.profile_id='{PROFILE_ID}') AND c.is_enabled) AS enabled_chunk_count
        FROM policy_corpus.t_kb_document_task t
        JOIN policy_corpus.t_policy_document d ON d.id=t.document_id
        WHERE t.id='{task_id}'
    """)
    return rows[0] if rows else {}


CLAIM_RE = re.compile(r"upload\.task\.claim taskId=(\S+) documentId=(\S+) owner=(\S+) attempts=(\d+) type=(\S+) claimedAt=(\d+)")
PUB_RE = re.compile(r"upload\.task\.published taskId=(\S+) documentId=(\S+) owner=(\S+) attempts=(\d+) versionId=(\S+) chunks=(\d+) publishedAt=(\d+)")
COMPLETE_RE = re.compile(r"upload\.task\.complete taskId=(\S+) documentId=(\S+) owner=(\S+) attempts=(\d+) completedAt=(\d+)")
FAIL_RE = re.compile(r"upload\.task\.fail taskId=(\S+) documentId=(\S+) owner=(\S+) attempts=(\d+) retryable=(\S+) error=(.*) at=(\d+)")
LEASE_RE = re.compile(r"upload\.task\.lease_lost taskId=(\S+) documentId=(\S+) owner=(\S+) attempts=(\d+) stage=(\S+) at=(\d+)")
HOOK_ENTER_RE = re.compile(r"upload\.task\.test_hook_enter point=(\S+) taskId=(\S+) owner=(\S+) attempts=(\d+) at=(\d+)")
HOOK_EXIT_RE = re.compile(r"upload\.task\.test_hook_exit point=(\S+) taskId=(\S+) owner=(\S+) attempts=(\d+) released=(\S+) at=(\d+)")
OWNER_RE = re.compile(r"文档上传 Worker 已启动：owner=(\S+?),")


def parse_worker_owner(log_path):
    text = Path(log_path).read_text(encoding="utf-8", errors="ignore")
    m = OWNER_RE.search(text)
    return m.group(1) if m else ""


def parse_log_since(instance_name, log_path, offset=0):
    p = Path(log_path)
    if not p.exists():
        return [], offset
    data = p.read_bytes()[offset:]
    text = data.decode("utf-8", errors="ignore")
    events = []
    for line in text.splitlines():
        for kind, regex in (("claim", CLAIM_RE), ("published", PUB_RE), ("complete", COMPLETE_RE),
                            ("fail", FAIL_RE), ("lease_lost", LEASE_RE),
                            ("hook_enter", HOOK_ENTER_RE), ("hook_exit", HOOK_EXIT_RE)):
            m = regex.search(line)
            if not m:
                continue
            groups = m.groups()
            if kind == "claim":
                ev = {"kind": kind, "taskId": groups[0], "documentId": groups[1], "owner": groups[2],
                      "attempts": int(groups[3]), "type": groups[4], "at": int(groups[5])}
            elif kind == "published":
                ev = {"kind": kind, "taskId": groups[0], "documentId": groups[1], "owner": groups[2],
                      "attempts": int(groups[3]), "versionId": groups[4], "chunks": int(groups[5]), "at": int(groups[6])}
            elif kind == "complete":
                ev = {"kind": kind, "taskId": groups[0], "documentId": groups[1], "owner": groups[2],
                      "attempts": int(groups[3]), "at": int(groups[4])}
            elif kind == "fail":
                ev = {"kind": kind, "taskId": groups[0], "documentId": groups[1], "owner": groups[2],
                      "attempts": int(groups[3]), "retryable": groups[4], "error": groups[5], "at": int(groups[6])}
            elif kind == "lease_lost":
                ev = {"kind": kind, "taskId": groups[0], "documentId": groups[1], "owner": groups[2],
                      "attempts": int(groups[3]), "stage": groups[4], "at": int(groups[5])}
            else:
                ev = {"kind": kind, "point": groups[0], "taskId": groups[1], "owner": groups[2],
                      "attempts": int(groups[3]), "at": int(groups[-1])}
            ev["instance"] = instance_name
            events.append(ev)
            break
    return events, offset + len(data)


def percentile(values, p):
    if not values:
        return None
    vals = sorted(values)
    idx = max(0, min(len(vals) - 1, math.ceil(p / 100.0 * len(vals)) - 1))
    return round(vals[idx], 2)


def stats(values):
    if not values:
        return {"count": 0}
    return {"count": len(values), "min": round(min(values), 2), "p50": percentile(values, 50),
            "p95": percentile(values, 95), "max": round(max(values), 2),
            "avg": round(sum(values) / len(values), 2)}


def proc_stat(pid):
    if not pid:
        return None
    cmd = (f"$p=Get-Process -Id {pid} -ErrorAction SilentlyContinue; "
           "if($p){ '{0:F2}|{1:F1}' -f $p.CPU, ($p.WorkingSet64/1MB) }")
    r = subprocess.run(["powershell.exe", "-NoProfile", "-Command", cmd], capture_output=True, text=True)
    out = r.stdout.strip()
    if not out or "|" not in out:
        return None
    cpu, mem = out.split("|", 1)
    return {"cpuSeconds": float(cpu), "workingSetMB": float(mem)}


def pg_connections():
    rows = pg_json(f"SELECT count(*) AS total, count(*) FILTER (WHERE state='active') AS active "
                   f"FROM pg_stat_activity WHERE datname='{DB}'")
    return rows[0] if rows else {}


def retrieval_probe(kb_id, markers):
    """按生产发布索引/启用分块/profile/库范围条件执行 pgvector 检索，并校验关键词命中。"""
    if not markers:
        return []
    values = []
    for marker in markers:
        vec = mock_embedding.embed_vector(marker)
        lit = "[" + ",".join(str(x) for x in vec) + "]"
        values.append(f"('{marker}', '{lit}'::vector)")
    sql = f"""
    WITH queries(marker, q) AS (VALUES {",".join(values)}),
    ranked AS (
      SELECT qs.marker,
             d.id AS doc_id, d.title, c.text,
             row_number() OVER (PARTITION BY qs.marker ORDER BY e.embedding <=> qs.q) AS rn,
             (e.embedding <=> qs.q) AS dist
      FROM queries qs
      CROSS JOIN policy_corpus.t_policy_embedding e
      JOIN policy_corpus.t_policy_chunk c ON c.id=e.chunk_id AND c.version_id=e.version_id AND c.is_enabled
      JOIN policy_corpus.t_document_index i ON i.version_id=c.version_id AND i.profile_id=e.profile_id AND i.profile_id='{PROFILE_ID}'
      JOIN policy_corpus.t_policy_document d ON d.id=i.document_id
      WHERE d.kb_id='{kb_id}'
    ),
    kw AS (
      SELECT qs.marker, (SELECT count(*) FROM policy_corpus.t_policy_chunk c2
             JOIN policy_corpus.t_document_index i2 ON i2.version_id=c2.version_id AND i2.profile_id='{PROFILE_ID}'
             JOIN policy_corpus.t_policy_document d2 ON d2.id=i2.document_id
             WHERE d2.kb_id='{kb_id}' AND c2.is_enabled AND c2.text LIKE '%' || qs.marker || '%') AS cnt
      FROM queries qs
    )
    SELECT r.marker, r.doc_id, r.title, round(r.dist::numeric, 4) AS distance,
           (r.text LIKE '%' || r.marker || '%') AS text_has_marker,
           (SELECT cnt FROM kw WHERE kw.marker=r.marker) AS keyword_chunks
    FROM ranked r WHERE r.rn=1 ORDER BY r.marker;
    """
    out = psql(sql)
    rows = []
    for line in out.splitlines():
        parts = line.split("\t")
        if len(parts) < 6:
            continue
        rows.append({"marker": parts[0], "doc_id": parts[1], "title": parts[2], "distance": float(parts[3]),
                     "text_has_marker": parts[4] == "t", "keyword_chunks": int(parts[5])})
    return rows
