// 停滞の判定と続きからの開き直し StallWatch のテスト（Android 非依存）。記録は StopBookTest。
// 実行: kt-test.sh StallWatchTest app/src/main/java/org/screenlite/webkiosk/data/StartupConfig.java app/src/main/java/org/screenlite/webkiosk/data/MusicResume.java app/src/main/java/org/screenlite/webkiosk/music/*.java
import org.screenlite.webkiosk.music.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class StallWatchTest {
  static int failed = 0, passed = 0;
  interface Body { void run() throws Exception; }
  static void check(String l, Body b) { try { b.run(); passed++; System.out.println("PASS " + l); } catch (Throwable t) { failed++; System.out.println("FAIL " + l + " -> " + t); } }
  static void ok(boolean c, String m) { if (!c) throw new AssertionError(m); }
  static void eq(Object e, Object a) { if (!Objects.equals(e, a)) throw new AssertionError("expected=" + e + " actual=" + a); }
  static File tmp() throws Exception { File d = Files.createTempDirectory("stoplog").toFile(); return new File(d, "log.txt"); }
  static Map<String, String> m(String... kv) { Map<String, String> r = new LinkedHashMap<>(); for (int i = 0; i < kv.length; i += 2) r.put(kv[i], kv[i + 1]); return r; }
  static int count(String s, String p) { int n = 0, i = 0; while ((i = s.indexOf(p, i)) >= 0) { n++; i += p.length(); } return n; }

  // v1|tick|page|media|paused|ended|seeking|pos|dur|ready|net|err|muted|vol|ad|site|vid|list|index|intent|live
  static final String V = "RY11iULaX7E", V2 = "AAAAAAAAAAA";
  static class S { String tick="none",page="ok",media="1",paused="0",ended="0",seeking="0",dur="3000",err="?",ad="0",site="yt",vid=V,list="?",index="?",muted="0",vol="1",intent="0",live="0"; double pos=100;
    String raw() { return String.join("|","v1",tick,page,media,paused,ended,seeking,String.valueOf(pos),dur,"2","2",err,muted,vol,ad,site,vid,list,index,intent,live); } }
  /** 5秒ごとに1回見張る模擬。 */
  static class Sim {
    final StallWatch w = new StallWatch(); final S s = new S(); long now = 1_000_000; boolean online = true, visible = true, retry = false, opens = true; List<String> all = new ArrayList<>();
    String host = "www.youtube.com"; List<String> kinds = new ArrayList<>(), urls = new ArrayList<>();
    void take(StallWatch.Out o) { for (StallWatch.Event e : o.events) kinds.add(e.kind); for (StallWatch.Event e : o.events) all.add(e.kind + e.fields); if (o.reopenUrl != null) { if (opens) urls.add(o.reopenUrl); take(w.confirmReopen(opens, now)); } }
    void tick() { now += 5000; take(w.onTick(StallWatch.Sample.parse(s.raw()), host, now, online, visible, retry)); }
    Sim play(int sec) { for (int i = 0; i < sec / 5; i++) { s.pos += 5; tick(); } return this; }
    Sim hold(int sec) { for (int i = 0; i < sec / 5; i++) tick(); return this; }
    Sim cmd(String a) { w.onUserCmd(now, a); return this; }
    int n(String k) { return Collections.frequency(kinds, k); }
  }
  static Sim started() { return new Sim().play(20); }
  static void none(Sim x) { eq(0, x.urls.size()); eq(0, x.n("reopen")); }

  public static void main(String[] a) throws Exception {
    check("P1 形の違うものは null", () -> { for (String b : new String[]{null, "", "null", "v1|a", "v2" + new S().raw().substring(2), "\"x\""}) ok(StallWatch.Sample.parse(b) == null, "" + b); });
    check("P2 evaluateJavascript の引用符つきも読める", () -> ok(StallWatch.Sample.parse("\"" + new S().raw() + "\"") != null, "null"));
    check("R1 25秒では開き直さず、35秒までに1回", () -> { Sim x = started(); x.hold(25); none(x); x.hold(10); eq(1, x.urls.size()); eq(1, x.n("reopen")); });
    check("R2 続きの位置・ほかの引数は無い", () -> { Sim x = started(); x.hold(35); eq("https://www.youtube.com/watch?v=" + V + "&t=120s", x.urls.get(0)); });
    check("R3 再生リストと番号を引き継ぐ・元のサイトのまま", () -> { Sim x = new Sim(); x.host = "m.youtube.com"; x.s.list = "PLx"; x.s.index = "3"; x.play(20).hold(35); eq("https://m.youtube.com/watch?v=" + V + "&list=PLx&index=3&t=120s", x.urls.get(0)); });
    check("R4 開き先は cast の検査に通る", () -> { Sim x = started(); x.hold(35); ok(CommandQueue.okCast(x.urls.get(0)), x.urls.get(0)); });
    check("R5 3秒未満なら先頭から", () -> { Sim x = new Sim(); x.s.pos = 0; x.tick(); x.s.pos = 2; x.tick(); x.hold(35); eq("https://www.youtube.com/watch?v=" + V, x.urls.get(0)); });
    check("N1 正常再生では記録も開き直しも無い", () -> { Sim x = new Sim().play(500); eq(0, x.kinds.size()); none(x); });
    check("N2 一時停止は長くても開き直さない", () -> { Sim x = started(); x.s.paused = "1"; x.hold(590); none(x); });
    check("N3 操作から60秒以内", () -> { for (String c : new String[]{"click", "scroll", "cast", "preset"}) { Sim x = started(); x.cmd(c).hold(55); none(x); } });
    check("N4 シーク中", () -> { Sim x = started(); x.s.seeking = "1"; x.hold(120); none(x); });
    check("N5 広告中", () -> { Sim x = started(); x.s.ad = "1"; x.hold(120); none(x); });
    check("N6 広告の判定不能", () -> { Sim x = started(); x.s.ad = "?"; x.hold(120); none(x); });
    check("N7 広告のあと本編が10秒進むまで", () -> { Sim x = started(); x.s.ad = "1"; x.hold(15); x.s.ad = "0"; x.play(5); x.hold(120); none(x); });
    check("N8 広告のあと本編が進めば対象・続きは本編の位置", () -> { Sim x = started(); double p = x.s.pos; x.s.ad = "1"; x.s.pos = 7; x.hold(15); x.s.ad = "0"; x.s.pos = p; x.play(20); x.hold(35); ok(x.urls.get(0).endsWith("&t=" + (int) x.s.pos + "s"), x.urls.get(0)); });
    check("N9 ライブ（長さ不明）", () -> { Sim x = new Sim(); x.s.dur = "?"; x.play(20).hold(120); none(x); });
    check("N10 MP3・その他サイト・ID 不明", () -> { for (String t : new String[]{"mp3", "other"}) { Sim x = new Sim(); x.s.site = t; x.s.vid = "?"; x.play(20).hold(120); none(x); } });
    check("N11 残り10秒以内", () -> { Sim x = new Sim(); x.s.pos = 2972; x.play(20).hold(120); none(x); });
    check("N12 終了", () -> { Sim x = started(); x.s.ended = "1"; x.hold(120); none(x); });
    check("N13 曲が替わったら計測やり直し", () -> { Sim x = started(); x.hold(20); x.s.vid = V2; x.hold(120); none(x); });
    check("N14 先頭に戻ったら計測やり直し", () -> { Sim x = started(); x.hold(25); x.s.pos = 0; x.tick(); x.hold(20); none(x); });
    check("N15 動画なし", () -> { Sim x = started(); x.s.media = "0"; x.hold(120); none(x); });
    check("N16 特別な画面・不明", () -> { for (String p : new String[]{"consent", "login", "age", "error", "dialog", "confirm", "unknown"}) { Sim x = started(); x.s.page = p; x.hold(120); none(x); } });
    check("N17 動画のエラー", () -> { Sim x = started(); x.s.err = "2"; x.hold(120); none(x); });
    check("N18 ネット切断・復帰後は最初から", () -> { Sim x = started(); x.online = false; x.hold(120); none(x); x.online = true; x.hold(25); none(x); });
    check("N19 裏に回っている・戻ったら最初から", () -> { Sim x = started(); x.visible = false; x.hold(120); none(x); x.visible = true; x.hold(25); none(x); });
    check("N20 既存の開き直しの予約中", () -> { Sim x = started(); x.retry = true; x.hold(120); none(x); });
    check("N21 一度も進んでいない画面", () -> { Sim x = new Sim(); x.hold(300); none(x); });
    check("N22 見張りの間隔が空いたら最初から", () -> { Sim x = started(); x.hold(20); x.now += 60000; x.tick(); x.hold(20); none(x); });
    check("N23 似たホストでは開き直さない", () -> { Sim x = new Sim(); x.host = "www.youtube.com.evil.example"; x.play(20).hold(120); none(x); });
    check("N24 観測が無い（null）でも例外にならず開き直さない", () -> { Sim x = started(); for (int i = 0; i < 30; i++) { x.now += 5000; x.take(x.w.onTick(null, x.host, x.now, true, true, false)); } none(x); });
    check("N25 停止のあと再開しても、止まっていた時間は数えない", () -> { Sim x = started(); x.s.paused = "1"; x.hold(120); x.s.paused = "0"; x.hold(25); none(x); });
    check("C1 同じ動画で連続2回まで・上限は1回だけ記録", () -> { Sim x = started(); for (int i = 0; i < 6; i++) { x.s.pos += 1; x.tick(); x.hold(180); } eq(2, x.urls.size()); eq(1, x.n("limit")); });
    check("C2 1回目と2回目は2分以上あける", () -> { Sim x = started(); x.hold(35); long t = x.now; x.s.pos += 1; x.tick(); x.hold(60); eq(1, x.urls.size()); x.s.pos += 1; x.tick(); x.hold(120); eq(2, x.urls.size()); ok(x.now - t >= 120000, "間隔"); });
    check("C3 1時間3回まで・枠が過ぎれば戻る", () -> { Sim x = started(); for (int i = 0; i < 5; i++) x.hold(60).play(200); eq(3, x.urls.size()); x.now += 3_600_000; x.play(40); x.hold(60); eq(4, x.urls.size()); });
    check("C4 60秒以上進んだら連続回数が戻る", () -> { Sim x = started(); x.hold(35).play(150).hold(35).play(150); eq(2, x.urls.size()); x.hold(35); eq(3, x.urls.size()); });
    check("C5 戻った: 結果はちょうど1件", () -> { Sim x = started(); x.hold(35).play(60); eq(1, x.n("reopen_ok")); eq(0, x.n("reopen_ng")); });
    check("C6 戻らない: 結果はちょうど1件", () -> { Sim x = started(); x.hold(35).hold(100); eq(1, x.n("reopen_ng")); eq(0, x.n("reopen_ok")); });
    check("C7 途中で人が操作したら結果不明", () -> { Sim x = started(); x.hold(35); x.hold(5); x.cmd("click"); x.hold(100); eq(1, x.n("reopen_unknown")); eq(0, x.n("reopen_ok") + x.n("reopen_ng")); });
    check("C8 開き直し後の広告は待つ（5分で結果不明）", () -> { Sim x = started(); x.hold(35); x.s.ad = "1"; x.hold(200); eq(0, x.n("reopen_ng") + x.n("reopen_unknown")); x.hold(120); eq(1, x.n("reopen_unknown")); });
    check("A2 広告とほかの状態が重なっても広告直後扱い", () -> { for (int c = 0; c < 7; c++) { Sim x = started(); x.s.ad = "1"; if (c == 0) x.s.paused = "1"; if (c == 1) x.s.seeking = "1"; if (c == 2) x.s.err = "2"; if (c == 3) x.s.page = "dialog"; if (c == 4) x.online = false; if (c == 5) x.visible = false; if (c == 6) x.retry = true; x.hold(20); x.s.ad = "0"; x.s.paused = "0"; x.s.seeking = "0"; x.s.err = "?"; x.s.page = "ok"; x.online = x.visible = true; x.retry = false; x.hold(120); none(x); } });
    check("A3 開かなかった見送りは回数・結果・開き直しに数えない", () -> { Sim x = started(); x.opens = false; x.hold(300); eq(0, x.n("reopen") + x.n("reopen_ng") + x.n("reopen_unknown") + x.n("reopen_ok") + x.n("limit")); ok(x.n("skip") >= 1 && x.n("skip") <= 2, "skip " + x.n("skip")); x.opens = true; x.hold(35); eq(1, x.urls.size()); });
    check("A4 開き直し後に0秒で固まっても続きの位置を失わない", () -> { Sim x = started(); x.hold(35); x.s.pos = 0; x.hold(200); eq(2, x.urls.size()); ok(x.urls.get(1).endsWith("&t=120s"), x.urls.get(1)); });
    check("A5 動画を行き来しても間隔2分・連続2回を破れない", () -> { Sim x = started(); double p = x.s.pos; List<Long> at = new ArrayList<>(); int seen = 0; for (int c = 0; c < 12; c++) { x.s.vid = V; for (int i = 0; i < 12; i++) { if (i < 3) x.s.pos = p += 2; x.tick(); if (x.urls.size() > seen) { seen = x.urls.size(); at.add(x.now); } } x.s.vid = V2; x.tick(); } for (int i = 1; i < at.size(); i++) ok(at.get(i) - at.get(i - 1) >= 120000, "間隔 " + at); ok(at.size() >= 1 && at.size() <= 2, "回数 " + at); ok(x.n("limit") <= 1, "limit " + x.n("limit")); });
    check("A6 同じ動画で60秒進んでも間隔2分", () -> { Sim x = started(); x.hold(35).play(70).hold(35); eq(1, x.urls.size()); });
    check("A12 t が効かず頭から進んでも、再生できていれば reopen_ok", () -> { Sim x = started(); x.hold(35); x.s.pos = 0; x.tick(); x.play(60); eq(1, x.n("reopen_ok")); eq(0, x.n("reopen_ng")); });
    check("A14 長さが有限でもライブ・判定不能なら開き直さない", () -> { for (String v : new String[]{"1", "?"}) { Sim x = new Sim(); x.s.live = v; x.play(20).hold(120); none(x); } });
    check("B6 広告のあと別動画を挟んでも広告直後のまま", () -> { Sim x = started(); double p = x.s.pos; x.s.ad = "1"; x.hold(15); x.s.ad = "0"; x.s.vid = V2; x.tick(); x.s.vid = V; x.s.pos = p; x.tick(); x.play(5); x.hold(120); none(x); });
    check("B8 limit は動画が交互でも1時間に1件まで", () -> { Sim x = started(); for (int c = 0; c < 24; c++) { x.s.vid = c % 2 == 0 ? V : V2; x.s.pos += 3; x.tick(); x.s.pos += 3; x.tick(); x.hold(140); } ok(x.n("limit") <= 1, "limit " + x.n("limit")); ok(x.urls.size() <= 3, "回数"); });
    check("R6 典型的な固まりなら40秒以内に必ず開く（位置・曲・サイトを変えて）", () -> { for (int i = 0; i < 200; i++) { Random r = new Random(i); Sim x = new Sim(); x.s.pos = r.nextInt(2000); x.host = new String[]{"www.youtube.com", "m.youtube.com", "music.youtube.com"}[i % 3]; x.s.list = i % 2 == 0 ? "?" : "PLx"; x.play(20 + 5 * r.nextInt(50)); x.hold(40); eq(1, x.urls.size()); } });
    check("R7 StallWatch が出すのは開き直しに関する出来事だけ", () -> { Sim x = started(); x.s.paused = "1"; x.hold(300); x.s.paused = "0"; x.hold(600); for (String k : x.kinds) ok(Arrays.asList("reopen", "reopen_ok", "reopen_ng", "reopen_unknown", "limit", "skip").contains(k), k); });
    System.out.println(failed == 0 ? "ALL PASS (" + passed + ")" : failed + " FAILED / " + passed + " passed"); System.exit(failed == 0 ? 0 : 1);
  }
}
