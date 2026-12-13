package cn.k2.smsrelay;

import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

public final class Util {
    public static final Charset UTF8 = Charset.forName("UTF-8");
    public static final String TAG = "SmsRelay";
    private static final SecureRandom RND = new SecureRandom();
    private static final LinkedList<String> LOG_BUF = new LinkedList<String>();

    private Util() {}

    public static synchronized void log(String where, String msg) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(new Date())
                + " [" + where + "] " + msg;
        Log.i(TAG, line);
        LOG_BUF.addLast(line);
        while (LOG_BUF.size() > 300) LOG_BUF.removeFirst();
    }

    public static synchronized List<String> logs() {
        return new ArrayList<String>(LOG_BUF);
    }

    public static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.NO_WRAP);
    }

    public static byte[] unb64(String s) {
        return Base64.decode(s, Base64.NO_WRAP);
    }

    public static String b64u(byte[] b) {
        return Base64.encodeToString(b, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
    }

    public static byte[] unb64u(String s) {
        return Base64.decode(s, Base64.NO_WRAP | Base64.URL_SAFE | Base64.NO_PADDING);
    }

    public static byte[] random(int n) {
        byte[] b = new byte[n];
        RND.nextBytes(b);
        return b;
    }

    public static String hex(int bytes) {
        byte[] b = random(bytes);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xff));
        return sb.toString();
    }

    public static String fold(String s, int width) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i += width) {
            if (i > 0) sb.append("\r\n");
            sb.append(s, i, Math.min(s.length(), i + width));
        }
        return sb.toString();
    }

    public static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return new String(bos.toByteArray(), UTF8);
    }

    public static String jq(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append("\"").toString();
    }

    /** 安全拼接 JSON 返回值，避免引号/换行破坏 evaluateJavascript */
    public static String jsStr(String s) {
        return jq(s);
    }

    public static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
