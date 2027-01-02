#!/usr/bin/env bash
# 启动单个知识库上传压测/故障验收实例（共享专用测试 PostgreSQL 与专用 MinIO bucket）。
# 用法：run_instance.sh <port> <logfile>
# 可通过环境变量覆盖：LT_DB、LT_BUCKET、LT_DASHSCOPE_URL、LT_WORKER_ENABLED、LT_INTERVAL_MS、
# LT_INITIAL_DELAY_MS、LT_LEASE_SECONDS、LT_RETRY_MAX_ATTEMPTS、POLICY_UPLOAD_TEST_HOOK。
set -euo pipefail

PORT="${1:?port}"
LOG="${2:?logfile}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
cd "$ROOT"

set -a
# shellcheck disable=SC1091
. ./.env
set +a

POSTGRES_PASSWORD="$(docker inspect bo-policy-local-postgres-1 --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^POSTGRES_PASSWORD=//p')"
MINIO_ACCESS_KEY="$(docker inspect bo-policy-local-minio-1 --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^MINIO_ROOT_USER=//p')"
MINIO_SECRET_KEY="$(docker inspect bo-policy-local-minio-1 --format '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^MINIO_ROOT_PASSWORD=//p')"
export POSTGRES_PASSWORD MINIO_ACCESS_KEY MINIO_SECRET_KEY
export MINIO_ENDPOINT="${MINIO_ENDPOINT:-http://127.0.0.1:9000}"
export DEEPSEEK_API_KEY="${DEEPSEEK_API_KEY:-local-placeholder}"

LT_DB="${LT_DB:-policy_kb_loadtest_0102}"
LT_BUCKET="${LT_BUCKET:-policy-kb-loadtest-0102}"
LT_DASHSCOPE_URL="${LT_DASHSCOPE_URL:-http://127.0.0.1:18990}"
LT_WORKER_ENABLED="${LT_WORKER_ENABLED:-true}"
LT_INTERVAL_MS="${LT_INTERVAL_MS:-3000}"
LT_INITIAL_DELAY_MS="${LT_INITIAL_DELAY_MS:-1000}"
LT_LEASE_SECONDS="${LT_LEASE_SECONDS:-30}"
LT_RETRY_MAX_ATTEMPTS="${LT_RETRY_MAX_ATTEMPTS:-1}"

mkdir -p "$(dirname "$LOG")"
DASHSCOPE_ARGS=(--spring.ai.retry.max-attempts="$LT_RETRY_MAX_ATTEMPTS")
if [ "${LT_REAL_EMBEDDING:-false}" != "true" ]; then
  DASHSCOPE_ARGS+=(--spring.ai.dashscope.base-url="$LT_DASHSCOPE_URL" --spring.ai.dashscope.api-key=loadtest-mock-key)
fi
if [ -n "${LT_CORPUS_LOCATION:-}" ]; then
  STORAGE_ARGS=(--policy.storage.corpus-location="$LT_CORPUS_LOCATION" --policy.storage.avatar-location="${LT_AVATAR_LOCATION:-$LT_CORPUS_LOCATION}")
else
  STORAGE_ARGS=(--policy.storage.corpus-location="minio://${LT_BUCKET}/corpus" --policy.storage.avatar-location="minio://${LT_BUCKET}/avatars")
fi
exec /e/JDK21/bin/java -Xms256m -Xmx768m -jar target/policy-tong-0.0.1-SNAPSHOT.jar \
  --spring.profiles.active=local,policy-local \
  --server.port="$PORT" \
  --spring.datasource.url="jdbc:postgresql://127.0.0.1:55432/${LT_DB}" \
  --spring.datasource.username=policy_dev \
  --spring.datasource.password="$POSTGRES_PASSWORD" \
  "${DASHSCOPE_ARGS[@]}" \
  "${STORAGE_ARGS[@]}" \
  --policy.upload.worker.enabled="$LT_WORKER_ENABLED" \
  --policy.upload.worker.interval-ms="$LT_INTERVAL_MS" \
  --policy.upload.worker.initial-delay-ms="$LT_INITIAL_DELAY_MS" \
  --policy.upload.worker.lease-seconds="$LT_LEASE_SECONDS" \
  >> "$LOG" 2>&1
