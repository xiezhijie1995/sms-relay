#!/usr/bin/env bash
# 本地端到端验证 Worker API，无需 Cloudflare 账号
set -e
cd "$(dirname "$0")"

W="${WRANGLER:-}"
if [ -z "$W" ]; then
  if [ -x "./node_modules/.bin/wrangler" ]; then
    W="./node_modules/.bin/wrangler"
  else
    W="npx wrangler"
  fi
fi

if [ ! -f .dev.vars ]; then
  python - <<'PY'
import secrets, pathlib
pathlib.Path('.dev.vars').write_text(
    'SECRET_PATH=/p/' + secrets.token_hex(16)
    + '\nAPI_TOKEN=' + secrets.token_urlsafe(32)
    + '\nTTL_DAYS=7\nFORCE_MEMORY=1\n', encoding='ascii')
PY
  echo "已生成 .dev.vars（本地测试密钥）"
fi

echo "启动本地 Worker…"
$W dev --local --port 8787 --ip 127.0.0.1 > wrangler-dev.log 2>&1 &
PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT

RDY=0
for i in $(seq 1 45); do
  if curl -sf --noproxy '*' --max-time 2 http://127.0.0.1:8787/health >/dev/null 2>&1; then RDY=1; break; fi
  sleep 1
done
if [ "$RDY" != 1 ]; then
  echo "Worker 未启动，日志："; tail -30 wrangler-dev.log; exit 1
fi

python -u tests/api_test.py
