package org.screenlite.webkiosk.music;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 音楽ブラウザの停滞判定（Android 非依存）。見張りの観測（kjProbe の21項目）を受け取り、
 * 開き直す URL の提案と、開き直しの出来事（reopen/reopen_ok/ng/unknown/limit/skip）を返す。止まった記録は StopBook。開き直しは confirmReopen で「開いた」と伝えられて初めて確定する。
 * UI スレッドから使う前提（同期は念のため）。
 */
public final class StallWatch {
    public static final class Event {
        public final String kind; public final Map<String, String> fields;
        Event(String kind, Map<String, String> fields) { this.kind = kind; this.fields = fields; }
    }
    public static final class Out {
        public final List<Event> events = new ArrayList<>();
        public String reopenUrl = null;
        /** 止まっているのに開き直さなかった理由（記録用）。無ければ null。 */
        public String why = null;
        void add(String kind, Map<String, String> f) { events.add(new Event(kind, f)); }
    }

    /** v1|tick|page|media|paused|ended|seeking|pos|dur|ready|net|err|muted|vol|ad|site|vid|list|index|intent|live */
    public static final class Sample {
        public final String tick, page, site, vid, list, index, ready, net, err;
        public final int media, paused, ended, seeking, ad, errCode, muted, intent, live;
        public final double pos, dur, vol;
        private Sample(String[] a) {
            tick = a[1];
            page = PAGES.contains(a[2]) ? a[2] : "unknown";
            media = flag(a[3]); paused = flag(a[4]); ended = flag(a[5]); seeking = flag(a[6]);
            pos = num(a[7]); dur = num(a[8]);
            ready = digit(a[9]); net = digit(a[10]); err = digit(a[11]);
            muted = flag(a[12]); vol = num(a[13]);
            ad = flag(a[14]);
            site = "yt".equals(a[15]) || "mp3".equals(a[15]) ? a[15] : "other";
            vid = VID.matcher(a[16]).matches() ? a[16] : "?";
            list = LIST.matcher(a[17]).matches() ? a[17] : "?";
            index = INDEX.matcher(a[18]).matches() ? a[18] : "?";
            intent = flag(a[19]); live = flag(a[20]);
            errCode = "?".equals(err) ? 0 : err.charAt(0) - '0';
        }
        /** 形の違うものは null。evaluateJavascript の引用符つきも読める。 */
        public static Sample parse(String raw) {
            try {
                if (raw == null) return null;
                String s = raw.trim();
                if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') s = s.substring(1, s.length() - 1);
                String[] a = s.split("\\|", -1);
                if (a.length != 21 || !"v1".equals(a[0])) return null;
                return new Sample(a);
            } catch (RuntimeException e) { return null; }
        }
        private static int flag(String v) { return "1".equals(v) ? 1 : "0".equals(v) ? 0 : -1; }
        private static String digit(String v) { return v != null && v.length() == 1 && v.charAt(0) >= '0' && v.charAt(0) <= '9' ? v : "?"; }
        private static double num(String v) {
            try {
                if (v == null || !NUM.matcher(v).matches()) return Double.NaN;
                double d = Double.parseDouble(v);
                return Double.isInfinite(d) ? Double.NaN : d;
            } catch (RuntimeException e) { return Double.NaN; }
        }
    }

    private static final Set<String> PAGES = new HashSet<>(Arrays.asList("ok", "consent", "login", "age", "error", "dialog", "confirm", "unknown"));
    private static final Set<String> SPECIAL = new HashSet<>(Arrays.asList("consent", "login", "age", "error", "dialog", "confirm"));
    private static final Set<String> HOSTS = new HashSet<>(Arrays.asList("www.youtube.com", "m.youtube.com", "music.youtube.com"));
    private static final Pattern VID = Pattern.compile("[A-Za-z0-9_-]{11}"), LIST = Pattern.compile("[A-Za-z0-9_-]{1,64}"),
        INDEX = Pattern.compile("[0-9]{1,4}"), NUM = Pattern.compile("[0-9]{1,9}(\\.[0-9]{1,6})?");
    private static final long STALL_MS = 30_000, GAP_MS = 15_000, USER_MS = 60_000, SPACING_MS = 120_000, HOUR_MS = 3_600_000,
        RESULT_MS = 60_000, RESULT_MAX_MS = 300_000, AGAIN_MS = 600_000;
    private static final int MAX_STREAKS = 16;

    private static final class Pending {
        final long at; final String vid; boolean user = false; long blockedAt = -1; double adv = 0;
        Pending(long at, String vid) { this.at = at; this.vid = vid; }
    }
    private static final class Proposal {
        final String url; final int t; final String vid;
        Proposal(String url, int t, String vid) { this.url = url; this.t = t; this.vid = vid; }
    }
    /** 動画ごとの連続回数。 */
    private static final class Streak { int count = 0; double adv = 0; long used; Streak(long used) { this.used = used; } }

    // ---- 開き直しの判定用の計測（状態が変わると最初から） ----
    private boolean haveAnchor = false;
    private double anchorPos, lastPos; private long anchorAt, lastTrackAt;
    private String trackVid = null;
    private boolean progressedOnce = false, adSeen = false, holdMainPos = false;
    private double adAdvance = 0, lastMainPos = Double.NaN;
    private long lastTickAt = -1;
    private String lastSkip = null; private long lastLimitAt = -1, lastSkipAt = -1;
    // 人の操作
    private boolean haveCmd = false; private long lastCmdAt = 0;
    // 開き直しの上限と結果
    private final LinkedHashMap<String, Streak> streaks = new LinkedHashMap<>();
    private final ArrayDeque<Long> times = new ArrayDeque<>(); private long lastReopenAt = -1;
    private Pending pending = null; private Proposal proposal = null;

    public synchronized Out onTick(Sample s, String host, long now, boolean online, boolean visible, boolean retryPending) {
        proposal = null;
        Out out = new Out();
        try {
            tick(out, s, host, now, online, visible, retryPending);
            return out;
        } catch (RuntimeException e) {
            resetTrack(); proposal = null;
            return new Out();
        }
    }

    /** 見張りの返事が来なかった（呼ぶたびに）。 */
    public synchronized Out onNoReply(long now) {
        Out out = new Out();
        try {
            if (pending != null) {
                pending.blockedAt = now;
                if (now - pending.at >= RESULT_MAX_MS) { out.add("reopen_unknown", new LinkedHashMap<String, String>()); pending = null; }
            }
            return out;
        } catch (RuntimeException e) { return new Out(); }
    }

    /** PC からの操作（cast/preset 含む）。 */
    public synchronized void onUserCmd(long now, String action) {
        haveCmd = true; lastCmdAt = now;
        if (pending != null) pending.user = true;
        if ("cast".equals(action) || "preset".equals(action) || "navigate".equals(action) || "back".equals(action)
            || "forward".equals(action) || "reload".equals(action) || "stop".equals(action)) {
            streaks.clear();
        }
    }

    public synchronized Out confirmReopen(boolean opened, long now) { return confirmReopen(opened, now, null); }

    /** onTick が返した開き直しを、実際に開いたか（true）見送ったか（false・理由 why）。true のときだけ回数・時刻・結果待ちに数える。 */
    public synchronized Out confirmReopen(boolean opened, long now, String why) {
        Out out = new Out();
        Proposal p = proposal; proposal = null;
        if (p == null) return out;
        if (!opened) {
            try {
                // 同じ理由の見送りは、進むか10分たつまで1回だけ
                String key = why == null ? "x" : why;
                if (!key.equals(lastSkip) || now - lastSkipAt >= AGAIN_MS) {
                    lastSkip = key; lastSkipAt = now;
                    Map<String, String> f = new LinkedHashMap<>();
                    if (why != null) f.put("why", why);
                    out.add("skip", f);
                }
            } catch (RuntimeException ignored) { }
            return out;
        }
        // 開いたので、回数・時刻・結果待ちの確定を先に行う（記録で失敗しても数え落とさない）
        try {
            Streak st = streak(p.vid, now, true);
            st.count++; st.adv = 0; st.used = now;
            times.addLast(now); lastReopenAt = now;
            pending = new Pending(now, p.vid);
            holdMainPos = true; resetTrack();
        } catch (RuntimeException ignored) { }
        try {
            Map<String, String> f = new LinkedHashMap<>();
            f.put("t", String.valueOf(p.t));
            out.add("reopen", f);
        } catch (RuntimeException ignored) { }
        return out;
    }

    private void tick(Out out, Sample s, String host, long now, boolean online, boolean visible, boolean retry) {
        long gap = lastTickAt < 0 ? 0 : now - lastTickAt;
        lastTickAt = now;
        if (s == null) {
            resetTrack();
            evalPending(out, null, now, false, true, false, false);
            return;
        }
        if (gap >= GAP_MS) resetTrack();
        boolean normal = false, blocked = false, ended = false, vidChanged = false;
        // 動画の切り替わりと広告は、ほかの状態より先に見る
        if (!"?".equals(s.vid) && !s.vid.equals(trackVid)) {
            if (pending != null && !s.vid.equals(pending.vid)) vidChanged = true;
            newVideo(s.vid);
        }
        if (s.ad == 1) { adSeen = true; adAdvance = 0; }
        boolean mp3 = "mp3".equals(s.site);
        if (host == null || host.isEmpty()) {
            resetTrack(); blocked = true;
        } else if (!online) {
            resetTrack(); blocked = true;
        } else if (!visible) {
            resetTrack(); blocked = true;
        } else if (retry) {
            resetTrack(); blocked = true;
        } else if (SPECIAL.contains(s.page)) {
            resetTrack(); blocked = true;
        } else if (s.media == 0) {
            resetTrack();
        } else if (s.media < 0 || "unknown".equals(s.page)) {
            resetTrack(); blocked = true;
        } else if (s.ended == 1) {
            ended = true; resetTrack();
        } else if (s.paused == 1) {
            resetTrack();
        } else if (s.seeking == 1) {
            resetTrack();
        } else if (s.paused != 0 || s.ended != 0 || s.seeking != 0) {
            resetTrack();
        } else if (s.errCode > 0) {
            resetTrack(); out.why = "error";
        } else if (s.ad == 1) {
            resetTrack(); blocked = true;
        } else if (s.ad < 0 && !mp3) {
            resetTrack(); blocked = true;
        } else {
            normal = true;
            analyze(out, s, host, now);
        }
        evalPending(out, s, now, normal, blocked, ended, vidChanged);
    }

    /** 開き直し判定の計測。 */
    private void analyze(Out out, Sample s, String host, long now) {
        double pos = s.pos;
        if (Double.isNaN(pos)) { resetTrack(); return; }
        boolean progress = false; double adv = 0;
        if (!haveAnchor) {
            haveAnchor = true; anchorPos = pos; anchorAt = now; lastPos = pos; lastTrackAt = now;
        } else {
            double d = pos - lastPos, dt = (now - lastTrackAt) / 1000.0;
            lastPos = pos; lastTrackAt = now;
            if (d < -0.5 || d > dt * 2 + 1.0) { anchorPos = pos; anchorAt = now; }
            else if (pos - anchorPos >= 0.5) { progress = true; adv = pos - anchorPos; anchorPos = pos; anchorAt = now; }
        }
        if (!holdMainPos) lastMainPos = pos;
        if (progress) {
            holdMainPos = false; lastMainPos = pos;
            progressedOnce = true; lastSkip = null;
            Streak st = streak(s.vid, now, false);
            if (st != null) {
                st.adv += adv; st.used = now;
                if (st.adv >= 60) { st.count = 0; st.adv = 0; }
            }
            if (pending != null && pending.vid.equals(s.vid)) pending.adv += adv;
            if (adSeen) { adAdvance += adv; if (adAdvance >= 10) adSeen = false; }
        } else if (now - anchorAt >= STALL_MS) {
            maybeReopen(out, s, host, now);
        }
    }

    private void maybeReopen(Out out, Sample s, String host, long now) {
        out.why = whyNot(out, s, host, now);
        if (out.why != null) return;
        int t = (int) Math.floor(lastMainPos);
        StringBuilder u = new StringBuilder("https://").append(host).append("/watch?v=").append(s.vid);
        if (!"?".equals(s.list)) {
            u.append("&list=").append(s.list);
            if (!"?".equals(s.index)) u.append("&index=").append(s.index);
        }
        if (t >= 3) u.append("&t=").append(t).append('s');
        String url = u.toString();
        if (!CommandQueue.okCast(url)) { out.why = "other"; return; }
        proposal = new Proposal(url, t >= 3 ? t : 0, s.vid);
        out.reopenUrl = url;
    }

    /**
     * 開き直さない理由（最初の1つ）。開き直せるなら null。
     * ad_after live user spacing limit end nostart site pending error other。ほかに問題が無くて上限だけが理由のときは limit を1時間に1件記録する。
     */
    private String whyNot(Out out, Sample s, String host, long now) {
        boolean yt = "yt".equals(s.site);
        boolean liveBad = yt && (s.live != 0 || Double.isNaN(s.dur));
        boolean user = haveCmd && now - lastCmdAt < USER_MS;
        boolean spacing = lastReopenAt >= 0 && now - lastReopenAt < SPACING_MS;
        while (!times.isEmpty() && now - times.peekFirst() >= HOUR_MS) times.pollFirst();
        Streak st = "?".equals(s.vid) ? null : streak(s.vid, now, false);
        boolean limit = (st != null && st.count >= 2) || times.size() >= 3;
        boolean end = !Double.isNaN(s.dur) && !Double.isNaN(s.pos) && s.dur - s.pos <= 10;
        boolean nostart = !progressedOnce || Double.isNaN(lastMainPos);
        boolean site = host == null || !HOSTS.contains(host) || !yt || "?".equals(s.vid);
        boolean pend = pending != null;
        if (limit && !adSeen && !liveBad && !user && !end && !nostart && !site && !pend
            && (lastLimitAt < 0 || now - lastLimitAt >= HOUR_MS)) {
            lastLimitAt = now; out.add("limit", new LinkedHashMap<String, String>());
        }
        if (adSeen) return "ad_after";
        if (liveBad) return "live";
        if (user) return "user";
        if (spacing) return "spacing";
        if (limit) return "limit";
        if (end) return "end";
        if (nostart) return "nostart";
        if (site) return "site";
        if (pend) return "pending";
        if (s.errCode > 0) return "error";
        return null;
    }

    private void evalPending(Out out, Sample s, long now, boolean normal, boolean blocked, boolean ended, boolean vidChanged) {
        Pending p = pending;
        if (p == null) return;
        if (blocked) p.blockedAt = now;
        String kind = null;
        if (p.user || ended || vidChanged) kind = "reopen_unknown";
        else if (normal && s != null && p.vid.equals(s.vid) && p.adv >= 5) kind = "reopen_ok";
        else if (now - p.at >= RESULT_MAX_MS) kind = "reopen_unknown";
        else if (now >= Math.max(p.at + RESULT_MS, p.blockedAt < 0 ? 0 : p.blockedAt + 30_000)) kind = "reopen_ng";
        if (kind == null) return;
        Map<String, String> f = new LinkedHashMap<>();
        f.put("sec", String.valueOf(Math.max(0, (now - p.at) / 1000)));
        out.add(kind, f);
        pending = null;
    }

    private Streak streak(String vid, long now, boolean create) {
        for (Iterator<Streak> it = streaks.values().iterator(); it.hasNext(); ) if (now - it.next().used >= HOUR_MS) it.remove();
        Streak st = streaks.get(vid);
        if (st == null && create) {
            while (streaks.size() >= MAX_STREAKS) { Iterator<String> k = streaks.keySet().iterator(); k.next(); k.remove(); }
            st = new Streak(now); streaks.put(vid, st);
        }
        return st;
    }

    /** 曲替わり: 計り直す（位置の基準を取り直す）。広告直後の扱い（adSeen）は動画が替わっても消さない。 */
    private void newVideo(String vid) {
        trackVid = vid; resetTrack();
        progressedOnce = false; lastMainPos = Double.NaN; holdMainPos = false;
    }

    private void resetTrack() { haveAnchor = false; }
}
