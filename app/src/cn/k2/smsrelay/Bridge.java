package cn.k2.smsrelay;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/** WebView 与原生层之间的异步桥：所有耗时操作都在单线程池执行，结果回调 window.__cb */
public final class Bridge {
    private final Activity act;
    private final WebView wv;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    public Bridge(Activity act, WebView wv) {
        this.act = act;
        this.wv = wv;
        Cfg.init(act);
    }

    @JavascriptInterface
    public void call(final String method, final String args, final String cbId) {
        pool.execute(new Runnable() {
            @Override public void run() {
                String json;
                try {
                    JSONObject a = (args == null || args.isEmpty()) ? new JSONObject() : new JSONObject(args);
                    Object data = dispatch(method, a);
                    JSONObject r = new JSONObject();
                    r.put("ok", true);
                    r.put("data", data == null ? "" : data);
                    json = r.toString();
                } catch (Exception e) {
                    String m = e.getMessage() == null ? e.toString() : e.getMessage();
                    Util.log("Bridge", method + " → " + m);
                    json = "{\"ok\":false,\"err\":" + Util.jq(m) + "}";
                }
                final String js = "window.__cb(" + Util.jq(cbId) + "," + json + ");";
                wv.post(new Runnable() {
                    @Override public void run() {
                        try { wv.evaluateJavascript(js, null); } catch (Exception ignore) {}
                    }
                });
            }
        });
    }

    private boolean granted(String p) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return act.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private JSONObject state() throws Exception {
        JSONObject d = new JSONObject();
        String ver = "?";
        try {
            ver = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Exception ignore) {}
        d.put("version", ver);
        d.put("appName", Builtin.appName());
        d.put("builtin", Builtin.asState());
        d.put("smsGranted", granted(Manifest.permission.RECEIVE_SMS) && granted(Manifest.permission.READ_SMS));
        d.put("notifyGranted", Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS));
        PowerManager pm = (PowerManager) act.getSystemService(Context.POWER_SERVICE);
        boolean batt = true;
        if (Build.VERSION.SDK_INT >= 23 && pm != null) batt = pm.isIgnoringBatteryOptimizations(act.getPackageName());
        d.put("batteryOk", batt);
        d.put("roleSender", Cfg.roleSender());
        d.put("roleReceiver", Cfg.roleReceiver());
        // 共享口令：两端填同一个即可互解；指纹用于远程核对是否一致
        d.put("relayPass", Cfg.relayPass());
        d.put("relaySet", Crypto.hasPass());
        d.put("passFp", Crypto.passFp());
        d.put("senders", Cfg.arr("senders"));
        d.put("receivers", Cfg.arr("receivers"));
        d.put("targets", Cfg.get("targets", ""));
        d.put("subjectTag", Cfg.subjectTag());
        d.put("pollSec", Cfg.pollSec());
        d.put("markSeen", Cfg.markSeen());
        d.put("notifyOn", Cfg.notifyOn());
        d.put("mailFanout", Cfg.mailFanout());
        d.put("deviceName", Cfg.get("deviceName", ""));
        d.put("deviceNameEff", Cfg.deviceName());
        d.put("presenceOn", Cfg.bool("presenceOn", false));
        d.put("presenceLoc", Cfg.bool("presenceLoc", false));
        d.put("placeLabels", Cfg.obj("placeLabels"));
        d.put("amapKey", Cfg.get("amapKey", ""));
        d.put("myDevId", Cfg.deviceId());
        d.put("locGranted", granted(Manifest.permission.ACCESS_FINE_LOCATION)
                || granted(Manifest.permission.ACCESS_COARSE_LOCATION));
        d.put("theme", Cfg.theme());
        d.put("defaultTab", Cfg.defaultTab());
        // 系统深色状态（「跟随系统」时前端据此切换）。WebView 的 prefers-color-scheme
        // 在不同 ROM 上可靠度不一致，直接由原生读配置最稳。
        boolean sysDark = false;
        try {
            sysDark = (act.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        } catch (Exception ignore) {}
        d.put("sysDark", sysDark);
        d.put("cloudEnabled", Cfg.bool("cloudEnabled", false));
        d.put("cloudReady", Cloud.enabled());
        d.put("cloudUrl", Cfg.get("cloudUrl", ""));
        d.put("cloudToken", Cfg.get("cloudToken", ""));
        d.put("cloudBackupMail", Cfg.cloudBackupMail());
        d.put("cloudPollSec", Cfg.cloudPollSec());
        d.put("cloudCursor", Cfg.cloudCursor());
        d.put("cloudBadStreak", Cfg.intv("cloudBadStreak", 0));
        d.put("cloudDeadCount", Cfg.arr("cloudDead").length());
        d.put("inboxCount", Cfg.arr("inbox").length());
        d.put("queueCount", Cfg.queue().length());
        d.put("kwOn", Cfg.kwOn());
        d.put("kwList", Cfg.kwList());
        d.put("kwTarget", Cfg.kwTarget());
        d.put("kwQueueCount", Cfg.kwQueue().length());
        JSONArray logs = new JSONArray();
        for (String l : Util.logs()) logs.put(l);
        d.put("logs", logs);
        return d;
    }

    private Object dispatch(String m, JSONObject a) throws Exception {
        if ("state".equals(m)) return state();

        // 共享口令：两端设置同一个口令即可互解，不再需要密钥对/私钥备份
        if ("savePass".equals(m)) {
            String p = a.optString("pass", "").trim();
            if (p.isEmpty()) throw new Exception("口令不能为空");
            if (p.length() < 6) throw new Exception("口令至少 6 位，建议字母+数字混合");
            Cfg.set("relayPass", p);
            JSONObject o = new JSONObject();
            o.put("fp", Crypto.passFp(p));
            return o;
        }

        // 口令通道自检：加密一条再当场解开，返回指纹/信封/可粘邮件的 SF1 文本
        if ("pwdTest".equals(m)) {
            if (!Crypto.hasPass()) throw new Exception("请先设置共享口令");
            String text = a.optString("text", "口令通道自检 123456");
            String plain = Mail.makePlain("口令自检", text, System.currentTimeMillis(), -5);
            String env = Crypto.encrypt(plain);
            String back = Crypto.decrypt(env);
            JSONObject o = new JSONObject();
            o.put("fp", Crypto.passFp());
            o.put("env", env);
            o.put("sf1", Crypto.buildBody(env));
            o.put("plain", back);
            return o;
        }

        if ("saveSenders".equals(m) || "saveReceivers".equals(m)) {
            boolean send = "saveSenders".equals(m);
            if (!send && Builtin.isBuiltin())
                throw new Exception("本机为专用转发端，不配置收件邮箱");
            JSONArray arr = new JSONArray(a.optString("list", "[]"));
            if (send) arr = Builtin.mergeSenders(arr);   // 内置账户永远保留、排在最前
            Cfg.setArr(send ? "senders" : "receivers", arr);
            return arr.length();
        }

        if ("saveSettings".equals(m)) {
            int old = Cfg.pollSec();
            if (a.has("targets")) Cfg.set("targets", a.optString("targets", "").trim());
            if (a.has("subjectTag")) Cfg.set("subjectTag", a.optString("subjectTag", "SF1-"));
            if (a.has("pollSec")) Cfg.setInt("pollSec", Math.max(15, a.optInt("pollSec", 60)));
            if (a.has("markSeen")) Cfg.setBool("markSeen", a.optBoolean("markSeen", true));
            if (a.has("notifyOn")) Cfg.setBool("notifyOn", a.optBoolean("notifyOn", true));
            if (a.has("roleSender")) Cfg.setBool("roleSender", a.optBoolean("roleSender", true));
            if (a.has("roleReceiver")) Cfg.setBool("roleReceiver", a.optBoolean("roleReceiver", false));
            if (a.has("mailFanout")) Cfg.setBool("mailFanout", a.optBoolean("mailFanout", true));
            if (a.has("deviceName")) Cfg.set("deviceName", a.optString("deviceName", "").trim());
            if (a.has("amapKey")) Cfg.set("amapKey", a.optString("amapKey", "").trim());
            if (a.has("theme")) {
                String t = a.optString("theme", "auto");
                Cfg.set("theme", ("light".equals(t) || "dark".equals(t)) ? t : "auto");
            }
            if (a.has("defaultTab")) {
                String t = a.optString("defaultTab", "status").trim();
                Cfg.set("defaultTab", t.isEmpty() ? "status" : t);
            }
            if (a.has("kwOn")) Cfg.setBool("kwOn", a.optBoolean("kwOn", true));
            if (a.has("kwList")) Cfg.set("kwList", a.optString("kwList", ""));
            if (a.has("kwTarget")) Cfg.set("kwTarget", a.optString("kwTarget", "").trim());
            if (Cfg.pollSec() != old) RelayService.start(act, RelayService.ACTION_RESTART);
            return "已保存";
        }

        // 前端应用主题后回传一次，让状态栏/导航栏和 WebView 底色一起变，避免白边
        if ("setTheme".equals(m)) {
            final boolean dark = a.optBoolean("dark", false);
            act.runOnUiThread(new Runnable() {
                @Override public void run() {
                    try { ((MainActivity) act).applyThemeColors(dark); } catch (Exception ignore) {}
                }
            });
            return dark ? "dark" : "light";
        }

        if ("saveCloud".equals(m)) {
            boolean oldOn = Cfg.bool("cloudEnabled", false);
            int oldSec = Cfg.cloudPollSec();
            if (a.has("enabled")) Cfg.setBool("cloudEnabled", a.optBoolean("enabled", false));
            if (a.has("url")) Cfg.set("cloudUrl", a.optString("url", "").trim().replaceAll("/+$", ""));
            if (a.has("token")) Cfg.set("cloudToken", a.optString("token", "").trim());
            if (a.has("backupMail")) Cfg.setBool("cloudBackupMail", a.optBoolean("backupMail", false));
            if (a.has("pollSec")) Cfg.setInt("cloudPollSec", Math.max(3, a.optInt("pollSec", 5)));
            if (Cfg.bool("cloudEnabled", false) != oldOn || Cfg.cloudPollSec() != oldSec)
                RelayService.start(act, RelayService.ACTION_RESTART);
            return "云端配置已保存";
        }

        if ("cloudTest".equals(m)) {
            JSONObject r = Cloud.test();
            return "云端连接正常 · 留存密文 " + r.optInt("n", 0) + " 条 · 服务端游标 " + r.optLong("maxSeq", 0);
        }

        if ("presenceSave".equals(m)) {
            if (a.has("on")) Cfg.setBool("presenceOn", a.optBoolean("on", false));
            if (a.has("loc")) Cfg.setBool("presenceLoc", a.optBoolean("loc", false));
            boolean on = Cfg.bool("presenceOn", false);
            if (on) {
                RelayService.start(act, RelayService.ACTION_TICK); // 立即签到一次并启动心跳
                return "在线共享已开启，稍后可刷新设备列表";
            }
            return "在线共享已关闭（不再签到，其他设备约几分钟后显示你离线）";
        }

        if ("presenceHeartbeat".equals(m)) {
            if (Cfg.get("cloudUrl", "").trim().isEmpty())
                throw new Exception("请先在「云端」页配置并启用云端通道");
            long ts = Presence.heartbeat(act);
            return "已签到 · 服务端时间 " + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(new java.util.Date(ts));
        }

        if ("presencePeers".equals(m)) {
            if (Cfg.get("cloudUrl", "").trim().isEmpty())
                throw new Exception("请先在「云端」页配置并启用云端通道");
            return Presence.peers();
        }

        if ("presenceLoc".equals(m)) {
            JSONObject loc = Presence.cachedLocation(act);
            if (loc == null) return "没有可用的缓存定位：请确认已授予定位权限，并先用地图等 App 定位过一次（本 App 只读缓存，不会主动开 GPS 耗电）";
            return "缓存定位 纬度 " + loc.optDouble("lat") + " / 经度 " + loc.optDouble("lng")
                    + "（精度约 " + Math.round(loc.optDouble("acc", 0)) + " 米，采集于 "
                    + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
                       .format(new java.util.Date(loc.optLong("locTs"))) + "）";
        }

        if ("placeSave".equals(m)) {
            String dev = a.optString("dev", "").trim();
            if (dev.isEmpty()) throw new Exception("缺少设备标识");
            JSONObject labels = Cfg.obj("placeLabels");
            String name = a.optString("name", "").trim();
            if (name.isEmpty()) labels.remove(dev); else labels.put(dev, name);
            Cfg.setObj("placeLabels", labels);
            return name.isEmpty() ? "已清除地点标注" : "已标注为「" + name + "」";
        }

        if ("geoName".equals(m)) {
            return Presence.geoName(a.optDouble("lat"), a.optDouble("lng"));
        }

        if ("cloudResetCursor".equals(m)) {
            Cfg.setLong("cloudCursor", 0);
            return "游标已重置，下次会重新拉取云端留存的全部密文";
        }

        if ("cloudPurge".equals(m)) return "已清理 " + Cloud.purgeAll() + " 条云端密文";

        if ("cloudRetryDead".equals(m)) return Mail.retryDead();

        if ("testSmtp".equals(m)) return Mail.testSmtp(a.optJSONObject("account"));
        if ("testImap".equals(m)) return Mail.testImap(a.optJSONObject("account"));
        if ("mailProbe".equals(m)) return Mail.probeMail(a.optString("text", "邮件通道自检"));

        if ("sendTest".equals(m)) {
            String text = a.optString("text", "");
            if (text.isEmpty()) throw new Exception("测试内容不能为空");
            if (!Crypto.hasPass()) throw new Exception("请先设置共享口令（两端要一样）");
            String plain = Mail.makePlain("测试号码", text, System.currentTimeMillis(), -2);
            String env = Crypto.encrypt(plain);
            String via = Mail.sendEnvelope(env);
            return "已通过 " + via + " 发出（口令指纹 " + Crypto.passFp() + "）";
        }

        // 关键词短信通道自检：构造一条明文测试短信，发到关键词专用邮箱。
        // muse 不能解密，关键词短信一律明文；只入队+触发投递，不动普通收件箱和历史数据。
        if ("kwTest".equals(m)) {
            String text = a.optString("text", "【关键词通道测试】您的验证码是 888888，5 分钟内有效。");
            long now = System.currentTimeMillis();
            String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                    java.util.Locale.CHINA).format(new java.util.Date(now));
            StringBuilder sb = new StringBuilder();
            sb.append("【关键词短信】\r\n");
            sb.append("来源号码：KW-TEST\r\n");
            sb.append("接收时间：").append(time).append("\r\n");
            sb.append("命中关键词：").append(text.contains("验证码") ? "验证码" : "测试").append("\r\n");
            sb.append("转发设备：").append(Cfg.deviceName()).append("\r\n\r\n");
            sb.append("短信正文：\r\n").append(text).append("\r\n");
            String plain = sb.toString();
            JSONObject item = new JSONObject();
            item.put("to", Cfg.kwTarget());
            item.put("subject", "KW-TEST-" + time);
            item.put("body", plain);
            Cfg.enqueueKw(item);
            RelayService.start(act, RelayService.ACTION_KW_FLUSH);
            JSONObject r = new JSONObject();
            r.put("to", Cfg.kwTarget());
            r.put("plain", plain);
            return r;
        }

        if ("localEncrypt".equals(m)) {
            String text = a.optString("text", "");
            if (text.trim().isEmpty()) throw new Exception("明文不能为空");
            String plain = Mail.makePlain(a.optString("from", "手动输入"), text,
                    System.currentTimeMillis(), -3);
            return Crypto.encrypt(plain);
        }

        // 手动加密：明文 → 本端口令加密 → 信封 JSON + 可直接粘进邮件正文的 SF1 文本
        if ("manualEncrypt".equals(m)) {
            String text = a.optString("text", "");
            if (text.trim().isEmpty()) throw new Exception("明文不能为空");
            String plain = Mail.makePlain(a.optString("from", "手动输入"), text,
                    System.currentTimeMillis(), -3);
            String env = Crypto.encrypt(plain);
            JSONObject o = new JSONObject();
            o.put("env", env);
            o.put("sf1", Crypto.buildBody(env));
            o.put("fp", Crypto.passFp());
            return o;
        }

        if ("localDecrypt".equals(m)) return Crypto.decrypt(a.optString("env", ""));

        if ("readSms".equals(m)) return querySms(Math.min(50, Math.max(1, a.optInt("limit", 5))));
        if ("replaySms".equals(m)) return replaySms(Math.min(30, Math.max(1, a.optInt("limit", 5))));

        if ("inbox".equals(m)) return Cfg.arr("inbox");
        if ("clearInbox".equals(m)) { Cfg.setArr("inbox", new JSONArray()); return "已清空"; }
        if ("clearQueue".equals(m)) { Cfg.setQueue(new JSONArray()); return "已清空"; }

        if ("pollNow".equals(m)) { RelayService.start(act, RelayService.ACTION_POLL); return "已触发收件"; }
        if ("flushNow".equals(m)) {
            RelayService.start(act, RelayService.ACTION_FLUSH);
            RelayService.start(act, RelayService.ACTION_KW_FLUSH);
            return "已触发补发（含关键词短信）";
        }

        if ("requestPerms".equals(m)) {
            act.runOnUiThread(new Runnable() {
                @Override public void run() { ((MainActivity) act).askPermissions(); }
            });
            return "已弹出授权请求";
        }

        if ("battery".equals(m)) {
            act.runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                        act.startActivity(i);
                    } catch (Exception e) {
                        try {
                            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                            i.setData(Uri.parse("package:" + act.getPackageName()));
                            act.startActivity(i);
                        } catch (Exception ignore) {}
                    }
                }
            });
            return "已打开电池设置";
        }

        if ("copy".equals(m)) {
            final String text = a.optString("text", "");
            act.runOnUiThread(new Runnable() {
                @Override public void run() {
                    ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("smsrelay", text));
                }
            });
            return "已复制";
        }

        if ("exportCfg".equals(m)) {
            JSONObject o = new JSONObject();
            // 版本标记与说明
            o.put("_cfgVer", 2);
            o.put("_exportAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA).format(new java.util.Date()));
            o.put("_app", "smsrelay");
            // 共享口令（敏感：导入到另一台手机即可两端一致，别发群聊）
            o.put("relayPass", Cfg.relayPass());
            o.put("passFp", Crypto.passFp());
            // 发信账户 / 收信账户 / 收件地址
            o.put("senders", Cfg.arr("senders"));
            o.put("receivers", Cfg.arr("receivers"));
            o.put("targets", Cfg.get("targets", ""));
            // 云端配置（含令牌与随机路径）
            o.put("cloudEnabled", Cfg.bool("cloudEnabled", false));
            o.put("cloudUrl", Cfg.get("cloudUrl", ""));
            o.put("cloudToken", Cfg.get("cloudToken", ""));
            o.put("cloudBackupMail", Cfg.bool("cloudBackupMail", false));
            o.put("cloudPollSec", Cfg.cloudPollSec());
            // 在线共享 / 定位
            o.put("presenceOn", Cfg.bool("presenceOn", false));
            o.put("presenceLoc", Cfg.bool("presenceLoc", false));
            o.put("presenceSec", Cfg.presenceSec());
            o.put("amapKey", Cfg.get("amapKey", ""));
            // 其余设置
            o.put("roleSender", Cfg.roleSender());
            o.put("roleReceiver", Cfg.roleReceiver());
            o.put("deviceName", Cfg.get("deviceName", ""));
            o.put("subjectTag", Cfg.subjectTag());
            o.put("pollSec", Cfg.pollSec());
            o.put("markSeen", Cfg.markSeen());
            o.put("notifyOn", Cfg.notifyOn());
            o.put("mailFanout", Cfg.mailFanout());
            o.put("theme", Cfg.theme());
            o.put("defaultTab", Cfg.defaultTab());
            // 关键词短信分流（明文直发，无口令）
            o.put("kwOn", Cfg.kwOn());
            o.put("kwList", Cfg.kwList());
            o.put("kwTarget", Cfg.kwTarget());
            return o.toString(2);
        }

        if ("importCfg".equals(m)) {
            JSONObject o = new JSONObject(a.optString("text", "{}"));
            int cnt = 0;
            // 共享口令：导入后两端即可互解（与授权码同级敏感）
            if (o.has("relayPass")) { Cfg.set("relayPass", o.optString("relayPass", "").trim()); cnt++; }
            // 账户 / 收件地址
            if (o.has("senders")) { Cfg.setArr("senders", o.optJSONArray("senders")); cnt++; }
            if (o.has("receivers")) { Cfg.setArr("receivers", o.optJSONArray("receivers")); cnt++; }
            if (o.has("targets")) { Cfg.set("targets", o.optString("targets", "")); cnt++; }
            // 云端
            if (o.has("cloudEnabled")) { Cfg.setBool("cloudEnabled", o.optBoolean("cloudEnabled", false)); cnt++; }
            if (o.has("cloudUrl")) { Cfg.set("cloudUrl", o.optString("cloudUrl", "").trim().replaceAll("/+$", "")); cnt++; }
            if (o.has("cloudToken")) { Cfg.set("cloudToken", o.optString("cloudToken", "").trim()); cnt++; }
            if (o.has("cloudBackupMail")) { Cfg.setBool("cloudBackupMail", o.optBoolean("cloudBackupMail", false)); cnt++; }
            if (o.has("cloudPollSec")) { Cfg.setInt("cloudPollSec", Math.max(3, o.optInt("cloudPollSec", 5))); cnt++; }
            // 在线 / 定位
            if (o.has("presenceOn")) { Cfg.setBool("presenceOn", o.optBoolean("presenceOn", false)); cnt++; }
            if (o.has("presenceLoc")) { Cfg.setBool("presenceLoc", o.optBoolean("presenceLoc", false)); cnt++; }
            if (o.has("presenceSec")) { Cfg.setInt("presenceSec", Math.max(20, o.optInt("presenceSec", 60))); cnt++; }
            if (o.has("amapKey")) { Cfg.set("amapKey", o.optString("amapKey", "").trim()); cnt++; }
            // 设置
            if (o.has("roleSender")) { Cfg.setBool("roleSender", o.optBoolean("roleSender", true)); cnt++; }
            if (o.has("roleReceiver")) { Cfg.setBool("roleReceiver", o.optBoolean("roleReceiver", false)); cnt++; }
            if (o.has("deviceName")) { Cfg.set("deviceName", o.optString("deviceName", "").trim()); cnt++; }
            if (o.has("subjectTag")) { Cfg.set("subjectTag", o.optString("subjectTag", "SF1-")); cnt++; }
            if (o.has("pollSec")) { Cfg.setInt("pollSec", Math.max(15, o.optInt("pollSec", 60))); cnt++; }
            if (o.has("markSeen")) { Cfg.setBool("markSeen", o.optBoolean("markSeen", true)); cnt++; }
            if (o.has("notifyOn")) { Cfg.setBool("notifyOn", o.optBoolean("notifyOn", true)); cnt++; }
            if (o.has("mailFanout")) { Cfg.setBool("mailFanout", o.optBoolean("mailFanout", true)); cnt++; }
            if (o.has("theme")) {
                String t = o.optString("theme", "auto");
                Cfg.set("theme", ("light".equals(t) || "dark".equals(t)) ? t : "auto"); cnt++;
            }
            if (o.has("defaultTab")) { Cfg.set("defaultTab", o.optString("defaultTab", "status")); cnt++; }
            if (o.has("kwOn")) { Cfg.setBool("kwOn", o.optBoolean("kwOn", true)); cnt++; }
            if (o.has("kwList")) { Cfg.set("kwList", o.optString("kwList", "")); cnt++; }
            if (o.has("kwTarget")) { Cfg.set("kwTarget", o.optString("kwTarget", "")); cnt++; }
            return "已导入 " + cnt + " 项配置（含共享口令；导入后建议重启 App）";
        }

        throw new Exception("未知方法: " + m);
    }

    /** 读取本机收件箱最近 N 条短信，用于验证 READ_SMS 授权与手动补发 */
    private JSONArray querySms(int limit) throws Exception {
        if (!granted(Manifest.permission.READ_SMS))
            throw new Exception("没有短信读取权限，请点「重新申请权限」并在系统弹窗中允许");
        JSONArray out = new JSONArray();
        Cursor c = null;
        try {
            c = act.getContentResolver().query(
                    Uri.parse("content://sms/inbox"),
                    new String[]{"address", "body", "date", "_id"},
                    null, null, "date DESC LIMIT " + limit);
            if (c == null) throw new Exception("系统拒绝了短信查询（部分 ROM 需额外授权）");
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("from", c.getString(0) == null ? "" : c.getString(0));
                o.put("body", c.getString(1) == null ? "" : c.getString(1));
                o.put("at", c.getLong(2));
                o.put("sid", c.getLong(3));
                out.put(o);
            }
        } finally { if (c != null) c.close(); }
        return out;
    }

    /** 把最近 N 条本机短信加密入队，用于补发被漏掉的短信 */
    private String replaySms(int limit) throws Exception {
        if (!Crypto.hasPass()) throw new Exception("请先设置共享口令（两端要一样）");
        JSONArray list = querySms(limit);
        int n = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) continue;
            String plain = Mail.makePlain(s.optString("from"), s.optString("body"), s.optLong("at"), -4);
            Cfg.enqueue(new JSONObject(Crypto.encrypt(plain)));
            n++;
        }
        if (n > 0) RelayService.start(act, RelayService.ACTION_FLUSH);
        return "已把 " + n + " 条短信加密入队并触发补发";
    }
}
