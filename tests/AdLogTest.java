// 広告の記録 AdLog と、スキップのオン/オフ・/api/adlog・/api/skipad のテスト（Android 非依存）。
// 1件＝1回の広告区間（ad=1 の始まりから ad=0 まで。? は中立）。最大100件。値は数値と決めた語だけ。
// item: {start, sec, end: main|left|gap|ongoing, skip: none|off|pressed|ng, presses, back, loop, still}
//  back＝広告の終わりから本編の位置が0.5秒以上進むまでの秒（60秒待っても進まなければ -1、測定中 -2、途中で測れなくなった〔移動・空白・人の停止・終了〕-3、続けて次の広告 -4） loop＝広告中と back の間に見張りが再生をかけ直した回数 still＝広告の位置が動かなかった秒の合計
import org.screenlite.webkiosk.music.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

public class AdLogTest {
  static int failed = 0, passed = 0;
  interface Body { void run() throws Exception; }
  static void check(String l, Body b) { try { b.run(); passed++; System.out.println("PASS " + l); } catch (Throwable t) { failed++; System.out.println("FAIL " + l + " -> " + t); } }
  static void ok(boolean c, String m) { if (!c) throw new AssertionError(m); }
  static void eq(Object e, Object a) { if (!Objects.equals(e, a)) throw new AssertionError("expected=" + e + " actual=" + a); }
  static File tmp() throws Exception { return new File(Files.createTempDirectory("adlog").toFile(), "ad.txt"); }
  static class Sim {
    final File f; AdLog l; long now = 1_000_000, wall = 1_796_000_000_000L; double pos = 100; String ad = "0", tick = "none", skip = "none", site = "yt", paused = "0", ended = "0", intent = "0";
    Sim() throws Exception { f = tmp(); l = new AdLog(f); }
    void obs() { now += 5000; wall += 5000; l.onSample(StallWatch.Sample.parse(String.join("|", "v1", tick, "ok", "1", paused, ended, "0", "" + pos, "3000", "4", "2", "?", "0", "1", ad, site, "RY11iULaX7E", "?", "?", intent, "0")), skip, now, wall); }
    Sim play(int s) { for (int i = 0; i < s / 5; i++) { pos += 5; obs(); } return this; }
    Sim hold(int s) { for (int i = 0; i < s / 5; i++) obs(); return this; }
    Sim ad(int s, boolean move) { double p = pos; ad = "1"; pos = 0; for (int i = 0; i < s / 5; i++) { if (move) pos += 5; obs(); } ad = "0"; pos = p; return this; }
    String js() { return l.toJson(); }
    List<String> items() { List<String> r = new ArrayList<>(); Matcher m = Pattern.compile("\\{[^{}]*\"start\"[^{}]*\\}").matcher(js()); while (m.find()) r.add(m.group()); return r; }
    String one() { eq(1, items().size()); return items().get(0); }
  }
  static long n(String s, String k) { Matcher m = Pattern.compile("\"" + k + "\":(-?[0-9]+)").matcher(s); return m.find() ? Long.parseLong(m.group(1)) : -99; }
  static String s(String t, String k) { Matcher m = Pattern.compile("\"" + k + "\":\"([^\"]*)\"").matcher(t); return m.find() ? m.group(1) : ""; }

  public static void main(String[] a) throws Exception {
    check("D1 広告なしなら0件", () -> eq(0, new Sim().play(600).items().size()));
    check("D2 広告1回: 長さと本編に戻るまで", () -> { String t = new Sim().play(60).ad(30, true).play(60).one(); eq("main", s(t, "end")); ok(n(t, "sec") >= 25 && n(t, "sec") <= 35, t); ok(n(t, "back") >= 0 && n(t, "back") <= 10, t); eq(0L, n(t, "still")); });
    check("D3 短い広告（1回の観測）も残る", () -> eq(1, new Sim().play(60).ad(5, true).play(60).items().size()));
    check("D4 広告のまま固まった秒数", () -> { String t = new Sim().play(60).ad(60, false).play(60).one(); ok(n(t, "still") >= 50 && n(t, "still") <= 65, t); });
    check("D5 広告のあと本編が始まらない", () -> { Sim x = new Sim().play(60).ad(30, true); x.hold(40); eq(-2L, n(x.one(), "back")); x.hold(60); eq(-1L, n(x.one(), "back")); });
    check("D6 戻るまで40秒かかった", () -> { String t = new Sim().play(60).ad(30, true).hold(40).play(60).one(); ok(n(t, "back") >= 35 && n(t, "back") <= 50, t); });
    check("D7 スキップ: 押した/効かない/オフ", () -> { for (String k : new String[]{"pressed", "ng", "off"}) { Sim x = new Sim().play(60); x.ad = "1"; x.skip = "wait"; x.pos = 0; x.obs(); x.skip = k.equals("ng") ? "pressed" : k; x.obs(); if (k.equals("ng")) { x.skip = "ng"; x.obs(); } x.ad = "0"; x.skip = "none"; x.pos = 160; x.play(30); String t = x.one(); eq(k, s(t, "skip")); eq(k.equals("off") ? 0L : 1L, n(t, "presses")); } });
    check("D8 押したその回に広告が終わっていても、その広告の1件に残る", () -> { Sim x = new Sim().play(60); x.ad = "1"; x.skip = "wait"; x.pos = 0; x.obs(); x.ad = "0"; x.skip = "pressed"; x.pos = 160; x.obs(); x.skip = "none"; x.play(30); String t = x.one(); eq("pressed", s(t, "skip")); eq(1L, n(t, "presses")); });
    check("D9 最初の観測で押して終わっても1件残る", () -> { Sim x = new Sim().play(60); x.skip = "pressed"; x.obs(); x.skip = "none"; x.play(30); eq("pressed", s(x.one(), "skip")); });
    check("D10 見張りの再生かけ直しを数える", () -> { Sim x = new Sim().play(60); x.ad = "1"; x.pos = 0; x.tick = "resume"; x.obs(); x.tick = "none"; x.obs(); x.tick = "replay"; x.obs(); x.tick = "none"; x.ad = "0"; x.pos = 160; x.play(30); eq(2L, n(x.one(), "loop")); });
    check("D11 ? は中立（区間を切らない）", () -> { Sim x = new Sim().play(60); x.ad = "1"; x.pos = 0; x.obs(); x.ad = "?"; x.obs(); x.ad = "1"; x.obs(); x.ad = "0"; x.pos = 160; x.play(30); eq(1, x.items().size()); });
    check("D12 ページ移動・見張りの空白で閉じる", () -> { Sim x = new Sim().play(60); x.ad = "1"; x.obs(); x.l.onBlank(x.now, x.wall); eq("left", s(x.one(), "end")); Sim y = new Sim().play(60); y.ad = "1"; y.obs(); y.now += 120000; y.wall += 120000; y.ad = "0"; y.obs(); eq("gap", s(y.one(), "end")); });
    check("D13 進行中は ongoing で一番上", () -> { Sim x = new Sim().play(60).ad(10, true).play(60); x.ad = "1"; x.obs(); eq("ongoing", s(x.items().get(0), "end")); eq(2, x.items().size()); });
    check("D14 最大100件・古い順に捨てる・再起動後も残る", () -> { Sim x = new Sim(); for (int i = 0; i < 150; i++) x.play(20).ad(10, true); x.play(60); ok(x.l.flush(), "flush"); AdLog l = new AdLog(x.f); eq(100, l.toJson().split("\"start\"", -1).length - 1); ok(x.f.length() < 32 * 1024, "" + x.f.length()); });
    check("D15 YouTube 以外は数えない", () -> { Sim x = new Sim(); x.site = "other"; x.ad(60, true).play(60); eq(0, x.items().size()); });
    check("D16 null・形違い・未知の語でも落ちず、値も残さない", () -> { Sim x = new Sim(); x.l.onSample(null, null, 1, 1); x.skip = "himitsu"; x.tick = "himitsu"; x.play(20).ad(20, true).play(60); ok(!x.js().contains("himitsu"), x.js()); });
    check("D17 壊れたファイル・書けない場所でも例外なし・オフになる", () -> { Sim x = new Sim().play(20).ad(20, true).play(60); x.l.setEnabled(true); x.l.flush(); byte[] b = Files.readAllBytes(x.f.toPath()); for (int i = 0; i < b.length; i += 3) { File g = tmp(); Files.write(g.toPath(), Arrays.copyOf(b, i)); new AdLog(g).toJson(); } File g = tmp(); Files.write(g.toPath(), "enabled=1\n".getBytes()); AdLog bad = new AdLog(g); bad.load(); ok(!bad.isEnabled(), "検査値の無い行でオンにならない"); File d = tmp(); d.mkdirs(); AdLog w = new AdLog(d); ok(!w.flush(), "flush"); ok(!w.isEnabled(), "オフ"); });
    check("D18 初めはオフ・オンは再起動後も残る・読む前はオフ", () -> { File f = tmp(); AdLog l = new AdLog(f); ok(!l.isEnabled(), "初期"); l.setEnabled(true); ok(l.isEnabled(), "オン"); ok(l.flush(), "flush"); AdLog n = new AdLog(f); ok(!n.isEnabled(), "読む前"); n.load(); ok(n.isEnabled(), "読んだ後"); n.setEnabled(false); n.flush(); AdLog o = new AdLog(f); o.load(); ok(!o.isEnabled(), "オフも残る"); });
    check("D19 読み込みより先にした切替を、読み込みが上書きしない", () -> { File f = tmp(); AdLog l = new AdLog(f); l.setEnabled(true); l.flush(); AdLog n = new AdLog(f); n.setEnabled(false); n.load(); ok(!n.isEnabled(), "上書きされた"); });
    check("D20 同時に書いて読んでも壊れない", () -> { Sim x = new Sim(); Throwable[] e = new Throwable[1]; Thread t = new Thread(() -> { try { for (int i = 0; i < 300; i++) { x.l.flush(); x.l.toJson(); } } catch (Throwable q) { e[0] = q; } }); t.start(); for (int i = 0; i < 300; i++) x.play(10).ad(10, true); t.join(); ok(e[0] == null, "" + e[0]); });

    // ---- 監査で見つかった穴（2026-12-01）: 保存できてから成功・読み違え ----
    check("E1 保存できてから true: オンもオフも、直後の電源断で変わらない", () -> { File f = tmp(); AdLog l = new AdLog(f); ok(l.setEnabledSaved(true), "オン"); AdLog b = new AdLog(f); b.load(); ok(b.isEnabled(), "オンが残る"); ok(b.setEnabledSaved(false), "オフ"); AdLog c = new AdLog(f); c.load(); ok(!c.isEnabled(), "オフが残る"); });
    check("E2 オンの保存に失敗したら false で、オフのまま（後の flush でもオンにならない）", () -> { File f = tmp(); File t = block(f); AdLog l = new AdLog(f); ok(!l.setEnabledSaved(true), "失敗を返す"); ok(!l.isEnabled(), "オンになった"); unblock(t); l.flush(); AdLog b = new AdLog(f); b.load(); ok(!b.isEnabled(), "後からオンになった"); });
    check("E3 オフの保存に失敗したら false、その場ではオフ、再試行でオフが残る", () -> { File f = tmp(); AdLog l = new AdLog(f); l.setEnabledSaved(true); File t = block(f); ok(!l.setEnabledSaved(false), "失敗を返す"); ok(!l.isEnabled(), "その場でオフ"); unblock(t); ok(l.flush(), "再試行"); AdLog b = new AdLog(f); b.load(); ok(!b.isEnabled(), "再起動でオン"); });
    check("E4 読み込みに失敗している間の切替も、成功と言わない", () -> { File d = tmp(); d.mkdirs(); AdLog l = new AdLog(d); ok(!l.setEnabledSaved(true) && !l.isEnabled(), "オン"); ok(!l.setEnabledSaved(false) && !l.isEnabled(), "オフ"); });
    check("E5 切替の保存で広告の記録が消えない", () -> { Sim x = new Sim().play(20).ad(20, true).play(60); x.l.setEnabledSaved(true); AdLog b = new AdLog(x.f); ok(b.toJson().contains("\"start\""), "消えた"); });
    check("E6 同時に切り替えても、最後に成功した値と保存が一致", () -> { for (int k = 0; k < 20; k++) { File f = tmp(); AdLog l = new AdLog(f); Thread[] t = new Thread[4]; for (int i = 0; i < 4; i++) { boolean on = i % 2 == 0; t[i] = new Thread(() -> l.setEnabledSaved(on)); t[i].start(); } for (Thread q : t) q.join(); AdLog b = new AdLog(f); b.load(); eq(l.isEnabled(), b.isEnabled()); } });
    check("E7 back: 移動・空白・人の停止・終了は -3、60秒待ったものだけ -1", () -> { for (int c = 0; c < 4; c++) { Sim x = new Sim().play(60).ad(30, true); x.hold(10); if (c == 0) x.l.onBlank(x.now, x.wall); if (c == 1) { x.now += 120000; x.wall += 120000; x.obs(); } if (c == 2) { x.paused = "1"; x.intent = "1"; x.hold(120); } if (c == 3) { x.ended = "1"; x.hold(120); } eq(c + ":-3", c + ":" + n(x.one(), "back")); } Sim y = new Sim().play(60).ad(30, true); y.paused = "1"; y.hold(100); eq(-1L, n(y.one(), "back")); });
    check("E8 続けて次の広告: 1本目は -4、次の広告の時間を待ち時間に数えない", () -> { Sim x = new Sim().play(60).ad(10, true); x.hold(5); x.ad(65, true).play(60); List<String> l = x.items(); eq(2, l.size()); eq(-4L, n(l.get(1), "back")); ok(n(l.get(0), "back") >= 0 && n(l.get(0), "back") <= 10, l.get(0)); });
    check("E9 still に人の一時停止を入れない・勝手な停止は入れる", () -> { for (String h : new String[]{"1", "0"}) { Sim x = new Sim().play(60); x.ad = "1"; x.pos = 0; x.hold(10); x.paused = "1"; x.intent = h; x.hold(120); x.paused = "0"; x.intent = "0"; x.ad = "0"; x.pos = 160; x.play(60); long t = n(x.one(), "still"); ok(h.equals("1") ? t <= 15 : t >= 115, h + " " + t); } });
    check("E10 新しい back の値も再起動後に残る", () -> { Sim x = new Sim().play(60).ad(30, true); x.hold(10); x.l.onBlank(x.now, x.wall); x.l.flush(); ok(new AdLog(x.f).toJson().contains("\"back\":-3"), x.js()); });

    final class Mem implements PinPairing.TokenStore { List<String> t = new ArrayList<>(); public List<String> load() { return t; } public void save(List<String> n) { t = n; } }
    final class Fr implements MusicHttp.Frames { public byte[] latestJpeg() { return null; } public String stateJson() { return "{}"; } }
    PinPairing pp = new PinPairing(new Mem(), new Random(3)); String tok = pp.pair(pp.pin(0), 0).token;
    MusicHttp h = new MusicHttp(pp, new CommandQueue(5), new Fr(), n -> null);
    Map<String, String> no = new HashMap<>(), yes = new HashMap<>(), ext = new HashMap<>(); no.put("host", "192.168.1.5:8787"); yes.putAll(no); yes.put("authorization", "Bearer " + tok); ext.putAll(yes); ext.put("host", "evil.example");
    check("W1 未接続は503", () -> { eq(503, go(h, "GET", "/api/adlog", yes, "").status); eq(503, go(h, "POST", "/api/skipad", yes, "value=on").status); });
    AdLog l = new Sim().play(20).ad(20, true).play(60).l; h.setAdLog(l);
    check("W2 通行証なし401・外部403・方法違い405", () -> { eq(401, go(h, "GET", "/api/adlog", no, "").status); eq(401, go(h, "POST", "/api/skipad", no, "value=on").status); ok(!l.isEnabled(), "切り替わった"); eq(403, go(h, "POST", "/api/skipad", ext, "value=on").status); eq(405, go(h, "POST", "/api/adlog", yes, "").status); eq(405, go(h, "GET", "/api/skipad", yes, "").status); });
    check("W3 記録と今の設定が読める", () -> { String j = new String(go(h, "GET", "/api/adlog", yes, "").body, "UTF-8"); ok(j.contains("\"skip\":\"off\"") && j.contains("\"items\":[{"), j); });
    check("W4 オン・オフ・それ以外は400", () -> { eq(200, go(h, "POST", "/api/skipad", yes, "value=on").status); ok(l.isEnabled(), "on"); for (String v : new String[]{"", "value=", "value=1", "value=ON", "value=on%20", "x=on"}) eq(400, go(h, "POST", "/api/skipad", yes, v).status); ok(l.isEnabled(), "変わった"); eq(200, go(h, "POST", "/api/skipad", yes, "value=off").status); ok(!l.isEnabled(), "off"); });
    check("W5 保存できなければ500で、今の値を返す", () -> { File d = tmp(); d.mkdirs(); MusicHttp g = new MusicHttp(pp, new CommandQueue(5), new Fr(), n -> null); g.setAdLog(new AdLog(d)); for (String q : new String[]{"on", "off"}) { MusicHttp.Response z = go(g, "POST", "/api/skipad", yes, "value=" + q); eq(500, z.status); ok(new String(z.body, "UTF-8").contains("\"skip\":\"off\""), new String(z.body, "UTF-8")); } });
    String html = rd("assets/store.html"), v = rd("java/org/screenlite/webkiosk/app/RemoteMusicView.java"), hub = rd("java/org/screenlite/webkiosk/app/MusicHub.kt");
    check("V1 画面: 切替・記録・文字としてだけ出す・自動取得なし", () -> { int i = html.indexOf("/*<adlog>*/"), j = html.indexOf("/*</adlog>*/"); ok(i > 0 && j > i, "目印"); String b = html.substring(i, j); for (String k : new String[]{"/api/adlog", "/api/skipad", "textContent", "back", "still", "presses", "loop", "まだ広告の記録はありません", "広告の記録を読めませんでした"}) ok(b.contains(k), k); ok(!b.contains("innerHTML") && !b.contains("insertAdjacentHTML") && !b.contains("setInterval"), "block"); ok(html.contains("スキップボタンが出たら押す"), "文言"); });
    check("V4 画面: 失敗時は不明にして読み直す・back の言い分け", () -> { String b = html.substring(html.indexOf("/*<adlog>*/"), html.indexOf("/*</adlog>*/")); for (String k : new String[]{"60秒たっても戻らない", "途中で測れなくなった", "続けて次の広告", "今の設定を確かめています", "今の設定を確かめられません"}) ok(b.contains(k), k); ok(!b.contains("戻りを確認できず"), "旧文言"); });
    check("V2 つなぎ込み", () -> { for (String k : new String[]{"kjSkipTick", "skip-ad.js", "AdLog", "isEnabled()"}) ok(v.contains(k), k); ok(hub.contains("setAdLog"), "hub"); });
    check("V3 既存の見張り・判定・capture/apply に手を入れていない", () -> { String B = "C:/Users/sanmi/claude-tmp/kiosk_round5_main/"; for (String p : new String[]{"assets/loop-watch.js", "java/org/screenlite/webkiosk/music/StallWatch.java", "java/org/screenlite/webkiosk/music/CommandQueue.java"}) eq(new String(Files.readAllBytes(Paths.get(B + p)), "UTF-8").replace("\r\n", "\n"), rd(p)); });
    System.out.println(failed == 0 ? "ALL PASS (" + passed + ")" : failed + " FAILED / " + passed + " passed"); System.exit(failed == 0 ? 0 : 1);
  }
  static MusicHttp.Response go(MusicHttp h, String m, String p, Map<String, String> hd, String b) { return h.handle(new MusicHttp.Request(m, p, hd, b.getBytes(StandardCharsets.UTF_8), "192.168.1.20"), 0); }
  /** 一時ファイルの場所をふさぎ、書けなくする。 */
  static File block(File f) throws Exception { File t = new File(f.getPath() + ".tmp"); t.mkdirs(); new File(t, "x").createNewFile(); return t; }
  static void unblock(File t) { new File(t, "x").delete(); t.delete(); }
  static String rd(String p) throws Exception { return new String(Files.readAllBytes(Paths.get("app/src/main/" + p)), "UTF-8").replace("\r\n", "\n"); }
}
