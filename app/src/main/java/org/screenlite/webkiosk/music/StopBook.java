package org.screenlite.webkiosk.music;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 音楽が止まった記録（Android 非依存・スレッド安全）。1つの停止は1件で、続く間は上書き更新する。
 * 正常の定義は1つだけ: 位置が実時間に見合って進み、消音・音量0でない。正常でない観測の累計が30秒で記録が確定し、正常が連続30秒で終わる。
 * 終わった停止は開始時刻の1時間の箱に「最初」「最長」（人以外）「人の停止の最長」「まとめ」だけ残す。進行中は箱の外。
 * 残す値は許可リストと数値範囲だけ（URL・題名・自由な文字列は残さない）。
 * ファイル操作は flush() と、最初の flush()/toJson() での読み込みだけ。観測側はファイルに触らず、ファイル操作中も待たない。
 */
public final class StopBook {
    public static final class Info {
        final int memMb, cmdSec; final boolean low; final String cmd;
        public Info(int memMb, boolean low, String cmd, int cmdSec) { this.memMb = memMb; this.low = low; this.cmd = cmd; this.cmdSec = cmdSec; }
    }

    private static final long CONFIRM_MS = 30_000, END_MS = 30_000, GAP_MAX_MS = 60_000, HOUR_MS = 3_600_000, SAVE_MS = 300_000,
        RESUME_MS = 10_000, CODE_MS = 60_000, FIX_MS = 60_000, OPS_MAX = 999, WALL_MAX = 9_999_999_999_999L, NUM_MAX = 999_999_999L;
    // 1件・2KB は進行中の停止のために空けておく
    private static final int MAX_ITEMS = 200 - 1, MAX_BYTES = 128 * 1024 - 2048, READ_MAX = 256 * 1024;

    private static Set<String> set(String s) { return new HashSet<>(Arrays.asList(s.split(" "))); }
    private static final Set<String> SPECIAL = set("consent login age error dialog confirm");
    private static final Set<String> SYMS = set("stall paused_auto paused_human resume_ng dialog error consent login confirm age noreply badreply silent ad_wait seek_wait ended offline hidden nomedia unknown");
    private static final Set<String> ENDS = set("recovered restart left"), RESULTS = set("ok ng unknown"), SITES = set("yt mp3 other");
    private static final Set<String> WHYS = set("ad_after live user spacing limit end nostart site pending error other video retry closed");
    /** 停止中に受けた操作として残す名前。 */
    private static final Set<String> OPS = set("click key text scroll scrollTo navigate back forward reload cast preset stop");
    private static final Pattern VID = Pattern.compile("[A-Za-z0-9_-]{11}"), CODE = Pattern.compile("-?[0-9]{1,5}");
    private static final Map<String, Pattern> STATE = new HashMap<>();
    static {
        for (String k : "media paused ended seeking muted intent live ad".split(" ")) STATE.put(k, Pattern.compile("[01?]"));
        for (String k : "low online visible".split(" ")) STATE.put(k, Pattern.compile("[01]"));
        for (String k : "ready net err".split(" ")) STATE.put(k, Pattern.compile("[0-9?]"));
        for (String k : "pos dur".split(" ")) STATE.put(k, Pattern.compile("[0-9]{1,9}(\\.[0-9])?"));
        STATE.put("page", Pattern.compile("ok|consent|login|age|error|dialog|confirm|unknown"));
        STATE.put("vol", Pattern.compile("[01]\\.[0-9]{2}"));
        STATE.put("mem", Pattern.compile("[0-9]{1,6}"));
        STATE.put("cmdSec", Pattern.compile("[0-9]{1,7}"));
        STATE.put("cmd", Pattern.compile("none|click|key|text|scroll|scrollTo|navigate|back|forward|reload|cast|preset|stop"));
    }

    /** 観測1回分の状態。文字にするのは書き出すときだけ。 */
    private static final class Snap {
        private final StallWatch.Sample s; private final boolean online, visible; private final Info i; private final Map<String, String> read;
        Snap(StallWatch.Sample s, boolean online, boolean visible, Info i) { this.s = s; this.online = online; this.visible = visible; this.i = i; this.read = null; }
        Snap(Map<String, String> read) { this.s = null; this.online = false; this.visible = false; this.i = null; this.read = read; }
        Map<String, String> map() {
            if (read != null) return read;
            Map<String, String> m = new LinkedHashMap<>();
            if (s != null) {
                put(m, "page", s.page);
                put(m, "media", flag(s.media)); put(m, "paused", flag(s.paused)); put(m, "ended", flag(s.ended)); put(m, "seeking", flag(s.seeking));
                put(m, "ad", flag(s.ad)); put(m, "muted", flag(s.muted)); put(m, "intent", flag(s.intent)); put(m, "live", flag(s.live));
                put(m, "pos", dec(s.pos, "%.1f")); put(m, "dur", dec(s.dur, "%.1f")); put(m, "vol", dec(s.vol, "%.2f"));
                put(m, "ready", s.ready); put(m, "net", s.net); put(m, "err", s.err);
                put(m, "online", online ? "1" : "0"); put(m, "visible", visible ? "1" : "0");
            }
            if (i != null) {
                put(m, "mem", String.valueOf(i.memMb)); put(m, "low", i.low ? "1" : "0");
                put(m, "cmd", i.cmd); put(m, "cmdSec", String.valueOf(i.cmdSec));
            }
            return m;
        }
        private static String flag(int f) { return f < 0 ? "?" : String.valueOf(f); }
        private static String dec(double d, String fmt) { return Double.isNaN(d) ? null : String.format(Locale.ROOT, fmt, d); }
    }
    private static void put(Map<String, String> m, String k, String v) {
        Pattern p = k == null ? null : STATE.get(k);
        if (p != null && v != null && v.length() <= 16 && p.matcher(v).matches()) m.put(k, v);
    }

    private static final class Stop {
        long start, firstAt, lastAt, acc = 0;   // start は時計、ほかは単調時計
        boolean human, confirmed = false, split = false, moved = false;
        String end = "ongoing", site = "other", vid = null, code = null, result = null, why = null;
        long resume = 0, reopen = 0;
        Snap first, last;
        /** 症状 → {最初の時刻（firstAt からの ms）, 現れた回数} */
        final LinkedHashMap<String, long[]> sym = new LinkedHashMap<>();
        Set<String> prev = Collections.emptySet();
        /** 停止中に受けた操作 → {最初の時刻（firstAt からの ms）, 回数}。lastOp は最後の操作、fix は終わる直前の操作 */
        final LinkedHashMap<String, long[]> ops = new LinkedHashMap<>();
        String lastOp = null, fix = null;
        long lastOpAt = 0;

        /** 残る中身が変わったら true。 */
        boolean addOp(String name, long at, long n) {
            if (lastOp == null || at >= lastOpAt) { lastOp = name; lastOpAt = at; }
            return count(ops, name, Math.max(0, Math.min(NUM_MAX * 1000, at - firstAt)), n);
        }
        private static boolean count(Map<String, long[]> m, String name, long off, long n) {
            long[] v = m.get(name);
            if (v == null) { m.put(name, new long[]{off, Math.min(OPS_MAX, n)}); return true; }
            long c = Math.min(OPS_MAX, v[1] + n), o = Math.min(v[0], off);
            if (c == v[1] && o == v[0]) return false;
            v[0] = o; v[1] = c;
            return true;
        }
        private void countAll(Map<String, long[]> m, Stop o) {
            for (Map.Entry<String, long[]> e : o.ops.entrySet()) count(m, e.getKey(), Math.max(0, o.firstAt - firstAt + e.getValue()[0]), e.getValue()[1]);
        }
        /** o（この停止の一部だったと分かったもの）の操作を足す。 */
        void takeOps(Stop o) {
            countAll(ops, o);
            if (o.lastOp != null && (lastOp == null || o.lastOpAt >= lastOpAt)) { lastOp = o.lastOp; lastOpAt = o.lastOpAt; }
        }
        /** 表示・保存する操作。どちら側か決まっていない部分 side の操作も見せる。 */
        private Map<String, long[]> shownOps(Stop side) {
            if (side == null || side.ops.isEmpty()) return ops;
            Map<String, long[]> m = new LinkedHashMap<>();
            for (Map.Entry<String, long[]> e : ops.entrySet()) m.put(e.getKey(), e.getValue().clone());
            countAll(m, side);
            return m;
        }
        /** 終わった: 直前60秒以内の操作と、開始時から別のサイト・動画に替わったかを残す。 */
        void ended(long at, String nowSite, String nowVid) {
            if (lastOp != null && at - lastOpAt <= FIX_MS) fix = lastOp;
            moveTo(nowSite, nowVid);
        }
        /** 動画ID が不明なら、替わったとは数えない。 */
        void moveTo(String nowSite, String nowVid) { moved = !site.equals(nowSite) || (vid != null && nowVid != null && !vid.equals(nowVid)); }

        long sec() { return Math.max(0, Math.min(NUM_MAX, (lastAt - firstAt) / 1000)); }
        /** 新しい症状があれば true。 */
        boolean add(Set<String> now, long at) {
            boolean fresh = false;
            for (String k : now) {
                long[] v = sym.get(k);
                if (v == null) { v = new long[]{Math.max(0, at - firstAt), 0}; sym.put(k, v); fresh = true; }
                if (!prev.contains(k)) v[1] = Math.min(NUM_MAX, v[1] + 1);
            }
            prev = now;
            return fresh;
        }
        /** 短い入れ替わり（別の停止と言えるほど続かなかった）を取り込む。新しい症状があれば true。 */
        boolean absorb(Stop o) {
            boolean fresh = false;
            for (Map.Entry<String, long[]> e : o.sym.entrySet()) {
                long at = Math.max(0, o.firstAt - firstAt + e.getValue()[0]);
                long[] v = sym.get(e.getKey());
                if (v == null) { sym.put(e.getKey(), new long[]{at, e.getValue()[1]}); fresh = true; }
                else { v[0] = Math.min(v[0], at); v[1] = Math.min(NUM_MAX, v[1] + e.getValue()[1]); }
            }
            acc += o.acc; resume += o.resume; reopen += o.reopen;
            if (o.code != null) code = o.code;
            if (o.reopen > 0) result = o.result;
            if (o.why != null) why = o.why;
            else if ("ok".equals(o.result)) why = null;
            takeOps(o);
            if (!confirmed) human = false;
            return fresh;
        }
        List<Map.Entry<String, long[]>> order() { return order(sym); }
        private static List<Map.Entry<String, long[]>> order(Map<String, long[]> m) {
            List<Map.Entry<String, long[]>> l = new ArrayList<>(m.entrySet());
            Collections.sort(l, (x, y) -> Long.compare(x.getValue()[0], y.getValue()[0]));
            return l;
        }
        void json(StringBuilder b, Stop side) {
            b.append("{\"type\":\"stop\",\"start\":").append(start).append(",\"sec\":").append(sec()).append(",\"end\":\"").append(end)
                .append("\",\"human\":").append(human ? 1 : 0).append(",\"site\":\"").append(site).append('"');
            if (vid != null) b.append(",\"vid\":\"").append(vid).append('"');
            b.append(",\"resume\":").append(resume).append(",\"reopen\":").append(reopen);
            if (split) b.append(",\"split\":1");
            if (result != null) b.append(",\"result\":\"").append(result).append('"');
            if (why != null) b.append(",\"why\":\"").append(why).append('"');
            if (code != null) b.append(",\"code\":").append(Integer.parseInt(code));
            if (fix != null) b.append(",\"fix\":\"").append(fix).append('"');
            if (moved) b.append(",\"moved\":1");
            String sep = "";
            Map<String, long[]> shown = shownOps(side);
            if (!shown.isEmpty()) {
                b.append(",\"ops\":{");
                for (Map.Entry<String, long[]> e : order(shown)) {
                    b.append(sep).append('"').append(e.getKey()).append("\":[").append(e.getValue()[0] / 1000).append(',').append(e.getValue()[1]).append(']');
                    sep = ",";
                }
                b.append('}');
                sep = "";
            }
            b.append(",\"sym\":{");
            for (Map.Entry<String, long[]> e : order()) {
                b.append(sep).append('"').append(e.getKey()).append("\":[").append(e.getValue()[0] / 1000).append(',').append(e.getValue()[1]).append(']');
                sep = ",";
            }
            b.append('}');
            state(b, "first", first); state(b, "last", last);
            b.append('}');
        }
        private static void state(StringBuilder b, String name, Snap s) {
            b.append(",\"").append(name).append("\":{");
            String sep = "";
            if (s != null) for (Map.Entry<String, String> e : s.map().entrySet()) {
                b.append(sep).append('"').append(e.getKey()).append("\":");
                if ("mem".equals(e.getKey()) || "cmdSec".equals(e.getKey())) b.append(Integer.parseInt(e.getValue()));
                else b.append('"').append(e.getValue()).append('"');
                sep = ",";
            }
            b.append('}');
        }
        String line(Stop side) {
            StringBuilder b = new StringBuilder("start=").append(start).append("\tsec=").append(sec()).append("\tend=").append(end)
                .append("\thuman=").append(human ? 1 : 0).append("\tsite=").append(site).append("\tresume=").append(resume).append("\treopen=").append(reopen);
            if (vid != null) b.append("\tvid=").append(vid);
            if (split) b.append("\tsplit=1");
            if (result != null) b.append("\tresult=").append(result);
            if (why != null) b.append("\twhy=").append(why);
            if (code != null) b.append("\tcode=").append(code);
            for (Map.Entry<String, long[]> e : order()) b.append("\ty.").append(e.getKey()).append('=').append(e.getValue()[0]).append(',').append(e.getValue()[1]);
            if (fix != null) b.append("\tfix=").append(fix);
            if (moved) b.append("\tmoved=1");
            for (Map.Entry<String, long[]> e : order(shownOps(side))) b.append("\to.").append(e.getKey()).append('=').append(e.getValue()[0]).append(',').append(e.getValue()[1]);
            if (first != null) for (Map.Entry<String, String> e : first.map().entrySet()) b.append("\tf.").append(e.getKey()).append('=').append(e.getValue());
            if (last != null) for (Map.Entry<String, String> e : last.map().entrySet()) b.append("\tl.").append(e.getKey()).append('=').append(e.getValue());
            return b.toString();
        }
        /** 読んだ値も許可リストと数値範囲を通す。形が違えば例外。 */
        static Stop read(String[] p, int from) {
            Stop s = new Stop();
            Map<String, String> f = new LinkedHashMap<>(), l = new LinkedHashMap<>();
            s.start = -1;
            for (int i = from; i < p.length; i++) {
                int eq = p[i].indexOf('=');
                if (eq < 1) continue;
                String k = p[i].substring(0, eq), v = p[i].substring(eq + 1);
                if (k.equals("start")) s.start = range(v, WALL_MAX);
                else if (k.equals("sec")) s.lastAt = range(v, NUM_MAX) * 1000;
                else if (k.equals("end")) { if (ENDS.contains(v)) s.end = v; }
                else if (k.equals("human")) s.human = "1".equals(v);
                else if (k.equals("site")) { if (SITES.contains(v)) s.site = v; }
                else if (k.equals("vid")) { if (VID.matcher(v).matches()) s.vid = v; }
                else if (k.equals("split")) s.split = "1".equals(v);
                else if (k.equals("resume")) s.resume = range(v, NUM_MAX);
                else if (k.equals("reopen")) s.reopen = range(v, NUM_MAX);
                else if (k.equals("result")) { if (RESULTS.contains(v)) s.result = v; }
                else if (k.equals("why")) { if (WHYS.contains(v)) s.why = v; }
                else if (k.equals("code")) { if (CODE.matcher(v).matches()) s.code = v; }
                else if (k.equals("fix")) { if (OPS.contains(v)) s.fix = v; }
                else if (k.equals("moved")) s.moved = "1".equals(v);
                else if (k.startsWith("o.")) {
                    int c = v.indexOf(',');
                    // 操作の欄だけ壊れていても、停止そのものは残す
                    try { if (OPS.contains(k.substring(2)) && c > 0) s.ops.put(k.substring(2), new long[]{range(v.substring(0, c), NUM_MAX * 1000), range(v.substring(c + 1), OPS_MAX)}); }
                    catch (RuntimeException ignored) { }
                }
                else if (k.startsWith("y.")) {
                    int c = v.indexOf(',');
                    if (SYMS.contains(k.substring(2)) && c > 0) s.sym.put(k.substring(2), new long[]{range(v.substring(0, c), NUM_MAX * 1000), range(v.substring(c + 1), NUM_MAX)});
                }
                else if (k.startsWith("f.")) put(f, k.substring(2), v);
                else if (k.startsWith("l.")) put(l, k.substring(2), v);
            }
            if (s.start < 0) throw new IllegalArgumentException("start");
            s.first = new Snap(f); s.last = new Snap(l); s.confirmed = true;
            return s;
        }
    }
    private static long range(String v, long max) {
        long n = Long.parseLong(v);
        if (n < 0 || n > max) throw new IllegalArgumentException("range");
        return n;
    }

    /** 開始時刻の1時間の箱。「最初」「最長」は人以外の停止、「人の停止の最長」は別。 */
    private static final class Box {
        final long hour; long n = 0, sec = 0, max = 0, human = 0, starts = 0;
        Stop first, longest, longestHuman;
        Box(long hour) { this.hour = hour; }
        void add(Stop s) {
            n++; sec += s.sec(); max = Math.max(max, s.sec());
            if (s.human) human++;
            keep(s);
        }
        private void keep(Stop s) {
            if (s.human) { if (longestHuman == null || s.sec() > longestHuman.sec()) longestHuman = s; return; }
            if (first == null) first = s;
            if (longest == null || s.sec() > longest.sec()) longest = s;
        }
        /** あとから来た同じ時間の箱を足す。 */
        void merge(Box o) {
            n += o.n; sec += o.sec; max = Math.max(max, o.max); human += o.human; starts += o.starts;
            for (Stop s : o.stops()) keep(s);
        }
        Set<Stop> stops() {
            Set<Stop> r = new LinkedHashSet<>();
            for (Stop s : new Stop[]{first, longest, longestHuman}) if (s != null) r.add(s);
            return r;
        }
        String line() { return "B\t" + hour + "\t" + n + "\t" + sec + "\t" + max + "\t" + human + "\t" + starts; }
        String line(Stop s) { return "S\t" + hour + "\t" + (s == first ? "f" : "") + (s == longest ? "l" : "") + (s == longestHuman ? "h" : "") + "\t" + s.line(null); }
    }

    private final File file;
    private final Object lock = new Object(), io = new Object();   // 取る順は io → lock。観測側は lock だけ
    private LinkedHashMap<Long, Box> boxes = new LinkedHashMap<>();   // 最後に触った順
    private boolean dirty = false;
    private volatile boolean loaded = false;
    private int changes = 0;
    // 進行中
    private Stop cur = null;       // 進行中の停止（未確定も含む）
    private Stop pend = null;      // 人の停止とそれ以外が入れ替わったかもしれない部分
    private long score = 0;        // pend の時間から、その後に cur 側へ戻っていた時間を引いたもの
    private long normalRun = 0, savedAt = 0;
    private Stop lastReopened = null;
    private boolean inNormal = false;   // 正常に戻り始めている（まだ30秒たっていない）
    private long normalAt = 0; private String normalSite = null, normalVid = null;   // 戻り始めた時刻と、そのときのサイト・動画
    // 前の観測より後に受けた操作（次の観測が別の側だと分かったら、そちらへ移す）
    private final LinkedHashMap<String, long[]> recent = new LinkedHashMap<>();
    private Stop recentOwner = null;
    // 鳴っている間（まだ30秒たっていない）に受けた操作の仮置き → {最初, 回数, 最後}。最後に受けた順。heldNew は前の観測より後の分
    private final LinkedHashMap<String, long[]> held = new LinkedHashMap<>(), heldNew = new LinkedHashMap<>();
    private String recentPrev = null, recentLast = null; private long recentPrevAt = 0, recentLastAt = 0;
    // 観測
    private boolean target = false, neutralOk = true;
    private long lastAt = -1, baseAt = 0, resumeAt = -1;
    private double basePos = 0;
    private String key = null, site = "other", vid = null;
    private String preCode = null; private long preCodeAt = 0;

    /** 作るだけではファイルを読まない。 */
    public StopBook(File file) { this.file = file; }

    /** アプリの起動を数える。 */
    public void start(long wall) {
        try { synchronized (lock) { box(hour(wall)).starts++; trim(); touch(); } } catch (Throwable ignored) { }
    }

    /** 見張りの返事。s が null なら形の違う返事。 */
    public void onSample(StallWatch.Sample s, boolean online, boolean visible, long now, long wall, Info info) {
        try { synchronized (lock) { sample(s, online, visible, now, wall, info); } } catch (Throwable ignored) { }
    }

    /** 見張りの返事が来なかった（呼ぶたびに）。 */
    public void onNoReply(long now, long wall, Info info) {
        try {
            synchronized (lock) { if (target) abnormal(Collections.singleton("noreply"), false, new Snap(null, false, false, info), advance(now), now, wall); }
        } catch (Throwable ignored) { }
    }

    /** 空白など、見張りを送らないページにいる。 */
    public void onBlank(long now, long wall) {
        try { synchronized (lock) { leave(now, site, vid); } } catch (Throwable ignored) { }
    }

    /** PC からの操作を受けた。停止中（正常に戻り始めるまで）の、許可した名前だけ残す。 */
    public void onCmd(String name, long now, long wall) {
        try { synchronized (lock) { command(name, now); } } catch (Throwable ignored) { }
    }

    /** 開き直し・見送り・読み込みエラーを、進行中の停止に書き添える。 */
    public void mark(String kind, String value, long wall) {
        try { synchronized (lock) { note(kind, value); } } catch (Throwable ignored) { }
    }

    /** 書き込みを頼むべき変化があるたびに増える。 */
    public int changes() { synchronized (lock) { return changes; } }

    private void touch() { dirty = true; changes++; }
    private static long clamp(long wall) { return Math.max(0, Math.min(WALL_MAX, wall)); }
    private static long hour(long wall) { long w = clamp(wall); return w - w % HOUR_MS; }

    // ---- ここから lock の中 ----

    private void sample(StallWatch.Sample s, boolean online, boolean visible, long now, long wall, Info info) {
        Snap snap = new Snap(s, online, visible, info);
        if (s == null) {
            if (target) abnormal(Collections.singleton("badreply"), false, snap, advance(now), now, wall);
            return;
        }
        // media が不明なのは見張り自体が失敗したとき。ページを移った証拠にはしない
        if (s.media >= 0) {
            boolean yt = "yt".equals(s.site) && (!"?".equals(s.vid) || s.media == 1);
            if (!yt && !"mp3".equals(s.site) && !SPECIAL.contains(s.page)) { leave(now, s.site, "?".equals(s.vid) ? null : s.vid); return; }
            target = true;
            site = s.site; vid = "?".equals(s.vid) ? null : s.vid;
        }
        if (!target) return;
        long dt = advance(now);
        boolean moving = false, neutral = false;
        if (!Double.isNaN(s.pos)) {
            String k = s.site + "|" + s.vid + "|" + (s.ad == 1);
            if (!k.equals(key)) { neutral = neutralOk; neutralOk = false; }
            else {
                double d = s.pos - basePos, e = (now - baseAt) / 1000.0;
                moving = e > 0 && d >= e * 0.5 && d <= e * 2 + 1;
            }
            key = k; basePos = s.pos; baseAt = now;
        }
        if (neutral) { recent.clear(); passHeld(); return; }
        if (moving && s.muted != 1 && !(s.vol <= 0)) { normal(s, dt, now); return; }
        Set<String> sym = new LinkedHashSet<>();
        if (!online) sym.add("offline");
        if (!visible) sym.add("hidden");
        if (SPECIAL.contains(s.page)) sym.add(s.page);
        if (moving) sym.add("silent");
        else {
            if (s.media == 0) sym.add("nomedia");
            else if (s.media < 0 || "unknown".equals(s.page) || Double.isNaN(s.pos) || (s.ad < 0 && "yt".equals(s.site))) sym.add("unknown");
            if (s.errCode > 0) sym.add("error");
            if (s.ended == 1) sym.add("ended");
            else if (s.paused == 1) sym.add(s.intent == 1 ? "paused_human" : "paused_auto");
            if (s.seeking == 1) sym.add("seek_wait");
            if (s.ad == 1) sym.add("ad_wait");
            if (sym.isEmpty()) sym.add("stall");
            if (resumeAt >= 0 && now - resumeAt >= RESUME_MS) sym.add("resume_ng");
        }
        abnormal(sym, !moving && s.paused == 1 && s.intent == 1, snap, dt, now, wall);
        if ("resume".equals(s.tick)) { countResume(); resumeAt = now; }
    }

    /** 前の観測からの時間（1回の間隔は最大60秒まで数える）。 */
    private long advance(long now) {
        long dt = lastAt < 0 ? 0 : Math.max(0, Math.min(GAP_MAX_MS, now - lastAt));
        lastAt = now;
        return dt;
    }

    private void countResume() {
        Stop t = pend != null ? pend : cur;
        if (t != null) t.resume = Math.min(NUM_MAX, t.resume + 1);
    }

    private void normal(StallWatch.Sample s, long dt, long now) {
        neutralOk = true; resumeAt = -1;
        if (cur == null) return;
        if ("resume".equals(s.tick)) countResume();
        cur.prev = Collections.emptySet();
        if (pend != null) pend.prev = Collections.emptySet();
        recent.clear(); passHeld();
        if (!inNormal) { inNormal = true; normalAt = now - dt; normalSite = site; normalVid = vid; }
        normalRun += dt;
        if (normalRun >= END_MS) close("recovered", normalAt, normalSite, normalVid);
    }

    private Stop open(boolean human, Snap snap, long dt, long now, long wall) {
        Stop s = new Stop();
        s.human = human; s.firstAt = now - dt; s.start = clamp(wall - dt); s.site = site; s.vid = vid; s.first = snap;
        if (preCode != null && now - preCodeAt <= CODE_MS) s.code = preCode;
        preCode = null;
        return s;
    }

    private void abnormal(Set<String> sym, boolean human, Snap snap, long dt, long now, long wall) {
        normalRun = 0; inNormal = false;
        if (cur == null) cur = open(human, snap, dt, now, wall);
        boolean same = human == cur.human, fresh = false;
        Stop owner = pend != null ? pend : cur;
        if (!same && pend == null) { pend = open(human, snap, dt, now, wall); score = 0; }
        Stop t = same ? cur : pend, other = same ? pend : cur;
        boolean added = t.add(sym, now - dt);
        if (other != null) other.prev = Collections.emptySet();
        t.acc += dt; t.lastAt = now; t.last = snap;
        settleOps(t, now - dt);
        if (dropHeldInto(owner, t, now - dt)) fresh = true;
        if (same && added) fresh = true;
        if (pend != null) {
            score += same ? -dt : dt;
            if (score >= CONFIRM_MS) {
                // 入れ替わりが30秒分になった: 別の停止として分ける
                cur.split = true; cur.end = "recovered"; cur.moveTo(pend.site, pend.vid);
                if (cur.confirmed) store(cur);
                cur = pend; pend = null;
            } else if (same && score <= 0) {
                Stop b = pend;
                pend = null;
                if (cur.absorb(b)) fresh = true;
            }
        }
        if (!cur.confirmed) {
            if (cur.acc < CONFIRM_MS) return;
            cur.confirmed = true; fresh = true;
        }
        dirty = true;
        if (fresh || now - savedAt >= SAVE_MS || now < savedAt) { savedAt = now; changes++; }
    }

    private void command(String name, long now) {
        if (name == null || !OPS.contains(name) || cur == null) return;
        if (inNormal) { hold(heldNew, name, now, 1, now); return; }
        Stop t = pend != null ? pend : cur;
        if (recent.isEmpty()) { recentOwner = t; recentPrev = t.lastOp; recentPrevAt = t.lastOpAt; }
        long[] v = recent.get(name);
        if (v == null) recent.put(name, new long[]{now, 1}); else v[1]++;
        recentLast = name; recentLastAt = now;
        if (t.addOp(name, now, 1) && cur.confirmed) touch();
    }

    /** 前の観測からの間に受けた操作は、今回の観測の側 t のもの（from より前に受けたものは元のまま）。 */
    private void settleOps(Stop t, long from) {
        if (!recent.isEmpty() && recentOwner != t) {
            boolean all = true;
            for (Map.Entry<String, long[]> e : recent.entrySet()) {
                if (e.getValue()[0] < from) { all = false; continue; }
                long[] v = recentOwner.ops.get(e.getKey());
                if (v != null && (v[1] -= e.getValue()[1]) <= 0) recentOwner.ops.remove(e.getKey());
                t.addOp(e.getKey(), e.getValue()[0], e.getValue()[1]);
            }
            if (recentLastAt >= from) {
                t.lastOp = recentLast; t.lastOpAt = recentLastAt;
                if (all) { recentOwner.lastOp = recentPrev; recentOwner.lastOpAt = recentPrevAt; }
            }
        }
        recent.clear();
    }

    private static void hold(Map<String, long[]> m, String name, long first, long n, long last) {
        long[] v = m.remove(name);
        m.put(name, v == null ? new long[]{first, n, last} : new long[]{v[0], Math.min(OPS_MAX, v[1] + n), last});
    }

    /** 観測が1回済んだ: 仮置きの新しい分を、前の観測より前の分へ移す。 */
    private void passHeld() {
        for (Map.Entry<String, long[]> e : heldNew.entrySet()) hold(held, e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2]);
        heldNew.clear();
    }

    /** 30秒続かず異常へ戻った: 仮置きの操作を停止へ入れる（前の観測より後に受けたものは、今回の観測の側 t のもの）。 */
    private boolean dropHeldInto(Stop owner, Stop t, long from) {
        boolean any = !held.isEmpty() || !heldNew.isEmpty();
        for (Map.Entry<String, long[]> e : held.entrySet()) take(owner, e.getKey(), e.getValue());
        for (Map.Entry<String, long[]> e : heldNew.entrySet()) take(e.getValue()[0] >= from ? t : owner, e.getKey(), e.getValue());
        held.clear(); heldNew.clear();
        return any;
    }

    private static void take(Stop s, String name, long[] v) {
        s.addOp(name, v[0], v[1]);
        if (v[2] >= s.lastOpAt) { s.lastOp = name; s.lastOpAt = v[2]; }
    }

    private void leave(long now, String nowSite, String nowVid) {
        if (cur != null) close("left", inNormal ? normalAt : now, nowSite, nowVid);
        target = false; lastAt = -1; key = null; neutralOk = true; resumeAt = -1;
    }

    private void close(String end, long at, String nowSite, String nowVid) {
        Stop s = cur;
        // 別の停止と言えるほど続かなかった側の操作も、この停止の間に受けたもの
        if (pend != null) s.takeOps(pend);
        cur = null; pend = null; normalRun = 0; inNormal = false; recent.clear(); held.clear(); heldNew.clear();
        if (!s.confirmed) return;
        s.end = end;
        s.ended(at, nowSite, nowVid);
        store(s);
    }

    private void store(Stop s) {
        box(hour(s.start)).add(s);
        if (s.reopen > 0 && s.result == null) lastReopened = s;
        trim(); touch();
    }

    private void note(String kind, String value) {
        if (kind == null) return;
        Stop t = pend != null ? pend : cur;
        switch (kind) {
            case "load_error":
                if (value == null || !CODE.matcher(value).matches()) return;
                if (t == null) { preCode = value; preCodeAt = lastAt; return; }
                if (value.equals(t.code)) return;
                t.code = value; break;
            case "reopen":
                lastReopened = null;
                if (t == null) return;
                t.reopen = Math.min(NUM_MAX, t.reopen + 1); t.result = null; break;
            case "reopen_ok": case "reopen_ng": case "reopen_unknown": {
                // 停止が終わったあとに届いた結果は、開き直した停止のほうに書く
                Stop r = lastReopened != null ? lastReopened : pend != null && pend.reopen > 0 ? pend : cur != null && cur.reopen > 0 ? cur : null;
                lastReopened = null;
                if (r == null) return;
                r.result = kind.substring(7);
                if ("ok".equals(r.result)) r.why = null;
                t = r; break;
            }
            case "limit": case "skip": {
                String w = "limit".equals(kind) ? "limit" : value;   // limit は上限で開き直さなかったこと
                if (t == null || w == null || !WHYS.contains(w) || w.equals(t.why)) return;
                t.why = w; break;
            }
            default: return;
        }
        if (t.confirmed) touch();
    }

    private Box box(long hour) {
        Box b = boxes.remove(hour);
        if (b == null) b = new Box(hour);
        boxes.put(hour, b);
        return b;
    }

    /** 満杯なら箱ごと捨てる。起動だけの箱を先に、次に最も古い箱（いま触った箱は残す）。 */
    private void trim() {
        int items = 0, bytes = 0;
        Map<Long, int[]> size = new LinkedHashMap<>();
        for (Box b : boxes.values()) {
            int n = 1, z = b.line().length() + 11;
            for (Stop s : b.stops()) { n++; z += b.line(s).length() + 11; }
            size.put(b.hour, new int[]{n, z}); items += n; bytes += z;
        }
        while ((items > MAX_ITEMS || bytes > MAX_BYTES) && boxes.size() > 1) {
            Long drop = null, oldest = null;
            int i = 0;
            for (Box b : boxes.values()) {
                if (++i == boxes.size()) break;
                if (oldest == null) oldest = b.hour;
                if (b.n == 0) { drop = b.hour; break; }
            }
            if (drop == null) drop = oldest;
            boxes.remove(drop);
            items -= size.get(drop)[0]; bytes -= size.get(drop)[1];
        }
    }

    // ---- ここまで lock の中 ----

    /** {"items":[...]}（進行中、続いて新しい時間の箱から。箱はまとめ→停止の新しい順）。まだなら前回の記録を読む。 */
    public String toJson(long wall) {
        try { ensureLoaded(); } catch (Throwable ignored) { }
        StringBuilder b = new StringBuilder("{\"items\":[");
        synchronized (lock) {
            if (cur != null && cur.confirmed) { cur.json(b, pend); b.append(','); }
            List<Box> all = new ArrayList<>(boxes.values());
            Collections.reverse(all);
            for (Box x : all) {
                b.append("{\"type\":\"sum\",\"hour\":").append(x.hour).append(",\"n\":").append(x.n).append(",\"sec\":").append(x.sec)
                    .append(",\"max\":").append(x.max).append(",\"human\":").append(x.human).append(",\"starts\":").append(x.starts).append("},");
                List<Stop> st = new ArrayList<>(x.stops());
                Collections.sort(st, (p, q) -> Long.compare(q.start, p.start));
                for (Stop s : st) { s.json(b, null); b.append(','); }
            }
        }
        if (b.charAt(b.length() - 1) == ',') b.setLength(b.length() - 1);
        return b.append("]}").toString();
    }

    private static String sum(String payload) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(payload.getBytes(StandardCharsets.UTF_8));
        StringBuilder h = new StringBuilder(Long.toHexString(c.getValue()));
        while (h.length() < 8) h.insert(0, '0');
        return h.toString();
    }

    /** まだなら前回の記録を読む。進行中のまま終わっていた停止は restart として閉じる。 */
    private boolean ensureLoaded() {
        if (loaded) return true;
        synchronized (io) {
            if (loaded) return true;
            LinkedHashMap<Long, Box> got = new LinkedHashMap<>();
            Stop[] open = new Stop[1];
            // 「ファイルが無い」は正常。在るのに読めないときは loaded にせず、次回に読み直す
            try { load(got, open); } catch (Throwable t) { return false; }
            synchronized (lock) {
                LinkedHashMap<Long, Box> mine = boxes;
                boxes = got;
                if (open[0] != null) { open[0].end = "restart"; box(hour(open[0].start)).add(open[0]); touch(); }
                for (Box m : mine.values()) box(m.hour).merge(m);
                trim();
                loaded = true;
            }
            return true;
        }
    }

    private File oldFile() { return new File(file.getAbsoluteFile().getParentFile(), file.getName() + ".old"); }

    private void load(Map<Long, Box> got, Stop[] open) throws Exception {
        if (this.file == null) return;
        File file = this.file;
        if (!file.exists() && oldFile().isFile()) file = oldFile();   // 置き換えの途中で切れていた
        if (!file.exists()) return;
        if (!file.isFile()) throw new IOException("not a file");
        if (file.length() > READ_MAX) return;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        for (String line : new String(out.toByteArray(), StandardCharsets.UTF_8).split("\n")) {
            try {
                int cut = line.lastIndexOf("\t#");
                if (cut < 0 || line.length() - cut - 2 != 8) continue;
                String payload = line.substring(0, cut);
                if (!sum(payload).equals(line.substring(cut + 2))) continue;
                String[] p = payload.split("\t", -1);
                if (p[0].equals("O")) { open[0] = Stop.read(p, 1); continue; }
                long h = range(p[1], WALL_MAX);
                if (h % HOUR_MS != 0) continue;
                if (p[0].equals("B")) {
                    Box b = new Box(h);
                    b.n = range(p[2], NUM_MAX); b.sec = range(p[3], WALL_MAX); b.max = range(p[4], NUM_MAX); b.human = range(p[5], NUM_MAX); b.starts = range(p[6], NUM_MAX);
                    got.put(h, b);
                } else if (p[0].equals("S")) {
                    Stop s = Stop.read(p, 3);
                    Box b = got.get(h);
                    // まとめの行だけ壊れていても、停止の行は残す
                    if (b == null) { b = new Box(h); got.put(h, b); }
                    if (p[2].contains("f")) b.first = s;
                    if (p[2].contains("l")) b.longest = s;
                    if (p[2].contains("h")) b.longestHuman = s;
                    b.n = Math.max(b.n, b.stops().size()); b.max = Math.max(b.max, s.sec()); b.sec = Math.max(b.sec, b.max);
                    if (s.human) b.human = Math.max(b.human, 1);
                }
            } catch (Exception ignored) { }
        }
    }

    /**
     * 変更があればファイルへ書く（一時ファイル→改名）。UI スレッドでは呼ばない。
     * 失敗しても例外にせず false を返す（呼ぶ側が後で再試行する）。
     */
    public boolean flush() {
        try {
            synchronized (io) {
                if (!ensureLoaded()) return false;
                List<String> lines = new ArrayList<>();
                synchronized (lock) {
                    if (!dirty) return true;
                    for (Box x : boxes.values()) {
                        lines.add(x.line());
                        for (Stop s : x.stops()) lines.add(x.line(s));
                    }
                    if (cur != null && cur.confirmed) lines.add("O\t" + cur.line(pend));
                    dirty = false;
                }
                boolean done = false;
                try { done = write(lines); } finally { if (!done) synchronized (lock) { dirty = true; } }
                return done;
            }
        } catch (Throwable t) { return false; }
    }

    private boolean write(List<String> lines) {
        File tmp = null;
        try {
            if (file == null || file.isDirectory()) return false;
            File dir = file.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
            StringBuilder b = new StringBuilder();
            for (String l : lines) b.append(l).append("\t#").append(sum(l)).append('\n');
            tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(b.toString().getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
            if (tmp.renameTo(file)) return true;
            // 上書きの改名ができない環境: 元のファイルを控えに回してから置き換える（どこで切れても片方は残る）
            File old = oldFile();
            if (file.isFile()) { old.delete(); if (!file.renameTo(old)) { tmp.delete(); return false; } }
            if (tmp.renameTo(file)) { old.delete(); return true; }
            old.renameTo(file);
            tmp.delete();
            return false;
        } catch (Throwable t) {
            try { if (tmp != null) tmp.delete(); } catch (Throwable ignored) { }
            return false;
        }
    }
}
