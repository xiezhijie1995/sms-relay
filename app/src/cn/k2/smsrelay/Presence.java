package cn.k2.smsrelay;

import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 设备在线状态与共享定位。
 *
 * 省电设计（用户明确要求"不能一直定位导致耗电快"）：
 *  - 定位只读系统已有缓存（getLastKnownLocation），不注册 requestLocationUpdates，
 *    因此本类永不主动开启 GPS/网络定位硬件，零额外耗电。
 *  - 缓存位置只在 App 打开、用户点刷新、或签到时顺带读取一次。
 *  - 签到（presence）是一次性短 HTTP POST，复用云端通道地址；频率由前台服务心跳控制。
 *  - 在线/离线由服务端签到时间戳判定（客户端本地时间可能不准，用服务端 serverTime 对齐）。
 *
 * 所有数据走云端令牌 + 随机路径双因子保护；位置是明文存在云端（仅本 App 设备可读），
 * 不含任何短信密文，与密信通道完全隔离。
 */
public final class Presence {
    private Presence() {}

    /** 是否启用在线/定位共享：需云端已配置（地址非空），开关可在设置里关 */
    public static boolean enabled() {
        return Cfg.bool("presenceOn", false)
                && !Cfg.get("cloudUrl", "").trim().isEmpty();
    }

    /** 是否随签到附带位置（默认关；位置是敏感信息，用户主动开） */
    public static boolean shareLoc() { return Cfg.bool("presenceLoc", false); }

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

    private static JSONObject readJson(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String body = in == null ? "" : Util.readAll(in);
        try { if (in != null) in.close(); } catch (Exception ignore) {}
        if (code < 200 || code >= 300)
            throw new Exception("云端 HTTP " + code + (body.length() > 160 ? " " + body.substring(0, 160) : " " + body));
        JSONObject o = new JSONObject(body);
        if (!o.optBoolean("ok", false)) throw new Exception(o.optString("err", "云端返回失败"));
        return o;
    }

    /** 读取系统缓存的最近一次位置（不主动定位、零耗电）。返回 null 表示没有缓存或无权限。 */
    public static JSONObject cachedLocation(Context c) {
        if (Build.VERSION.SDK_INT >= 23
                && c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                   != PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                   != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            try {
                Location gps = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (gps != null) best = gps;
            } catch (Exception ignore) {}
            try {
                Location net = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (net != null && (best == null || net.getTime() > best.getTime())) best = net;
            } catch (Exception ignore) {}
            if (best == null) return null;
            JSONObject o = new JSONObject();
            o.put("lat", best.getLatitude());
            o.put("lng", best.getLongitude());
            o.put("acc", best.getAccuracy());
            o.put("locTs", best.getTime());
            return o;
        } catch (Exception e) {
            Util.log("Presence", "读取缓存定位失败: " + e);
            return null;
        }
    }

    /** 签到：上报本机 dev/名称，可选附带缓存位置。返回服务端时间戳。 */
    public static long heartbeat(Context c) throws Exception {
        JSONObject body = new JSONObject();
        body.put("dev", Cfg.deviceId());
        body.put("name", Cfg.deviceName());
        boolean wantLoc = shareLoc();
        if (wantLoc) {
            JSONObject loc = cachedLocation(c);
            if (loc != null) {
                body.put("hasLoc", true);
                body.put("lat", loc.optDouble("lat"));
                body.put("lng", loc.optDouble("lng"));
                body.put("acc", loc.optDouble("acc", 0));
                body.put("locTs", loc.optLong("locTs", 0));
            } else {
                body.put("hasLoc", false);
            }
        } else {
            body.put("hasLoc", false);
        }
        HttpURLConnection hc = conn(url("/presence"), "POST");
        hc.setDoOutput(true);
        hc.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        OutputStream os = hc.getOutputStream();
        os.write(body.toString().getBytes(Util.UTF8));
        os.flush();
        os.close();
        return readJson(hc).optLong("ts", System.currentTimeMillis());
    }

    /** 拉取所有设备最近签到；返回 {peers:[...], serverTime:...} */
    public static JSONObject peers() throws Exception {
        return readJson(conn(url("/peers"), "GET"));
    }

    // ---- 逆地理编码：把经纬度换成看得懂的地名 ----
    /** 同一坐标约 11 米粒度缓存，避免重复请求。设备少，简单 HashMap 足够。 */
    private static final java.util.Map<String, String> GEO_CACHE = new java.util.HashMap<String, String>();

    /** 通用 GET（返回响应体字符串；非 2xx 抛异常）。 */
    private static String httpGet(String u) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(u).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            c.setUseCaches(false);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = in == null ? "" : Util.readAll(in);
            try { if (in != null) in.close(); } catch (Exception ignore) {}
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            return body;
        } finally {
            if (c != null) try { c.disconnect(); } catch (Exception ignore) {}
        }
    }

    /**
     * 把经纬度反查成看得懂的地名。
     * 默认走 BigDataCloud 免费接口（无需 key，返回 省/市/县，如「广东省湛江市遂溪县」）；
     * 若用户在设置里填了高德 Web 服务 Key，则优先用高德（能到乡镇/街道，更精确）。
     * 失败返回空串（前端会降级显示经纬度小字）。
     */
    public static synchronized String geoName(double lat, double lng) {
        String ck = String.format(java.util.Locale.CHINA, "%.4f,%.4f", lat, lng);
        if (GEO_CACHE.containsKey(ck)) return GEO_CACHE.get(ck);
        String result = "";
        String key = Cfg.get("amapKey", "").trim();
        if (!key.isEmpty()) {
            try { result = geoAmap(lat, lng, key); } catch (Exception e) { Util.log("Geocode", "高德反查失败: " + e); }
        }
        if (result.isEmpty()) {
            try { result = geoFree(lat, lng); } catch (Exception e) { Util.log("Geocode", "免费反查失败: " + e); }
        }
        if (result.length() > 48) result = result.substring(0, 48);
        if (!result.isEmpty()) GEO_CACHE.put(ck, result);
        return result;
    }

    /** 免费无 key：BigDataCloud，返回「省 + 市 + 县/区」。 */
    private static String geoFree(double lat, double lng) throws Exception {
        String u = "https://api.bigdatacloud.net/data/reverse-geocode-client"
                + "?latitude=" + lat + "&longitude=" + lng + "&localityLanguage=zh";
        JSONObject o = new JSONObject(httpGet(u));
        StringBuilder sb = new StringBuilder();
        addPart(sb, o.optString("principalSubdivision", ""));
        String city = o.optString("city", "");
        if (!city.isEmpty() && !city.equals(sb.toString())) addPart(sb, city);
        addPart(sb, o.optString("locality", ""));
        return sb.toString();
    }

    /** 高德（可选增强）：能到乡镇/街道。 */
    private static String geoAmap(double lat, double lng, String key) throws Exception {
        String u = "https://restapi.amap.com/v3/geocode/regeo?output=json&location="
                + lng + "," + lat + "&key=" + java.net.URLEncoder.encode(key, "UTF-8")
                + "&radius=1500&extensions=base";
        JSONObject o = new JSONObject(httpGet(u));
        if (!"1".equals(o.optString("status"))) return "";
        JSONObject re = o.optJSONObject("regeocode");
        if (re == null) return "";
        String full = re.optString("formatted_address", "");
        JSONObject ac = re.optJSONObject("addressComponent");
        StringBuilder sb = new StringBuilder();
        if (ac != null) {
            addPart(sb, ac.optString("city", ""));
            if (sb.length() == 0) addPart(sb, ac.optString("province", ""));
            addPart(sb, ac.optString("district", ""));
            addPart(sb, ac.optString("township", ""));
            addPart(sb, ac.optString("streetName", ""));
        }
        String result = sb.length() > 0 ? sb.toString() : full;
        return (result.isEmpty() || "[]".equals(result)) ? "" : result;
    }

    private static void addPart(StringBuilder sb, String s) {
        if (s != null && !s.isEmpty() && !"[]".equals(s)) sb.append(s);
    }
}
