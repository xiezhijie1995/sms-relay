# 密信中转 · SMS Relay

> **直接下载 APK：[sms-relay-1.9.0.apk](https://github.com/xiezhijie1995/sms-relay/raw/main/dist/sms-relay-1.9.0.apk)** （97 KB，Android 6.0 / API 23 及以上）
> SHA-256：`ba8c2ea7c4b3c43f98d7f72591fbdd00866afd546c6b9e9285cc4166d2c4b6cf`
> 包内不含任何服务器地址、邮箱或口令，首次启动后在 App 里填你自己的配置即可。

把一台**备用 Android 手机**收到的短信，加密转发到你**主力手机**上。

典型场景：旧手机插着副卡、放在家里当固定号收验证码；人在外面用主力机，短信几秒内就到手，不用带两台手机。

- **端到端加密**：短信在离开备用机之前就用共享口令加密（AES-GCM），云端只经手密文。
- **双通道**：优先走自建云端（秒级），失败自动回退邮件（几秒~几分钟）。
- **零第三方 SDK**：纯 Java + 原生 WebView，无推送服务、无统计、无广告、无网络框架依赖。
- **云端可自建**：Cloudflare Worker 或自己的 Python 服务，二选一，都不需要付费。

> 仅用于**你本人名下设备之间**的短信同步。请遵守当地法律与运营商规定，不要用它读取他人短信。

---

## 它是怎么工作的

```
      备用机（转发端）                云端（只存密文）                  主力机（接收端）
 ┌──────────────────────┐        ┌────────────────────┐        ┌──────────────────────┐
 │ SMS 到达 SmsReceiver │        │  Worker / 自建服务  │        │ 每 5 秒按游标拉取     │
 │  → 共享口令 AES-GCM  │──POST→ │  messages 表       │ ←GET── │  → 解密 → 收件箱/通知 │
 │  → 密文信封入队      │        │  只存密文与时间戳    │        │                      │
 └──────────┬───────────┘        └────────────────────┘        └──────────────────────┘
            │                                                              ▲
            └──────────────── 邮件通道（可选备份，SMTP → IMAP）─────────────┘
```

三条通道的关系：

| 通道 | 延迟 | 前置条件 | 说明 |
| --- | --- | --- | --- |
| 自建云端 | 1–6 秒 | 有一个能公网访问的 HTTPS 端点 | 推荐，免费额度绰绰有余 |
| 邮件 | 数秒到数十分钟 | 一个邮箱的 SMTP + IMAP | 兜底，可能被灰名单延迟 |
| 手动 SF1 文本 | 即时 | 无 | 紧急时把密文粘进任意聊天工具，对端解密 |

转发端默认**优先云端、失败回退邮件**；接收端**同时轮询云端和邮箱**，按消息 ID 去重。

## 安全模型

- 加密：`PWD1` 共享口令，AES-256-GCM；两端口令相同才能互解。口令不出手机，云端拿不到。
- 身份：口令指纹（8 字节十六进制）用于人工核对两端口令是否一致，不必互相念出口令。
- 云端：双因子访问——不可猜的随机路径（16 字节 hex）+ Bearer 令牌（32 字节）。
- 不落敏感数据：云端只存消息 ID、时间戳、设备短码、密文。**不存号码、不存明文、不存 IP、不打印请求体**。
- 自动清理：每天定时删除超过 TTL（默认 7 天）的密文，App 里也能一键清空。
- 关键词分流（可选）：命中自定义关键词的短信可以走明文直发到单独邮箱，便于和其他通知分开处理。**这条通道不加密**，默认关闭，明确提示风险后才可启用。

## 目录结构

```
.
├── app/                 Android 客户端（不依赖 Gradle 的构建脚本）
│   ├── src/cn/k2/smsrelay/
│   ├── res/  assets/index.html      内置控制台（WebView）
│   └── build.sh          aapt2 + javac + d8 + apksigner 一键构建
├── cloudflare/          Cloudflare Worker 云端（推荐）
│   ├── src/worker.js     全部逻辑，无第三方依赖
│   ├── deploy.sh         一键建 D1、生成密钥、部署、写 secrets
│   └── test.sh           本地端到端测试（不需要 CF 账号）
├── selfhost/            自建云端（Python 标准库，挂到任意 HTTP 服务）
│   ├── sms_cloud.py      与 Worker 完全相同的 API 契约
│   └── gen_config.py     生成随机路径与令牌
└── docs/
    ├── deploy-cloudflare.md   云端部署详解（含免费额度、接口、坑）
    ├── selfhost.md            自建云端接入说明
    └── usage.md               手机端配置与使用步骤
```

## 快速开始

### 1. 装 App（两台手机都要装）

```bash
cd app
BUILD_HOME=/path/to/android-build KS_PASS='你的签名口令' bash build.sh
# 产物 sms-relay.apk
```

需要 JDK 17、Android SDK（build-tools 34.0.0、platforms android-34）。详见 [app/README.md](app/README.md)。

### 2. 搭一个云端（二选一，约 3 分钟）

- **Cloudflare Worker**（推荐）：`cd cloudflare && npx wrangler login && bash deploy.sh`，脚本会把「云端地址 + 令牌」直接打印出来。详见 [docs/deploy-cloudflare.md](docs/deploy-cloudflare.md)。
- **自建 Python 服务**：把 `selfhost/sms_cloud.py` 挂到你已有的 HTTP 服务上，三行接入。详见 [docs/selfhost.md](docs/selfhost.md)。

### 3. 两台手机配对

1. 两台都进「口令」页，设**同一个**共享口令（≥6 位，建议字母+数字）。
2. 比对两端的「口令指纹」，一致才算配对成功。
3. 备用机勾「转发端」，主力机勾「接收端」。
4. 两台都在「云端」页填**相同**的地址和令牌，勾「启用云端通道」，点「测试连接」。
5. 备用机「设置」页填接收邮箱（邮件兜底用），两台都配好收发邮箱账户。

完整步骤与常见问题见 [docs/usage.md](docs/usage.md)。

## 云端接口（供审阅）

全部位于随机前缀 `SECRET_PATH` 之下，除 `/health` 外都需要 `Authorization: Bearer <API_TOKEN>`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 存活检查，只返回 `{ok,v,mode}` |
| POST | `/push` | 上传 `{id,ts,dev,env}`，`env` 为 SF1 密文信封，`id` 幂等 |
| GET | `/pull?since=<游标>&limit=50` | 增量拉取，返回 `{messages,cursor,hasMore}` |
| GET | `/stat` | `{n,maxSeq}`，用于连通性测试 |
| POST | `/purge` | `{before:<毫秒>}` 清理过期密文 |

两种后端（Worker 与 Python）的契约完全一致，App 端只需要换地址。

## 适合谁

- 有闲置 Android 手机、想把副卡短信并到主力机上的人。
- 不想把短信交给第三方云服务、愿意自己搭一个端点的人。
- 想读一份完整可运行的「端到端加密 + 自建轻量同步」参考实现的人。

## 不适合谁

- 需要 **iMessage / 微信 / RCS** 之类富媒体同步的（本项目只处理 SMS）。
- 完全不想碰命令行、不想部署任何服务的。
- 想用它读取非本人设备短信的——不支持，也请不要这么用。

## 许可

MIT，见 [LICENSE](LICENSE)。代码按原样提供，请自行评估合规性与风险。
