# Android 客户端

纯 Java，无 Gradle、无第三方库，靠 Android SDK 自带工具链直接编译出 APK。

## 构建

### 依赖

| 项 | 版本 | 说明 |
| --- | --- | --- |
| JDK | 17 | 只需要 `javac` / `keytool` |
| build-tools | 34.0.0 | `aapt2`、`d8`、`zipalign`、`apksigner` |
| platform | android-34 | `android.jar` |
| Python | 3.x | 仅用于清理目录与把 `classes.dex` 打进 APK |

### 环境变量

| 变量 | 必填 | 默认 | 作用 |
| --- | --- | --- | --- |
| `BUILD_HOME` | 二选一 | `$HOME/android-build` | 下面应有 `jdk-17.0.21+9/` 与 `sdk/` |
| `ANDROID_SDK_ROOT` | 二选一 | `$BUILD_HOME/sdk` | 单独指定 SDK 目录 |
| `KS_PASS` | **必填** | — | 签名库口令 |
| `KS_FILE` | 否 | `./keystore.jks` | 签名库路径，不存在会自动生成 |
| `KS_ALIAS` | 否 | `k2aid` | 签名别名 |

### 执行

```bash
export ANDROID_SDK_ROOT=/opt/android-sdk
export KS_PASS='换成你自己的口令'
bash build.sh
```

产物是同目录下的 `sms-relay.apk`。

```bash
# 直接装到已连接的设备
adb install -r sms-relay.apk
```

> **签名库务必自己备份。** 换一个 keystore 签出来的包无法覆盖安装旧版本，只能卸载重装（配置会丢）。

如果 SDK 里没有 `jdk-17.0.21+9` 这个目录名，把 `JAVA_HOME` 直接指到你的 JDK 17 即可。

## 版本

`AndroidManifest.xml` 与 `build.sh` 里各有一处版本号，升级时两处一起改：

```
android:versionCode="15"  android:versionName="1.9.0"
--version-code 15 --version-name 1.9.0
```

## 模块

| 文件 | 职责 |
| --- | --- |
| `MainActivity.java` | 单 Activity 承载 WebView 控制台，暴露 `Bridge` |
| `Bridge.java` | WebView 与 Java 之间的全部方法（30 个左右动作） |
| `RelayService.java` | 前台服务：发队列、收邮箱、轮询云端 |
| `SmsReceiver.java` | 短信广播接收，命中口令通道或关键词分流 |
| `BootReceiver.java` | 开机 / 应用更新后自动恢复服务 |
| `Cfg.java` | 全部配置读写（SharedPreferences，单点入口） |
| `Crypto.java` | 共享口令 AES-256-GCM 加解密、口令指纹 |
| `Mail.java` / `Smtp.java` / `Imap.java` | 邮件通道：信封拼装、多账户并发发送、UID 增量收信 |
| `Cloud.java` | 云端通道：push / pull / purge，游标与重试 |
| `Presence.java` | 设备在线状态与位置（经纬度 → 地名，可选用高德 Key） |
| `Builtin.java` | 可选的内置配置（`assets/builtin.json`，通用版不含此文件） |
| `Util.java` | 日志与工具函数 |

控制台是 `assets/index.html`，一个自包含的 HTML/JS 文件，通过 `Bridge` 调用原生能力。改界面不需要动 Java。

图标是矢量占位（`res/drawable/ic_launcher.xml`，蓝底信封）。想换成自己的品牌图，直接替换这个 XML
即可——矢量在任何分辨率下都不失真，也比放五套 PNG 更省仓库体积。

## 权限说明

| 权限 | 用途 |
| --- | --- |
| `RECEIVE_SMS` / `READ_SMS` | 接收并读取转发端短信 |
| `INTERNET` / `ACCESS_NETWORK_STATE` | 云端与邮件通道 |
| `FOREGROUND_SERVICE(_DATA_SYNC)` / `WAKE_LOCK` | 保证后台持续收信 |
| `RECEIVE_BOOT_COMPLETED` | 重启后自动恢复 |
| `ACCESS_FINE/COARSE_LOCATION` | 可选的设备位置显示，**不上报云端**，只在设备页本地查询地名 |
| `POST_NOTIFICATIONS` | 新消息通知 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | 引导用户关闭电池优化，避免后台被杀 |

位置权限可以不给：拒绝后设备页只显示在线状态，其他功能不受影响。

## 注意事项

- 国产 ROM（MIUI / EMUI / ColorOS 等）普遍会清理后台，需要手动把 App 加入「自启动」「后台运行白名单」「电池优化例外」，否则转发会断。
- 前台服务通知不要关，关掉后系统更容易回收进程。
- `allowBackup="false"`：配置（含口令）不进系统备份。
