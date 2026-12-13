package cn.k2.smsrelay;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;

/** Cloudflare Worker 云端通道：只上传/下载密文，令牌仅放请求头 */
public final class Cloud {
    private Cloud() {}

    public static boolean enabled() {
        return Cfg.bool("cloudEnabled", false) && !Cfg.get("cloudUrl", "").trim().isEmpty();
    }

    private static String url(String suffix) {
        String base = Cfg.get("cloudUrl", "").trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + suffix;
    }

    private static HttpURLConnection conn(String u, String method) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(10000);
        c.setReadTimeout(15000);
        c.setUseCaches(false);
        c.setRequestProperty("Authorization", "Bearer " + Cfg.get("cloudToken", "").trim());
        c.setRequestProperty("Accept", "application/json");
        return c;
    }

    private static String read(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = in == null ? "" : Util.readAll(in);
        try { if (in != null) in.close(); } catch (Exception ignore) {}
        if (code < 200 || code >= 300)
            throw new Exception("云端 HTTP " + code + (body.length() > 160 ? " " + body.substring(0, 160) : " " + body));
        return body;
    }

    private static JSONObject ok(String s) throws Exception {
        JSONObject o = new JSONObject(s);
        if (!o.optBoolean("ok", false)) throw new Exception(o.optString("err", "云端返回失败"));
        return o;
    }

    /** 连通性测试：/stat 不需要读取任何密文内容 */
    public static JSONObject test() throws Exception {
        if (!enabled()) throw new Exception("云端通道未启用或地址为空");
        return ok(read(conn(url("/stat"), "GET")));
    }

    /** 上传一个已加密信封；服务端按 id 幂等去重 */
    public static boolean push(String envelopeJson) throws Exception {
        JSONObject env = new JSONObject(envelopeJson);
        JSONObject body = new JSONObject();
        body.put("id", env.getString("id"));
        body.put("ts", env.getLong("ts"));
        body.put("dev", env.optString("dev", Cfg.deviceId()));
        body.put("env", envelopeJson);
        HttpURLConnection c = conn(url("/push"), "POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes(Util.UTF8));
        os.flush();
        os.close();
        return ok(read(c)).optBoolean("ok", false);
    }

    /** 按游标增量拉取密文，返回 {messages, cursor} */
    public static JSONObject pull(long since) throws Exception {
        return ok(read(conn(url("/pull?since=" + since + "&limit=50"), "GET")));
    }

    /** 手动清理云端历史密文（不影响本机已解密记录） */
    public static int purgeAll() throws Exception {
        JSONObject body = new JSONObject();
        body.put("before", System.currentTimeMillis() + 60000);
        HttpURLConnection c = conn(url("/purge"), "POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        OutputStream os = c.getOutputStream();
        os.write(body.toString().getBytes(Util.UTF8));
        os.flush();
        os.close();
        return ok(read(c)).optInt("deleted", 0);
    }
}
