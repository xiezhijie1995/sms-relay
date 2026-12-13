package cn.k2.smsrelay;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** 编排层：发件账户故障切换、待发队列、多收件账户轮询解密入库 */
public final class Mail {
    private Mail() {}

    public static String makePlain(String from, String body, long at, int slot) throws Exception {
        JSONObject o = new JSONObject();
        o.put("from", from == null ? "" : from);
        o.put("body", body == null ? "" : body);
        o.put("at", at);
        o.put("slot", slot);
        // 转发端设备名随机密文一起加密，接收端解密后据此标注"由哪台手机转发"
        o.put("devName", Cfg.deviceName());
        return o.toString();
    }

    /** 多渠道投递：云端优先，失败回退邮件；可配置同时双发做备份 */
    public static String sendEnvelope(String envelope) throws Exception {
        StringBuilder errs = new StringBuilder();
        boolean cloudOk = false;
        if (Cloud.enabled()) {
            try {
                Cloud.push(envelope);
                cloudOk = true;
                Util.log("Mail", "云端投递成功");
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                Util.log("Mail", "云端失败: " + m);
                errs.append("云端: ").append(m).append("; ");
            }
        }
        boolean backup = Cfg.cloudBackupMail();
        String viaMail = null;
        String mailErr = null;
        if (!cloudOk || backup) {
            try { viaMail = sendByMail(envelope); }
            catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                mailErr = m;
                Util.log("Mail", "邮件失败: " + m);
                errs.append("邮件: ").append(m).append("; ");
            }
        }
        if (cloudOk) {
            // 旧版在这里只回「云端」，把「没勾备份开关」和「邮件发失败」都吞掉了，
            // 用户看到官方邮箱里没邮件却完全不知道原因，必须把真实情况写清楚。
            if (!backup) return "云端（未发邮件：备份开关未开启）";
            if (viaMail != null) return "云端 + " + viaMail;
            return "云端（邮件备份失败：" + mailErr + "）";
        }
        if (viaMail != null) return viaMail;
        throw new Exception("全部通道失败 → " + errs);
    }

    /** 独立邮件通道自检：完全绕过云端，强制走一次真实 SMTP 投递。
     *  账户「测试登录」只做到 AUTH LOGIN，不验证 MAIL FROM / RCPT TO / DATA；
     *  这个方法把整条发信链路跑完，任何一步被拒都会把原因原样抛给用户。 */
    public static String probeMail(String text) throws Exception {
        if (!Crypto.hasPass()) throw new Exception("请先设置共享口令（两端要一样）");
        String targets = Cfg.get("targets", "").trim();
        if (targets.isEmpty()) throw new Exception("还没填目标邮箱（设置页 → 收件地址）");
        String plain = makePlain("邮件通道自检", text, System.currentTimeMillis(), -4);
        String env = Crypto.encrypt(plain);
        String via = sendByMail(env);
        Util.log("Mail", "邮件通道自检成功：" + via + " → " + targets);
        return "已达发件通道（" + via + "）→ " + targets
                + "。请到官方邮箱客户端查收（正文是 SF1 密文，明文要在 App 收件箱里看）";
    }

    /** 邮件通道：默认把所有已启用发件账户并发用一遍（多邮箱同时投递，任一到达即可）；
     *  关掉「全部账户群发」时退回按池顺序故障切换（成功即停）。
     *
     *  之所以要并发：国内免费邮箱 SMTP 首次握手常常要 3~10 秒，串行 3 个账户就会把
     *  一条短信的时延拖到十几秒。并发时耗时等于最慢的那个账户，而不是总和。 */
    private static String sendByMail(String envelope) throws Exception {
        String targets = Cfg.get("targets", "").trim();
        if (targets.isEmpty()) throw new Exception("还没填目标邮箱（设置页 → 收件地址）");
        JSONArray ss = Cfg.arr("senders");

        final java.util.List<JSONObject> pool = new java.util.ArrayList<JSONObject>();
        for (int i = 0; i < ss.length(); i++) {
            JSONObject s = ss.optJSONObject(i);
            if (s == null || s.optBoolean("disabled", false)) continue;
            if (s.optString("host", "").isEmpty()) {
                Util.log("Mail", s.optString("label", s.optString("email", "#" + i)) + " 缺 SMTP 地址，已跳过");
                continue;
            }
            pool.add(s);
        }
        if (pool.isEmpty()) throw new Exception("发件账户池里没有可用的账户（地址为空或全部停用）");

        final String body = Crypto.buildBody(envelope);
        final String subject = Cfg.subjectTag() + Util.hex(4);

        if (pool.size() > 1 && Cfg.mailFanout()) return fanout(pool, targets, subject, body);

        // 单账户或用户关掉了群发：按顺序试，第一个成功就收工
        StringBuilder errs = new StringBuilder();
        for (JSONObject s : pool) {
            String label = s.optString("label", s.optString("email", "账户"));
            try {
                new Smtp(s.optString("host", ""), s.optInt("port", 465),
                        s.optString("email", ""), s.optString("auth", "")).send(targets, subject, body);
                Util.log("Mail", "投递成功 via " + label);
                return "「" + label + "」";
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                Util.log("Mail", label + " 失败: " + m);
                errs.append(label).append(": ").append(m).append("; ");
            }
        }
        throw new Exception("全部发件邮箱失败 → " + errs);
    }

    /** 并发投递：所有启用账户各连一次，等最慢的那个结束；至少一封成功即算成功 */
    private static String fanout(final java.util.List<JSONObject> pool, final String targets,
                                 final String subject, final String body) throws Exception {
        final java.util.concurrent.ExecutorService ex =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(pool.size(), 8));
        java.util.List<java.util.concurrent.Future<String>> fs =
                new java.util.ArrayList<java.util.concurrent.Future<String>>();
        for (int i = 0; i < pool.size(); i++) {
            final JSONObject s = pool.get(i);
            fs.add(ex.submit(new java.util.concurrent.Callable<String>() {
                @Override public String call() {
                    String label = s.optString("label", s.optString("email", "账户"));
                    try {
                        new Smtp(s.optString("host", ""), s.optInt("port", 465),
                                s.optString("email", ""), s.optString("auth", ""))
                                .send(targets, subject, body);
                        return "OK\u0001" + label;
                    } catch (Exception e) {
                        String m = e.getMessage() == null ? e.toString() : e.getMessage();
                        return "ERR\u0001" + label + "\u0001" + m;
                    }
                }
            }));
        }
        ex.shutdown();
        // SMTP 单步超时 20 秒，45 秒足够跑完整条 DATA；超时未回的直接按失败计
        boolean done = ex.awaitTermination(45, java.util.concurrent.TimeUnit.SECONDS);
        if (!done) ex.shutdownNow();

        java.util.List<String> ok = new java.util.ArrayList<String>();
        java.util.List<String> bad = new java.util.ArrayList<String>();
        for (int i = 0; i < fs.size(); i++) {
            String r;
            try {
                r = fs.get(i).get(1, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                r = "ERR\u0001" + pool.get(i).optString("label", "账户") + "\u0001超时未返回";
            }
            if (r.startsWith("OK\u0001")) {
                ok.add(r.substring(3));
            } else {
                String[] p = r.split("\u0001", 3);
                String label = p.length > 1 ? p[1] : "账户";
                String why = p.length > 2 ? p[2] : "未知错误";
                bad.add(label + ": " + why);
                Util.log("Mail", "并发发信 · " + label + " 失败: " + why);
            }
        }
        if (ok.isEmpty()) throw new Exception("全部发件邮箱失败 → " + join(bad, "; "));
        if (!bad.isEmpty()) Util.log("Mail", "并发发信：" + ok.size() + " 成功 / " + bad.size() + " 失败");
        StringBuilder sb = new StringBuilder();
        sb.append(ok.size()).append(" 个发件箱并发发出（").append(join(ok, " / ")).append("）");
        if (!bad.isEmpty()) sb.append("，失败 ").append(bad.size()).append(" 个");
        return sb.toString();
    }

    private static String join(java.util.List<String> xs, String sep) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) b.append(sep);
            b.append(xs.get(i));
        }
        return b.toString();
    }

    /** 关键词短信独立队列：把明文发到专用邮箱（与口令加密通道完全隔离，互不影响）。
     *  一条失败不影响其他条，失败的留在队列里等下次 tick 重试。 */
    public static int flushKwQueue() {
        JSONArray q = Cfg.kwQueue();
        if (q.length() == 0) return 0;
        JSONArray left = new JSONArray();
        int ok = 0;
        for (int i = 0; i < q.length(); i++) {
            Object o = q.opt(i);
            if (!(o instanceof JSONObject)) continue;
            JSONObject item = (JSONObject) o;
            try {
                sendKwByMail(item);
                ok++;
            } catch (Exception e) {
                left.put(o);
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                Util.log("Mail", "关键词短信投递失败: " + m);
            }
        }
        Cfg.setKwQueue(left);
        if (ok > 0) Util.log("Mail", "关键词短信投递成功 " + ok + " 条，剩余 " + left.length() + " 条");
        return ok;
    }

    /** 关键词短信走邮件通道投递（复用发件池群发/故障切换，目标地址独立） */
    private static void sendKwByMail(JSONObject item) throws Exception {
        String to = item.optString("to", "");
        if (to.isEmpty()) throw new Exception("关键词短信没填目标邮箱");
        String subject = item.optString("subject", "SF1-KW");
        String body = item.optString("body", "");
        if (body.isEmpty()) throw new Exception("关键词短信密文为空");

        JSONArray ss = Cfg.arr("senders");
        final String fto = to, fsub = subject, fbody = body;
        final java.util.List<JSONObject> pool = new java.util.ArrayList<JSONObject>();
        for (int i = 0; i < ss.length(); i++) {
            JSONObject s = ss.optJSONObject(i);
            if (s == null || s.optBoolean("disabled", false)) continue;
            if (s.optString("host", "").isEmpty()) continue;
            pool.add(s);
        }
        if (pool.isEmpty()) throw new Exception("发件账户池里没有可用的账户（关键词短信发不出去）");

        if (pool.size() > 1 && Cfg.mailFanout()) {
            sendKwFanout(pool, fto, fsub, fbody);
            return;
        }
        StringBuilder errs = new StringBuilder();
        for (JSONObject s : pool) {
            String label = s.optString("label", s.optString("email", "账户"));
            try {
                new Smtp(s.optString("host", ""), s.optInt("port", 465),
                        s.optString("email", ""), s.optString("auth", "")).send(fto, fsub, fbody);
                Util.log("Mail", "关键词短信投递成功 via " + label + " → " + fto);
                return;
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                errs.append(label).append(": ").append(m).append("; ");
            }
        }
        throw new Exception("关键词短信全部发件箱失败 → " + errs);
    }

    private static void sendKwFanout(final java.util.List<JSONObject> pool, final String to,
                                     final String subject, final String body) throws Exception {
        final java.util.concurrent.ExecutorService ex =
                java.util.concurrent.Executors.newFixedThreadPool(Math.min(pool.size(), 8));
        java.util.List<java.util.concurrent.Future<String>> fs =
                new java.util.ArrayList<java.util.concurrent.Future<String>>();
        for (int i = 0; i < pool.size(); i++) {
            final JSONObject s = pool.get(i);
            fs.add(ex.submit(new java.util.concurrent.Callable<String>() {
                @Override public String call() {
                    String label = s.optString("label", s.optString("email", "账户"));
                    try {
                        new Smtp(s.optString("host", ""), s.optInt("port", 465),
                                s.optString("email", ""), s.optString("auth", "")).send(to, subject, body);
                        return "OK\u0001" + label;
                    } catch (Exception e) {
                        String m = e.getMessage() == null ? e.toString() : e.getMessage();
                        return "ERR\u0001" + label + "\u0001" + m;
                    }
                }
            }));
        }
        ex.shutdown();
        boolean done = ex.awaitTermination(45, java.util.concurrent.TimeUnit.SECONDS);
        if (!done) ex.shutdownNow();
        int good = 0;
        StringBuilder bad = new StringBuilder();
        for (int i = 0; i < fs.size(); i++) {
            String r;
            try { r = fs.get(i).get(1, java.util.concurrent.TimeUnit.SECONDS); }
            catch (Exception e) { r = "ERR\u0001超时"; }
            if (r.startsWith("OK\u0001")) good++;
            else {
                String[] p = r.split("\u0001", 3);
                bad.append(p.length > 1 ? p[1] : "账户").append(": ")
                        .append(p.length > 2 ? p[2] : "未知").append("; ");
            }
        }
        if (good == 0) throw new Exception("关键词短信全部发件箱失败 → " + bad);
        Util.log("Mail", "关键词短信并发投递 " + good + " 个发件箱成功 → " + to);
    }

    /** 重试待发队列，成功即移除；返回成功条数 */
    public static int flushQueue() {
        JSONArray q = Cfg.queue();
        if (q.length() == 0) return 0;
        JSONArray left = new JSONArray();
        int ok = 0;
        for (int i = 0; i < q.length(); i++) {
            Object o = q.opt(i);
            if (!(o instanceof JSONObject)) continue;
            try { sendEnvelope(o.toString()); ok++; }
            catch (Exception e) { left.put(o); }
        }
        Cfg.setQueue(left);
        if (ok > 0) Util.log("Mail", "队列补发 " + ok + " 条，剩余 " + left.length() + " 条");
        return ok;
    }

    private static boolean hasInbox(String id) {
        if (id == null || id.isEmpty()) return false;
        JSONArray a = Cfg.arr("inbox");
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && id.equals(o.optString("id", ""))) return true;
        }
        return false;
    }

    /** 解密一个信封并入本地收件箱；返回 1=新增，0=重复，-1=解密失败。
     *  失败原因按文本汇总计数，由调用方一次性打印，避免每 5 秒把同样的错误刷满日志。 */
    private static int absorb(String envelope, String label, JSONArray fresh,
                              java.util.Map<String, Integer> reasons) {
        try {
            JSONObject env = new JSONObject(envelope);
            String id = env.optString("id", "");
            String plain = Crypto.decrypt(envelope);
            JSONObject item = new JSONObject(plain);
            item.put("id", id.isEmpty() ? Util.hex(8) : id);
            item.put("recvAt", System.currentTimeMillis());
            item.put("acct", label);
            // 原文信封一起存：收件箱里可以「复制密文」，便于换设备/给别人手动解密
            item.put("env", envelope);
            boolean isNew = !hasInbox(item.optString("id"));
            Cfg.addInbox(item);
            if (isNew) fresh.put(item);
            return isNew ? 1 : 0;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            Integer n = reasons.get(msg);
            reasons.put(msg, n == null ? 1 : n + 1);
            return -1;
        }
    }

    private static String topReason(java.util.Map<String, Integer> reasons) {
        String best = "";
        int max = 0;
        for (java.util.Map.Entry<String, Integer> e : reasons.entrySet()) {
            if (e.getValue() > max) { max = e.getValue(); best = e.getKey(); }
        }
        if (best.isEmpty()) return "";
        return reasons.size() > 1 ? best + "（另有 " + (reasons.size() - 1) + " 种原因）" : best;
    }

    /** 解不开的密文原样存档，最多留 30 条；密钥找回来后可在云端页点「重试存档」 */
    private static void archiveDead(JSONArray raws) {
        if (raws == null || raws.length() == 0) return;
        JSONArray cur = Cfg.arr("cloudDead");
        for (int i = 0; i < raws.length(); i++) {
            String s = raws.optString(i, "");
            if (!s.isEmpty()) cur.put(s);
        }
        while (cur.length() > 30) cur.remove(0);
        Cfg.setArr("cloudDead", cur);
    }

    /** 重试坏密文存档：成功入收件箱，仍失败的留着 */
    public static String retryDead() {
        JSONArray cur = Cfg.arr("cloudDead");
        if (cur.length() == 0) return "没有存档的坏密文";
        JSONArray left = new JSONArray();
        JSONArray fresh = new JSONArray();
        java.util.Map<String, Integer> reasons = new java.util.LinkedHashMap<String, Integer>();
        int ok = 0;
        for (int i = 0; i < cur.length(); i++) {
            String s = cur.optString(i, "");
            if (absorb(s, "存档", fresh, reasons) >= 0) ok++;
            else left.put(s);
        }
        Cfg.setArr("cloudDead", left);
        Util.log("Mail", "坏密文重试：成功 " + ok + " 条，仍失败 " + left.length() + " 条");
        return "存档密文重试：成功 " + ok + " 条，仍失败 " + left.length() + " 条"
                + (reasons.isEmpty() ? "" : " · " + topReason(reasons));
    }

    /** 轮询云端与所有启用的收件邮箱；云端是主链路，必须排在最前，避免被慢 IMAP 拖住 */
    public static JSONObject pollAll() throws Exception {
        JSONObject res = new JSONObject();
        JSONArray fresh = new JSONArray();
        int added = 0, bad = 0, accounts = 0;

        // ---- 云端优先 ----
        // 定时器是 scheduleWithFixedDelay（本轮跑完再等间隔），所以若先连 IMAP，
        // 一次登录/SEARCH/FETCH 卡几秒，云端消息就会整体推迟十几秒甚至更久。
        if (Cloud.enabled()) {
            accounts++;
            long since = Cfg.cloudCursor();
            try {
                JSONObject cloudRes = Cloud.pull(since);
                JSONArray msgs = cloudRes.optJSONArray("messages");
                java.util.Map<String, Integer> reasons = new java.util.LinkedHashMap<String, Integer>();
                JSONArray badRaw = new JSONArray();
                int okCnt = 0, failCnt = 0;
                if (msgs != null) {
                    for (int k = 0; k < msgs.length(); k++) {
                        JSONObject m = msgs.optJSONObject(k);
                        if (m == null) continue;
                        String raw = m.optString("env", "");
                        int x = absorb(raw, "云端", fresh, reasons);
                        if (x < 0) { bad++; failCnt++; badRaw.put(raw); }
                        else { added += x; okCnt++; }
                    }
                }
                long cursor = cloudRes.optLong("cursor", since);
                if (failCnt > 0) archiveDead(badRaw);
                // 只有至少一条解密成功才推进游标。全部失败通常意味着两端公钥/密钥不匹配，
                // 盲推游标会让这些密文被永久跳过，且用户完全看不到原因。
                if (okCnt > 0 && cursor > since) {
                    Cfg.setLong("cloudCursor", cursor);
                    Cfg.setInt("cloudBadStreak", 0);
                } else if (failCnt > 0) {
                    // 但也不能无限重试同一批：旧版就卡死在这里，每 5 秒把同一批老密文
                    // 重解一遍，日志刷屏、新密文也永远出不来。连续 6 次（约 30 秒）
                    // 仍一条都解不开，就把这批存进「坏密文存档」并放行游标。
                    int streak = Cfg.intv("cloudBadStreak", 0) + 1;
                    Cfg.setInt("cloudBadStreak", streak);
                    if (streak == 1 || streak % 30 == 0) {
                        Util.log("Mail", "云端 " + failCnt + " 条解密失败（第 " + streak
                                + " 次重试）· " + topReason(reasons));
                    }
                    if (streak >= 6) {
                        if (cursor > since) Cfg.setLong("cloudCursor", cursor);
                        Cfg.setInt("cloudBadStreak", 0);
                        Util.log("Mail", "这批密文连续 6 次解不开，已跳过 " + failCnt
                                + " 条（游标→" + Cfg.cloudCursor()
                                + "），原文存进坏密文存档，可在云端页点「重试存档」");
                    }
                }
                if (added > 0 || failCnt > 0) {
                    Util.log("Mail", "云端 since=" + since + " → " + (okCnt + failCnt)
                            + " 条，成功 " + okCnt + "，失败 " + failCnt
                            + "，游标→" + Cfg.cloudCursor());
                }
            } catch (Exception e) {
                bad++;
                Util.log("Mail", "云端拉取失败 since=" + since + ": " + e.getMessage());
            }
        }

        // ---- 邮件通道（备份/历史），排在云端之后 ----
        JSONArray rs = Cfg.arr("receivers");
        for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            if (r == null || r.optBoolean("disabled", false)) continue;
            String email = r.optString("email", "");
            String label = r.optString("label", email);
            String host = r.optString("host", "");
            if (host.isEmpty()) continue;
            accounts++;
            java.util.Map<String, Integer> reasons = new java.util.LinkedHashMap<String, Integer>();
            try {
                Imap im = new Imap(host, r.optInt("port", 993), email, r.optString("auth", ""));
                List<Imap.Msg> msgs = im.poll(Cfg.lastUid(email), Cfg.markSeen());
                if (im.lastSeenUid > Cfg.lastUid(email)) Cfg.setLastUid(email, im.lastSeenUid);
                for (Imap.Msg m : msgs) {
                    int got = absorb(m.envelope, label, fresh, reasons);
                    if (got < 0) bad++; else added += got;
                }
                if (!reasons.isEmpty()) {
                    Util.log("Mail", "收件账户 " + label + " 有 " + reasons.size()
                            + " 类解密失败 · " + topReason(reasons));
                }
            } catch (Exception e) {
                bad++;
                Util.log("Mail", "收件账户 " + label + " 拉取失败: " + e.getMessage());
            }
        }

        res.put("added", added);
        res.put("bad", bad);
        res.put("accounts", accounts);
        res.put("fresh", fresh);
        return res;
    }

    public static String testSmtp(JSONObject a) throws Exception {
        String host = a.optString("host", "");
        if (host.isEmpty()) throw new Exception("请填 SMTP 服务器");
        return new Smtp(host, a.optInt("port", 465), a.optString("email", ""),
                a.optString("auth", "")).test();
    }

    public static String testImap(JSONObject a) throws Exception {
        String host = a.optString("host", "");
        if (host.isEmpty()) throw new Exception("请填 IMAP 服务器");
        return new Imap(host, a.optInt("port", 993), a.optString("email", ""),
                a.optString("auth", "")).test();
    }
}
