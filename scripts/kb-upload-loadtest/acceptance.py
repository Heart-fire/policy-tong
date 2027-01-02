#!/usr/bin/env python3
"""知识库上传双实例压测与故障恢复验收执行脚本（真实本地后端/PG/MinIO + 可控 Embedding 模拟服务）。"""
import concurrent.futures
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time
import traceback
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from lt_common import (  # noqa: E402
    BASE_A, BASE_B, BUCKET, DB, MOCK, OUT, PORT_A, PORT_B, PROFILE_ID, ROOT, SCRIPT_DIR,
    Instance, cancel_doc, create_fresh_db, create_kb, drop_db, get_doc, kill_port, login, mock_config,
    mock_release, mock_reset, mock_state, parse_log_since, parse_worker_owner, percentile, pg_connections,
    pg_json, port_pid, proc_stat, psql, retrieval_probe, start_mock, stats, task_row, upload_doc,
    wait_doc_terminal, wait_file, wait_health, wait_task_status,
)

RESULT_PATH = OUT / "results.json"
RESULTS = {"startedAt": time.strftime("%Y-%m-%d %H:%M:%S"), "config": {}, "phases": {}, "faults": {}, "realEmbedding": {}}
HOOK_DIR = OUT / "hooks"
HOOK_DIR.mkdir(parents=True, exist_ok=True)


def log(msg):
    print(f"[{time.strftime('%H:%M:%S')}] {msg}", flush=True)


def save():
    RESULT_PATH.write_text(json.dumps(RESULTS, ensure_ascii=False, indent=2, default=str), encoding="utf-8")


def find_events(inst, task_id=None, kind=None):
    events, _ = parse_log_since(inst.name, inst.log, 0)
    return [e for e in events if (task_id is None or e.get("taskId") == task_id) and (kind is None or e["kind"] == kind)]


def fail_next_attempts(inst, task_id):
    values = {}
    if not Path(inst.log).exists():
        return values
    for line in Path(inst.log).read_text(encoding="utf-8", errors="ignore").splitlines():
        if "upload.task.fail " in line and f"taskId={task_id}" in line:
            attempts = re.search(r"attempts=(\d+)", line)
            delay = re.search(r"nextAttemptInMs=(\d+)", line)
            if attempts:
                values[int(attempts.group(1))] = int(delay.group(1)) if delay else None
    return values


def wait_for_log_event(inst, task_id, kind, timeout=60, min_count=1):
    deadline = time.time() + timeout
    while time.time() < deadline:
        ev = find_events(inst, task_id, kind)
        if len(ev) >= min_count:
            return ev
        time.sleep(0.15)
    return find_events(inst, task_id, kind)


def wait_condition(fn, timeout=60, interval=0.3, desc=""):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = fn()
        if last:
            return last
        time.sleep(interval)
    raise RuntimeError(f"condition timeout: {desc}, last={last}")


def file_for(marker, index=0, ext=None):
    ext = ext or ("md" if index % 2 else "txt")
    title = f"压测文档 {marker}"
    if ext == "md":
        body = f"# {title}\n\n{marker} 这是合成压测资料，编号 {index:04d}，用于知识库上传并发与吞吐对比。\n"
    else:
        body = f"{title}\n\n{marker} 这是合成压测资料，编号 {index:04d}，用于知识库上传并发与吞吐对比。\n"
    return f"lt-{marker.lower()}.{ext}", body.encode("utf-8"), title


def probe_for(kb_id, expected):
    """expected: {marker: doc_id}；返回每条标记的检索命中结果。"""
    rows = retrieval_probe(kb_id, list(expected.keys()))
    by_marker = {r["marker"]: r for r in rows}
    out = []
    for marker, doc_id in expected.items():
        r = by_marker.get(marker)
        hit = bool(r and r["doc_id"] == doc_id and r["text_has_marker"])
        out.append({"marker": marker, "expectedDoc": doc_id, "found": hit,
                    "topDoc": r["doc_id"] if r else None, "distance": r["distance"] if r else None,
                    "keywordChunks": r["keyword_chunks"] if r else 0})
    return out


# ───────────────────────── 冒烟 ─────────────────────────
def run_smoke(session):
    log("smoke: start A(worker=false) + B(worker=true)")
    a = Instance("A", PORT_A, "A_smoke.log").start(worker=False, lease=30, interval=3000)
    b = Instance("B", PORT_B, "B_smoke.log").start(worker=True, lease=30, interval=3000)
    try:
        mock_config(0, [])
        kb = create_kb(session, "LT-smoke")
        docs = []
        for idx, (marker, base, other) in enumerate([
            ("KBSMOKE-A-0102", BASE_A, BASE_B),
            ("KBSMOKE-B-0102", BASE_B, BASE_A),
        ]):
            name, content, title = file_for(marker, idx)
            r = upload_doc(session, base, kb, name, content, title)
            doc_id = r["body"].get("documentId")
            task_id = r["body"].get("taskId")
            detail = wait_doc_terminal(session, other, kb, doc_id, timeout=40)
            row = task_row(task_id)
            docs.append({"marker": marker, "uploadVia": base.rsplit(":", 1)[1], "statusViaOther": detail.get("status"),
                         "http": r["status"], "documentId": doc_id, "taskId": task_id,
                         "detail": {k: detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount")},
                         "db": {k: row.get(k) for k in ("task_status", "attempts", "lease_owner", "version_id", "chunk_count", "obs_ms")}})
        probe = probe_for(kb, {d["marker"]: d["documentId"] for d in docs})
        b_claims = [e for e in find_events(b) if e["kind"] == "claim" and e.get("taskId") in {d["taskId"] for d in docs}]
        a_claims = [e for e in find_events(a) if e["kind"] == "claim"]
        passed = (all(d["statusViaOther"] == "COMPLETED" for d in docs) and all(p["found"] for p in probe)
                  and len(b_claims) == 2 and len(a_claims) == 0
                  and all(e["owner"] == b.owner for e in b_claims))
        RESULTS["phases"]["smoke"] = {"kbId": kb, "workerOwners": {"A": a.owner, "B": b.owner}, "docs": docs,
                                     "probe": probe, "bClaimCount": len(b_claims), "aClaimCount": len(a_claims),
                                     "pass": passed}
        save()
        log(f"smoke: {'PASS' if passed else 'FAIL'}")
        return a, b
    except Exception as exc:  # noqa: BLE001
        RESULTS["phases"]["smoke"] = {"error": str(exc), "trace": traceback.format_exc()[-2000:]}
        save()
        log(f"smoke error: {exc}")
        raise


# ───────────────────────── 压测 ─────────────────────────
def warmup(session, instances, tag, count=4, delay_ms=150):
    mock_config(delay_ms, [])
    kb = create_kb(session, f"LT-warm-{tag}")
    tasks = []
    for i in range(count):
        marker = f"KBW{tag}-{i:02d}"
        name, content, title = file_for(marker, i)
        base = instances[i % len(instances)].base
        r = upload_doc(session, base, kb, name, content, title)
        if r["status"] in (200, 202):
            tasks.append(r["body"]["documentId"])
    for doc_id in tasks:
        wait_doc_terminal(session, instances[0].base, kb, doc_id, timeout=60, interval=0.5)
    log(f"warmup {tag} done ({count} docs)")


def run_load_round(session, instances, label, tag, count=60, concurrency=6, delay_ms=150):
    log(f"load round {label} start: count={count}, concurrency={concurrency}, delay={delay_ms}ms, instances={[i.name for i in instances]}")
    mock_config(delay_ms, [])
    kb = create_kb(session, f"LT-{label}-{int(time.time())}")
    offsets = {inst.name: inst.log_offset() for inst in instances}
    proc_before = {inst.name: proc_stat(inst.pid) for inst in instances}
    pg_before = pg_connections()
    files = [file_for(f"KBLT-{tag}-{i:04d}", i) for i in range(count)]
    results = []
    lock = threading.Lock()

    def do_upload(i):
        marker = f"KBLT-{tag}-{i:04d}"
        name, content, title = files[i]
        inst = instances[i % len(instances)]
        r = upload_doc(session, inst.base, kb, name, content, title)
        with lock:
            results.append({"index": i, "marker": marker, "instance": inst.name, "base": inst.base,
                            "fileName": name, "title": title, "http": r["status"], "body": r["body"],
                            "clientStart": r["clientStart"], "clientEnd": r["clientEnd"], "acceptMs": r["acceptMs"]})
    wall_start = time.time()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        list(pool.map(do_upload, range(count)))
    results.sort(key=lambda x: x["index"])
    uploads_done = time.time()
    proc_mid = {inst.name: proc_stat(inst.pid) for inst in instances}
    pg_mid = pg_connections()

    accepted = [r for r in results if r["http"] in (200, 202) and r["body"].get("documentId")]
    doc_ids = {r["body"]["documentId"]: r for r in accepted}
    terminal = {}
    deadline = time.time() + 180
    while True:
        pending = [d for d in doc_ids if d not in terminal]
        if not pending or time.time() > deadline:
            break
        def poll(doc_id):
            return doc_id, get_doc(session, instances[0].base, kb, doc_id)
        with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
            for doc_id, d in pool.map(poll, pending):
                if isinstance(d, dict) and d.get("status") in ("COMPLETED", "FAILED", "CANCELLED"):
                    terminal[doc_id] = {"status": d.get("status"), "observedAtMs": time.time() * 1000,
                                        "versionId": d.get("versionId"), "chunkCount": d.get("chunkCount"),
                                        "enabledChunkCount": d.get("enabledChunkCount"), "attempts": d.get("attempts"),
                                        "taskError": d.get("taskError"), "errorMessage": d.get("errorMessage")}
        if pending:
            time.sleep(0.3)
    poll_done = time.time()

    events = []
    for inst in instances:
        ev, _ = parse_log_since(inst.name, inst.log, offsets[inst.name])
        events.extend(ev)
    task_ids = {r["body"].get("taskId") for r in accepted if r["body"].get("taskId")}
    events = [e for e in events if e.get("taskId") in task_ids]
    claims = {}
    published = {}
    completes = {}
    fails = {}
    for e in events:
        if e["kind"] == "claim":
            claims.setdefault(e["taskId"], []).append(e)
        elif e["kind"] == "published":
            published.setdefault(e["taskId"], []).append(e)
        elif e["kind"] == "complete":
            completes.setdefault(e["taskId"], []).append(e)
        elif e["kind"] == "fail":
            fails.setdefault(e["taskId"], []).append(e)

    expected = {r["marker"]: r["body"]["documentId"] for r in accepted}
    probes = probe_for(kb, expected)
    probe_by_marker = {p["marker"]: p for p in probes}
    rows_out = []
    for r in results:
        body = r["body"] if isinstance(r["body"], dict) else {}
        task_id = body.get("taskId")
        doc_id = body.get("documentId")
        dbrow = task_row(task_id) if task_id else {}
        claim = (claims.get(task_id) or [None])[0]
        pub = (published.get(task_id) or [None])[0]
        comp = (completes.get(task_id) or [None])[0]
        term = terminal.get(doc_id, {})
        created_ms = dbrow.get("created_ms")
        row = {
            "index": r["index"], "marker": r["marker"], "instance": r["instance"], "http": r["http"],
            "documentId": doc_id, "taskId": task_id, "acceptMs": round(r["acceptMs"], 2) if r["acceptMs"] is not None else None,
            "clientStartMs": round(r["clientStart"] * 1000), "clientEndMs": round(r["clientEnd"] * 1000),
            "createdMs": created_ms, "queueMs": (claim["at"] - created_ms) if (claim and created_ms) else None,
            "publishMs": (pub["at"] - created_ms) if (pub and created_ms) else None,
            "searchableObservedMs": (term.get("observedAtMs") - created_ms) if (term.get("observedAtMs") and created_ms) else None,
            "claimedBy": claim["instance"] if claim else None, "claimAttempts": claim["attempts"] if claim else None,
            "completedBy": comp["instance"] if comp else None, "publishedBy": pub["instance"] if pub else None,
            "publishedAt": pub["at"] if pub else None, "publishedVersion": pub["versionId"] if pub else None,
            "publishedChunks": pub["chunks"] if pub else None,
            "dbStatus": dbrow.get("task_status"), "docStatus": dbrow.get("doc_status"), "dbAttempts": dbrow.get("attempts"),
            "dbVersion": dbrow.get("version_id"), "dbChunks": dbrow.get("chunk_count"), "error": dbrow.get("error_message") or "",
            "terminalStatus": term.get("status"), "probeFound": probe_by_marker.get(r["marker"], {}).get("found", False),
            "probeDistance": probe_by_marker.get(r["marker"], {}).get("distance"),
            "keywordChunks": probe_by_marker.get(r["marker"], {}).get("keywordChunks"),
        }
        rows_out.append(row)

    proc_after = {inst.name: proc_stat(inst.pid) for inst in instances}
    pg_after = pg_connections()

    def backlog_peak(rows):
        ev = []
        for row in rows:
            if row.get("createdMs") is None or row.get("queueMs") is None:
                continue
            ev.append((row["createdMs"], 1))
            ev.append((row["createdMs"] + row["queueMs"], -1))
        ev.sort(key=lambda x: (x[0], x[1]))
        cur = peak = 0
        for _, d in ev:
            cur += d
            peak = max(peak, cur)
        return peak

    def running_peak(rows):
        ev = []
        for row in rows:
            claim = (claims.get(row["taskId"]) or [None])[0]
            comp = (completes.get(row["taskId"]) or [None])[0]
            if claim and comp:
                ev.append((claim["at"], 1))
                ev.append((comp["at"], -1))
        ev.sort(key=lambda x: (x[0], x[1]))
        cur = peak = 0
        for _, d in ev:
            cur += d
            peak = max(peak, cur)
        return peak

    accept_vals = [row["acceptMs"] for row in rows_out if row["acceptMs"] is not None]
    queue_vals = [row["queueMs"] for row in rows_out if row["queueMs"] is not None]
    publish_vals = [row["publishMs"] for row in rows_out if row["publishMs"] is not None]
    searchable_vals = [row["searchableObservedMs"] for row in rows_out if row["searchableObservedMs"] is not None]
    completed_rows = [row for row in rows_out if row.get("docStatus") == "COMPLETED" and row.get("probeFound")
                      and row.get("dbStatus") == "COMPLETED"]
    last_searchable_wall = max((row["searchableObservedMs"] + (row["createdMs"] or 0) for row in rows_out
                                if row.get("searchableObservedMs") is not None), default=None)
    first_start_wall = min(r["clientStart"] for r in results) * 1000 if results else None
    first_accept = min(r["clientStart"] for r in results) if results else None
    last_accept = max(r["clientEnd"] for r in results) if results else None
    accept_throughput = round(len(accept_vals) / max(0.001, last_accept - first_accept), 2) if results else 0
    batch_ms = round(last_searchable_wall - first_start_wall) if (last_searchable_wall and first_start_wall) else None
    throughput_searchable = round(len(completed_rows) / (batch_ms / 1000.0), 3) if batch_ms else None
    by_instance = {}
    for inst in instances:
        name = inst.name
        by_instance[name] = {
            "claims": sum(1 for row in rows_out if row.get("claimedBy") == name),
            "publishes": sum(1 for row in rows_out if row.get("publishedBy") == name),
            "completes": sum(1 for row in rows_out if row.get("completedBy") == name),
            "owner": inst.owner,
        }
    http_counts = {}
    for r in results:
        http_counts[str(r["http"])] = http_counts.get(str(r["http"]), 0) + 1
    summary = {
        "label": label, "kbId": kb, "count": count, "concurrency": concurrency, "mockDelayMs": delay_ms,
        "roundWallSeconds": round(uploads_done - wall_start, 2), "pollDoneSeconds": round(poll_done - wall_start, 2),
        "httpStatusCounts": http_counts,
        "accepted": len(accepted), "expectedSuccess": count,
        "taskCompleted": sum(1 for row in rows_out if row.get("dbStatus") == "COMPLETED"),
        "taskFailed": sum(1 for row in rows_out if row.get("dbStatus") == "FAILED"),
        "taskCancelled": sum(1 for row in rows_out if row.get("dbStatus") == "CANCELLED"),
        "taskUnfinished": sum(1 for row in rows_out if row.get("dbStatus") not in ("COMPLETED", "FAILED", "CANCELLED")),
        "probePassed": sum(1 for row in rows_out if row.get("probeFound")),
        "unexpectedFailures": [row for row in rows_out if row.get("docStatus") != "COMPLETED" or not row.get("probeFound")],
        "acceptMs": stats(accept_vals), "acceptThroughputReqPerSec": accept_throughput,
        "queueMs": stats(queue_vals), "publishMs": stats(publish_vals), "searchableObservedMs": stats(searchable_vals),
        "batchDurationMs": batch_ms,
        "throughputSearchableDocsPerSec": throughput_searchable,
        "backlogPeakPending": backlog_peak(rows_out), "peakRunning": running_peak(rows_out),
        "attemptsDistribution": {str(a): sum(1 for row in rows_out if row.get("dbAttempts") == a)
                                 for a in sorted({row.get("dbAttempts") for row in rows_out})},
        "byInstance": by_instance,
        "workerOwners": {inst.name: inst.owner for inst in instances},
        "metrics": {"procBefore": proc_before, "procMid": proc_mid, "procAfter": proc_after,
                    "pgBefore": pg_before, "pgMid": pg_mid, "pgAfter": pg_after},
        "logOffsets": offsets,
        "rows": rows_out,
    }
    RESULTS["phases"].setdefault("load", {})[label] = summary
    save()
    log(f"load round {label} done: batch={batch_ms}ms throughput={throughput_searchable}/s "
        f"acceptP50={summary['acceptMs'].get('p50')} queueP50={summary['queueMs'].get('p50')} "
        f"publishP95={summary['publishMs'].get('p95')} byInstance={by_instance} ok={len(completed_rows)}/{count}")
    return summary


# ───────────────────────── 重复提交 ─────────────────────────
def run_duplicates(session, a, b):
    log("duplicates: start")
    mock_config(delay_ms=800, rules=[])
    kb = create_kb(session, "LT-dup-0102")
    marker = "KBDUP-0102-A"
    name, content, title = file_for(marker, 1, "md")
    barrier = threading.Barrier(2)
    results = {}
    def worker(tag, base):
        barrier.wait()
        results[tag] = upload_doc(session, base, kb, name, content, title)
    t1 = threading.Thread(target=worker, args=("A", BASE_A))
    t2 = threading.Thread(target=worker, args=("B", BASE_B))
    t1.start(); t2.start(); t1.join(); t2.join()
    bodies = {k: v["body"] for k, v in results.items()}
    doc_ids = {v.get("documentId") for v in bodies.values()}
    task_ids = {v.get("taskId") for v in bodies.values() if v.get("taskId")}
    doc_id = next(iter(doc_ids))
    wait_doc_terminal(session, BASE_A, kb, doc_id, timeout=60, interval=0.4)
    tasks = pg_json(f"SELECT id, status, attempts, document_id FROM policy_corpus.t_kb_document_task WHERE document_id='{doc_id}' ORDER BY created_at")
    docs = pg_json(f"SELECT id, status FROM policy_corpus.t_policy_document WHERE kb_id='{kb}'")
    indexes = pg_json(f"SELECT document_id, version_id FROM policy_corpus.t_document_index WHERE document_id='{doc_id}' AND profile_id='{PROFILE_ID}'")
    probe = probe_for(kb, {marker: doc_id})
    # completed duplicate
    r_again = upload_doc(session, BASE_B, kb, name, content, title)
    tasks_after = pg_json(f"SELECT id, status FROM policy_corpus.t_kb_document_task WHERE document_id='{doc_id}' ORDER BY created_at")
    # cross KB
    kb2 = create_kb(session, "LT-dup-cross-0102")
    r_cross = upload_doc(session, BASE_A, kb2, name, content, title)
    doc2 = r_cross["body"].get("documentId")
    wait_doc_terminal(session, BASE_A, kb2, doc2, timeout=60, interval=0.4)
    probe2 = probe_for(kb2, {marker: doc2})
    docs_kb2 = pg_json(f"SELECT id, status FROM policy_corpus.t_policy_document WHERE kb_id='{kb2}'")
    dup_ok = (len(doc_ids) == 1 and len(task_ids) == 1
              and sorted([bodies["A"].get("duplicate"), bodies["B"].get("duplicate")]) == [False, True]
              and all(v.get("status") == 200 or v.get("status") == 202 or v.get("status") == "PENDING" for v in bodies.values())
              and len(tasks) == 1)
    again_ok = (r_again["status"] == 200 and r_again["body"].get("duplicate") is True
                and r_again["body"].get("status") == "COMPLETED" and r_again["body"].get("taskId") is None
                and r_again["body"].get("documentId") == doc_id and len(tasks_after) == 1)
    cross_ok = (doc2 and doc2 != doc_id and r_cross["body"].get("duplicate") is False
                and len(docs_kb2) == 1 and probe2 and probe2[0]["found"])
    RESULTS["phases"]["duplicates"] = {
        "kbId": kb, "marker": marker, "concurrent": {k: {"http": v["status"], "body": v["body"]} for k, v in results.items()},
        "sameDocumentId": len(doc_ids) == 1, "sameActiveTaskId": len(task_ids) == 1,
        "tasks": tasks, "docs": docs, "indexes": indexes, "probe": probe,
        "again": {"http": r_again["status"], "body": r_again["body"], "taskCountAfter": len(tasks_after)},
        "crossKb": {"kbId": kb2, "http": r_cross["status"], "body": r_cross["body"], "docStatus": get_doc(session, BASE_A, kb2, doc2).get("status") if doc2 else None,
                    "docs": docs_kb2, "probe": probe2},
        "pass": bool(dup_ok and again_ok and cross_ok and probe and probe[0]["found"]),
        "checks": {"concurrentActiveReuse": bool(dup_ok), "completedReuse": bool(again_ok), "crossKbIndependent": bool(cross_ok)},
    }
    save()
    log(f"duplicates: {'PASS' if RESULTS['phases']['duplicates']['pass'] else 'FAIL'} checks={RESULTS['phases']['duplicates']['checks']}")
    mock_config(0, [])
    return RESULTS["phases"]["duplicates"]


# ───────────────────────── 故障辅助 ─────────────────────────
def upload_file(session, base, kb, marker, index=0, ext=None, wait_terminal=True, timeout=60):
    name, content, title = file_for(marker, index, ext)
    r = upload_doc(session, base, kb, name, content, title)
    body = r["body"] if isinstance(r["body"], dict) else {}
    doc_id, task_id = body.get("documentId"), body.get("taskId")
    if wait_terminal and doc_id:
        wait_doc_terminal(session, base, kb, doc_id, timeout=timeout, interval=0.3)
    return {"http": r["status"], "body": body, "documentId": doc_id, "taskId": task_id,
            "clientStart": r["clientStart"], "clientEnd": r["clientEnd"], "acceptMs": r["acceptMs"], "marker": marker}


def occupy_worker_with_blocker(session, inst, tag, rule_id, mock_rule_extra=None):
    """让指定实例的 Worker 在 Embedding 阶段被阻塞，便于确定另一实例领取目标任务。"""
    marker = f"KBLK-{tag}"
    rules = [{"id": rule_id, "match": marker, "mode": "hold", "times": 1}]
    if mock_rule_extra:
        rules.extend(mock_rule_extra)
    mock_config(0, rules)
    kb = create_kb(session, f"LT-block-{tag}")
    r = upload_file(session, inst.base, kb, marker, 0, "txt", wait_terminal=False)
    task_id = r["taskId"]
    deadline = time.time() + 20
    row = {}
    while time.time() < deadline:
        row = task_row(task_id)
        if row.get("task_status") == "RUNNING" and row.get("lease_owner") == inst.owner:
            break
        time.sleep(0.15)
    deadline = time.time() + 10
    hold = None
    while time.time() < deadline:
        st = mock_state()
        hold = (st.get("holds") or {}).get(rule_id)
        if hold and hold.get("arrived_at"):
            break
        time.sleep(0.1)
    if not (row.get("task_status") == "RUNNING" and row.get("lease_owner") == inst.owner and hold and hold.get("arrived_at")):
        raise RuntimeError(f"blocker on {inst.name} not claimed/held: row={row}, hold={hold}")
    log(f"blocker {tag} holds {inst.name} (task={task_id}, owner={inst.owner})")
    return {"kb": kb, "marker": marker, "taskId": task_id, "docId": r["documentId"], "ruleId": rule_id}


def prepare_blocker_b(session, b, tag, rule_id, extra_rules=None):
    """仅 B 在运行时（A 已停止）让 B 领取 blocker 并停在 Embedding；随后再启动 A。"""
    marker = f"KBLK-{tag}"
    rules = [{"id": rule_id, "match": marker, "mode": "hold", "times": 1}]
    if extra_rules:
        rules.extend(extra_rules)
    mock_config(0, rules)
    kb = create_kb(session, f"LT-block-{tag}", base=b.base)
    r = upload_file(session, b.base, kb, marker, 0, "txt", wait_terminal=False)
    task_id = r["taskId"]
    deadline = time.time() + 20
    row = {}
    while time.time() < deadline:
        row = task_row(task_id)
        if row.get("task_status") == "RUNNING" and row.get("lease_owner") == b.owner:
            break
        time.sleep(0.15)
    hold = None
    deadline = time.time() + 10
    while time.time() < deadline:
        hold = (mock_state().get("holds") or {}).get(rule_id)
        if hold and hold.get("arrived_at"):
            break
        time.sleep(0.1)
    if not (row.get("task_status") == "RUNNING" and row.get("lease_owner") == b.owner and hold and hold.get("arrived_at")):
        raise RuntimeError(f"blocker on B not claimed/held: row={row}, hold={hold}")
    log(f"blocker {tag} holds B (task={task_id}, owner={b.owner})")
    return {"kb": kb, "marker": marker, "taskId": task_id, "docId": r["documentId"], "ruleId": rule_id}


def release_blocker_and_wait(session, inst, blocker, timeout=40):
    mock_release(blocker["ruleId"])
    deadline = time.time() + timeout
    row = {}
    while time.time() < deadline:
        row = task_row(blocker["taskId"])
        if row.get("task_status") == "COMPLETED":
            return row
        time.sleep(0.2)
    return row


def hook_paths(name):
    sig = HOOK_DIR / f"{name}.signal"
    rel = HOOK_DIR / f"{name}.release"
    for p in (sig, rel):
        if p.exists():
            p.unlink()
    return sig, rel


def hook_env(point, marker, name):
    sig, rel = hook_paths(name)
    return f"{point}|{marker}|{sig.as_posix()}|{rel.as_posix()}", sig, rel


def release_hook(rel):
    Path(rel).write_text("release", encoding="utf-8")


# ───────────────────────── F4：429 重试 ─────────────────────────
def run_f4(session, a, b):
    log("F4: start")
    mock_config(0, [
        {"id": "f4-once", "match": "KBF4-ONCE-0102", "mode": "fail429", "times": 1, "retry_after": 2},
        {"id": "f4-always", "match": "KBF4-FAIL-0102", "mode": "fail429", "times": -1},
    ])
    kb = create_kb(session, "LT-f4-429")
    once = upload_file(session, BASE_A, kb, "KBF4-ONCE-0102", 1, "md", wait_terminal=False)
    fail = upload_file(session, BASE_B, kb, "KBF4-FAIL-0102", 2, "md", wait_terminal=False)
    normal = upload_file(session, BASE_A, kb, "KBF4-OK-0102", 3, "txt", wait_terminal=False)
    for item in (once, fail, normal):
        wait_doc_terminal(session, BASE_A, kb, item["documentId"], timeout=90, interval=0.3)
    rows = {k: task_row(v["taskId"]) for k, v in (("once", once), ("fail", fail), ("normal", normal))}
    details = {k: get_doc(session, BASE_A, kb, v["documentId"]) for k, v in (("once", once), ("fail", fail), ("normal", normal))}
    st = mock_state()
    req_times = {}
    for req in st.get("requests", []):
        for m in req.get("markers", []):
            if m.startswith("KBF4-"):
                req_times.setdefault(m, []).append({"t": req.get("t"), "status": req.get("status"), "retry_after": req.get("retry_after")})
    probe = probe_for(kb, {"KBF4-ONCE-0102": once["documentId"], "KBF4-OK-0102": normal["documentId"]})
    fail_probe = probe_for(kb, {"KBF4-FAIL-0102": fail["documentId"]})
    fail_claims = sorted(find_events(a, fail["taskId"], "claim") + find_events(b, fail["taskId"], "claim"), key=lambda e: e["at"])
    once_claims = sorted(find_events(a, once["taskId"], "claim") + find_events(b, once["taskId"], "claim"), key=lambda e: e["at"])
    normal_claims = sorted(find_events(a, normal["taskId"], "claim") + find_events(b, normal["taskId"], "claim"), key=lambda e: e["at"])
    normal_complete = sorted(find_events(a, normal["taskId"], "complete") + find_events(b, normal["taskId"], "complete"), key=lambda e: e["at"])
    once_delay_map = {**fail_next_attempts(b, once["taskId"]), **fail_next_attempts(a, once["taskId"])}
    fail_delay_map = {**fail_next_attempts(b, fail["taskId"]), **fail_next_attempts(a, fail["taskId"])}
    once_delays = [once_delay_map.get(1)] if once_delay_map.get(1) is not None else []
    fail_delays = [fail_delay_map.get(1), fail_delay_map.get(2)]
    once_claim_gap = (once_claims[1]["at"] - once_claims[0]["at"]) if len(once_claims) >= 2 else None
    fail_claim_gaps = [fail_claims[i + 1]["at"] - fail_claims[i]["at"] for i in range(len(fail_claims) - 1)]
    checks = {
        "transientCompleted": rows["once"].get("doc_status") == "COMPLETED" and rows["once"].get("attempts") == 2,
        "transientRetryable": bool(rows["once"].get("version_id")),
        "persistentFailed": rows["fail"].get("task_status") == "FAILED" and rows["fail"].get("attempts") == 3
                            and rows["fail"].get("doc_status") == "FAILED",
        "persistentNoIndex": not rows["fail"].get("version_id") and rows["fail"].get("chunk_count") == 0,
        "persistentErrorReadable": bool(rows["fail"].get("error_message")),
        "normalCompleted": rows["normal"].get("doc_status") == "COMPLETED" and rows["normal"].get("attempts") == 1,
        "probesPass": all(p["found"] for p in probe),
        "failedMarkerNotSearchable": not any(p["found"] for p in fail_probe),
        "retryAfterHonored": len(once_delays) == 1 and once_delays[0] == 2000 and once_claim_gap is not None and once_claim_gap >= 1900,
        "exponentialBackoffWithJitter": len(fail_delays) == 2 and fail_delays[0] is not None and fail_delays[1] is not None
                                       and 800 <= fail_delays[0] <= 1200 and 1600 <= fail_delays[1] <= 2400,
        "workerContinuesOtherTasksWhileWaiting": bool(normal_complete and len(once_claims) >= 2
                                                      and normal_complete[0]["at"] < once_claims[1]["at"]),
    }
    out = {
        "kbId": kb, "once": once, "fail": fail, "normal": normal,
        "rows": rows, "details": details, "mockRequests": req_times,
        "onceClaims": once_claims, "failClaims": fail_claims, "normalClaims": normal_claims, "normalComplete": normal_complete,
        "onceRetryDelaysMs": once_delays, "failRetryDelaysMs": fail_delays,
        "onceRetryDelayByAttempt": once_delay_map, "failRetryDelayByAttempt": fail_delay_map,
        "onceClaimGapMs": once_claim_gap, "failClaimGapsMs": fail_claim_gaps,
        "onceRetryIntervalsMs": [once_claims[i + 1]["at"] - once_claims[i]["at"] for i in range(len(once_claims) - 1)],
        "failRetryIntervalsMs": [fail_claims[i + 1]["at"] - fail_claims[i]["at"] for i in range(len(fail_claims) - 1)],
        "probe": probe, "failProbe": fail_probe, "checks": checks, "pass": all(checks.values()),
    }
    RESULTS["faults"]["F4"] = out
    save()
    log(f"F4: {'PASS' if out['pass'] else 'FAIL'} checks={checks} onceDelays={once_delays} failDelays={fail_delays} claimGaps={fail_claim_gaps}")
    mock_config(0, [])
    return out


# ───────────────────────── F1：宕机租约接管 ─────────────────────────
def run_f1(session, a, b, blocker):
    log("F1: start")
    kb = create_kb(session, "LT-f1-lease")
    target_marker = "KBF1-0102-TARGET"
    target = upload_file(session, BASE_A, kb, target_marker, 4, "md", wait_terminal=False)
    row_running = wait_task_status(target["taskId"], {"RUNNING"}, timeout=15)
    hold = wait_condition(lambda: (mock_state().get("holds") or {}).get("f1-hold")
                          if ((mock_state().get("holds") or {}).get("f1-hold") or {}).get("arrived_at") else None,
                          timeout=15, desc="f1 target embedding hold")
    row_at_hold = task_row(target["taskId"])
    log(f"F1: A claimed target task={target['taskId']} owner={row_at_hold.get('lease_owner')} leaseUntil={row_at_hold.get('lease_until')}")
    stop_at = time.time() * 1000
    a.stop()
    lease_until_ms = row_at_hold.get("lease_until")  # text; also compute from updated? use next claim time; record text
    # 释放 B 的 blocker，使 B 可在租约到期后接管
    blk_row = release_blocker_and_wait(session, b, blocker)
    release_at = time.time() * 1000
    mock_release("f1-hold")
    takeover = wait_condition(lambda: (lambda r: r if r.get("attempts", 0) >= 2 else None)(task_row(target["taskId"])),
                              timeout=60, interval=0.2, desc="B takeover F1")
    b_claims = [e for e in find_events(b, target["taskId"], "claim")]
    b_claim_at = min(e["at"] for e in b_claims) if b_claims else None
    final = wait_task_status(target["taskId"], {"COMPLETED", "FAILED", "CANCELLED"}, timeout=60)
    final_row = task_row(target["taskId"])
    detail = get_doc(session, BASE_B, kb, target["documentId"])
    b_pub = find_events(b, target["taskId"], "published")
    b_comp = find_events(b, target["taskId"], "complete")
    probe = probe_for(kb, {target_marker: target["documentId"]})
    # lease expiry时间：从停止时数据库记录的 lease_until 无法直接转 ms，用 B 首次领取日志与停止时间计算
    take_ms = (b_claim_at - stop_at) if b_claim_at else None
    out = {
        "kbId": kb, "target": target, "blocker": blocker, "blockerFinalStatus": blk_row.get("task_status"),
        "rowWhileRunning": row_at_hold, "stoppedAtMs": stop_at,
        "takeoverClaimAtMs": b_claim_at, "takeoverAfterStopMs": take_ms,
        "final": final_row, "detail": {k: detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
        "bClaims": b_claims, "bPublished": b_pub, "bComplete": b_comp, "probe": probe,
        "checks": {
            "stoppedWhileRunningOwnedByA": row_at_hold.get("task_status") == "RUNNING" and row_at_hold.get("lease_owner") == a.owner,
            "bClaimedSameTask": bool(b_claims) and b_claims[0]["taskId"] == target["taskId"] and b_claims[0]["attempts"] == 2,
            "finalCompleted": final_row.get("task_status") == "COMPLETED" and final_row.get("doc_status") == "COMPLETED" and final_row.get("attempts") == 2,
            "searchable": bool(probe and probe[0]["found"]),
            "blockerContinued": blk_row.get("task_status") == "COMPLETED",
        },
    }
    out["pass"] = all(out["checks"].values())
    RESULTS["faults"]["F1"] = out
    save()
    log(f"F1: {'PASS' if out['pass'] else 'FAIL'} checks={out['checks']} takeoverAfterStopMs={take_ms}")
    mock_config(0, [])
    return out


# ───────────────────────── 可控停点故障用例（F2a / F2b / F5b / F3） ─────────────────────────
def run_single_hook_case(session, a, b, case, marker, point, name, blocker):
    log(f"{case}: start (point={point}, marker={marker})")
    sig = HOOK_DIR / f"{name}.signal"
    rel = HOOK_DIR / f"{name}.release"
    for f in (sig, rel):
        if f.exists():
            f.unlink()
    if case in ("F2a", "F2b"):
        kb = create_kb(session, f"LT-{case}-hook")
        target = upload_file(session, BASE_A, kb, marker, 5, "md", wait_terminal=False)
        sig_text = wait_file(sig, timeout=30)
        row_paused = task_row(target["taskId"])
        log(f"{case}: A paused task={target['taskId']} owner={row_paused.get('lease_owner')} status={row_paused.get('task_status')}")
        blk_final = release_blocker_and_wait(session, b, blocker)
        if case == "F2a":
            mock_config(0, [{"id": "f2a-b", "match": marker, "mode": "hold", "times": 1}])
            b_take = wait_condition(lambda: (lambda r: r if r.get("lease_owner") == b.owner and r.get("attempts", 0) >= 2 else None)(task_row(target["taskId"])),
                                    timeout=60, interval=0.2, desc="B takeover F2a")
            b_hold = wait_condition(lambda: (lambda h: h if h and h.get("arrived_at") else None)((mock_state().get("holds") or {}).get("f2a-b")),
                                    timeout=15, desc="B held in embedding F2a")
            b_claims = sorted(find_events(b, target["taskId"], "claim"), key=lambda e: e["at"])
            release_hook(rel)
            a_done = wait_for_log_event(a, target["taskId"], "published", timeout=15)
            a_complete = wait_for_log_event(a, target["taskId"], "complete", timeout=10)
            row_while_b_held = task_row(target["taskId"])
            b_still_held = ((mock_state().get("holds") or {}).get("f2a-b") or {}).get("released_at") is None
            stale_wrote = bool(a_done or a_complete) or (row_while_b_held.get("task_status") == "COMPLETED" and b_still_held) or bool(row_while_b_held.get("observed_ms"))
            mock_release("f2a-b")
            wait_condition(lambda: task_row(target["taskId"]).get("task_status") in ("COMPLETED", "FAILED", "CANCELLED"), timeout=30, desc="F2a final")
            time.sleep(1.0)
            final_row = task_row(target["taskId"])
            final_detail = get_doc(session, BASE_A, kb, target["documentId"])
            probe = probe_for(kb, {marker: target["documentId"]})
            checks = {
                "aPausedAfterChecks": row_paused.get("task_status") == "RUNNING" and row_paused.get("lease_owner") == a.owner,
                "bTookOver": bool(b_claims) and b_claims[0]["attempts"] == 2,
                "bWasStillRunningWhenAResumed": b_still_held,
                "oldAttemptDidNotPublish": not a_done,
                "oldAttemptDidNotCompleteTask": not a_complete,
                "dbNotRewrittenWhileBHeld": not (row_while_b_held.get("task_status") == "COMPLETED" and b_still_held) and not stale_wrote,
            }
            res = {"kbId": kb, "marker": marker, "target": target, "blocker": blocker.get("taskId"),
                   "blockerFinalStatus": blk_final.get("task_status"), "signal": sig_text,
                   "rowPaused": row_paused, "bTakeoverRow": b_take, "bHold": b_hold, "bClaims": b_claims,
                   "aPublishedEvents": a_done, "aCompleteEvents": a_complete,
                   "rowWhileBHeld": row_while_b_held, "bHeldWhenObserved": b_still_held,
                   "finalRow": final_row, "finalDetail": {k: final_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
                   "probe": probe, "checks": checks, "pass": all(checks.values())}
        else:
            b_take = wait_condition(lambda: (lambda r: r if r.get("attempts", 0) >= 2 else None)(task_row(target["taskId"])),
                                    timeout=60, interval=0.2, desc="B takeover F2b")
            b_final = wait_condition(lambda: (lambda r: r if r.get("task_status") in ("COMPLETED", "FAILED") else None)(task_row(target["taskId"])),
                                     timeout=60, interval=0.3, desc="B complete F2b")
            time.sleep(0.5)
            before_release = task_row(target["taskId"])
            release_hook(rel)
            a_done = wait_for_log_event(a, target["taskId"], "published", timeout=15)
            a_complete = wait_for_log_event(a, target["taskId"], "complete", timeout=10)
            time.sleep(0.5)
            after_release = task_row(target["taskId"])
            final_detail = get_doc(session, BASE_A, kb, target["documentId"])
            probe = probe_for(kb, {marker: target["documentId"]})
            stale_wrote = bool(a_done or a_complete) or before_release.get("observed_ms") != after_release.get("observed_ms")
            checks = {
                "aPausedAfterChecks": row_paused.get("task_status") == "RUNNING" and row_paused.get("lease_owner") == a.owner,
                "bCompletedBeforeRelease": b_final.get("task_status") == "COMPLETED" and b_final.get("attempts") == 2,
                "oldAttemptDidNotPublishAfterBComplete": not a_done,
                "oldAttemptDidNotCompleteTaskAfterBComplete": not a_complete,
                "dbObservedNotChanged": before_release.get("observed_ms") == after_release.get("observed_ms"),
                "singleVersion": final_detail.get("versionId") == before_release.get("version_id") and final_detail.get("chunkCount") == before_release.get("chunk_count"),
            }
            res = {"kbId": kb, "marker": marker, "target": target, "blocker": blocker.get("taskId"),
                   "blockerFinalStatus": blk_final.get("task_status"), "signal": sig_text,
                   "rowPaused": row_paused, "bTakeoverRow": b_take, "bFinalRow": b_final,
                   "beforeRelease": before_release, "afterRelease": after_release,
                   "aPublishedEvents": a_done, "aCompleteEvents": a_complete,
                   "finalDetail": {k: final_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
                   "probe": probe, "staleWrote": stale_wrote, "checks": checks, "pass": all(checks.values())}
        mock_config(0, [])
        RESULTS["faults"][case] = res
        save()
        log(f"{case}: {'PASS' if res['pass'] else 'FAIL'} checks={res['checks']}")
        return res

    if case in ("F3a", "F3b"):
        blk_id = blocker["ruleId"]
        kb = create_kb(session, f"LT-{case}-atomic")
        target = upload_file(session, BASE_A, kb, marker, 7, "md", wait_terminal=False)
        sig_text = wait_file(sig, timeout=30)
        row_paused = task_row(target["taskId"])
        a_pub = find_events(a, target["taskId"], "published")
        a_comp = find_events(a, target["taskId"], "complete")
        if case == "F3a":
            stop_at = time.time() * 1000
            a.stop()
            blk_final = release_blocker_and_wait(session, b, blocker)
            takeover = wait_condition(lambda: (lambda r: r if r.get("attempts", 0) >= 2 else None)(task_row(target["taskId"])),
                                      timeout=60, interval=0.2, desc="B takeover F3a")
            final = wait_condition(lambda: (lambda r: r if r.get("task_status") in ("COMPLETED", "FAILED", "CANCELLED") else None)(task_row(target["taskId"])),
                                   timeout=60, interval=0.2, desc="B complete F3a")
            b_claims = sorted(find_events(b, target["taskId"], "claim"), key=lambda e: e["at"])
            b_pub = find_events(b, target["taskId"], "published")
            b_comp = find_events(b, target["taskId"], "complete")
            final_detail = get_doc(session, BASE_B, kb, target["documentId"])
            probe = probe_for(kb, {marker: target["documentId"]})
            checks = {
                "pausedBeforeCommit": row_paused.get("task_status") == "RUNNING" and row_paused.get("lease_owner") == a.owner
                                      and not row_paused.get("version_id") and row_paused.get("doc_status") == "PROCESSING",
                "bClaimedSameTask": bool(b_claims) and b_claims[0]["attempts"] == 2,
                "finalCompletedAtomically": final.get("task_status") == "COMPLETED" and final.get("doc_status") == "COMPLETED" and final.get("attempts") == 2,
                "indexProvenanceIsAttempt2": final.get("index_published_task_id") == target["taskId"] and final.get("index_published_attempt") == 2
                                             and final.get("task_published_attempt") == 2,
                "versionMatches": final.get("version_id") == final_detail.get("versionId") and final.get("chunk_count") == final_detail.get("chunkCount"),
                "searchable": bool(probe and probe[0]["found"]),
                "blockerContinued": blk_final.get("task_status") == "COMPLETED",
            }
            res = {"kbId": kb, "marker": marker, "target": target, "signal": sig_text, "rowPaused": row_paused,
                   "stoppedAtMs": stop_at, "bTakeoverRow": takeover, "bClaims": b_claims, "bPublished": b_pub, "bComplete": b_comp,
                   "finalRow": final, "finalDetail": {k: final_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
                   "probe": probe, "checks": checks, "pass": all(checks.values())}
        else:
            commits_ok = (row_paused.get("task_status") == "COMPLETED" and row_paused.get("doc_status") == "COMPLETED"
                          and row_paused.get("attempts") == 1 and row_paused.get("version_id")
                          and row_paused.get("index_published_task_id") == target["taskId"]
                          and row_paused.get("index_published_attempt") == 1
                          and row_paused.get("task_published_version") == row_paused.get("version_id")
                          and row_paused.get("task_published_attempt") == 1
                          and bool(a_pub) and bool(a_comp))
            stop_at = time.time() * 1000
            a.stop()
            blk_final = release_blocker_and_wait(session, b, blocker)
            time.sleep(4.5)
            final = task_row(target["taskId"])
            b_claims = find_events(b, target["taskId"], "claim")
            final_detail = get_doc(session, BASE_B, kb, target["documentId"])
            probe = probe_for(kb, {marker: target["documentId"]})
            checks = {
                "terminalStateCommittedBeforeKill": commits_ok,
                "noReclaimAfterKill": len(b_claims) == 0 and final.get("task_status") == "COMPLETED" and final.get("attempts") == 1,
                "indexAndDocumentIntact": final.get("version_id") == row_paused.get("version_id")
                                          and final.get("chunk_count") == row_paused.get("chunk_count")
                                          and final_detail.get("status") == "COMPLETED",
                "provenanceAttempt1": final.get("index_published_task_id") == target["taskId"] and final.get("index_published_attempt") == 1,
                "searchable": bool(probe and probe[0]["found"]),
                "blockerContinued": blk_final.get("task_status") == "COMPLETED",
            }
            res = {"kbId": kb, "marker": marker, "target": target, "signal": sig_text, "rowPaused": row_paused,
                   "stoppedAtMs": stop_at, "aPublished": a_pub, "aComplete": a_comp, "bClaimsAfterKill": b_claims,
                   "finalRow": final, "finalDetail": {k: final_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
                   "probe": probe, "checks": checks, "pass": all(checks.values())}
        RESULTS["faults"][case] = res
        save()
        log(f"{case}: {'PASS' if res['pass'] else 'FAIL'} checks={checks}")
        mock_config(0, [])
        return res

    if case == "F5b":
        blk_id = blocker["ruleId"]
        kb = create_kb(session, "LT-F5b-cancel-race")
        target = upload_file(session, BASE_A, kb, marker, 6, "md", wait_terminal=False)
        sig_text = wait_file(sig, timeout=30)
        row_paused = task_row(target["taskId"])
        cancel_res = cancel_doc(session, BASE_B, kb, target["documentId"])
        row_after_cancel = task_row(target["taskId"])
        release_hook(rel)
        time.sleep(1.5)
        final_row = task_row(target["taskId"])
        final_detail = get_doc(session, BASE_A, kb, target["documentId"])
        probe = probe_for(kb, {marker: target["documentId"]})
        fail_events = find_events(a, target["taskId"], "fail")
        checks = {
            "aPausedBeforePublish": row_paused.get("task_status") == "RUNNING" and row_paused.get("lease_owner") == a.owner,
            "cancelAccepted": cancel_res["status"] == 200 and row_after_cancel.get("task_status") == "CANCELLED",
            "taskStaysCancelled": final_row.get("task_status") == "CANCELLED",
            "docStaysCancelled": final_detail.get("status") == "CANCELLED",
            "noIndexPublished": not final_row.get("version_id") and final_row.get("chunk_count") == 0,
            "notSearchable": not any(p["found"] for p in probe),
        }
        res = {"kbId": kb, "marker": marker, "target": target, "signal": sig_text,
               "rowPaused": row_paused, "cancelResponse": cancel_res, "rowAfterCancel": row_after_cancel,
               "finalRow": final_row, "finalDetail": {k: final_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
               "failEvents": fail_events, "probe": probe, "checks": checks, "pass": all(checks.values())}
        RESULTS["faults"]["F5b"] = res
        save()
        log(f"F5b: {'PASS' if res['pass'] else 'FAIL'} checks={checks} finalTaskStatus={final_row.get('task_status')}")
        mock_release(blk_id)
        release_blocker_and_wait(session, b, blocker)
        mock_config(0, [])
        return res
    raise ValueError(f"unknown case {case}")


# ───────────────────────── F5：Embedding 阶段取消 ─────────────────────────
def run_f5(session, a, b, blocker):
    log("F5: start")
    marker = "KBF5-0102-TARGET"
    kb = create_kb(session, "LT-F5-cancel")
    target = upload_file(session, BASE_A, kb, marker, 8, "md", wait_terminal=False)
    row_running = wait_task_status(target["taskId"], {"RUNNING"}, timeout=15)
    hold = wait_condition(lambda: (lambda h: h if h and h.get("arrived_at") else None)((mock_state().get("holds") or {}).get("f5-hold")),
                          timeout=15, desc="F5 target embedding hold")
    doc_processing = get_doc(session, BASE_A, kb, target["documentId"])
    cancel_res = cancel_doc(session, BASE_B, kb, target["documentId"])
    row_after_cancel = task_row(target["taskId"])
    mock_release("blk-f5")
    blk_final = release_blocker_and_wait(session, b, blocker)
    mock_release("f5-hold")
    lease_events = wait_for_log_event(a, target["taskId"], "lease_lost", timeout=15)
    time.sleep(1.0)
    final_row = task_row(target["taskId"])
    final_detail = get_doc(session, BASE_B, kb, target["documentId"])
    probe = probe_for(kb, {marker: target["documentId"]})
    checks = {
        "aClaimedAndProcessing": row_running.get("status") == "RUNNING" and row_running.get("lease_owner") == a.owner and doc_processing.get("status") == "PROCESSING",
        "heldInEmbedding": bool(hold and hold.get("arrived_at")),
        "cancelAccepted": cancel_res["status"] == 200,
        "taskStaysCancelled": final_row.get("task_status") == "CANCELLED",
        "docStaysCancelled": final_detail.get("status") == "CANCELLED",
        "noIndexPublished": not final_row.get("version_id") and final_row.get("chunk_count") == 0,
        "notSearchable": not any(p["found"] for p in probe),
        "blockerContinued": blk_final.get("task_status") == "COMPLETED",
    }
    out = {"kbId": kb, "marker": marker, "target": target, "holdId": "f5-hold", "hold": hold,
           "rowRunning": row_running, "docProcessing": {k: doc_processing.get(k) for k in ("status", "taskStatus", "versionId", "chunkCount")},
           "cancelResponse": cancel_res, "rowAfterCancel": row_after_cancel,
           "leaseLostEvents": lease_events, "finalRow": final_row,
           "finalDetail": {k: final_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
           "probe": probe, "checks": checks, "pass": all(checks.values())}
    RESULTS["faults"]["F5"] = out
    save()
    log(f"F5: {'PASS' if out['pass'] else 'FAIL'} checks={checks}")
    mock_config(0, [])
    return out


# ───────────────────────── 真实 Embedding 低并发联调 ─────────────────────────
def run_real_embedding(session):
    log("real embedding: start instance C (real DashScope)")
    kill_port(PORT_A); kill_port(PORT_B)
    c = Instance("C", 18233, "C_real.log").start(worker=True, lease=30, interval=3000, real_embedding=True)
    try:
        mock_config(0, [])
        kb = create_kb(session, "LT-real-embedding", base=c.base)
        docs = []
        for i, marker in enumerate(["KBREAL-0102-ONE", "KBREAL-0102-TWO", "KBREAL-0102-THREE"]):
            name, content, title = file_for(marker, i, "md")
            r = upload_doc(session, c.base, kb, name, content, title)
            doc_id, task_id = r["body"].get("documentId"), r["body"].get("taskId")
            detail = wait_doc_terminal(session, c.base, kb, doc_id, timeout=90, interval=1.0)
            row = task_row(task_id)
            docs.append({"marker": marker, "http": r["status"], "acceptMs": round(r["acceptMs"], 2), "documentId": doc_id,
                         "taskId": task_id, "detail": {k: detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError", "errorMessage")},
                         "dbStatus": row.get("task_status"), "dbAttempts": row.get("attempts")})
        # 真实 DashScope embedding 查询向量，按同一检索 SQL 验证
        env = {}
        for line in (ROOT / ".env").read_text(encoding="utf-8-sig").splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip()
        import requests as _rq
        ok_docs = [d for d in docs if d["detail"].get("status") == "COMPLETED" and d["detail"].get("versionId")]
        probe = []
        if ok_docs and env.get("DASHSCOPE_API_KEY"):
            markers = [d["marker"] for d in ok_docs]
            qr = _rq.post("https://dashscope.aliyuncs.com/api/v1/services/embeddings/text-embedding/text-embedding",
                          headers={"Authorization": "Bearer " + env["DASHSCOPE_API_KEY"], "Content-Type": "application/json"},
                          json={"model": env.get("POLICY_EMBEDDING_MODEL") or "text-embedding-v4",
                                "input": {"texts": markers}, "parameters": {"dimension": 1024, "text_type": "query"}},
                          timeout=30)
            qr.raise_for_status()
            emb = qr.json()["output"]["embeddings"]
            vals = []
            for item in emb:
                vec = item["embedding"]
                vals.append("('" + markers[item['text_index']] + "', '[" + ",".join(str(x) for x in vec) + "]'::vector)")
            sql = f"""
            WITH queries(marker, q) AS (VALUES {",".join(vals)}),
            ranked AS (
              SELECT qs.marker, d.id AS doc_id, d.title, c.text, row_number() OVER (PARTITION BY qs.marker ORDER BY e.embedding <=> qs.q) AS rn,
                     (e.embedding <=> qs.q) AS dist
              FROM queries qs CROSS JOIN policy_corpus.t_policy_embedding e
              JOIN policy_corpus.t_policy_chunk c ON c.id=e.chunk_id AND c.version_id=e.version_id AND c.is_enabled
              JOIN policy_corpus.t_document_index i ON i.version_id=c.version_id AND i.profile_id=e.profile_id AND i.profile_id='{PROFILE_ID}'
              JOIN policy_corpus.t_policy_document d ON d.id=i.document_id
              WHERE d.kb_id='{kb}'
            )
            SELECT marker, doc_id, title, round(dist::numeric,4), (text LIKE '%' || marker || '%') FROM ranked WHERE rn=1 ORDER BY marker;
            """
            out = psql(sql)
            for line in out.splitlines():
                parts = line.split("\t")
                if len(parts) >= 5:
                    probe.append({"marker": parts[0], "docId": parts[1], "title": parts[2], "distance": float(parts[3]),
                                  "textHasMarker": parts[4] == "t"})
        passed = len(ok_docs) == len(docs) and all(d["dbStatus"] == "COMPLETED" for d in docs)
        RESULTS["realEmbedding"] = {"instance": "C:18233", "db": DB, "deepseekKeyWasPlaceholder": True,
                                    "docs": docs, "probe": probe, "completed": len(ok_docs), "expected": len(docs),
                                    "pass": passed, "note": "真实 DashScope text-embedding-v4，低并发 3 份合成资料；DeepSeek 凭据未参与；检索向量直接调用 DashScope 查询接口后走同一 pgvector 条件。"}
        save()
        log(f"real embedding: {'PASS' if passed else 'FAIL'} completed={len(ok_docs)}/{len(docs)}")
        return RESULTS["realEmbedding"]
    except Exception as exc:  # noqa: BLE001
        RESULTS["realEmbedding"] = {"error": str(exc), "trace": traceback.format_exc()[-2000:], "pass": False}
        save()
        log(f"real embedding error: {exc}")
        return RESULTS["realEmbedding"]
    finally:
        c.stop()


# ───────────────────────── 重解析期间持续提问 ─────────────────────────
def run_reparse_query_case(session):
    log("reparse query: start instance R (local ObjectStore) on 18234")
    for p in (PORT_A, PORT_B, 18233):
        kill_port(p)
    local_dir = OUT / "reparse-local-store"
    if local_dir.exists():
        shutil.rmtree(local_dir, ignore_errors=True)
    local_dir.mkdir(parents=True, exist_ok=True)
    inst = Instance("R", 18234, "R_reparse.log")
    result = {}
    try:
        inst.start(worker=True, lease=30, interval=500, extra_env={"LT_CORPUS_LOCATION": local_dir.as_posix()})
        old_marker = "KBREP-0102-OLD"
        new_marker = "KBREP-0102-NEW"
        title = "重解析测试文档"
        old_content = (f"# {title}\n\n{old_marker} 这是旧版本内容，用于验证重解析期间持续提问仍能命中旧索引。\n").encode("utf-8")
        new_content = (f"# {title}\n\n{new_marker} 这是新版本内容，发布后应命中新索引；旧版本保留供旧引用打开。\n").encode("utf-8")
        kb = create_kb(session, "LT-reparse-query", base=inst.base)
        r = upload_doc(session, inst.base, kb, "reparse.md", old_content, title)
        body = r["body"]
        doc_id, task1 = body.get("documentId"), body.get("taskId")
        old_detail = wait_doc_terminal(session, inst.base, kb, doc_id, timeout=60, interval=0.3)
        old_version = old_detail.get("versionId")
        task1_row = task_row(task1)
        raw_path = task1_row.get("raw_path") or ""
        raw_file = local_dir / raw_path
        if not raw_file.exists():
            raise RuntimeError(f"raw file not found in local store: {raw_file}")
        mock_config(0, [{"id": "reparse-hold", "match": new_marker, "mode": "hold", "times": 1}])
        raw_file.write_bytes(new_content)
        rr = session.post(f"{inst.base}/ai/kbs/{kb}/documents/{doc_id}/reparse",
                          headers={"X-Policy-Request": "1"}, timeout=15)
        rr.raise_for_status()
        task2 = rr.json().get("taskId")

        hold = wait_condition(lambda: (lambda h: h if h and h.get("arrived_at") else None)((mock_state().get("holds") or {}).get("reparse-hold")),
                              timeout=20, desc="reparse embedding hold")
        row_while = task_row(task2)

        def preview_contains(version_id, marker):
            if not version_id:
                return {"http": None, "contains": False, "text": ""}
            resp = session.get(f"{inst.base}/ai/documents/{version_id}/preview", timeout=10)
            text = ""
            if resp.status_code == 200:
                data = resp.json()
                blocks = data.get("blocks") or []
                text = "\n".join(str(b.get("text") or "") for b in blocks if isinstance(b, dict))
            return {"http": resp.status_code, "contains": marker in text, "text": text[:300]}

        queries = []
        for i in range(3):
            old_probe = probe_for(kb, {old_marker: doc_id})[0]
            new_probe = probe_for(kb, {new_marker: doc_id})[0]
            d = get_doc(session, inst.base, kb, doc_id)
            queries.append({"seq": i + 1, "atMs": round(time.time() * 1000),
                            "oldFound": old_probe["found"], "oldTopDoc": old_probe.get("topDoc"),
                            "newFound": new_probe["found"], "newTopDoc": new_probe.get("topDoc"),
                            "docStatus": d.get("status"), "indexVersion": d.get("versionId"),
                            "taskStatus": d.get("taskStatus")})
            time.sleep(0.8)
        old_preview_before = preview_contains(old_version, old_marker)

        mock_release("reparse-hold")
        new_detail = wait_doc_terminal(session, inst.base, kb, doc_id, timeout=60, interval=0.2)
        new_version = new_detail.get("versionId")
        task2_row = task_row(task2)
        old_probe_after = probe_for(kb, {old_marker: doc_id})[0]
        new_probe_after = probe_for(kb, {new_marker: doc_id})[0]
        old_preview_after = preview_contains(old_version, old_marker)
        new_preview_after = preview_contains(new_version, new_marker)
        old_chunk_count = int(psql(f"SELECT count(*) FROM policy_corpus.t_policy_chunk WHERE version_id='{old_version}'") or "0") if old_version else 0
        new_chunk_count = int(psql(f"SELECT count(*) FROM policy_corpus.t_policy_chunk WHERE version_id='{new_version}'") or "0") if new_version else 0
        checks = {
            "oldIndexSearchableBeforePublish": all(q["oldFound"] and q["indexVersion"] == old_version and q["docStatus"] == "PROCESSING" for q in queries),
            "newIndexNotSearchableBeforePublish": all(not q["newFound"] for q in queries),
            "oldCitationOpensBeforePublish": old_preview_before["http"] == 200 and old_preview_before["contains"],
            "versionChangedAfterReparse": bool(new_version) and new_version != old_version,
            "newIndexSearchableAfterPublish": new_probe_after["found"],
            "oldMarkerNoLongerInCurrentIndex": not old_probe_after["found"],
            "oldCitationStillOpensAfterPublish": old_preview_after["http"] == 200 and old_preview_after["contains"],
            "newCitationPreviewHasNewMarker": new_preview_after["http"] == 200 and new_preview_after["contains"],
            "oldVersionChunksPreserved": old_chunk_count > 0 and new_chunk_count > 0,
            "reparseTaskCompletedWithProvenance": task2_row.get("task_status") == "COMPLETED" and task2_row.get("attempts") == 1
                                                 and task2_row.get("index_published_task_id") == task2 and task2_row.get("index_published_attempt") == 1,
            "continuousQueriesCoveredBeforePublish": len(queries) >= 3,
        }
        result = {"kbId": kb, "docId": doc_id, "oldMarker": old_marker, "newMarker": new_marker,
                  "oldVersionBeforeReparse": old_version, "newVersionAfterReparse": new_version,
                  "reparseTaskId": task2, "hold": hold, "rowWhileHeld": row_while,
                  "queriesBeforePublish": queries, "oldPreviewBeforePublish": old_preview_before,
                  "oldPreviewAfterPublish": old_preview_after, "newPreviewAfterPublish": new_preview_after,
                  "oldProbeAfterPublish": old_probe_after, "newProbeAfterPublish": new_probe_after,
                  "oldVersionChunkCount": old_chunk_count, "newVersionChunkCount": new_chunk_count,
                  "finalTaskRow": task2_row, "finalDetail": {k: new_detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount", "taskError")},
                  "checks": checks, "pass": all(checks.values()),
                  "note": "专用实例 R 使用本地目录 ObjectStore 以便测试夹具替换 raw 原件模拟内容更新；其余用例使用 MinIO 测试桶。"}
        RESULTS["phases"]["reparseQuery"] = result
        save()
        log(f"reparse query: {'PASS' if result['pass'] else 'FAIL'} checks={checks}")
        return result
    except Exception as exc:  # noqa: BLE001
        RESULTS["phases"]["reparseQuery"] = {"error": str(exc), "trace": traceback.format_exc()[-2000:], "pass": False, "partial": result}
        save()
        log(f"reparse query error: {exc}")
        return RESULTS["phases"]["reparseQuery"]
    finally:
        try:
            mock_release("reparse-hold")
        except Exception:  # noqa: BLE001
            pass
        inst.stop()
        mock_config(0, [])


# ───────────────────────── 主流程 ─────────────────────────
def main():
    log("acceptance start; fresh DB + mock")
    try:
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=str(ROOT), text=True).strip()
        dirty = bool(subprocess.check_output(["git", "status", "--short"], cwd=str(ROOT), text=True).strip())
    except Exception:  # noqa: BLE001
        commit, dirty = "", False
    RESULTS["config"] = {
        "codeCommit": commit, "worktreeDirty": dirty,
        "jar": "target/policy-tong-0.0.1-SNAPSHOT.jar",
        "database": DB, "minioBucket": BUCKET, "embeddingProfile": PROFILE_ID,
        "ports": {"A": PORT_A, "B": PORT_B, "mock": MOCK},
        "worker": {"intervalMs": 3000, "leaseSeconds": 30, "initialDelayMs": 1000, "maxAttemptsPerTask": 3,
                   "knowledgeBaseLeaseMinClampSeconds": 30, "springAiRetryMaxAttempts": 1},
        "load": {"documentsPerRound": 60, "clientConcurrency": 6, "mockDelayMsPerEmbeddingRequest": 150,
                 "roundsPerGroup": 1, "warmupDocsPerGroup": 4},
    }
    create_fresh_db()
    start_mock()
    a = b = None
    results_summary = {}
    try:
        # 冒烟
        a_smoke = Instance("A", PORT_A, "A_smoke.log")
        b_smoke = Instance("B", PORT_B, "B_smoke.log")
        log("smoke: start A(worker=false) + B(worker=true)")
        a_smoke.start(worker=False, lease=30, interval=3000)
        b_smoke.start(worker=True, lease=30, interval=3000)
        session = login(BASE_A)
        # 用已启动实例跑冒烟（重写 run_smoke 的启动部分以复用 session/实例）
        mock_config(0, [])
        kb = create_kb(session, "LT-smoke")
        docs = []
        for idx, (marker, base, other) in enumerate([
            ("KBSMOKE-A-0102", BASE_A, BASE_B),
            ("KBSMOKE-B-0102", BASE_B, BASE_A),
        ]):
            name, content, title = file_for(marker, idx)
            r = upload_doc(session, base, kb, name, content, title)
            doc_id, task_id = r["body"].get("documentId"), r["body"].get("taskId")
            detail = wait_doc_terminal(session, other, kb, doc_id, timeout=40)
            row = task_row(task_id)
            docs.append({"marker": marker, "uploadVia": base.rsplit(":", 1)[1], "statusViaOther": detail.get("status"),
                         "http": r["status"], "documentId": doc_id, "taskId": task_id,
                         "detail": {k: detail.get(k) for k in ("status", "taskStatus", "attempts", "versionId", "chunkCount", "enabledChunkCount")},
                         "db": {k: row.get(k) for k in ("task_status", "attempts", "lease_owner", "version_id", "chunk_count")}})
        probe = probe_for(kb, {d["marker"]: d["documentId"] for d in docs})
        b_claims = [e for e in find_events(b_smoke) if e["kind"] == "claim" and e.get("taskId") in {d["taskId"] for d in docs}]
        a_claims = [e for e in find_events(a_smoke) if e["kind"] == "claim"]
        smoke_pass = (all(d["statusViaOther"] == "COMPLETED" and d["detail"].get("status") == "COMPLETED" for d in docs)
                      and all(p["found"] for p in probe) and len(b_claims) == 2 and len(a_claims) == 0
                      and all(e["owner"] == b_smoke.owner for e in b_claims))
        RESULTS["phases"]["smoke"] = {"kbId": kb, "workerOwners": {"A": a_smoke.owner, "B": b_smoke.owner}, "docs": docs,
                                     "probe": probe, "bClaims": b_claims, "aClaimCount": len(a_claims), "pass": smoke_pass}
        save()
        log(f"smoke: {'PASS' if smoke_pass else 'FAIL'} bClaims={len(b_claims)} aClaims={len(a_claims)}")
        a_smoke.stop(); b_smoke.stop()

        # 单实例基线
        log("single baseline: start A only")
        a = Instance("A", PORT_A, "A_load.log").start(worker=True, lease=30, interval=3000)
        warmup(session, [a], "S")
        single = run_load_round(session, [a], "single", "SL")

        # 双实例对照
        log("dual: start B; both workers enabled")
        b = Instance("B", PORT_B, "B_load.log").start(worker=True, lease=30, interval=3000)
        warmup(session, [a, b], "D")
        dual = run_load_round(session, [a, b], "dual", "DL")

        # 重复提交
        run_duplicates(session, a, b)

        # 故障组：相同代码，仅把轮询缩短为 500ms（租约受 30s 下限约束）
        log("fault phase: restart A/B with interval=500ms, lease=30s")
        kill_port(PORT_A); kill_port(PORT_B)
        a = Instance("A", PORT_A, "A_fault_load.log").start(worker=True, lease=30, interval=500)
        b = Instance("B", PORT_B, "B_fault_load.log").start(worker=True, lease=30, interval=500)

        # 故障 F4（A/B 正常运行）
        run_f4(session, a, b)

        # F1（先停 A，仅 B 运行时占住 B，再启动 A 领取目标任务）
        log("F1 prepare: stop A; occupy B with blocker; restart A normal")
        kill_port(PORT_A)
        blk_f1 = prepare_blocker_b(session, b, "F1B", "blk-f1",
                                   [{"id": "f1-hold", "match": "KBF1-0102-TARGET", "mode": "hold", "times": 1}])
        a = Instance("A", PORT_A, "A_f1.log").start(worker=True, lease=30, interval=3000)
        run_f1(session, a, b, blk_f1)
        kill_port(PORT_A)

        def start_a_after_blocker(point, marker, name, tag, blk_id):
            kill_port(PORT_A)
            blk = prepare_blocker_b(session, b, tag, blk_id)
            env, sig, rel = hook_env(point, marker, name)
            inst = Instance("A", PORT_A, f"A_fault_{name}.log").start(worker=True, lease=30, interval=3000, hook=env)
            return inst, blk

        # F2a
        a, blk = start_a_after_blocker("before-publish", "KF2A-0102-TARGET", "f2a", "F2AB", "blk-f2a")
        log(f"F2a hook owner={a.owner}")
        f2a = run_single_hook_case(session, a, b, "F2a", "KF2A-0102-TARGET", "before-publish", "f2a", blk)
        # F2b
        a, blk = start_a_after_blocker("before-publish", "KF2B-0102-TARGET", "f2b", "F2BB", "blk-f2b")
        log(f"F2b hook owner={a.owner}")
        f2b = run_single_hook_case(session, a, b, "F2b", "KF2B-0102-TARGET", "before-publish", "f2b", blk)
        # F5b
        a, blk = start_a_after_blocker("before-publish", "KF5B-0102-TARGET", "f5b", "F5BB", "blk-f5b")
        log(f"F5b hook owner={a.owner}")
        f5b = run_single_hook_case(session, a, b, "F5b", "KF5B-0102-TARGET", "before-publish", "f5b", blk)
        # F3a 发布事务提交前退出（可由 B 接管）
        a, blk = start_a_after_blocker("before-publish", "KF3A-0102-TARGET", "f3a", "F3AB", "blk-f3a")
        log(f"F3a hook owner={a.owner}")
        run_single_hook_case(session, a, b, "F3a", "KF3A-0102-TARGET", "before-publish", "f3a", blk)
        # F3b 发布事务提交后退出（终态已齐）
        a, blk = start_a_after_blocker("after-publish", "KF3B-0102-TARGET", "f3b", "F3BB", "blk-f3b")
        log(f"F3b hook owner={a.owner}")
        run_single_hook_case(session, a, b, "F3b", "KF3B-0102-TARGET", "after-publish", "f3b", blk)
        # F5 正常实例
        log("F5 prepare: stop A; occupy B; restart A normal")
        kill_port(PORT_A)
        blk_f5 = prepare_blocker_b(session, b, "F5B", "blk-f5",
                                   [{"id": "f5-hold", "match": "KBF5-0102-TARGET", "mode": "hold", "times": 1}])
        a = Instance("A", PORT_A, "A_f5.log").start(worker=True, lease=30, interval=3000)
        f5 = run_f5(session, a, b, blk_f5)

        # 重解析期间持续提问：旧索引可查 -> 新索引发布 -> 旧引用仍可打开
        run_reparse_query_case(session)

        # 真实 Embedding
        run_real_embedding(session)
    except Exception as exc:  # noqa: BLE001
        RESULTS["error"] = str(exc)
        RESULTS["trace"] = traceback.format_exc()[-3000:]
        save()
        log(f"ACCEPTANCE ERROR: {exc}\n{traceback.format_exc()[-800:]}")
    finally:
        save()
        for p in (PORT_A, PORT_B, 18233):
            kill_port(p)
        kill_port(18990)
        # 保留专用测试库内容和 MinIO 桶供复核；记录清理说明
        RESULTS["cleanup"] = {"instancesStopped": True, "mockStopped": True, "databaseRetained": DB,
                              "bucketRetained": BUCKET,
                              "note": "专用测试库与 MinIO 测试桶保留合成数据供复核；未修改正式库/正式桶。"}
        save()
        log("acceptance finished")


# 占位：后面按需替换为各用例函数（见模块下方实际实现）
if __name__ == "__main__":
    main()
