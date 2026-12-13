package cn.k2.smsrelay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

public class RelayService extends Service {
    public static final String ACTION_FLUSH = "flush";
    public static final String ACTION_KW_FLUSH = "kwflush";
    public static final String ACTION_POLL = "poll";
    public static final String ACTION_TICK = "tick";
    public static final String ACTION_RESTART = "restart";
    private static final String CH_BG = "smsrelay_bg";
    private static final String CH_NEW = "smsrelay_new";

    private ScheduledExecutorService sched;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private NotificationManager nm;
    private long lastPresence = 0;   // 上次签到时间，按 presenceSec 节流

    public static void start(Context c, String action) {
        Cfg.init(c);
        Intent i = new Intent(c, RelayService.class);
        i.setAction(action == null ? ACTION_TICK : action);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) { Util.log("Service", "启动失败: " + e); }
    }

    @Override public void onCreate() {
        super.onCreate();
        Cfg.init(this);
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        makeChannels();
    }

    private void makeChannels() {
        if (Build.VERSION.SDK_INT < 26 || nm == null) return;
        NotificationChannel bg = new NotificationChannel(CH_BG, "后台运行", NotificationManager.IMPORTANCE_LOW);
        bg.setDescription("保持邮件轮询与短信补发");
        nm.createNotificationChannel(bg);
        NotificationChannel nw = new NotificationChannel(CH_NEW, "收到新短信", NotificationManager.IMPORTANCE_HIGH);
        nw.setDescription("解密后的短信通知");
        nm.createNotificationChannel(nw);
    }

    private PendingIntent openIntent(String tab) {
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("tab", tab);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flag = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flag |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 0, i, flag);
    }

    private Notification.Builder nb(String ch) {
        if (Build.VERSION.SDK_INT >= 26) return new Notification.Builder(this, ch);
        return new Notification.Builder(this);
    }

    private Notification status(String text) {
        return nb(CH_BG).setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("密信中转 · 运行中")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openIntent("status"))
                .build();
    }

    private void updateStatus(String extra) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
        int inbox = Cfg.arr("inbox").length();
        int queue = Cfg.queue().length();
        int kwq = Cfg.kwQueue().length();
        String s = "收件 " + inbox + " · 待发 " + queue + " · 关键词待发 " + kwq + " · " + t
                + (extra.isEmpty() ? "" : " · " + extra);
        if (nm != null) nm.notify(1, status(s));
    }

    @Override public int onStartCommand(Intent in, int flags, int startId) {
        startForeground(1, status("初始化中"));
        final String a = (in == null || in.getAction() == null) ? ACTION_TICK : in.getAction();
        if (ACTION_RESTART.equals(a) && sched != null) {
            sched.shutdownNow();
            sched = null;
            Util.log("Service", "轮询间隔已变更，重建定时器");
        }
        if (sched == null) {
            int sec = Cloud.enabled() ? Cfg.cloudPollSec() : Cfg.pollSec();
            sched = Executors.newSingleThreadScheduledExecutor();
            sched.scheduleWithFixedDelay(new Runnable() {
                @Override public void run() { runAction(ACTION_TICK); }
            }, 5, sec, TimeUnit.SECONDS);
            Util.log("Service", "定时轮询已启动，间隔 " + sec + " 秒");
        }
        worker.execute(new Runnable() {
            @Override public void run() { runAction(a); }
        });
        return START_STICKY;
    }

    private void runAction(String action) {
        try {
            if (ACTION_FLUSH.equals(action)) {
                Mail.flushQueue();
                Mail.flushKwQueue();
            } else if (ACTION_KW_FLUSH.equals(action)) {
                Mail.flushKwQueue();
            } else {
                if (Cfg.roleReceiver()) {
                    JSONObject r = Mail.pollAll();
                    JSONArray fresh = r.optJSONArray("fresh");
                    int n = fresh == null ? 0 : fresh.length();
                    if (n > 0 && Cfg.notifyOn()) notifyNew(fresh);
                    if (n > 0) Util.log("Service", "本次收到 " + n + " 条新短信");
                }
                Mail.flushQueue();
                Mail.flushKwQueue();
            }
            // 在线签到：按间隔节流，复用本次 tick 的线程，不额外开定时器/唤醒，省电
            if (Presence.enabled()
                    && System.currentTimeMillis() - lastPresence >= Cfg.presenceSec() * 1000L) {
                try {
                    Presence.heartbeat(this);
                    lastPresence = System.currentTimeMillis();
                } catch (Exception e) {
                    Util.log("Service", "签到失败: " + e.getMessage());
                }
            }
            updateStatus("");
        } catch (Exception e) {
            Util.log("Service", "任务异常: " + e);
            updateStatus("异常");
        }
    }

    private void notifyNew(JSONArray fresh) {
        if (nm == null) return;
        for (int i = 0; i < Math.min(fresh.length(), 5); i++) {
            JSONObject o = fresh.optJSONObject(i);
            if (o == null) continue;
            String from = o.optString("from", "未知号码");
            String body = o.optString("body", "");
            String brief = body.length() > 60 ? body.substring(0, 60) + "…" : body;
            Notification n = nb(CH_NEW).setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("新短信 · " + from)
                    .setContentText(brief)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(openIntent("inbox"))
                    .build();
            nm.notify(1000 + (int) (System.currentTimeMillis() % 100000), n);
        }
    }

    @Override public void onDestroy() {
        if (sched != null) sched.shutdownNow();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
