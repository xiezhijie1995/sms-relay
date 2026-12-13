/* 确保账户已注册 workers.dev 子域（wrangler deploy 在非交互环境不会替你注册）
   凭据从环境变量读取，不写入任何文件：
   CF_KEY + CF_EMAIL（Global API Key）或 CF_TOKEN（API Token），可选 CF_ACC */
import { randomBytes } from 'node:crypto';

const KEY = process.env.CF_KEY;
const EMAIL = process.env.CF_EMAIL;
const TOKEN = process.env.CF_TOKEN;
let ACC = process.env.CF_ACC;
const API = 'https://api.cloudflare.com/client/v4';

if (!((KEY && EMAIL) || TOKEN)) {
  console.log('未提供 API 凭据，跳过子域注册');
  process.exit(0);
}
const headers = KEY && EMAIL
  ? { 'X-Auth-Key': KEY, 'X-Auth-Email': EMAIL }
  : { 'Authorization': 'Bearer ' + TOKEN };

async function call(path, opt = {}) {
  const r = await fetch(API + path, {
    ...opt,
    headers: { ...headers, ...(opt.headers || {}) },
    signal: AbortSignal.timeout(20000)
  });
  return { status: r.status, body: await r.json().catch(() => ({})) };
}

try {
  if (!ACC) {
    const a = await call('/accounts?per_page=50');
    ACC = a.body?.result?.[0]?.id;
    if (!ACC) throw new Error('无法获取 account_id: ' + JSON.stringify(a.body?.errors || []));
  }
  const cur = await call(`/accounts/${ACC}/workers/subdomain`);
  if (cur.status === 200 && cur.body?.result?.subdomain) {
    console.log('workers.dev 子域已存在: ' + cur.body.result.subdomain);
    process.exit(0);
  }
  const sub = 'smsrelay' + randomBytes(3).toString('hex');
  const made = await call(`/accounts/${ACC}/workers/subdomain`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ subdomain: sub })
  });
  if (made.body?.success) console.log('已注册 workers.dev 子域: ' + made.body.result.subdomain);
  else console.log('子域注册失败: ' + made.status + ' ' + JSON.stringify(made.body?.errors || []));
} catch (e) {
  console.log('子域检查失败（不阻断部署）: ' + e.message);
}
