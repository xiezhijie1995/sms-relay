"""本地 Worker API 端到端测试（直连 127.0.0.1，绕过系统代理）"""
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[1]
BASE = "http://127.0.0.1:8787"
cfg = {}
for line in (ROOT / ".dev.vars").read_text(encoding="ascii").splitlines():
    if "=" in line:
        k, v = line.split("=", 1)
        cfg[k.strip()] = v.strip()
API = BASE + cfg["SECRET_PATH"]
TOKEN = cfg["API_TOKEN"]
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def req(path, method="GET", body=None, token=TOKEN, timeout=10):
    data = json.dumps(body).encode() if body is not None else None
    r = urllib.request.Request(BASE + path, data=data, method=method)
    r.add_header("Accept", "application/json")
    if token is not None:
        r.add_header("Authorization", "Bearer " + token)
    if data:
        r.add_header("Content-Type", "application/json")
    try:
        with OPENER.open(r, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        raw = e.read().decode()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw


def check(name, cond, extra=""):
    if not cond:
        print("  FAIL " + name + " " + str(extra))
        sys.exit(1)
    print("  ok   " + name)


def main():
    for _ in range(45):
        try:
            code, body = req("/health")
            if code == 200 and body.get("ok"):
                print("worker ready, mode =", body.get("mode"))
                break
        except Exception:
            pass
        time.sleep(1)
    else:
        print("worker 未就绪")
        sys.exit(1)

    print("[1] 鉴权与路径")
    check("错误路径 404", req("/p/wrong/stat")[0] == 404)
    check("无令牌 401", req(cfg["SECRET_PATH"] + "/stat", token=None)[0] == 401)
    check("错令牌 401", req(cfg["SECRET_PATH"] + "/stat", token="wrong")[0] == 401)
    code, body = req(cfg["SECRET_PATH"] + "/stat")
    check("正确令牌 200", code == 200 and body["ok"] is True, body)

    print("[1b] 清理历史测试数据，保证可重复运行")
    req(cfg["SECRET_PATH"] + "/purge", "POST",
        {"before": int(time.time() * 1000) + 60000})
    code, body = req(cfg["SECRET_PATH"] + "/stat")
    check("清空后计数 0", body["n"] == 0, body)

    print("[2] 推送与幂等")
    env = "SF1TESTENVELOPE-0123456789-abcdefghijklmnop"
    payload = {"id": "testmsg0001", "ts": 1794500000000, "dev": "a1b2", "env": env}
    code, body = req(cfg["SECRET_PATH"] + "/push", "POST", payload)
    check("push 200", code == 200 and body["ok"] is True, body)
    check("首次非重复", body.get("dup") is False, body)
    code, body = req(cfg["SECRET_PATH"] + "/push", "POST", payload)
    check("重复 push 幂等", code == 200 and body.get("dup") is True, body)
    code, _ = req(cfg["SECRET_PATH"] + "/push", "POST", {"id": "x", "env": "short"})
    check("非法载荷 400", code == 400, code)

    print("[3] 拉取与游标")
    code, body = req(cfg["SECRET_PATH"] + "/pull?since=0")
    check("pull 200", code == 200 and body["ok"] is True, body)
    check("拉到 1 条", len(body["messages"]) == 1, body)
    check("密文原样返回", body["messages"][0]["env"] == env, body)
    cursor = body["cursor"]
    check("游标有效", cursor >= 1, cursor)
    code, body2 = req(cfg["SECRET_PATH"] + "/pull?since=%d" % cursor)
    check("按游标再拉为空", len(body2["messages"]) == 0, body2)

    print("[4] 统计与清理")
    code, body = req(cfg["SECRET_PATH"] + "/stat")
    check("stat 计数 1", body["n"] == 1, body)
    code, body = req(cfg["SECRET_PATH"] + "/purge", "POST",
                     {"before": int(time.time() * 1000) + 60000})
    check("purge 200", code == 200 and body["deleted"] >= 1, body)
    code, body = req(cfg["SECRET_PATH"] + "/stat")
    check("purge 后计数 0", body["n"] == 0, body)

    print("\nALL WORKER API TESTS PASSED")


if __name__ == "__main__":
    main()
