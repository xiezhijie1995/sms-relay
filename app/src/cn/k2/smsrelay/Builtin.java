package cn.k2.smsrelay;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 专用端内置配置（assets/builtin.json）。
 *
 * 文件存在 = 这一版是「内置配置的专用端」（云端邮箱）：
 *  - 角色固定为转发端，接收端强制关闭；
 *  - 云端地址/令牌、发件账户、收件地址、对端公钥由包内配置决定，用户不能改、不能删；
 *  - 用户仍然可以在内置账户之后新增自己的发件账户、在内置收件地址之后追加地址。
 *
 * 通用版（密信中转）的 assets 里没有这个文件，isBuiltin() 恒为 false，行为完全不变。
 */
public final class Builtin {
    private static JSONObject cfg;
    private static boolean applied;
    private static String appName = "云端邮箱";

    private Builtin() {}

    public static synchronized void apply(Context c) {
        if (applied) return;
        applied = true;
        String raw = readAsset(c, "builtin.json");
        if (raw == null) return;
        try {
            cfg = new JSONObject(raw);
        } catch (Exception e) {
            cfg = null;
            Util.log("Builtin", "内置配置解析失败（已按通用版运行）: " + e.getMessage());
            return;
        }
        appName = cfg.optString("appName", "云端邮箱");

        // ---- 角色：专用端只做转发，接收端固定关闭 ----
        Cfg.setBool("roleSender", true);
        Cfg.setBool("roleReceiver", false);

        // ---- 云端 ----
        JSONObject cl = cfg.optJSONObject("cloud");
        if (cl != null) {
            Cfg.setBool("cloudEnabled", cl.optBoolean("enabled", true));
            String url = cl.optString("url", "").trim().replaceAll("/+$", "");
            if (!url.isEmpty()) Cfg.set("cloudUrl", url);
            String token = cl.optString("token", "").trim();
            if (!token.isEmpty()) Cfg.set("cloudToken", token);
            Cfg.setBool("cloudBackupMail", cl.optBoolean("backupMail", false));
            Cfg.setInt("cloudPollSec", Math.max(3, cl.optInt("pollSec", 5)));
        }

        // ---- 共享口令（内置时直接设定，两端必须一致）----
        String pass = cfg.optString("relayPass", "").trim();
        if (!pass.isEmpty()) {
            Cfg.set("relayPass", pass);
        } else if (!cfg.optString("peerPub", "").trim().isEmpty()) {
            Util.log("Builtin", "内置配置还是旧版公钥格式，请到「口令」页设置共享口令");
        }

        // ---- 只写入一次的偏好：之后保留用户自己的选择 ----
        if (!Cfg.has("theme")) Cfg.set("theme", cfg.optString("theme", "light"));
        if (!Cfg.has("defaultTab")) Cfg.set("defaultTab", cfg.optString("defaultTab", "status"));
        if (!Cfg.has("subjectTag")) Cfg.set("subjectTag", cfg.optString("subjectTag", "SF1-"));
        if (!Cfg.has("mailFanout")) Cfg.setBool("mailFanout", cfg.optBoolean("mailFanout", true));
        if (!Cfg.has("notifyOn")) Cfg.setBool("notifyOn", cfg.optBoolean("notifyOn", true));
        if (!Cfg.has("pollSec")) Cfg.setInt("pollSec", Math.max(15, cfg.optInt("pollSec", 60)));

        // 专用端不做接收，清掉收件账户，避免误拉信
        Cfg.setArr("receivers", new JSONArray());
        Cfg.setArr("senders", mergeSenders(Cfg.arr("senders")));
        Cfg.set("targets", normalizeTargets(Cfg.get("targets", "")));
        Util.log("Builtin", "已加载内置配置：" + appName + " · 发件 " + builtinSenders().length()
                + " 个 · 收件地址 " + builtinTargets().length() + " 个");
    }

    public static boolean isBuiltin() { return cfg != null; }

    public static String appName() { return cfg == null ? "密信中转" : appName; }

    /** 给前端的锁状态：哪些东西是内置不可改的 */
    public static JSONObject asState() {
        JSONObject o = new JSONObject();
        try {
            o.put("mode", isBuiltin());
            o.put("appName", appName());
            JSONObject lk = cfg == null ? null : cfg.optJSONObject("lock");
            o.put("lockRoles", lock(lk, "roles", true));
            o.put("lockCloud", lock(lk, "cloud", true));
            o.put("lockPass", lock(lk, "relayPass", true));
            o.put("lockSenders", lock(lk, "senders", true));
            o.put("lockTargets", lock(lk, "targets", true));
            o.put("targets", builtinTargets());
            o.put("senderCount", builtinSenders().length());
        } catch (Exception ignore) {}
        return o;
    }

    private static boolean lock(JSONObject lk, String k, boolean def) {
        if (lk == null) return def;
        return lk.optBoolean(k, def);
    }

    public static JSONArray builtinSenders() {
        JSONArray a = cfg == null ? null : cfg.optJSONArray("senders");
        return a == null ? new JSONArray() : a;
    }

    /** 内置收件地址（数组，便于前端逐条展示成不可删的标签） */
    public static JSONArray builtinTargets() {
        JSONArray out = new JSONArray();
        if (cfg == null) return out;
        String raw = cfg.optString("targets", "");
        for (String s : raw.split("[,;\\s]+")) {
            String t = s.trim();
            if (!t.isEmpty() && !containsIgnoreCase(out, t)) out.put(t);
        }
        return out;
    }

    private static boolean containsIgnoreCase(JSONArray a, String s) {
        String l = s.toLowerCase(Locale.ROOT);
        for (int i = 0; i < a.length(); i++) {
            if (l.equals(a.optString(i, "").toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * 合并发件账户：内置账户永远在最前、字段以包内配置为准（用户只能停用），
     * 用户自己新增的账户原样跟在后面。用户在界面上删掉内置账户也会被这里加回来。
     */
    public static JSONArray mergeSenders(JSONArray incoming) {
        if (!isBuiltin()) return incoming;
        JSONArray bi = builtinSenders();
        JSONArray in = incoming == null ? new JSONArray() : incoming;
        JSONArray out = new JSONArray();
        List<String> builtinEmails = new ArrayList<String>();

        for (int i = 0; i < bi.length(); i++) {
            JSONObject b = bi.optJSONObject(i);
            if (b == null) continue;
            String id = b.optString("biId", "b" + (i + 1));
            String email = b.optString("email", "");
            JSONObject old = null;
            for (int k = 0; k < in.length(); k++) {
                JSONObject x = in.optJSONObject(k);
                if (x == null) continue;
                if (id.equals(x.optString("biId", ""))) { old = x; break; }
                if (old == null && email.equalsIgnoreCase(x.optString("email", ""))) old = x;
            }
            try {
                JSONObject o = new JSONObject(b.toString());
                o.put("bi", true);
                o.put("biId", id);
                // 只继承用户的「停用」开关，其余字段一律以内置配置为准
                o.put("disabled", old != null && old.optBoolean("disabled", false));
                out.put(o);
            } catch (Exception ignore) {}
            builtinEmails.add(email.toLowerCase(Locale.ROOT));
        }

        for (int i = 0; i < in.length(); i++) {
            JSONObject x = in.optJSONObject(i);
            if (x == null) continue;
            if (x.optBoolean("bi", false) || !x.optString("biId", "").isEmpty()) continue;
            if (builtinEmails.contains(x.optString("email", "").toLowerCase(Locale.ROOT))) continue;
            out.put(x);
        }
        return out;
    }

    /**
     * 收件地址归一化：内置地址永远保留在最前，用户新增的排在后面。
     * 传进来的字符串里删掉了内置地址也没用，这里会补回来。
     */
    public static String normalizeTargets(String raw) {
        if (!isBuiltin()) return raw == null ? "" : raw;
        LinkedHashMap<String, String> map = new LinkedHashMap<String, String>();
        JSONArray bi = builtinTargets();
        for (int i = 0; i < bi.length(); i++) {
            String t = bi.optString(i, "").trim();
            if (!t.isEmpty()) map.put(t.toLowerCase(Locale.ROOT), t);
        }
        if (raw != null) {
            for (String s : raw.split("[,;\\s]+")) {
                String t = s.trim();
                if (!t.isEmpty() && !map.containsKey(t.toLowerCase(Locale.ROOT)))
                    map.put(t.toLowerCase(Locale.ROOT), t);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String v : map.values()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(v);
        }
        return sb.toString();
    }

    /** 内置配置的对外摘要（导出/自检用，不含授权码） */
    public static JSONObject summary() {
        JSONObject o = new JSONObject();
        try {
            o.put("mode", isBuiltin());
            o.put("appName", appName());
            o.put("senders", builtinSenders().length());
            o.put("targets", builtinTargets());
            o.put("passFp", cfg == null ? "" : Crypto.passFp(cfg.optString("relayPass", "")));
        } catch (Exception ignore) {}
        return o;
    }

    private static String readAsset(Context c, String name) {
        InputStream in = null;
        try {
            in = c.getAssets().open(name);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignore) {}
        }
    }
}
