package cn.k2.smsrelay;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/**
 * 共享口令对称加密（v2 / PWD1）：
 *   PBKDF2-HMAC-SHA256(pass, 随机盐, 20000 次) → 32 字节 AES 密钥
 *   AES-256-GCM 加密明文，随机 12 字节 IV，id/ts/dev 进 AAD 防篡改
 * 收发两端设置同一个口令即可互相解密；不再需要公钥/私钥/密钥对。
 * SF1 邮件封装格式保持不变，云端与邮件通道无需改动。
 */
public final class Crypto {
    private static final SecureRandom RND = new SecureRandom();
    private static final int ITER = 20000;          // 老手机也能秒级完成
    private static final int KEY_LEN = 32;         // AES-256
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final String FP_SALT = "smsrelay-pass-v2";

    private Crypto() {}

    /** 本端共享口令（未设置返回空串） */
    public static String pass() {
        String p = Cfg.get("relayPass", "");
        return p == null ? "" : p.trim();
    }

    public static boolean hasPass() { return !pass().isEmpty(); }

    /** 口令指纹：两端填的口令是否一致，比对这 8 字节十六进制即可，不必互相念口令 */
    public static String passFp(String p) {
        try {
            String s = (p == null ? "" : p.trim()) + FP_SALT;
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(Util.UTF8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02X", h[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) { return "无效"; }
    }

    public static String passFp() { return hasPass() ? passFp(pass()) : ""; }

    /** 自实现 PBKDF2-HMAC-SHA256（minSdk 23 上系统没有 PBKDF2WithHmacSHA256） */
    private static byte[] pbkdf2(String pass, byte[] salt, int iter, int dkLen) throws Exception {
        if (iter < 1 || iter > 1000000) throw new Exception("PBKDF2 迭代次数异常");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(pass.getBytes(Util.UTF8), "HmacSHA256"));
        int hLen = mac.getMacLength();
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] out = new byte[blocks * hLen];
        byte[] buf = new byte[salt.length + 4];
        System.arraycopy(salt, 0, buf, 0, salt.length);
        for (int i = 1; i <= blocks; i++) {
            buf[salt.length]     = (byte) (i >>> 24);
            buf[salt.length + 1] = (byte) (i >>> 16);
            buf[salt.length + 2] = (byte) (i >>> 8);
            buf[salt.length + 3] = (byte) i;
            byte[] u = mac.doFinal(buf);
            byte[] t = u.clone();
            for (int j = 1; j < iter; j++) {
                u = mac.doFinal(u);
                for (int k = 0; k < hLen; k++) t[k] ^= u[k];
            }
            System.arraycopy(t, 0, out, (i - 1) * hLen, hLen);
        }
        return Arrays.copyOf(out, dkLen);
    }

    private static byte[] aad(JSONObject env) {
        return ("2|" + env.optString("id") + "|" + env.optLong("ts") + "|" + env.optString("dev"))
                .getBytes(Util.UTF8);
    }

    /** 加密明文 JSON，返回信封 JSON 字符串 */
    public static String encrypt(String plain) throws Exception {
        String pw = pass();
        if (pw.isEmpty()) throw new Exception("还没设置共享口令，请先在「口令」页设置（两端必须一样）");
        String id = Util.hex(8);
        long ts = System.currentTimeMillis();
        String dev = Cfg.deviceId();

        JSONObject env = new JSONObject();
        env.put("v", 2);
        env.put("alg", "PWD1");
        env.put("id", id);
        env.put("ts", ts);
        env.put("dev", dev);

        byte[] salt = Util.random(SALT_LEN);
        byte[] key = pbkdf2(pw, salt, ITER, KEY_LEN);
        byte[] iv = Util.random(IV_LEN);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(aad(env));
        byte[] ct = c.doFinal(plain.getBytes(Util.UTF8));

        env.put("salt", Util.b64u(salt));
        env.put("iv", Util.b64u(iv));
        env.put("ct", Util.b64u(ct));
        return env.toString();
    }

    /** 兼容旧调用点：第二个参数（原对端公钥）已忽略 */
    public static String encrypt(String plain, String ignoredPeerPub) throws Exception {
        return encrypt(plain);
    }

    /** 用本端口令解密信封，返回明文 JSON 字符串 */
    public static String decrypt(String envelopeJson) throws Exception {
        String pw = pass();
        if (pw.isEmpty()) throw new Exception("还没设置共享口令，无法解密（两端必须设成同一个口令）");
        JSONObject env;
        try { env = new JSONObject(envelopeJson); }
        catch (Exception e) { throw new Exception("密文格式不是有效的 SF1 信封"); }
        int v = env.optInt("v", 0);
        if (v != 2) {
            if (v == 1) throw new Exception("这是旧版公私钥加密的密文，口令版解不开；请两端都升级后再重新发送");
            throw new Exception("不支持的密文版本");
        }
        long ts = env.optLong("ts", 0);
        if (Math.abs(System.currentTimeMillis() - ts) > 7L * 24 * 3600 * 1000)
            throw new Exception("密文已过期（超过 7 天），拒绝解密");

        byte[] salt = Util.unb64u(env.getString("salt"));
        byte[] iv = Util.unb64u(env.getString("iv"));
        byte[] ct = Util.unb64u(env.getString("ct"));
        byte[] key = pbkdf2(pw, salt, ITER, KEY_LEN);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        c.updateAAD(aad(env));
        try {
            return new String(c.doFinal(ct), Util.UTF8);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new Exception("解密失败：两端口令不一致，或密文被改过（核对双方「口令指纹」是否相同）");
        }
    }

    /** 把信封打包成邮件正文（格式与旧版一致） */
    public static String buildBody(String envelopeJson) {
        String payload = Util.b64u(envelopeJson.getBytes(Util.UTF8));
        return "Sync record\r\n\r\nSF1:\r\n" + Util.fold(payload, 76) + "\r\n:END\r\n";
    }

    /** 从邮件正文提取信封 JSON；兼容正文被 base64 编码的情况 */
    public static String parseBody(String raw) throws Exception {
        String r = extract(raw);
        if (r == null) throw new Exception("正文里没找到 SF1 信封");
        return new String(Util.unb64u(r), Util.UTF8);
    }

    private static String extract(String raw) {
        if (raw == null) return null;
        String flat = raw.replaceAll("\\s", "");
        int i = flat.indexOf("SF1:");
        if (i < 0) return null;
        int j = flat.indexOf(":END", i + 4);
        if (j < 0) return null;
        String s = flat.substring(i + 4, j);
        return s.matches("[A-Za-z0-9_-]+") ? s : null;
    }
}
