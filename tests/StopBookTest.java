// 音楽停止の記録 StopBook（1停止＝1件・上書き更新）のテスト。検査するのは「PC で最後に読める記録」。Android 非依存。
// 実行: javac -encoding UTF-8 -d <out> app/src/main/java/org/screenlite/webkiosk/data/*.java app/src/main/java/org/screenlite/webkiosk/music/*.java tests/StopBookTest.java
//       java -cp <out> StopBookTest
// 仕様: 正常＝位置が実時間に見合って進む（増分が経過の0.5倍以上・2倍+1秒以下。本編と広告は別の位置列）かつ消音・音量0でない。
//  正常でない観測の累計が30秒で記録が確定（開始時刻は最初の異常）。正常が連続30秒で終わり。1時間の箱に「最初」「最長」「人の停止の最長」「まとめ」の最大4件。
//  進行中の停止は枠の外。人の停止（paused かつ intent=1）とそれ以外が入れ替わったら別の停止に分ける。
//  item: type=stop(start,sec,end=recovered|ongoing|restart|left,human,site,vid,sym,first,last,resume,reopen,result,why) / type=sum(hour,n,sec,max,human,starts)
import org.screenlite.webkiosk.music.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

public class StopBookTest {
  static int failed = 0, passed = 0;
  interface Body { void run() throws Exception; }
  static void check(String l, Body b) { try { b.run(); passed++; System.out.println("PASS " + l); } catch (Throwable t) { failed++; System.out.println("FAIL " + l + " -> " + t); } }
  static void ok(boolean c, String m) { if (!c) throw new AssertionError(m); }
  static void eq(Object e, Object a) { if (!Objects.equals(e, a)) throw new AssertionError("expected=" + e + " actual=" + a); }
  static final long T0 = 1_796_000_400_000L - 1_796_000_400_000L % 3_600_000L;
  static final String V = "RY11iULaX7E", V2 = "AAAAAAAAAAA";
  static File tmp() throws Exception { return new File(Files.createTempDirectory("stopbook").toFile(), "book.txt"); }

  static class Sim {
    final File f; StopBook b; long now = 1_000_000, wall = T0; boolean online = true, visible = true; double pos = 100;
    String tick="none",page="ok",media="1",paused="0",ended="0",seeking="0",dur="3000",err="?",muted="0",vol="1",ad="0",site="yt",vid=V,intent="0",live="0",ready="4";
    String cmd = "none"; int cmdSec = -1;
    Sim() throws Exception { f = tmp(); b = new StopBook(f); b.start(wall); }
    StopBook.Info info() { return new StopBook.Info(260, false, cmd, cmdSec); }
    String raw() { return String.join("|","v1",tick,page,media,paused,ended,seeking,String.valueOf(pos),dur,ready,"2",err,muted,vol,ad,site,vid,"?","?",intent,live); }
    void step(int s) { now += s * 1000L; wall += s * 1000L; }
    void obs() { b.onSample(StallWatch.Sample.parse(raw()), online, visible, now, wall, info()); }
    Sim play(int sec) { for (int i = 0; i < sec / 5; i++) { pos += 5; step(5); obs(); } return this; }
    Sim hold(int sec) { for (int i = 0; i < sec / 5; i++) { step(5); obs(); } return this; }
    Sim noReply(int sec) { for (int i = 0; i < sec / 5; i++) { step(5); b.onNoReply(now, wall, info()); } return this; }
    Sim pause(boolean human, int sec) { paused = "1"; intent = human ? "1" : "0"; hold(sec); paused = "0"; intent = "0"; return this; }
    List<String> items() { return split(b.toJson(wall)); }
    List<String> stops() { List<String> r = new ArrayList<>(); for (String s : items()) if (s.contains("\"type\":\"stop\"")) r.add(s); return r; }
    Sim restart() { b.flush(); b = new StopBook(f); step(20); b.start(wall); now = 5_000; return this; }
  }
  static Sim sim() throws Exception { return new Sim().play(60); }
  /** items 配列を1件ずつに切る（入れ子の {} を数える）。 */
  static List<String> split(String j) { List<String> r = new ArrayList<>(); ok(j.startsWith("{\"items\":[") && j.endsWith("]}"), j); int d = 0, st = -1; for (int i = 10; i < j.length() - 2; i++) { char c = j.charAt(i); if (c == '{' && d++ == 0) st = i; else if (c == '}' && --d == 0) r.add(j.substring(st, i + 1)); } return r; }
  static long num(String it, String k) { Matcher m = Pattern.compile("\"" + k + "\":(-?[0-9]+)").matcher(it); return m.find() ? Long.parseLong(m.group(1)) : -1; }
  static String str(String it, String k) { Matcher m = Pattern.compile("\"" + k + "\":\"([^\"]*)\"").matcher(it); return m.find() ? m.group(1) : ""; }
  static boolean sym(String it, String k) { Matcher m = Pattern.compile("\"sym\":\\{([^}]*)\\}").matcher(it); return m.find() && m.group(1).contains("\"" + k + "\""); }
  static String one(Sim x) { eq(1, x.stops().size()); return x.stops().get(0); }

  public static void main(String[] a) throws Exception {
    // ---- 残ること ----
    check("K1 12の原因を見分けられる", () -> { String[] k = {"stall","paused_auto","paused_human","resume_ng","dialog","error","noreply","silent","ad_wait","seek_wait","ended","offline","hidden","nomedia","unknown"};
      for (String c : k) { Sim x = sim(); switch (c) { case "stall": x.ready = "2"; break; case "paused_auto": x.paused = "1"; break; case "paused_human": x.paused = "1"; x.intent = "1"; break; case "dialog": case "error": case "unknown": x.page = c; break; case "silent": x.muted = "1"; break; case "ad_wait": x.ad = "1"; break; case "seek_wait": x.seeking = "1"; break; case "ended": x.ended = "1"; break; case "offline": x.online = false; break; case "hidden": x.visible = false; break; case "nomedia": x.media = "0"; break; default: }
        if (c.equals("noreply")) x.noReply(300); else if (c.equals("silent")) x.play(300); else if (c.equals("resume_ng")) for (int i = 0; i < 60; i++) { x.tick = i % 3 == 2 ? "resume" : "none"; x.paused = i % 3 == 2 ? "0" : "1"; x.step(5); x.obs(); } else x.hold(300);
        String it = one(x); ok(sym(it, c), c + " が無い: " + it); eq("ongoing", str(it, "end")); ok(num(it, "sec") >= 270 && num(it, "sec") <= 305, c + " sec " + it); eq(c.equals("paused_human") ? 1L : 0L, num(it, "human")); } });
    check("K2 短い中断15回で調子が悪くなった後の6時間停止が残る", () -> { Sim x = sim(); for (int i = 0; i < 15; i++) x.pause(false, 45).play(60); x.hold(21600); ok(x.stops().stream().anyMatch(s -> num(s, "sec") >= 21500 && str(s, "end").equals("ongoing")), "ongoing"); x.play(60); ok(x.stops().stream().anyMatch(s -> num(s, "sec") >= 21500 && str(s, "end").equals("recovered")), "recovered"); });
    check("K3 2分ごとの中断が24時間続いても、最初の1件と後の1時間停止が残る", () -> { Sim x = sim(); long first = x.wall; x.pause(false, 60).play(60); for (int i = 0; i < 360; i++) x.hold(60).play(180); x.hold(3600).play(60); List<String> s = x.stops(); ok(s.stream().anyMatch(t -> Math.abs(num(t, "start") - first) <= 10_000), "最初"); ok(s.stream().anyMatch(t -> num(t, "sec") >= 3500), "1時間"); ok(x.items().size() <= 200, "" + x.items().size()); });
    check("K4 人の停止の直後の短い勝手な停止も別に残る", () -> { for (int gap : new int[]{0, 5, 60}) { Sim x = sim(); x.pause(true, 600).play(gap); x.pause(false, 45).play(60); List<String> s = x.stops(); ok(s.stream().anyMatch(t -> num(t, "human") == 1 && sym(t, "paused_human") && !sym(t, "paused_auto")), gap + " 人 " + s); ok(s.stream().anyMatch(t -> num(t, "human") == 0 && sym(t, "paused_auto") && !sym(t, "paused_human")), gap + " 勝手 " + s); } });
    check("K5 人の長い停止を何度しても、勝手な停止の詳細が消えない", () -> { Sim x = sim(); x.pause(true, 300).play(60); x.pause(false, 40).play(60); for (int i = 0; i < 4; i++) x.pause(true, 400).play(60); ok(x.stops().stream().anyMatch(t -> num(t, "human") == 0), x.stops().toString()); });
    check("K6 1件の中に起きた順と回数", () -> { Sim x = sim(); x.hold(40); x.online = false; x.hold(40); x.online = true; x.page = "dialog"; x.hold(40); String it = one(x); Matcher m = Pattern.compile("\"stall\":\\[([0-9]+),([0-9]+)\\].*\"offline\":\\[([0-9]+),([0-9]+)\\].*\"dialog\":\\[([0-9]+),([0-9]+)\\]").matcher(it); ok(m.find(), it); ok(Integer.parseInt(m.group(1)) < Integer.parseInt(m.group(3)) && Integer.parseInt(m.group(3)) < Integer.parseInt(m.group(5)), it); });
    check("K7 最初と最後の状態・操作・空きメモリ・動画ID", () -> { Sim x = sim(); x.cmd = "scroll"; x.cmdSec = 8; x.ready = "1"; x.hold(40); x.ready = "3"; x.hold(40); String it = one(x); for (String k : new String[]{"\"first\":{", "\"last\":{", "\"ready\":\"1\"", "\"ready\":\"3\"", "\"mem\":260", "\"cmd\":\"scroll\"", "\"cmdSec\":8", "\"vid\":\"" + V + "\""}) ok(it.contains(k), k + " " + it); });
    check("K8 再開・開き直し・見送り・エラーが停止の1件に入る", () -> { Sim x = sim(); x.hold(40); x.b.mark("reopen", "", x.wall); x.hold(10); x.b.mark("reopen_ng", "", x.wall); x.b.mark("skip", "ad_after", x.wall); x.b.mark("load_error", "-2", x.wall); x.tick = "resume"; x.hold(10); String it = one(x); eq(1L, num(it, "reopen")); eq("ng", str(it, "result")); eq("ad_after", str(it, "why")); ok(num(it, "resume") >= 1, it); eq(-2L, num(it, "code")); });
    check("K9 再起動をまたぐ: 確定済みは残り、進行中は打ち切り", () -> { Sim x = sim(); x.hold(300); x.restart(); String it = one(x); eq("restart", str(it, "end")); ok(num(it, "sec") >= 270, it); ok(x.items().stream().anyMatch(s -> s.contains("\"type\":\"sum\"") && num(s, "starts") == 2), x.items().toString()); });
    check("K10 起動を500回繰り返しても証拠を押し出さない", () -> { Sim x = sim(); x.hold(300); for (int i = 0; i < 500; i++) x.restart(); ok(x.stops().size() >= 1 && x.items().size() <= 10, "" + x.items().size()); });
    check("K11 一度も鳴らない（watch で不動・MP3 で不動）も残る", () -> { Sim x = new Sim(); x.pos = 0; x.hold(120); one(x); Sim y = new Sim(); y.site = "mp3"; y.vid = "?"; y.ad = "?"; y.live = "?"; y.pos = 0; y.hold(120); one(y); });
    check("K12 少しずつしか進まない（25秒に0.5秒）・状態の入れ替わり・曲が替わり続ける も1件", () -> { for (int c = 0; c < 5; c++) { Sim x = sim(); for (int i = 0; i < 240; i++) { if (c == 0 && i % 5 == 0) x.pos += 0.6; if (c == 1) x.seeking = i % 2 == 0 ? "1" : "0"; if (c == 2) x.ad = i / 4 % 2 == 0 ? "1" : "0"; if (c == 3) x.vid = i % 2 == 0 ? V : V2; if (c == 4) x.pos = i % 2 == 0 ? 0 : 120; x.step(5); x.obs(); } ok(x.stops().size() == 1 && num(x.stops().get(0), "sec") >= 1000, c + " " + x.stops()); } });
    check("K13 返事が20秒ごとに遅れて不動でも残る", () -> { Sim x = sim(); for (int i = 0; i < 60; i++) { x.step(20); x.obs(); } one(x); });
    check("K14 再開の15秒周期で固まっても1件", () -> { Sim x = sim(); for (int i = 0; i < 720; i++) { x.tick = i % 3 == 2 ? "resume" : "none"; x.paused = i % 3 == 2 ? "0" : "1"; x.step(5); x.obs(); } ok(num(one(x), "resume") >= 200, one(x)); });
    check("K15 形の違う返事は返事なしと区別", () -> { Sim x = sim(); for (int i = 0; i < 20; i++) { x.step(5); x.b.onSample(null, true, true, x.now, x.wall, x.info()); } ok(sym(one(x), "badreply") && !sym(one(x), "noreply"), one(x)); });
    check("K16 確認・ログイン画面は動画の無い別サイトでも残る", () -> { for (String p : new String[]{"consent", "login", "confirm", "age"}) { Sim x = sim(); x.site = "other"; x.vid = "?"; x.media = "0"; x.page = p; x.hold(120); ok(sym(one(x), p), p); } });
    check("K17 進行中の停止も flush で残り、途中で切れても前の内容が読める", () -> { Sim x = sim(); x.hold(120); ok(x.b.flush(), "flush"); byte[] d = Files.readAllBytes(x.f.toPath()); ok(d.length > 0, "空"); for (int n = 1; n < d.length - 1; n += 7) { File g = tmp(); Files.write(g.toPath(), Arrays.copyOf(d, n)); split(new StopBook(g).toJson(x.wall)); } });
    // ---- 監査4回目: 人が直した停止を、ひとりでに戻ったと読ませない ----
    // ops＝停止中に受けた操作 {名前:[開始から何秒,回数]}。fix＝正常に戻る直前60秒以内の最後の操作。moved=1＝終わったときのサイトか動画が開始時と違う
    check("M1 MP3 切替・別の動画のキャストで直した跡が残る", () -> { for (int c = 0; c < 2; c++) { Sim x = sim(); x.hold(600); x.step(2); x.b.onCmd(c == 0 ? "preset" : "cast", x.now, x.wall); if (c == 0) { x.site = "mp3"; x.vid = "?"; x.ad = "?"; x.live = "?"; } else x.vid = V2; x.pos = 0; x.play(60); String it = one(x); eq("recovered", str(it, "end")); eq(c == 0 ? "preset" : "cast", str(it, "fix")); eq(1L, num(it, "moved")); eq(V, str(it, "vid")); ok(it.contains("\"ops\":{\"" + (c == 0 ? "preset" : "cast") + "\":[60"), it); } });
    check("M2 ひとりでに戻った停止・曲が替わって戻った停止には操作が出ない", () -> { Sim x = sim(); x.hold(120); x.play(60); String it = one(x); eq("", str(it, "fix")); ok(!it.contains("\"ops\""), it); ok(num(it, "moved") != 1, it); Sim y = sim(); y.hold(120); y.vid = V2; y.pos = 0; y.play(60); eq("", str(one(y), "fix")); eq(1L, num(one(y), "moved")); });
    check("M3 ずっと前の操作・停止の前の操作・戻った後の操作は fix にしない", () -> { Sim x = sim(); x.hold(60); x.b.onCmd("click", x.now, x.wall); x.hold(300); x.play(60); ok(one(x).contains("\"ops\":{\"click\":[") && str(one(x), "fix").isEmpty(), one(x)); Sim y = sim(); y.b.onCmd("cast", y.now, y.wall); y.play(60); y.hold(60); y.play(60); ok(!one(y).contains("\"ops\"") && str(one(y), "fix").isEmpty(), one(y)); Sim z = sim(); z.hold(120); z.play(15); z.b.onCmd("scroll", z.now, z.wall); z.play(60); eq("", str(one(z), "fix")); });
    check("M4 確定前（30秒未満）の操作も、確定すれば残る", () -> { Sim x = sim(); x.hold(15); x.b.onCmd("click", x.now, x.wall); x.hold(60); ok(one(x).contains("\"ops\":{\"click\":["), one(x)); });
    check("M5 操作の回数・許可した名前だけ・再起動後も残る・停止中でなければ何もしない", () -> { Sim x = sim(); x.b.onCmd("click", x.now, x.wall); x.play(60); eq(0, x.stops().size()); x.hold(60); for (int i = 0; i < 500; i++) x.b.onCmd("click", x.now, x.wall); x.b.onCmd("himitsu", x.now, x.wall); x.b.onCmd(null, x.now, x.wall); x.b.onCmd("autoReturn", x.now, x.wall); ok(one(x).contains("\"click\":[") && one(x).contains(",500]") && !one(x).contains("himitsu") && !one(x).contains("autoReturn"), one(x)); x.restart(); ok(one(x).contains("\"ops\":{\"click\":["), one(x)); });
    check("M6 停止中に about:blank（停止ボタン）・別ページへ移した操作も残る", () -> { Sim x = sim(); x.hold(120); x.b.onCmd("stop", x.now, x.wall); x.step(1); x.b.onBlank(x.now, x.wall); eq("left", str(one(x), "end")); eq("stop", str(one(x), "fix")); });
    check("M7 開き直しが成功したら、前の見送り理由を残さない", () -> { Sim x = sim(); x.hold(40); x.b.mark("skip", "user", x.wall); x.hold(40); x.b.mark("reopen", "", x.wall); x.play(10); x.b.mark("reopen_ok", "", x.wall); x.play(60); eq("ok", str(one(x), "result")); eq("", str(one(x), "why")); });
    check("M8 再起動が間に入っても、操作した停止と次の停止を取り違えない", () -> { Sim x = sim(); x.hold(120); x.b.onCmd("click", x.now, x.wall); x.play(120); x.hold(60); ok(x.stops().stream().filter(t -> t.contains("\"ops\"")).count() == 1, x.stops().toString()); });
    check("M9 全部の操作の種類が重なっても1件の大きさは収まる", () -> { Sim x = sim(); for (int h = 0; h < 60; h++) for (int i = 0; i < 3; i++) { x.hold(60); for (String c : new String[]{"click","key","text","scroll","scrollTo","navigate","back","forward","reload","cast","preset","stop"}) x.b.onCmd(c, x.now, x.wall); x.play(1140); } x.b.flush(); ok(x.f.length() <= 128 * 1024 && x.stops().size() >= 40, x.f.length() + " " + x.stops().size()); });
    check("M10 画面とつなぎ込み", () -> { String h3 = rd("assets/store.html"); String b3 = h3.substring(h3.indexOf("/*<stoplog>*/"), h3.indexOf("/*</stoplog>*/")); for (String w : new String[]{"it.ops", "it.fix", "it.moved"}) ok(b3.contains(w), w); ok(rd("java/org/screenlite/webkiosk/app/RemoteMusicView.java").contains(".onCmd("), "onCmd"); });

    // ---- 監査5回目: 鳴っている数秒の間に受けた操作 ----
    check("M11 途切れ途切れの最中、鳴っている間の切替も残る", () -> { Sim x = sim(); for (int i = 0; i < 40; i++) x.pause(false, 10).play(15); x.b.onCmd("preset", x.now, x.wall); x.media = "0"; x.hold(10); x.media = "1"; x.site = "mp3"; x.vid = "?"; x.ad = "?"; x.live = "?"; x.pos = 0; x.play(60); String it = one(x); eq("preset", str(it, "fix")); ok(it.contains("\"ops\":{\"preset\":["), it); });
    check("M12 停止→10秒鳴る→キャスト→読み込み20秒→別の動画", () -> { Sim x = sim(); x.hold(120); x.play(10); x.b.onCmd("cast", x.now, x.wall); x.media = "0"; x.hold(20); x.media = "1"; x.vid = V2; x.pos = 0; x.play(60); String it = one(x); eq("cast", str(it, "fix")); });
    check("M13 30秒鳴り続けて終わったら、その間の操作は入れない", () -> { Sim x = sim(); x.hold(120); x.play(10); x.b.onCmd("scroll", x.now, x.wall); x.play(60); String it = one(x); ok(!it.contains("\"ops\"") && str(it, "fix").isEmpty(), it); Sim y = sim(); y.hold(120); y.play(10); y.b.onCmd("scroll", y.now, y.wall); y.play(60); y.hold(120); ok(y.stops().stream().noneMatch(t -> t.contains("\"ops\"")), y.stops().toString()); });
    check("M14 仮置きの操作を二重に数えない・上限・再起動", () -> { Sim x = sim(); x.hold(60); x.play(10); for (int i = 0; i < 3; i++) x.b.onCmd("click", x.now, x.wall); x.hold(20); x.play(10); x.hold(20); String it = one(x); ok(it.contains("\"click\":[") && it.contains(",3]"), it); x.restart(); ok(one(x).contains(",3]"), one(x)); });

    // ---- 増えないこと ----
    check("Z1 正常再生は0件（YouTube・MP3・曲替わり・広告・切断中・裏）", () -> { for (int c = 0; c < 6; c++) { Sim x = new Sim(); if (c == 1) { x.site = "mp3"; x.vid = "?"; x.ad = "?"; x.live = "?"; } if (c == 4) x.online = false; if (c == 5) x.visible = false; for (int i = 0; i < 60; i++) { x.play(115); if (c == 2) { x.ended = "1"; x.hold(10); x.ended = "0"; x.vid = i % 2 == 0 ? V2 : V; x.pos = 0; x.hold(5); } if (c == 3) { double p = x.pos; x.ad = "1"; x.pos = 0; x.play(30); x.ad = "0"; x.pos = p; x.hold(5); } } eq(c + ":0", c + ":" + x.stops().size()); } });
    check("Z2 20秒の読み込み・短い停止・短い消音は0件", () -> { for (int c = 0; c < 3; c++) { Sim x = sim(); for (int i = 0; i < 20; i++) { if (c == 0) x.hold(20); if (c == 1) x.pause(false, 15); if (c == 2) { x.muted = "1"; x.play(20); x.muted = "0"; } x.play(120); } eq(c + ":0", c + ":" + x.stops().size()); } });
    check("Z3 トップ画面・検索は0件、停止後の空白ページで進行中は left で閉じる", () -> { Sim x = new Sim(); x.media = "0"; x.vid = "?"; x.page = "unknown"; x.hold(3600); eq(0, x.stops().size()); Sim y = sim(); y.hold(120); y.b.onBlank(y.now, y.wall); y.step(7200); eq("left", str(one(y), "end")); ok(num(one(y), "sec") <= 130, one(y)); Sim z = sim(); z.hold(120); z.media = "0"; z.vid = "?"; z.page = "unknown"; z.hold(600); eq("left", str(one(z), "end")); });
    check("Z4 48時間止まっても1件、書き込み依頼も増え続けない", () -> { Sim x = sim(); x.hold(172800); eq(1, x.stops().size()); ok(x.b.changes() < 800, "更新回数 " + x.b.changes()); });
    check("Z5 1時間の箱は最大4件・全体200件・128KB・あふれたら古い時間から捨てる", () -> { Sim x = sim(); for (int h = 0; h < 80; h++) for (int i = 0; i < 12; i++) { x.pause(i % 3 == 0, 60 + i * 5); x.play(60); } Map<Long, Integer> per = new HashMap<>(); for (String s : x.items()) { long t = s.contains("\"type\":\"sum\"") ? num(s, "hour") : num(s, "start") - num(s, "start") % 3_600_000L; per.merge(t, 1, Integer::sum); } for (int n : per.values()) ok(n <= 4, "箱 " + n); ok(x.items().size() <= 200 && x.items().size() >= 40, "" + x.items().size()); x.b.flush(); ok(x.f.length() <= 128 * 1024, "" + x.f.length()); });
    check("Z6 残すのは決めた値だけ", () -> { Sim x = sim(); x.cmd = "himitsu"; x.vid = "https://himitsu"; x.page = "himitsu"; x.hold(120); x.b.mark("skip", "himitsu", x.wall); x.b.mark("himitsu", "himitsu", x.wall); x.b.mark("load_error", "himitsu\"<b>", x.wall); x.b.flush(); String all = x.b.toJson(x.wall) + new String(Files.readAllBytes(x.f.toPath()), StandardCharsets.UTF_8); ok(!all.contains("himitsu") && !all.contains("<b>"), all); });
    check("Z7 時計が巻き戻っても例外なし・長さは実経過", () -> { Sim x = sim(); x.hold(60); x.wall -= 86_400_000L * 30; x.hold(240); x.play(60); long s = num(one(x), "sec"); ok(s >= 270 && s <= 305, one(x)); });
    check("Z8 書けなくても例外なし・add 側はファイルを待たない", () -> { File d = tmp(); d.mkdirs(); StopBook b = new StopBook(d); b.start(T0); ok(!b.flush(), "flush"); split(b.toJson(T0)); });
    check("Z9 初回読込が失敗しても、前回の記録を上書きで消さない", () -> { Sim x = sim(); x.hold(300); x.b.flush(); byte[] keep = Files.readAllBytes(x.f.toPath()); x.f.delete(); x.f.mkdirs(); StopBook n = new StopBook(x.f); n.start(x.wall + 10_000); ok(!n.flush(), "失敗を返す"); x.f.delete(); Files.write(x.f.toPath(), keep); ok(n.flush(), "再試行"); ok(split(new StopBook(x.f).toJson(x.wall)).stream().anyMatch(s -> num(s, "sec") >= 270), "消えた"); });
    check("Z10 同時に書いて読んでも壊れない", () -> { Sim x = sim(); Throwable[] er = new Throwable[1]; List<Thread> ts = new ArrayList<>(); for (int t = 0; t < 3; t++) { Thread th = new Thread(() -> { try { for (int i = 0; i < 200; i++) { x.b.flush(); split(x.b.toJson(T0)); } } catch (Throwable e) { er[0] = e; } }); ts.add(th); th.start(); } for (int i = 0; i < 100; i++) x.pause(false, 60).play(60); for (Thread t : ts) t.join(); ok(er[0] == null, "" + er[0]); });
    // ---- 1日分の乱数と正解の照合 ----
    check("F1 乱数300日: 10分以上の勝手な停止は必ず残る・その日最初の停止も残る・正解に無い停止は無い", () -> { for (int seed = 0; seed < 300; seed++) { Random r = new Random(seed); Sim x = sim(); List<long[]> truth = new ArrayList<>(); long end = T0 + 86_400_000L;
      while (x.wall < end) { x.play(60 + 5 * r.nextInt(seed % 3 == 0 ? 20 : 400)); long st = x.wall; int d = r.nextInt(8) == 0 ? 600 + 5 * r.nextInt(600) : 45 + 5 * r.nextInt(30); int k = r.nextInt(7); boolean human = k == 0;
        if (k <= 1) x.pause(human, d); else if (k == 2) { x.online = false; x.hold(d); x.online = true; } else if (k == 3) { x.seeking = "1"; x.hold(d); x.seeking = "0"; } else if (k == 4) { double p = x.pos; x.ad = "1"; x.hold(d); x.ad = "0"; x.pos = p; } else if (k == 5) x.noReply(d); else x.hold(d);
        truth.add(new long[]{st, d, human ? 1 : 0}); if (r.nextInt(40) == 0) { x.play(60); x.restart(); x.play(60); } }
      x.play(60); List<String> got = x.stops(); boolean first = true;
      for (long[] t : truth) { boolean need = t[2] == 0 && (first || t[1] >= 3600); if (t[2] == 0) first = false; if (need) ok(got.stream().anyMatch(s -> Math.abs(num(s, "start") - t[0]) <= 15_000 && Math.abs(num(s, "sec") - t[1]) <= 25 && num(s, "human") == 0), "seed " + seed + " 抜け " + Arrays.toString(t)); }
      for (long[] t : truth) if (t[2] == 0 && t[1] >= 600) { long h = t[0] - t[0] % 3_600_000L; boolean kept = got.stream().anyMatch(s -> num(s, "human") == 0 && num(s, "start") - num(s, "start") % 3_600_000L == h && num(s, "sec") >= t[1] - 25); ok(kept, "seed " + seed + " その時間の最長が無い " + Arrays.toString(t)); }
      for (String s : got) ok(truth.stream().anyMatch(t -> Math.abs(num(s, "start") - t[0]) <= 15_000), "seed " + seed + " 正解に無い " + s);
      ok(x.items().size() <= 200, "件数"); long n = 0; for (String s : x.items()) if (s.contains("\"type\":\"sum\"")) n += num(s, "n"); ok(Math.abs(n - truth.size()) <= 1, "seed " + seed + " まとめの件数 " + n + "/" + truth.size()); } });

    // ---- HTTP・画面・つなぎ込み ----
    final class Mem implements PinPairing.TokenStore { List<String> t = new ArrayList<>(); public List<String> load() { return t; } public void save(List<String> n) { t = n; } }
    final class Fr implements MusicHttp.Frames { public byte[] latestJpeg() { return null; } public String stateJson() { return "{}"; } }
    PinPairing pp = new PinPairing(new Mem(), new Random(3)); String tok = pp.pair(pp.pin(0), 0).token;
    MusicHttp h = new MusicHttp(pp, new CommandQueue(5), new Fr(), n -> null);
    Map<String, String> no = new HashMap<>(), yes = new HashMap<>(), ext = new HashMap<>(); no.put("host", "192.168.1.5:8787"); yes.putAll(no); yes.put("authorization", "Bearer " + tok); ext.putAll(yes); ext.put("host", "evil.example");
    check("H1 未接続なら503", () -> eq(503, get(h, "GET", yes).status));
    Sim hx = sim(); hx.hold(120); h.setStopBook(hx.b);
    check("H2 通行証なしは401・中身なし", () -> { MusicHttp.Response r = get(h, "GET", no); eq(401, r.status); ok(!new String(r.body).contains("stop"), "漏れ"); });
    check("H3 外部 Host は403", () -> eq(403, get(h, "GET", ext).status));
    check("H4 POST は405", () -> eq(405, get(h, "POST", yes).status));
    check("H5 通行証ありで記録・保存禁止・CORS なし", () -> { MusicHttp.Response r = get(h, "GET", yes); eq(200, r.status); ok(new String(r.body, "UTF-8").contains("\"type\":\"stop\""), "中身"); eq("no-store", r.headers.get("Cache-Control")); ok(!r.headers.containsKey("Access-Control-Allow-Origin"), "CORS"); });
    String html = rd("assets/store.html"), rmv = rd("java/org/screenlite/webkiosk/app/RemoteMusicView.java"), hub = rd("java/org/screenlite/webkiosk/app/MusicHub.kt");
    int bi = html.indexOf("/*<stoplog>*/"), bj = html.indexOf("/*</stoplog>*/"); String blk = bi > 0 && bj > bi ? html.substring(bi, bj) : "";
    check("U1 画面の文言", () -> { for (String s : new String[]{"音楽の記録", "/api/stoplog", "まだ記録はありません", "記録を読めませんでした"}) ok(html.contains(s), s); });
    check("U2 文字としてだけ出す・自動取得なし", () -> ok(blk.contains("textContent") && !blk.contains("innerHTML") && !blk.contains("insertAdjacentHTML") && !blk.contains("setInterval"), "block"));
    check("U3 全症状の日本語がある", () -> { for (String k : new String[]{"stall","paused_auto","paused_human","resume_ng","dialog","error","consent","login","confirm","age","noreply","badreply","silent","ad_wait","seek_wait","ended","offline","hidden","nomedia","unknown","recovered","ongoing","restart","left","starts"}) ok(blk.contains(k), k); });
    check("U4 つなぎ込み", () -> { for (String s : new String[]{"StopBook", "kjProbe", "StallWatch", "confirmReopen(", "onBlank(", "onNoReply("}) ok(rmv.contains(s), s); ok(hub.contains("setStopBook") && !hub.contains(".join("), "hub"); ok(!cap(rmv).contains("topBook"), "state に足していない"); ok(rmv.contains("\"autoReturn\".equals") && rmv.contains("\"checkUpdate\".equals"), "裏方の指示を除く"); });
    check("U5 古い記録方式が残っていない", () -> ok(!new File("app/src/main/java/org/screenlite/webkiosk/music/StopLog.java").exists(), "StopLog"));
    System.out.println(failed == 0 ? "ALL PASS (" + passed + ")" : failed + " FAILED / " + passed + " passed"); System.exit(failed == 0 ? 0 : 1);
  }
  static MusicHttp.Response get(MusicHttp h, String m, Map<String, String> hd) { return h.handle(new MusicHttp.Request(m, "/api/stoplog", hd, new byte[0], "192.168.1.20"), 0); }
  static String rd(String p) throws Exception { return new String(Files.readAllBytes(Paths.get("app/src/main/" + p)), "UTF-8").replace("\r\n", "\n"); }
  static String cap(String s) { int i = s.indexOf("private void capture()"), j = s.indexOf("private void apply("); return s.substring(i, j); }
}
