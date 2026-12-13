/**
 * 密信中转 · Cloudflare Worker
 *
 * 只承接密文，不持密钥、不解密、不记录请求体。
 * 双因子访问：不可猜的随机路径 SECRET_PATH + Bearer API_TOKEN。
 * 生产用 D1 持久化；本地 / 临时预览无 D1 时自动降级为内存模式（易失，仅用于测试）。
 */

const HDR = {
  'content-type': 'application/json; charset=utf-8',
  'cache-control': 'no-store, private',
  'x-robots-tag': 'noindex, nofollow, noarchive, nosnippet',
  'referrer-policy': 'no-referrer'
};
const json = (o, s = 200) => new Response(JSON.stringify(o), { status: s, headers: HDR });
const fail = (msg, s) => json({ ok: false, err: msg }, s);

const MEM = new Map();
let MEM_SEQ = 0;
const MEM_MAX = 500;
let schemaDone = false;

function db(env) {
  if (env.FORCE_MEMORY) return null;
  return env.DB && typeof env.DB.prepare === 'function' ? env.DB : null;
}

async function ensure(d) {
  if (schemaDone) return;
  await d.prepare(`CREATE TABLE IF NOT EXISTS messages (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    id TEXT NOT NULL UNIQUE,
    ts INTEGER NOT NULL,
    dev TEXT NOT NULL DEFAULT '',
    env TEXT NOT NULL,
    created_at INTEGER NOT NULL
  )`).run();
  await d.prepare('CREATE INDEX IF NOT EXISTS idx_created ON messages(created_at)').run();
  schemaDone = true;
}

async function insert(env, rec) {
  const d = db(env);
  if (d) {
    await ensure(d);
    const r = await d.prepare(
      'INSERT OR IGNORE INTO messages(id,ts,dev,env,created_at) VALUES(?,?,?,?,?)'
    ).bind(rec.id, rec.ts, rec.dev, rec.env, rec.created_at).run();
    return !(r.meta && r.meta.changes === 0);
  }
  for (const v of MEM.values()) if (v.id === rec.id) return false;
  rec.seq = ++MEM_SEQ;
  MEM.set(rec.seq, rec);
  while (MEM.size > MEM_MAX) MEM.delete(MEM.keys().next().value);
  return true;
}

async function list(env, since, limit) {
  const d = db(env);
  if (d) {
    await ensure(d);
    const r = await d.prepare(
      'SELECT seq,id,ts,env FROM messages WHERE seq > ? ORDER BY seq ASC LIMIT ?'
    ).bind(since, limit).all();
    return r.results || [];
  }
  return [...MEM.values()]
    .filter(v => v.seq > since)
    .sort((a, b) => a.seq - b.seq)
    .slice(0, limit)
    .map(({ seq, id, ts, env: payload }) => ({ seq, id, ts, env: payload }));
}

async function count(env) {
  const d = db(env);
  if (d) {
    await ensure(d);
    const r = await d.prepare('SELECT COUNT(*) AS n, COALESCE(MAX(seq),0) AS maxSeq FROM messages').first();
    return { n: r.n, maxSeq: r.maxSeq };
  }
  let maxSeq = 0;
  for (const k of MEM.keys()) if (k > maxSeq) maxSeq = k;
  return { n: MEM.size, maxSeq };
}

async function purge(env, before) {
  const d = db(env);
  if (d) {
    await ensure(d);
    const r = await d.prepare('DELETE FROM messages WHERE created_at < ?').bind(before).run();
    return (r.meta && r.meta.changes) || 0;
  }
  let n = 0;
  for (const [k, v] of MEM) if (v.created_at < before) { MEM.delete(k); n++; }
  return n;
}

function validId(id) {
  return typeof id === 'string' && /^[A-Za-z0-9_-]{8,64}$/.test(id);
}

export default {
  async fetch(req, env) {
    const u = new URL(req.url);

    if (u.pathname === '/health') return json({ ok: true, v: 1, mode: db(env) ? 'd1' : 'memory' });
    if (u.pathname === '/robots.txt') {
      return new Response('User-agent: *\nDisallow: /\n', {
        headers: { 'content-type': 'text/plain; charset=utf-8', 'x-robots-tag': 'noindex' }
      });
    }

    const base = env.SECRET_PATH || '/p/__unset__';
    if (!u.pathname.startsWith(base)) {
      return new Response('Not found', { status: 404, headers: { 'x-robots-tag': 'noindex' } });
    }
    if ((req.headers.get('authorization') || '') !== 'Bearer ' + env.API_TOKEN) {
      return fail('unauthorized', 401);
    }

    const sub = u.pathname.slice(base.length);

    if (sub === '/push' && req.method === 'POST') {
      let body;
      try {
        const raw = await req.text();
        if (raw.length > 20000) return fail('payload too large', 413);
        body = JSON.parse(raw);
      } catch (e) { return fail('bad json', 400); }
      if (!validId(body.id)) return fail('bad id', 400);
      if (typeof body.env !== 'string' || body.env.length < 20 || body.env.length > 16000)
        return fail('bad envelope', 400);
      const rec = {
        id: body.id,
        ts: Number(body.ts) || Date.now(),
        dev: String(body.dev || '').slice(0, 32),
        env: body.env,
        created_at: Date.now()
      };
      try {
        const fresh = await insert(env, rec);
        return json({ ok: true, id: rec.id, dup: !fresh });
      } catch (e) { return fail('store error: ' + e.message, 500); }
    }

    if (sub === '/pull' && req.method === 'GET') {
      let since = parseInt(u.searchParams.get('since') || '0', 10);
      if (!Number.isFinite(since) || since < 0) since = 0;
      let limit = parseInt(u.searchParams.get('limit') || '50', 10);
      if (!Number.isFinite(limit) || limit < 1) limit = 50;
      limit = Math.min(100, limit);
      try {
        const messages = await list(env, since, limit);
        const cursor = messages.length ? messages[messages.length - 1].seq : since;
        return json({ ok: true, messages, cursor, hasMore: messages.length === limit, serverTime: Date.now() });
      } catch (e) { return fail('read error: ' + e.message, 500); }
    }

    if (sub === '/stat' && req.method === 'GET') {
      try { return json({ ok: true, ...(await count(env)), serverTime: Date.now() }); }
      catch (e) { return fail('stat error: ' + e.message, 500); }
    }

    if (sub === '/purge' && req.method === 'POST') {
      try {
        const b = await req.json().catch(() => ({}));
        const before = Number(b.before) || (Date.now() - 7 * 86400000);
        const deleted = await purge(env, before);
        return json({ ok: true, deleted });
      } catch (e) { return fail('purge error: ' + e.message, 500); }
    }

    return fail('not found', 404);
  },

  async scheduled(event, env) {
    const days = Number(env.TTL_DAYS || 7) || 7;
    await purge(env, Date.now() - days * 86400000);
  }
};
