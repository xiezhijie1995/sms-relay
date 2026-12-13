# 密信中转 · Cloudflare 云端通道部署说明

## 它解决了什么

邮件通道是「存储—转发」，正常几秒，遇到灰名单重试可能拖到几十分钟，验证码会过期。云端通道是直连 HTTPS：转发端把密文 POST 给 Worker，接收端默认每 5 秒按游标增量拉取，**端到端通常在 1–6 秒**。

Worker 只做三件事：收密文、存密文、按游标发密文。它**没有密钥、不解密、不记录请求体、不打印日志**。即使 Cloudflare 账号或数据库被完整读取，拿到的也只是 AES-GCM 密文。

```
转发端 App ──POST 密文──▶ Worker + D1 ──GET 增量拉取──▶ 接收端 App
     │                                                    ▲
     └──────────── 邮件备份（可选，默认关）──────────────────┘
```

## 免费额度够用吗

| 项目 | 免费额度 | 实际用量 |
| --- | --- | --- |
| Worker 请求 | 10 万次/天 | 5 秒轮询约 1.7 万次/天 + 短信几十次 |
| D1 | 500 万行读/天、10 万行写/天 | 每天几十行 |
| CPU | 10ms/次调用 | 每次 1–2ms，加解密在手机端做 |
| 出站流量 | 不限 | 每条约几百字节 |

完全不用付费。5 秒轮询是默认值，可在 App「云端」页改成 10 或 30 秒进一步省额度。

## 部署（约 3 分钟）

前置：Node.js 20+、一个 Cloudflare 账号（免费即可）。首次需要浏览器授权一次。

```bash
cd cloudflare
npm install                 # 安装 wrangler（本机已有可跳过）
npx wrangler login           # 浏览器点一次允许
bash deploy.sh               # 自动建 D1、生成密钥、部署、写入机密
```

`deploy.sh` 会依次完成：

1. 生成 32 位随机路径 `/p/<随机串>` 和 32 字节随机令牌；
2. `wrangler d1 create smsrelay-db`，自动把 `database_id` 写回 `wrangler.jsonc`；
3. 调 Cloudflare API 确保账户已注册 `workers.dev` 子域（**新账户常卡在这一步**：wrangler 非交互模式不会替你注册，会一直挂着直到超时）；
4. `wrangler deploy`（`CI=1`，全程不弹交互提示）；
5. `wrangler d1 execute --remote --file=schema.sql` 远程建表，避免等手机首次请求才建；
6. `wrangler secret bulk` 写入 `SECRET_PATH` / `API_TOKEN` / `TTL_DAYS`；
7. 打印出可直接填进 App 的「云端地址」和「令牌」，并存一份到 `cloud-config.txt`。

如果你的环境里已经有 wrangler，可设 `WRANGLER=/path/to/wrangler bash deploy.sh` 复用。

### 填进两台手机

把输出的这两项填到两台手机 App 的「云端」页，勾上「启用云端通道」，点「测试连接」应返回「云端连接正常」：

```
云端地址 : https://sms-relay-cloud.<你的子域>.workers.dev/p/<随机串>
令牌     : <deploy.sh 输出的 API_TOKEN>
```

转发端和接收端填**完全相同**的地址和令牌。启用后：

- 转发端优先走云端，云端失败自动回退邮件；
- 接收端同时轮询云端和收件邮箱，按消息 ID 去重；
- 想保留邮件做双保险，勾「同时发一封邮件做备份」。

## 安全设计

- **双因子**：不可猜的随机路径（16 字节）+ Bearer 令牌（32 字节）。路径不对直接 404，令牌不对 401，两者都不会泄露任何信息。
- **不可枚举**：`/health` 只返回版本号；`robots.txt` 全 Disallow；所有响应带 `noindex, nofollow, noarchive, nosnippet`。
- **不落敏感数据**：D1 里只有消息 ID、时间戳、设备短码和密文。不存发件人、号码、明文、IP。
- **幂等**：消息 ID 是唯一键，重复 POST 返回 `dup:true`，不会重复投递。
- **自动清理**：cron 每天 03:00 UTC 删除超过 7 天的密文；App 里也能一键清空。
- **前向安全**：每条短信一个临时 EC 密钥，数据库泄露也解不开历史内容。

建议再在 Cloudflare Dashboard 给这个 Worker 加一条 WAF 速率限制（例如每 IP 每分钟 120 次），防止有人扫到路径后暴力试令牌。

## 接口（供审查）

全部在 `SECRET_PATH` 下，都需要 `Authorization: Bearer <API_TOKEN>`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 存活检查，**不需要令牌**，只返回 `{ok,v,mode}` |
| POST | `/push` | 上传 `{id,ts,dev,env}`，`env` 是 SF1 信封字符串 |
| GET | `/pull?since=<游标>&limit=50` | 增量拉取，返回 `{messages,cursor,hasMore}` |
| GET | `/stat` | 返回 `{n,maxSeq}`，用于连通性测试 |
| POST | `/purge` | `{before:<毫秒>}` 清理指定时间前的密文 |

## 本地测试（不需要 Cloudflare 账号）

```bash
bash test.sh
```

会自动生成 `.dev.vars`（含本地随机密钥）、用 `wrangler dev` 起本地 Worker，再跑 `tests/api_test.py` 验证：鉴权失败/成功、推送幂等、非法载荷、游标增量、统计、清理。默认 `FORCE_MEMORY=1` 走内存模式；把它从 `.dev.vars` 删掉重启，即可验证 D1 持久化路径（两种模式都已跑通）。

> 本机 wrangler 自带的 miniflare 只支持到 2026-07-15 的兼容日期，所以 `compatibility_date` 固定为 `2026-07-10`。这个 Worker 没用到任何新特性，正式部署无需修改。

## 几个坑

1. **`workers.dev` 在国内可达性不稳定**。部分省份/运营商会 DNS 污染或超时。长期使用建议在 Cloudflare 上绑一个自己的域名（Dashboard → Worker → Settings → Domains & Routes），并在两台手机上连续观察几天。域名不需要备案（不经过国内服务器 80/443）。
2. **没有配置 D1 时 Worker 会自动降级到内存模式**，进程重启就丢数据。这只适合本地测试，正式部署务必确认 `wrangler.jsonc` 里的 `database_id` 是真实 UUID，`/health` 返回 `"mode":"d1"`。
3. **免费版超额是直接报错而非降速**。如果改了轮询间隔，注意别把间隔设到低于 3 秒。
4. **授权给 App 的地址含机密**，别发群聊、别截图外传。泄露了就重新跑一次 `deploy.sh` 换密钥（旧密文会留在旧库里，但解不开）。

## 文件清单

| 文件 | 作用 |
| --- | --- |
| `src/worker.js` | Worker 全部逻辑，无第三方依赖 |
| `wrangler.jsonc` | D1 绑定、cron、兼容日期 |
| `schema.sql` | 表结构（Worker 也会自动建表） |
| `deploy.sh` | 一键部署 |
| `test.sh` / `tests/api_test.py` | 本地端到端验证 |
| `.dev.vars` | 本地测试密钥（不分发、已 gitignore） |
| `register-subdomain.mjs` | 自动注册 workers.dev 子域（凭据只从环境变量读） |
| `cloud-config.txt` | 部署后生成的地址与令牌（含机密，不分发） |

## 实测提醒

`workers.dev` 子域在部分网络环境（尤其是国内部分省份/运营商）存在 DNS 污染或连接超时。如果 App
「测试连接」一直超时，但 `wrangler deploy` 明确显示部署成功，通常是网络可达性问题而不是部署失败。
处理办法见上文「几个坑」第 1 条：接一个自己的域名并给 Worker 加 route。
