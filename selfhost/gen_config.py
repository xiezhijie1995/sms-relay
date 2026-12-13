# -*- coding: utf-8 -*-
"""生成本机云端配置（含令牌，禁止写入公开页面、源码包或外链）

用法：
  python gen_config.py            # 已存在则不动
  python gen_config.py --force    # 重新生成随机路径与令牌（会让两台手机上的旧配置失效）
"""
import json
import secrets
import sys
from pathlib import Path

CFG = Path(__file__).resolve().parent / "config.json"


def main():
    if CFG.exists() and "--force" not in sys.argv:
        print("配置已存在，未改动: %s" % CFG)
        print("如需重新生成令牌: python gen_config.py --force")
        return 0
    d = {
        "secret_path": "/sms/p/" + secrets.token_hex(16),
        "api_token": secrets.token_urlsafe(32),
        "ttl_days": 7,
        "_note": "本机云端配置，含令牌。禁止写入公开页面、源码包或外链。",
    }
    CFG.write_text(json.dumps(d, ensure_ascii=False, indent=2), encoding="utf-8")
    print("已生成: %s" % CFG)
    print("secret_path: %s" % d["secret_path"])
    print("api_token  : %s" % d["api_token"])
    return 0


if __name__ == "__main__":
    sys.exit(main())
