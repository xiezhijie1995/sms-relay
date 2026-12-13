package cn.k2.smsrelay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import org.json.JSONObject;

/** 监听系统短信广播，本地加密后入队，交给前台服务异步投递 */
public class SmsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        Cfg.init(c);
        if (!Cfg.roleSender()) return;
        if (in == null || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(in.getAction())) return;
        try {
            SmsMessage[] msgs = Telephony.Sms.Intents.getMessagesFromIntent(in);
            if (msgs == null || msgs.length == 0) return;
            String from = msgs[0].getOriginatingAddress() == null ? "" : msgs[0].getOriginatingAddress();
            StringBuilder body = new StringBuilder();
            for (SmsMessage m : msgs) {
                if (m != null && m.getMessageBody() != null) body.append(m.getMessageBody());
            }
            long at = msgs[0].getTimestampMillis();

            // ---- 关键词短信优先分流：命中关键词 → 明文 → 单独发到指定邮箱 ----
            // muse 有「不做任何解密动作」的限制，所以关键词短信一律明文发送，邮件正文直接可读。
            // 未命中或开关关闭 → 走下面的共享口令加密通道，行为不变。
            String hit = Cfg.kwOn() ? Cfg.kwHit(body.toString()) : null;
            if (hit != null) {
                try {
                    String plain = makeKwPlain(from, body.toString(), at, hit);
                    String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                            java.util.Locale.CHINA).format(new java.util.Date(at));
                    String subject = "KW-" + time + "-" + hit;
                    JSONObject item = new JSONObject();
                    item.put("to", Cfg.kwTarget());
                    item.put("subject", subject);
                    item.put("body", plain);
                    Cfg.enqueueKw(item);
                    Util.log("Sms", "关键词短信(明文)已入队 命中=" + hit + " → " + Cfg.kwTarget()
                            + " 字数=" + body.length());
                    RelayService.start(c, RelayService.ACTION_KW_FLUSH);
                } catch (Exception e) {
                    Util.log("Sms", "关键词短信处理失败: " + e);
                }
                return;
            }

            if (!Crypto.hasPass()) {
                Util.log("Sms", "收到短信但没设置共享口令，已跳过（请先在「口令」页设置，两端要一样）");
                return;
            }
            String plain = Mail.makePlain(from, body.toString(), at, -1);
            String env = Crypto.encrypt(plain);
            Cfg.enqueue(new JSONObject(env));
            Util.log("Sms", "新短信已用共享口令加密入队 来自=" + from + " 字数=" + body.length());
            RelayService.start(c, RelayService.ACTION_FLUSH);
        } catch (Exception e) {
            Util.log("Sms", "处理短信失败: " + e);
        }
    }

    /** 关键词短信邮件正文：纯文本、带字段标签，打开邮件即读，无需任何解密 */
    private static String makeKwPlain(String from, String body, long at, String hit) {
        String time = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                java.util.Locale.CHINA).format(new java.util.Date(at));
        StringBuilder sb = new StringBuilder();
        sb.append("【关键词短信】\r\n");
        sb.append("来源号码：").append(from == null || from.isEmpty() ? "（未知）" : from).append("\r\n");
        sb.append("接收时间：").append(time).append("\r\n");
        sb.append("命中关键词：").append(hit == null ? "" : hit).append("\r\n");
        sb.append("转发设备：").append(Cfg.deviceName()).append("\r\n");
        sb.append("\r\n");
        sb.append("短信正文：\r\n");
        sb.append(body == null ? "" : body).append("\r\n");
        return sb.toString();
    }
}
