package org.screenlite.webkiosk.music;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 広告の記録と「スキップボタンが出たら押す」のオン/オフ（Android 非依存・スレッド安全）。1件＝1回の広告区間。最大100件。
 * 残す値は数値と決めた語だけ（URL・題名・動画ID は残さない）。
 * back は本編に戻るまでの秒。-1=60秒待っても進まない -2=測定中 -3=途中で測れなくなった -4=続けて次の広告。
 * ファイル操作は load()・flush()・toJson()・setEnabledSaved() だけ。観測側と setEnabled はファイルに触らず、ファイル操作中も待たない。
 */
public final class AdLog {
    private static final int MAX_ITEMS = 100, READ_MAX = 64 * 1024;
    private static final long GAP_MS = 60_000, BACK_MS = 60_000, SAVE_MS = 300_000, WALL_MAX = 9_999_999_999_999L, NUM_MAX = 999_999L;
    private static final double MOVED = 0.5;
    private static final Set<String> ENDS = new HashSet<>(Arrays.asList("main", "left", "gap", "ongoing")),
        SKIPS = new HashSet<>(Arrays.asList("none", "off", "pressed", "ng"));

    private static final class Item {
        long start, sec = 0, presses = 0, back = -2, loop = 0, still = 0;
        String end = "ongoing", skip = "none";
        long firstAt, endAt, stillMs = 0;        // 単調時計
        double base = Double.NaN; long baseAt;   // 広告のあとの本編の位置

        void skip(String k) {
            if ("pressed".equals(k)) { presses = Math.min(NUM_MAX, presses + 1); skip = k; }
            else if ("ng".equals(k) && presses > 0) skip = k;
            else if ("off".equals(k) && "none".equals(skip)) skip = k;
        }
        String json() {
            return "{\"start\":" + start + ",\"sec\":" + sec + ",\"end\":\"" + end + "\",\"skip\":\"" + skip + "\",\"presses\":" + presses
                + ",\"back\":" + back + ",\"loop\":" + loop + ",\"still\":" + still + "}";
        }
        String line() { return "A\t" + start + "\t" + sec + "\t" + end + "\t" + skip + "\t" + presses + "\t" + back + "\t" + loop + "\t" + still; }
        /** 読んだ値も許可リストと数値範囲を通す。形が違えば例外。 */
        static Item read(String[] p) {
            if (p.length != 9 || !ENDS.contains(p[3]) || !SKIPS.contains(p[4])) throw new IllegalArgumentException("item");
            Item i = new Item();
            i.start = range(p[1], 0, WALL_MAX); i.sec = range(p[2], 0, NUM_MAX); i.end = p[3]; i.skip = p[4];
            i.presses = range(p[5], 0, NUM_MAX); i.back = range(p[6], -4, NUM_MAX); i.loop = range(p[7], 0, NUM_MAX); i.still = range(p[8], 0, NUM_MAX);
            // 途中でアプリが終わっていたもの
            if ("ongoing".equals(i.end)) i.end = "gap";
            if (i.back == -2) i.back = -3;
            return i;
        }
    }
    private static long range(String v, long min, long max) {
        long n = Long.parseLong(v);
        if (n < min || n > max) throw new IllegalArgumentException("range");
        return n;
    }
    private static long sec(long ms) { return Math.max(0, Math.min(NUM_MAX, ms / 1000)); }

    private final File file;
    private final Object lock = new Object(), io = new Object();   // 取る順は io → lock。観測側は lock だけ
    private final ArrayDeque<Item> items = new ArrayDeque<>();     // 古い順（進行中も含む）
    private final ArrayDeque<Item> waiting = new ArrayDeque<>();   // 終わったが、本編がまだ進んでいない
    private volatile boolean enabled = false, loaded = false;
    private boolean enabledSet = false, dirty = false;
    private int changes = 0, turns = 0, offs = 0;   // turns: 設定を変えた回数  offs: 保存を待っているオフ
    private Item cur = null;
    private long lastAt = -1, posAt = 0, savedAt = 0;
    private double pos = Double.NaN;   // 広告の位置

    /** 作るだけではファイルを読まない。 */
    public AdLog(File file) { this.file = file; }

    /** 前回の記録と設定を読む。UI スレッドでは呼ばない。 */
    public void load() { try { ensureLoaded(); } catch (Throwable ignored) { } }

    /** 読む前・読めないときはオフ。 */
    public boolean isEnabled() { return enabled; }

    public void setEnabled(boolean on) {
        synchronized (lock) { enabled = on; enabledSet = true; turns++; touch(); }
    }

    /**
     * 保存まで済ませる（UI スレッドでは呼ばない）。ディスクに残ったときだけ true。
     * オンは保存できてから有効にする。オフはその場で無効にし、保存に失敗しても無効のまま（後の flush が保存する）。
     */
    public boolean setEnabledSaved(boolean on) {
        if (!on) synchronized (lock) { offs++; turnOff(); }
        try {
            synchronized (io) {
                int turn;
                boolean done = false;
                try {
                    if (!ensureLoaded()) return false;
                    synchronized (lock) {
                        // 後から来たオフを、オンで上書きしない
                        if (on && offs > 0) return false;
                        if (!on) turnOff();
                        turn = turns;
                    }
                    done = save(on);
                } finally {
                    if (!on) synchronized (lock) { offs--; }
                    if (!done) synchronized (lock) { touch(); }
                }
                if (!done) return false;
                synchronized (lock) {
                    if (turn != turns) { touch(); return !on && !enabled; }   // 書いている間に切り替えられた
                    if (on) { enabled = true; enabledSet = true; turns++; }
                }
                return true;
            }
        } catch (Throwable t) { return false; }
    }

    private void turnOff() { enabled = false; enabledSet = true; turns++; touch(); }

    /** 見張りの返事と、kjSkipTick の返事。 */
    public void onSample(StallWatch.Sample s, String skip, long now, long wall) {
        try { synchronized (lock) { sample(s, skip, now, wall); } } catch (Throwable ignored) { }
    }

    /** 別のページへ移った・空白のページにいる。 */
    public void onBlank(long now, long wall) {
        try { synchronized (lock) { leave(now); } } catch (Throwable ignored) { }
    }

    /** 書き込みを頼むべき変化があるたびに増える。 */
    public int changes() { synchronized (lock) { return changes; } }

    private void touch() { dirty = true; changes++; }

    // ---- ここから lock の中 ----

    private void sample(StallWatch.Sample s, String skip, long now, long wall) {
        if (s == null) return;
        if (lastAt >= 0 && (now < lastAt || now - lastAt > GAP_MS)) { finish("gap", lastAt); dropWaiting(-3); }
        lastAt = now;
        if (!"yt".equals(s.site)) {
            // media が不明なのは見張り自体が失敗したとき。ページを移った証拠にはしない
            if (s.media >= 0) leave(now);
            return;
        }
        boolean again = "resume".equals(s.tick) || "replay".equals(s.tick), pressed = "pressed".equals(skip);
        if (cur == null && (s.ad == 1 || pressed)) {
            cur = new Item();
            cur.start = Math.max(0, Math.min(WALL_MAX, wall)); cur.firstAt = now;
            pos = Double.NaN;
            items.addLast(cur); trim();
            savedAt = now; touch();
            // 待っている間に次の広告が来た（待ち切っていたものは -1）
            for (Item w : waiting) w.back = now - w.endAt > BACK_MS ? -1 : -4;
            waiting.clear();
        }
        boolean human = s.paused == 1 && s.intent == 1;
        if (human) pos = Double.NaN;   // 人の一時停止は still に数えない
        // 進行中なら広告の分、終わっていれば戻り待ちの最後の分
        Item t = cur != null ? cur : waiting.peekLast();
        if (again && t != null && t.loop < NUM_MAX) { t.loop++; dirty = true; }
        if (cur != null) {
            long presses = cur.presses; String k = cur.skip;
            cur.skip(skip);
            if (presses != cur.presses || !k.equals(cur.skip)) touch();
            cur.sec = sec(now - cur.firstAt); dirty = true;
            if (s.ad == 1 && !human && !Double.isNaN(s.pos)) {
                if (!Double.isNaN(pos) && Math.abs(s.pos - pos) < MOVED) { cur.stillMs += Math.max(0, now - posAt); cur.still = sec(cur.stillMs); }
                pos = s.pos; posAt = now;
            }
            if (s.ad == 0) {
                Item done = cur;
                finish("main", now);
                done.back = -2; done.endAt = now;
                waiting.addLast(done);
            } else if (now - savedAt >= SAVE_MS) { savedAt = now; touch(); }
        }
        for (Iterator<Item> it = waiting.iterator(); it.hasNext(); ) {
            Item w = it.next();
            boolean main = s.ad == 0 && !Double.isNaN(s.pos);
            double d = s.pos - w.base;
            // 再生では進めない飛び方（位置の移動）は、そこから測り直す
            if (main && (Double.isNaN(w.base) || d < 0 || d > (now - w.baseAt) / 1000.0 * 2 + 1)) { w.base = s.pos; w.baseAt = now; }
            else if (main && d >= MOVED) { w.back = now - w.endAt <= BACK_MS ? sec(now - w.endAt) : -1; it.remove(); touch(); continue; }
            boolean over = now - w.endAt > BACK_MS, cut = human || s.ended == 1;
            if (!over && cut) { w.back = -3; it.remove(); touch(); }
            else if (now - w.endAt >= BACK_MS) { w.back = -1; it.remove(); touch(); }
        }
    }

    private void leave(long now) {
        finish("left", lastAt >= 0 && now >= lastAt && now - lastAt <= GAP_MS ? now : lastAt);
        dropWaiting(-3);
        lastAt = -1;
    }

    private void finish(String end, long at) {
        if (cur == null) return;
        cur.end = end; cur.sec = sec(at - cur.firstAt);
        cur.back = -3;
        cur = null; pos = Double.NaN;
        touch();
    }

    private void dropWaiting(long back) {
        if (waiting.isEmpty()) return;
        for (Item w : waiting) w.back = back;
        waiting.clear();
        touch();
    }

    private void trim() { while (items.size() > MAX_ITEMS) items.pollFirst(); }

    // ---- ここまで lock の中 ----

    /** {"skip":"on|off","items":[...]}（新しい順）。まだなら前回の記録を読む。 */
    public String toJson() {
        load();
        synchronized (lock) {
            StringBuilder b = new StringBuilder("{\"skip\":\"").append(enabled ? "on" : "off").append("\",\"items\":[");
            String sep = "";
            for (Iterator<Item> it = items.descendingIterator(); it.hasNext(); ) { b.append(sep).append(it.next().json()); sep = ","; }
            return b.append("]}").toString();
        }
    }

    private static String sum(String payload) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(payload.getBytes(StandardCharsets.UTF_8));
        StringBuilder h = new StringBuilder(Long.toHexString(c.getValue()));
        while (h.length() < 8) h.insert(0, '0');
        return h.toString();
    }

    private boolean ensureLoaded() {
        if (loaded) return true;
        synchronized (io) {
            if (loaded) return true;
            List<Item> got = new ArrayList<>();
            boolean on;
            // 「ファイルが無い」は正常。在るのに読めないときは loaded にせず、次回に読み直す
            try { on = read(got); } catch (Throwable t) { return false; }
            synchronized (lock) {
                for (int i = got.size() - 1; i >= 0 && items.size() < MAX_ITEMS; i--) items.addFirst(got.get(i));
                // 読み込みより先に切り替えていれば、そちらが新しい
                if (!enabledSet) enabled = on;
                loaded = true;
            }
            return true;
        }
    }

    private File oldFile() { return new File(file.getAbsoluteFile().getParentFile(), file.getName() + ".old"); }

    /** 記録を got へ足し、オンオフを返す。 */
    private boolean read(List<Item> got) throws Exception {
        if (this.file == null) return false;
        File file = this.file;
        boolean current = true, on = false;
        if (!file.exists() && oldFile().isFile()) { file = oldFile(); current = false; }   // 置き換えの途中で切れていた
        if (!file.exists()) return false;
        if (!file.isFile()) throw new IOException("not a file");
        if (file.length() > READ_MAX) return false;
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
                // 控えの設定は古いかもしれないので使わない（オフになる）
                if (p[0].equals("E") && p.length == 2) on = current && p[1].equals("1");
                else if (p[0].equals("A")) got.add(Item.read(p));
            } catch (Exception ignored) { }
        }
        return on;
    }

    /**
     * 変更があればファイルへ書く（一時ファイル→改名）。UI スレッドでは呼ばない。
     * 失敗しても例外にせず false を返す（呼ぶ側が後で再試行する）。
     */
    public boolean flush() {
        try {
            synchronized (io) {
                if (!ensureLoaded()) return false;
                boolean on;
                synchronized (lock) {
                    if (!dirty) return true;
                    on = enabled;
                }
                return save(on);
            }
        } catch (Throwable t) { return false; }
    }

    /** io の中で呼ぶ。 */
    private boolean save(boolean on) {
        List<String> lines = new ArrayList<>();
        boolean done = false;
        synchronized (lock) {
            lines.add("E\t" + (on ? 1 : 0));
            for (Item i : items) lines.add(i.line());
            dirty = false;
        }
        try { done = write(lines); } finally { if (!done) synchronized (lock) { dirty = true; } }
        return done;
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
