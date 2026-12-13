# 自建云端（Python）

`selfhost/sms_cloud.py` 是一个**零依赖**（只用 Python 标准库）的云端实现，API 契约和 Cloudflare
Worker 完全一致。App 端只需要把「云端地址」换成你自己的域名，令牌沿用，代码零改动。

适合已经有一台常开机器（NAS、小主机、VPS）和一个 HTTPS 入口的人。成本为零，数据在自己手里。

## 组成

| 文件 | 作用 |
| --- | --- |
| `sms_cloud.py` | 服务实现：`/sms/` 前缀路由 + 双因子鉴权 + SQLite 存储 + 诊断台账 |
| `gen_config.py` | 生成随机路径与令牌，写入 `config.json` |
| `api_test.py` | 全量 API 测试：鉴权、推送幂等、游标增量、统计、清理 |
| `config.example.json` | 配置模板 |

## 三步接入

### 1. 生成配置

```bash
cd selfhost
python gen_config.py
# 输出 secret_path 与 api_token，写入 config.json
```

`config.json` 与 `sms.db` 默认都放在本目录；想放到别处就设 `SMS_RELAY_DATA_DIR`。
**这两个文件都不要提交、不要放进任何公开目录。**

### 2. 挂到你的 HTTP 服务上

`dispatch(handler, path)` 接收任何带 `headers` / `command` / `path` 属性的请求对象
（`http.server.BaseHTTPRequestHandler`、各类迷你框架的 handler 都符合）。接三行：

```python
import sms_cloud

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        if sms_cloud.dispatch(self, urlparse(self.path).path):
            return          # 已处理
        ...                 # 原有路由

    def do_POST(self):
        if sms_cloud.dispatch(self, urlparse(self.path).path):
            return
        ...
```

返回 `True` 表示本模块已经响应完；`False` 表示不是 `/sms/` 的请求，交回你原来的路由。

### 3. 配到手机上

云端地址 = `https://<你的域名>/sms/p/<32位hex>`，令牌 = `config.json` 里的 `api_token`。
两台手机填完全相同的值。

> App 默认用 `https`，且清单里 `usesCleartextTraffic="false"`。**内网纯 http 调试会连不上**，
> 需要给入口配一个证书（反代 + Let's Encrypt 最省事），或者临时用 `adb reverse` + 改清单，不建议长期这样。

## 验证

```bash
python api_test.py --base http://127.0.0.1:8899        # 本机
python api_test.py --base https://<你的域名>            # 公网
```

测试会覆盖：无令牌 401、错令牌 401、推送成功、重复推送返回 `dup`、非法载荷拒绝、游标增量、
统计正确、清理。跑完会 purge 掉测试数据。

## 存储与清理

- 表结构自动创建，一次一张 `messages` 表：`seq / id / ts / dev / env / created_at`。
- 只存密文，不存发件人、号码、明文、IP。
- `ttl_days`（默认 7）控制保留期；App 端也能手动 `purge`。
- `sms_cloud.log` 是**只记元数据**的诊断台账（谁在什么时候拉了几条），用于判断接收端有没有来取，不含请求体。

## 与 Cloudflare 版的取舍

| | 自建 Python | Cloudflare Worker |
| --- | --- | --- |
| 成本 | 一台常开机器 + 域名证书 | 免费额度 |
| 数据位置 | 完全自己控制 | Cloudflare 的 D1 |
| 运维 | 要自己保证常开、证书续期 | 全托管 |
| 国内可达性 | 看你自己的入口 | `workers.dev` 部分网络不通，需绑自定义域名 |
| 适合 | 已有 NAS/软路由/VPS 的人 | 想零运维的人 |
