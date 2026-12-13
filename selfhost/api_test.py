# -*- coding: utf-8 -*-
"""本机云端 API 端到端测试（与 Cloudflare Worker 契约一致）

用法：
  python api_test.py --base http://127.0.0.1:8898
  python api_test.py --base https://<你的域名>      # 公网链路
配置从同目录 config.json 读取。测试结束会 purge 清空测试密文。
"""
import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

CFG = json.loads((Path(__file__).resolve().parent / "config.json")
                 .read_text(encoding="utf-8"))
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))
FAILED = []


def req(base, sub, token=None, method="GET", body=None, timeout=20):
    url = base.rstrip("/") + sub
    data = None
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=UTF-8"
    r = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with OPENER.open(r, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            try:
                return resp.status, json.loads(raw or "{}")
            except Exception:
                return resp.status, {"raw": raw[:120]}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        try:
            return e.code, json.loads(raw or "{}")
        except Exception:
            return e.code, {"raw": raw[:120]}


def check(label, cond, extra=""):
    mark = "OK  " if cond else "FAIL"
    if not cond:
        FAILED.append(label)
    print("  %s %-38s %s" % (mark, label, extra))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True)
    a = ap.parse_args()
    c = a.base.rstrip("/") + CFG["secret_path"]
    tok = CFG["api_token"]

    print("目标: %s" % a.base)
    print("路径: %s" % CFG["secret_path"])

    print("\n[1] 鉴权与隔离")
    code, _ = req(a.base, "/health")
    check("宿主服务 /health 未被影响", code == 200, "HTTP %s" % code)
    code, _ = req(a.base, CFG["secret_path"] + "x/stat", tok)
    check("错误路径 404", code == 404, "HTTP %s" % code)
    code, _ = req(a.base, CFG["secret_path"] + "/stat")
    check("无令牌 401", code == 401, "HTTP %s" % code)
    code, _ = req(a.base, CFG["secret_path"] + "/stat", "wrong-token")
    check("错误令牌 401", code == 401, "HTTP %s" % code)

    print("\n[2] 统计 / 推送 / 幂等")
    code, r = req(a.base, CFG["secret_path"] + "/stat", tok)
    check("stat 200 + ok", code == 200 and r.get("ok") is True, "n=%s" % r.get("n"))
    stamp = str(int(time.time() * 1000))
    env1 = "SF1:TEST-ENVELOPE-" + stamp + "-A-0123456789"
    env2 = "SF1:TEST-ENVELOPE-" + stamp + "-B-0123456789"
    code, r = req(a.base, CFG["secret_path"] + "/push", tok, "POST",
                  {"id": "t" + stamp + "a", "ts": int(time.time() * 1000),
                   "dev": "apitest", "env": env1})
    check("push 首条 ok", code == 200 and r.get("ok") is True, "dup=%s" % r.get("dup"))
    code, r = req(a.base, CFG["secret_path"] + "/push", tok, "POST",
                  {"id": "t" + stamp + "a", "ts": int(time.time() * 1000),
                   "dev": "apitest", "env": env1})
    check("重复 push 幂等 dup=true", code == 200 and r.get("dup") is True)
    code, r = req(a.base, CFG["secret_path"] + "/push", tok, "POST",
                  {"id": "t" + stamp + "b", "ts": int(time.time() * 1000),
                   "dev": "apitest", "env": env2})
    check("push 第二条 ok", code == 200 and r.get("ok") is True)
    code, _ = req(a.base, CFG["secret_path"] + "/push", tok, "POST",
                  {"id": "x", "env": env1})
    check("非法 id 400", code == 400, "HTTP %s" % code)
    code, _ = req(a.base, CFG["secret_path"] + "/push", tok, "POST",
                  {"id": "t" + stamp + "c", "env": "short"})
    check("非法信封 400", code == 400, "HTTP %s" % code)

    print("\n[3] 游标增量拉取")
    code, r = req(a.base, CFG["secret_path"] + "/pull?since=0&limit=50", tok)
    msgs = r.get("messages", [])
    check("pull 200 + ok", code == 200 and r.get("ok") is True,
          "%d 条" % len(msgs))
    check("信封字段 env 完整", any(m.get("env") == env1 for m in msgs))
    check("cursor 为整数", isinstance(r.get("cursor"), int), str(r.get("cursor")))
    cursor = r.get("cursor", 0)
    code, r2 = req(a.base, CFG["secret_path"] + "/pull?since=%d&limit=50" % cursor, tok)
    check("按游标增量无重复", code == 200 and len(r2.get("messages", [])) == 0)

    print("\n[4] 清理")
    code, r = req(a.base, CFG["secret_path"] + "/purge", tok, "POST",
                  {"before": int(time.time() * 1000) + 60000})
    check("purge 200 + deleted", code == 200 and r.get("deleted", 0) >= 2,
          "deleted=%s" % r.get("deleted"))
    code, r = req(a.base, CFG["secret_path"] + "/stat", tok)
    check("清理后 n=0", code == 200 and r.get("n") == 0, "n=%s" % r.get("n"))

    print("\n" + ("全部通过" if not FAILED else "失败项: " + ", ".join(FAILED)))
    return 1 if FAILED else 0


if __name__ == "__main__":
    sys.exit(main())
