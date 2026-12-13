package cn.k2.smsrelay;

import android.util.Base64;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** 最小 SMTP over implicit SSL（465）实现，仅用 Android 标准库 */
public final class Smtp implements AutoCloseable {
    private final String host;
    private final int port;
    private final String user;
    private final String pass;
    private SSLSocket sock;
    private BufferedReader in;
    private OutputStream os;

    public Smtp(String host, int port, String user, String pass) {
        this.host = host; this.port = port; this.user = user; this.pass = pass;
    }

    private static String b64(String s) {
        return Base64.encodeToString(s.getBytes(Util.UTF8), Base64.NO_WRAP);
    }

    private String reply(String cmd) throws Exception {
        if (cmd != null) {
            os.write((cmd + "\r\n").getBytes("ISO-8859-1"));
            os.flush();
        }
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(line);
            if (line.length() < 4 || line.charAt(3) != '-') break;
        }
        String s = sb.toString();
        if (s.length() < 3) throw new Exception("SMTP 无响应");
        int code;
        try { code = Integer.parseInt(s.substring(0, 3)); }
        catch (Exception e) { throw new Exception("SMTP 响应异常: " + s); }
        if (code >= 400) throw new Exception("SMTP " + (cmd == null ? "DATA" : cmd.split(" ")[0]) + " 失败: " + s);
        return s;
    }

    private void connect() throws Exception {
        sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket(host, port);
        sock.setSoTimeout(20000);
        in = new BufferedReader(new InputStreamReader(sock.getInputStream(), "ISO-8859-1"));
        os = sock.getOutputStream();
        reply(null);
        String ehlo = reply("EHLO smsrelay");
        if (!ehlo.toUpperCase(Locale.US).contains("AUTH"))
            Util.log("Smtp", "EHLO 未声明 AUTH，仍尝试 AUTH LOGIN");
        reply("AUTH LOGIN");
        reply(b64(user));
        String r = reply(b64(pass));
        if (!r.startsWith("235")) throw new Exception("邮箱登录被拒绝（检查授权码）: " + r);
    }

    private static String encodeSubject(String s) {
        boolean ascii = true;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) { ascii = false; break; }
        if (ascii) return s;
        return "=?UTF-8?B?" + Base64.encodeToString(s.getBytes(Util.UTF8), Base64.NO_WRAP) + "?=";
    }

    private String mime(String to, String subject, String body) {
        String date = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).format(new Date());
        StringBuilder m = new StringBuilder();
        m.append("From: ").append(user).append("\r\n");
        m.append("To: ").append(to).append("\r\n");
        m.append("Subject: ").append(encodeSubject(subject)).append("\r\n");
        m.append("Date: ").append(date).append("\r\n");
        m.append("Message-ID: <").append(Util.hex(12)).append("@smsrelay>\r\n");
        m.append("MIME-Version: 1.0\r\n");
        m.append("Content-Type: text/plain; charset=UTF-8\r\n");
        m.append("Content-Transfer-Encoding: 7bit\r\n");
        m.append("\r\n");
        m.append(body.replace("\r\n", "\n").replace("\n", "\r\n"));
        if (!m.toString().endsWith("\r\n")) m.append("\r\n");
        return m.toString();
    }

    /** 登录测试：只握手不投递 */
    public String test() throws Exception {
        try {
            connect();
            return "SMTP 登录成功（" + host + ":" + port + "）";
        } finally { close(); }
    }

    /** 发送一封纯文本密文邮件；to 支持逗号分隔多个地址 */
    public void send(String to, String subject, String body) throws Exception {
        connect();
        try {
            reply("MAIL FROM:<" + user + ">");
            String[] rcpts = to.split("[,;]");
            int ok = 0;
            for (String r : rcpts) {
                String a = r.trim();
                if (a.isEmpty()) continue;
                reply("RCPT TO:<" + a + ">");
                ok++;
            }
            if (ok == 0) throw new Exception("没有填写收件地址");
            reply("DATA");
            os.write(mime(to, subject, body).getBytes("UTF-8"));
            os.write("\r\n.\r\n".getBytes("ISO-8859-1"));
            os.flush();
            String r = reply(null);
            if (!r.startsWith("250")) throw new Exception("投递未被接受: " + r);
            try { reply("QUIT"); } catch (Exception ignore) {}
        } finally { close(); }
    }

    @Override public void close() {
        try { if (sock != null) sock.close(); } catch (Exception ignore) {}
        sock = null; in = null; os = null;
    }
}
