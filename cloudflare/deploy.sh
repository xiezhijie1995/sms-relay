#!/usr/bin/env bash
# 一键部署密信中转 Worker（需先执行一次 wrangler login 完成浏览器授权）
set -e
cd "$(dirname "$0")"
export CI=1
export WRANGLER_SEND_METRICS=false

W="${WRANGLER:-}"
if [ -z "$W" ]; then
  # 依次尝试：项目内 node_modules → 全局 npx
  if [ -x "./node_modules/.bin/wrangler" ]; then
    W="./node_modules/.bin/wrangler"
  else
    W="npx wrangler"
  fi
fi

echo "[1/5] 检查 Cloudflare 登录态"
if ! $W whoami >/dev/null 2>&1; then
  echo "尚未登录。请先执行："
  echo "    $W login"
  echo "浏览器授权完成后再运行本脚本。"
  exit 1
fi

echo "[2/5] 生成随机路径与令牌"
python - <<'PY'
import secrets, pathlib
path = '/p/' + secrets.token_hex(16)
token = secrets.token_urlsafe(32)
pathlib.Path('.env.production').write_text(
    'SECRET_PATH=' + path + '\nAPI_TOKEN=' + token + '\nTTL_DAYS=7\n', encoding='ascii')
pathlib.Path('cloud-config.txt').write_text(
    'SECRET_PATH=' + path + '\nAPI_TOKEN=' + token + '\n', encoding='ascii')
PY

echo "[3/5] 创建 D1 数据库并写入 database_id"
OUT=$($W d1 create smsrelay-db 2>&1) || true
echo "$OUT" | tail -12
ID=$(echo "$OUT" | grep -oE '[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}' | head -1)
if [ -z "$ID" ]; then
  # 已存在时 create 会报错，改从 list 里取
  OUT2=$($W d1 list 2>&1) || true
  echo "$OUT2" | tail -20
  echo ""
  echo "没能自动解析 database_id。若数据库已存在，请到 Cloudflare Dashboard 复制它的 ID，"
  echo "填入 wrangler.jsonc 的 d1_databases[0].database_id，然后重新运行本脚本。"
  exit 1
fi
python - "$ID" <<'PY'
import json, sys, pathlib
p = pathlib.Path('wrangler.jsonc')
d = json.loads(p.read_text(encoding='utf-8'))
d['d1_databases'][0]['database_id'] = sys.argv[1]
p.write_text(json.dumps(d, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
print('database_id =', sys.argv[1])
PY

echo "[3.5] 确保 workers.dev 子域已注册"
CF_KEY="${CLOUDFLARE_API_KEY:-}" CF_EMAIL="${CLOUDFLARE_EMAIL:-}" \
CF_TOKEN="${CLOUDFLARE_API_TOKEN:-}" CF_ACC="${CLOUDFLARE_ACCOUNT_ID:-}" \
  node register-subdomain.mjs || true

echo "[4/5] 部署 Worker"
DEPLOY_OUT=$(timeout 180 $W deploy 2>&1) || { echo "$DEPLOY_OUT"; exit 1; }
echo "$DEPLOY_OUT" | tail -20
URL=$(echo "$DEPLOY_OUT" | grep -oE 'https://[A-Za-z0-9._-]+\.workers\.dev' | head -1)

echo "[4.5] 远程初始化 D1 表结构"
timeout 120 $W d1 execute smsrelay-db --remote --file=schema.sql --yes >/dev/null 2>&1 \
  || echo "（跳过，Worker 首次请求会自动建表）"

echo "[5/5] 写入机密（SECRET_PATH / API_TOKEN / TTL_DAYS）"
$W secret bulk .env.production 2>&1 | tail -10

SECRET_PATH=$(grep '^SECRET_PATH=' cloud-config.txt | cut -d= -f2-)
API_TOKEN=$(grep '^API_TOKEN=' cloud-config.txt | cut -d= -f2-)

echo ""
echo "================ 部署完成 ================"
echo "Worker 域名 : ${URL:-（见上面 deploy 输出）}"
echo "云端地址    : ${URL}${SECRET_PATH}"
echo "令牌        : ${API_TOKEN}"
echo ""
echo "把上面「云端地址」和「令牌」填进两台手机 App 的「云端」页即可。"
echo "配置已保存在 cloud-config.txt（含机密，请勿外传）。"
echo "=========================================="
