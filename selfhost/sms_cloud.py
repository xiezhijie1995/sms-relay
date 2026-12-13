# -*- coding: utf-8 -*-
"""密信中转 · 自建云端服务（可挂到任意 Python HTTP 服务的 /sms/ 子路径）

与 Cloudflare Worker 保持**完全相同的 API 契约**：
    GET  <base>/stat                  统计
    POST <base>/push                 上传密文信封（msgId 幂等）
    GET  <base>/pull?since=&limit=   按游标增量拉取
    POST <base>/purge                清理历史密文
App 端只需把「云端地址」从 Workers 换成本机地址，令牌沿用，App 代码零改动。

接入宿主服务只要三行（见 README）：import 本模块，然后在 do_GET / do_POST 开头各调一次
    if sms_cloud.dispatch(self, path): return

只承接密文：不持密钥、不解密、不记录请求体到访问日志。
双因子访问：不可猜的随机路径 secret_path + Bearer api_token。
数据默认与本文件同目录（config.json / sms.db），可用 SMS_RELAY_DATA_DIR 另置，
与宿主服务自己的数据库完全隔离。
"""
import hmac
import json
import os
import re
import sqlite3
import threading
import time
from pathlib import Path
from urllib.parse import parse_qs, urlparse

# 数据目录：默认与本文件同级（config.json 与 sms.db 都放这里），
# 可用环境变量 SMS_RELAY_DATA_DIR 指向别处，便于和现有面板的数据分开存放。
DATA_DIR = Path(os.environ.get("SMS_RELAY_DATA_DIR") or Path(__file__).resolve().parent)
CFG_DIR = DATA_DIR
CFG_FILE = CFG_DIR / "config.json"
DB_FILE = CFG_DIR / "sms.db"
DIAG_FILE = DATA_DIR / "sms_cloud.log"
PREFIX = "/sms"

ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
MAX_BODY = 20000
MAX_LIMIT = 100
DEFAULT_TTL_DAYS = 7

_lock = threading.Lock()
_ready = [False]
_last_purge = [0.0]
_cfg_cache = [None, 0.0]


def cfg():
    """每次比对 mtime 读配置，支持改令牌后不重启面板；缺失/损坏则停用本服务"""
    try:
        m = CFG_FILE.stat().st_mtime
        if _cfg_cache[0] is not None and m == _cfg_cache[1]:
            return _cfg_cache[0]
        d = json.loads(CFG_FILE.read_text(encoding="utf-8"))
        if not str(d.get("secret_path", "")).startswith(PREFIX + "/"):
            return None
        if not d.get("api_token"):
            return None
        _cfg_cache[0], _cfg_cache[1] = d, m
        return d
    except Exception:
        return None


def db():
    c = sqlite3.connect(str(DB_FILE), timeout=10)
    c.execute("PRAGMA journal_mode=WAL")
    with _lock:
        if not _ready[0]:
            c.execute("""CREATE TABLE IF NOT EXISTS messages (
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                id TEXT NOT NULL UNIQUE,
                ts INTEGER NOT NULL,
                dev TEXT NOT NULL DEFAULT '',
                env TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )""")
            c.execute("CREATE INDEX IF NOT EXISTS idx_created ON messages(created_at)")
            c.commit()
            _ready[0] = True
    return c


def _json(h, code, obj):
    # 不把随机路径写进 panel.access.log
    h._quiet = True
    body = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    h.send_response(code)
    h.send_header("Content-Type", "application/json; charset=utf-8")
    h.send_header("Content-Length", str(len(body)))
    h.send_header("Cache-Control", "no-store, private")
    h.send_header("X-Robots-Tag", "noindex, nofollow, noarchive, nosnippet")
    h.send_header("Referrer-Policy", "no-referrer")
    h.end_headers()
    try:
        h.wfile.write(body)
    except Exception:
        pass
    return True


def _fail(h, code, msg):
    return _json(h, code, {"ok": False, "err": msg})


def _now_ms():
    return int(time.time() * 1000)


def _diag(kind, **kw):
    """只记元数据用于排障：接口、游标、条数、状态码。

    绝不记录随机路径、令牌、密文或请求体；日志与 panel.access.log 分开，
    便于判断接收端到底有没有来拉、拉到几条、游标有没有推进。
    """
    try:
        if DIAG_FILE.exists() and DIAG_FILE.stat().st_size > 200000:
            try:
                DIAG_FILE.replace(DIAG_FILE.with_suffix(".log.old"))
            except Exception:
                pass
        parts = " ".join("%s=%s" % (k, v) for k, v in sorted(kw.items()))
        with open(DIAG_FILE, "a", encoding="utf-8") as f:
            f.write("%s %-5s %s\n" % (time.strftime("%m-%d %H:%M:%S"), kind, parts))
    except Exception:
        pass


def _read_body(h):
    n = int(h.headers.get("Content-Length") or 0)
    if n <= 0:
        return b""
    if n > MAX_BODY:
        raise ValueError("payload too large")
    return h.rfile.read(n)


def _auto_purge(c, ttl_days):
    """每小时顺带清一次过期密文，不额外开线程或计划任务"""
    now = time.time()
    if now - _last_purge[0] < 3600:
        return
    with _lock:
        if now - _last_purge[0] < 3600:
            return
        _last_purge[0] = now
    try:
        cut = int((now - ttl_days * 86400) * 1000)
        c.execute("DELETE FROM messages WHERE created_at < ?", (cut,))
        c.commit()
    except Exception:
        pass


def _push(h, c):
    try:
        raw = _read_body(h)
    except ValueError:
        return _fail(h, 413, "payload too large")
    try:
        b = json.loads(raw.decode("utf-8"))
    except Exception:
        return _fail(h, 400, "bad json")
    mid = b.get("id", "")
    if not isinstance(mid, str) or not ID_RE.match(mid):
        return _fail(h, 400, "bad id")
    env = b.get("env", "")
    if not isinstance(env, str) or not (20 <= len(env) <= 16000):
        return _fail(h, 400, "bad envelope")
    ts = b.get("ts")
    try:
        ts = int(ts)
    except Exception:
        ts = _now_ms()
    dev = str(b.get("dev", ""))[:32]
    try:
        cur = c.execute(
            "INSERT OR IGNORE INTO messages(id,ts,dev,env,created_at) VALUES(?,?,?,?,?)",
            (mid, ts, dev, env, _now_ms()))
        c.commit()
        fresh = cur.rowcount > 0
    except Exception as e:
        return _fail(h, 500, "store error: " + str(e)[:120])
    _diag("push", id=mid[:8], size=len(env), dup=int(not fresh))
    _auto_purge(c, DEFAULT_TTL_DAYS)
    return _json(h, 200, {"ok": True, "id": mid, "dup": not fresh})


def _pull(h, c, query):
    try:
        since = int(query.get("since", ["0"])[0])
    except Exception:
        since = 0
    if since < 0:
        since = 0
    try:
        limit = int(query.get("limit", ["50"])[0])
    except Exception:
        limit = 50
    if limit < 1:
        limit = 50
    limit = min(MAX_LIMIT, limit)
    rows = c.execute(
        "SELECT seq,id,ts,env FROM messages WHERE seq > ? ORDER BY seq ASC LIMIT ?",
        (since, limit)).fetchall()
    msgs = [{"seq": r[0], "id": r[1], "ts": r[2], "env": r[3]} for r in rows]
    cursor = msgs[-1]["seq"] if msgs else since
    _diag("pull", since=since, n=len(msgs), cursor=cursor)
    return _json(h, 200, {"ok": True, "messages": msgs, "cursor": cursor,
                          "hasMore": len(msgs) == limit, "serverTime": _now_ms()})


def _stat(h, c):
    r = c.execute("SELECT COUNT(*) AS n, COALESCE(MAX(seq),0) FROM messages").fetchone()
    _diag("stat", n=r[0], maxSeq=r[1])
    return _json(h, 200, {"ok": True, "n": r[0], "maxSeq": r[1],
                          "serverTime": _now_ms()})


def _purge(h, c, ttl_days):
    try:
        raw = _read_body(h)
        b = json.loads(raw.decode("utf-8")) if raw else {}
    except ValueError:
        return _fail(h, 413, "payload too large")
    except Exception:
        b = {}
    try:
        before = int(b.get("before"))
    except Exception:
        before = _now_ms() - ttl_days * 86400000
    cur = c.execute("DELETE FROM messages WHERE created_at < ?", (before,))
    c.commit()
    return _json(h, 200, {"ok": True, "deleted": cur.rowcount})


def dispatch(h, path):
    """返回 True 表示本次请求已被本模块处理；False 交回宿主服务原有路由"""
    if not path.startswith(PREFIX + "/"):
        return False
    conf = cfg()
    if conf is None:
        return _fail(h, 503, "云端服务未配置")
    base = str(conf["secret_path"]).rstrip("/")
    if path != base and not path.startswith(base + "/"):
        return _fail(h, 404, "not found")
    auth = h.headers.get("Authorization") or ""
    if not hmac.compare_digest(auth, "Bearer " + str(conf["api_token"])):
        _diag("authFAIL", method=method)
        return _fail(h, 401, "unauthorized")

    sub = path[len(base):]
    method = h.command
    u = urlparse(getattr(h, "path", path))
    q = parse_qs(u.query, keep_blank_values=True)
    ttl = conf.get("ttl_days") or DEFAULT_TTL_DAYS

    conn = None
    try:
        conn = db()
        if sub == "/stat" and method == "GET":
            return _stat(h, conn)
        if sub == "/push" and method == "POST":
            return _push(h, conn)
        if sub == "/pull" and method == "GET":
            return _pull(h, conn, q)
        if sub == "/purge" and method == "POST":
            return _purge(h, conn, ttl)
        return _fail(h, 404, "not found")
    except Exception as e:
        return _fail(h, 500, "server error: " + str(e)[:120])
    finally:
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
