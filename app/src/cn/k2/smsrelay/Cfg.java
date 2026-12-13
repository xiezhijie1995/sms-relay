package cn.k2.smsrelay;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class Cfg {
    private static SharedPreferences sp;

    private Cfg() {}

    public static void init(Context c) {
        if (sp == null) {
            sp = c.getApplicationContext().getSharedPreferences("smsrelay", Context.MODE_PRIVATE);
            // 专用端：assets 里有 builtin.json 时，用包内配置覆盖并锁死关键项
            Builtin.apply(c.getApplicationContext());
        }
    }

    public static boolean has(String k) { return p().contains(k); }

    private static SharedPreferences p() {
        if (sp == null) throw new IllegalStateException("Cfg not initialized");
        return sp;
    }

    public static String get(String k, String d) { return p().getString(k, d); }
    public static void set(String k, String v) { p().edit().putString(k, v).apply(); }
    public static boolean bool(String k, boolean d) { return p().getBoolean(k, d); }
    public static void setBool(String k, boolean v) { p().edit().putBoolean(k, v).apply(); }
    public static int intv(String k, int d) { return p().getInt(k, d); }
    public static void setInt(String k, int v) { p().edit().putInt(k, v).apply(); }
    public static long longv(String k, long d) { return p().getLong(k, d); }
    public static void setLong(String k, long v) { p().edit().putLong(k, v).apply(); }

    public static int cloudPollSec() { int v = intv("cloudPollSec", 5); return v < 3 ? 3 : v; }
    public static boolean cloudBackupMail() { return bool("cloudBackupMail", false); }
    public static long cloudCursor() { return longv("cloudCursor", 0); }

    /** 在线签到间隔（秒），默认 60。判定离线阈值 = 3 倍间隔。 */
    public static int presenceSec() { int v = intv("presenceSec", 60); return v < 20 ? 20 : v; }

    public static JSONArray arr(String k) {
        try { return new JSONArray(get(k, "[]")); }
        catch (JSONException e) { return new JSONArray(); }
    }

    public static void setArr(String k, JSONArray a) { set(k, a.toString()); }

    public static JSONObject obj(String k) {
        try { return new JSONObject(get(k, "{}")); }
        catch (JSONException e) { return new JSONObject(); }
    }

    public static void setObj(String k, JSONObject o) { set(k, o.toString()); }

    public static String deviceId() {
        String d = get("deviceId", "");
        if (d.isEmpty()) { d = Util.hex(4); set("deviceId", d); }
        return d;
    }

    /** 设备显示名：设置里留空时回退到手机型号（Build.MODEL）。
     *  转发时写进加密明文，接收端据此标注"由哪台手机转发"，用于多机区分来源。 */
    public static String deviceName() {
        String n = get("deviceName", "");
        if (n != null && !n.trim().isEmpty()) return n.trim();
        String model = "";
        try { model = android.os.Build.MODEL; } catch (Throwable ignore) {}
        if (model == null || model.trim().isEmpty()) model = "未命名手机";
        return model.trim();
    }

    public static String subjectTag() {
        String t = get("subjectTag", "SF1-");
        return t.isEmpty() ? "SF1-" : t;
    }

    public static int pollSec() {
        int v = intv("pollSec", 60);
        return v < 15 ? 15 : v;
    }

    public static boolean roleSender() { return bool("roleSender", true); }
    /** 新装机默认只开转发端；已配好口令的老机器保持「两个都开」，
     *  否则升级后收信端会一声不响地停止拉取，看起来就像坏了。 */
    public static boolean roleReceiver() {
        if (p().contains("roleReceiver")) return bool("roleReceiver", false);
        return !get("relayPass", "").trim().isEmpty();
    }

    /** 收发两端共享的口令：同一个口令才能互相解密。
     *  不设默认值，必须两端各自设置一致；指纹见 Crypto.passFp()。 */
    public static String relayPass() { return get("relayPass", "").trim(); }
    public static boolean notifyOn() { return bool("notifyOn", true); }
    public static boolean markSeen() { return bool("markSeen", true); }

    /** 发信时是否用全部已启用账户并发群发；关掉则退回「按顺序故障切换」的旧行为 */
    public static boolean mailFanout() { return bool("mailFanout", true); }

    /** auto / light / dark */
    public static String theme() {
        String t = get("theme", "auto");
        return ("light".equals(t) || "dark".equals(t)) ? t : "auto";
    }

    /** 打开 App 默认停留的页面 id */
    public static String defaultTab() {
        String t = get("defaultTab", "status");
        return t == null || t.isEmpty() ? "status" : t;
    }

    /** 追加一条记录到收件箱，自动去重（按 msgId），最多保留 500 条 */
    public static synchronized void addInbox(JSONObject item) {
        try {
            String id = item.optString("id", "");
            JSONArray a = arr("inbox");
            if (!id.isEmpty()) {
                for (int i = 0; i < a.length(); i++) {
                    if (a.optJSONObject(i) != null && id.equals(a.optJSONObject(i).optString("id"))) return;
                }
            }
            a.put(item);
            while (a.length() > 500) a.remove(0);
            setArr("inbox", a);
        } catch (Exception e) { Util.log("Cfg", "addInbox: " + e); }
    }

    /** 待发队列：网络失败时暂存，服务下次重试 */
    public static synchronized void enqueue(JSONObject envelope) {
        JSONArray q = arr("queue");
        q.put(envelope);
        while (q.length() > 300) q.remove(0);
        setArr("queue", q);
    }

    public static synchronized JSONArray queue() { return arr("queue"); }
    public static synchronized void setQueue(JSONArray q) { setArr("queue", q); }

    // ==================== 关键词短信分流（明文直发 → 独立邮箱）====================
    // muse 有「不做任何解密动作」的限制，关键词短信一律明文发送；
    // 需要加密的普通短信走共享口令加密通道，两边互不干扰。
    /** 默认目标邮箱（关键词短信单独发到这里）。占位示例，正式使用请在「设置」页改成自己的地址 */
    public static final String KW_DEFAULT_TARGET = "you@example.com";
    /** 默认关键词：短信里常见的口令/验证码类关键词，可在设置页自行修改 */
    public static final String KW_DEFAULT_LIST = "验证码,核验码,校验码,动态码,登录码,注册码,短信码,验证,密码,code";

    public static boolean kwOn() { return bool("kwOn", true); }
    public static String kwTarget() {
        String t = get("kwTarget", "");
        return t == null || t.trim().isEmpty() ? KW_DEFAULT_TARGET : t.trim();
    }
    public static String kwList() { return get("kwList", KW_DEFAULT_LIST); }

    /** 逗号（含中文逗号）/换行/分号分隔 → 去空关键词数组 */
    public static String[] kwTokens() {
        String raw = kwList();
        if (raw == null || raw.trim().isEmpty()) return new String[0];
        String[] parts = raw.split("[,，;；\\r\\n]+");
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (String s : parts) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out.toArray(new String[0]);
    }

    /** 命中任一关键词返回该关键词，否则 null */
    public static String kwHit(String body) {
        if (body == null) return null;
        String[] toks = kwTokens();
        for (String k : toks) if (body.contains(k)) return k;
        return null;
    }

    /** 关键词短信独立待发队列：元素 {to, subject, body(明文)}，与口令加密队列完全隔离 */
    public static synchronized void enqueueKw(JSONObject item) {
        JSONArray q = arr("kwQueue");
        q.put(item);
        while (q.length() > 300) q.remove(0);
        setArr("kwQueue", q);
    }
    public static synchronized JSONArray kwQueue() { return arr("kwQueue"); }
    public static synchronized void setKwQueue(JSONArray q) { setArr("kwQueue", q); }

    /** 记住每个收件账户已处理到的最大 UID，避免重复拉取 */
    public static long lastUid(String acctKey) { return obj("lastUid").optLong(acctKey, 0); }
    public static synchronized void setLastUid(String acctKey, long uid) {
        JSONObject o = obj("lastUid");
        try { o.put(acctKey, uid); setObj("lastUid", o); }
        catch (JSONException e) { Util.log("Cfg", "lastUid: " + e); }
    }
}
