package cn.k2.smsrelay;

import android.util.Base64;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** 最小 IMAP over implicit SSL（993）实现：LOGIN / ID / SELECT / UID SEARCH / UID FETCH / STORE */
public final class Imap implements AutoCloseable {
    public static final class Msg {
        public long uid;
        public String envelope;
        public String subject;
    }

    private final String host;
    private final int port;
    private final String user;
    private final String pass;
    private SSLSocket sock;
    private BufferedInputStream bin;
    private OutputStream os;
    private int tagNo = 0;
    public long lastSeenUid = 0;

    public Imap(String host, int port, String user, String pass) {
        this.host = host; this.port = port; this.user = user; this.pass = pass;
    }

    private String readLine() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = bin.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
        }
        if (c == -1 && bos.size() == 0) throw new Exception("IMAP 连接被服务器关闭");
        return new String(bos.toByteArray(), "ISO-8859-1");
    }

    private byte[] readN(int n) throws Exception {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = bin.read(b, off, n - off);
            if (r < 0) throw new Exception("IMAP literal 提前结束");
            off += r;
        }
        return b;
    }

    private void write(String s) throws Exception {
        os.write(s.getBytes("UTF-8"));
        os.flush();
    }

    private static String q(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String cmd(String command) throws Exception {
        String t = "A" + (++tagNo);
        write(t + " " + command + "\r\n");
        StringBuilder sb = new StringBuilder();
        while (true) {
            String line = readLine();
            if (line.startsWith(t + " ")) {
                if (!line.startsWith(t + " OK")) throw new Exception("IMAP " + command.split(" ")[0] + " 失败: " + line);
                break;
            }
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    private void connect() throws Exception {
        sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, port);
        sock.setSoTimeout(25000);
        bin = new BufferedInputStream(sock.getInputStream());
        os = sock.getOutputStream();
        readLine();
        cmd("LOGIN \"" + q(user) + "\" \"" + q(pass) + "\"");
        // 163/126 要求客户端上报 ID，否则 SELECT 会被拒；QQ 邮箱会忽略
        try { cmd("ID (\"name\" \"smsrelay\" \"version\" \"1.0\" \"vendor\" \"k2\" \"contact\" \"" + q(user) + "\")"); }
        catch (Exception e) { Util.log("Imap", "ID 命令被忽略: " + e.getMessage()); }
        cmd("SELECT \"INBOX\"");
    }

    public String test() throws Exception {
        try { connect(); return "IMAP 登录并选中收件箱成功（" + host + ":" + port + "）"; }
        finally { close(); }
    }

    private List<Long> unseen() throws Exception {
        String t = "A" + (++tagNo);
        write(t + " UID SEARCH UNSEEN\r\n");
        List<Long> uids = new ArrayList<Long>();
        while (true) {
            String line = readLine();
            if (line.startsWith(t + " ")) {
                if (!line.startsWith(t + " OK")) throw new Exception("UID SEARCH 失败: " + line);
                break;
            }
            if (line.startsWith("* SEARCH")) {
                for (String p : line.substring(8).trim().split(" ")) {
                    try { if (!p.isEmpty()) uids.add(Long.parseLong(p.trim())); } catch (Exception ignore) {}
                }
            }
        }
        Collections.sort(uids);
        return uids;
    }

    private byte[] fetch(long uid) throws Exception {
        String t = "A" + (++tagNo);
        write(t + " UID FETCH " + uid + " (BODY.PEEK[])\r\n");
        byte[] raw = null;
        while (true) {
            String line = readLine();
            if (line.startsWith(t + " ")) {
                if (!line.startsWith(t + " OK")) throw new Exception("UID FETCH 失败: " + line);
                break;
            }
            int p = line.indexOf("{");
            if (p >= 0) {
                int e = line.indexOf("}", p);
                if (e > p) {
                    String num = line.substring(p + 1, e).replace("~", "").trim();
                    try { raw = readN(Integer.parseInt(num)); } catch (NumberFormatException ignore) {}
                }
            }
        }
        return raw;
    }

    private void markSeen(long uid) {
        try { cmd("UID STORE " + uid + " +FLAGS (\\Seen)"); }
        catch (Exception e) { Util.log("Imap", "标记已读失败 uid=" + uid + ": " + e.getMessage()); }
    }

    private static String subjectOf(String raw) {
        int end = raw.indexOf("\r\n\r\n");
        if (end < 0) end = raw.indexOf("\n\n");
        String h = end < 0 ? raw : raw.substring(0, end);
        for (String line : h.split("\n")) {
            if (line.toLowerCase().startsWith("subject:")) return line.substring(8).trim();
        }
        return "";
    }

    private static String bodyOf(String raw) {
        int end = raw.indexOf("\r\n\r\n");
        int skip = 4;
        if (end < 0) { end = raw.indexOf("\n\n"); skip = 2; }
        if (end < 0) return "";
        String head = raw.substring(0, end);
        String body = raw.substring(end + skip);
        if (head.toLowerCase().contains("content-transfer-encoding: base64")) {
            try {
                String flat = body.replaceAll("\\s", "");
                return new String(Base64.decode(flat, Base64.NO_WRAP), Util.UTF8);
            } catch (Exception e) { return body; }
        }
        return body;
    }

    /**
     * 拉取未读邮件中的密文信封。只处理大于 sinceUid 的邮件，最多 40 封。
     * 只把成功解析出 SF1 信封的邮件标记为已读，不碰用户的其他未读邮件。
     */
    public List<Msg> poll(long sinceUid, boolean markSeen) throws Exception {
        try {
            connect();
            List<Long> uids = unseen();
            lastSeenUid = 0;
            for (Long u : uids) if (u != null && u > lastSeenUid) lastSeenUid = u;
            List<Msg> out = new ArrayList<Msg>();
            int handled = 0;
            for (Long uid : uids) {
                if (uid <= sinceUid) continue;
                if (handled >= 40) break;
                handled++;
                byte[] raw = fetch(uid);
                if (raw == null) continue;
                String text = new String(raw, "ISO-8859-1");
                String env;
                try { env = Crypto.parseBody(bodyOf(text)); }
                catch (Exception e) { continue; }
                Msg m = new Msg();
                m.uid = uid;
                m.envelope = env;
                m.subject = subjectOf(text);
                out.add(m);
                if (markSeen) markSeen(uid);
            }
            try { cmd("LOGOUT"); } catch (Exception ignore) {}
            return out;
        } finally { close(); }
    }

    public long maxUidOf(List<Long> seen, long fallback) {
        long max = fallback;
        for (Long u : seen) if (u != null && u > max) max = u;
        return max;
    }

    @Override public void close() {
        try { if (sock != null) sock.close(); } catch (Exception ignore) {}
        sock = null; bin = null; os = null;
    }
}
