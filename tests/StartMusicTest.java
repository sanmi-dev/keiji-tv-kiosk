// 「起動したら音楽を流す」オン/オフ（StartMusic）・待機中の判断（Standby）・見回りの判断・/api/startmusic・店PC画面のテスト（Android 非依存）。
// 実行: kiosk_all.sh（data/*.java music/*.java と一緒にコンパイル）
import org.screenlite.webkiosk.data.AutoStart;
import org.screenlite.webkiosk.data.Standby;
import org.screenlite.webkiosk.music.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

public class StartMusicTest {
  static int failed = 0, passed = 0;
  interface Body { void run() throws Exception; }
  static void check(String l, Body b) { try { b.run(); passed++; System.out.println("PASS " + l); } catch (Throwable t) { failed++; System.out.println("FAIL " + l + " -> " + t); } }
  static void ok(boolean c, String m) { if (!c) throw new AssertionError(m); }
  static void eq(Object e, Object a) { if (!Objects.equals(e, a)) throw new AssertionError("expected=" + e + " actual=" + a); }
  static File tmp() throws Exception { return new File(Files.createTempDirectory("startmusic").toFile(), "start.txt"); }
  static MusicHttp.Response go(MusicHttp h, String m, String p, Map<String, String> hd, String b) { return h.handle(new MusicHttp.Request(m, p, hd, b.getBytes(StandardCharsets.UTF_8), "192.168.1.20"), 0); }
  static String s(MusicHttp.Response r) { return new String(r.body, StandardCharsets.UTF_8); }

  public static void main(String[] a) throws Exception {
    // ---- 設定の保存 ----
    check("M1 初めはオン（今までと同じ）", () -> { StartMusic m = new StartMusic(tmp()); m.load(); ok(m.isOn(), "初期"); });
    check("M2 ファイルが無い・読む前もオン", () -> ok(new StartMusic(tmp()).isOn(), "読む前"));
    check("M3 オフを保存したら true、再起動後もオフ", () -> { File f = tmp(); StartMusic m = new StartMusic(f); m.load(); ok(m.setSaved(false), "保存"); ok(!m.isOn(), "その場"); StartMusic n = new StartMusic(f); n.load(); ok(!n.isOn(), "再起動後"); });
    check("M4 オフ→オンに戻しても残る", () -> { File f = tmp(); StartMusic m = new StartMusic(f); m.load(); m.setSaved(false); ok(m.setSaved(true), "保存"); StartMusic n = new StartMusic(f); n.load(); ok(n.isOn(), "オンが残る"); });
    check("M5 壊れた・知らない中身はオン扱い・例外なし", () -> { for (String c : new String[]{"", "x", "start=", "start=2", "\u0000\u0001", "start=offx"}) { File f = tmp(); Files.write(f.toPath(), c.getBytes(StandardCharsets.UTF_8)); StartMusic m = new StartMusic(f); m.load(); ok(m.isOn(), "中身=" + c); } });
    check("M6 書けない場所では false を返し、値は変わらない", () -> { File d = tmp(); d.mkdirs(); StartMusic m = new StartMusic(d); m.load(); ok(!m.setSaved(false), "失敗を返す"); ok(m.isOn(), "変わった"); });
    check("M7 同時に切り替えても、今の値と保存が一致", () -> { for (int k = 0; k < 20; k++) { File f = tmp(); StartMusic m = new StartMusic(f); m.load(); Thread[] t = new Thread[4]; for (int i = 0; i < 4; i++) { boolean on = i % 2 == 0; t[i] = new Thread(() -> m.setSaved(on)); t[i].start(); } for (Thread q : t) q.join(); StartMusic n = new StartMusic(f); n.load(); eq(m.isOn(), n.isOn()); } });

    // ---- 起動時に開くページ ----
    check("U1 オンならテレビ内MP3、オフなら空白", () -> { eq("http://127.0.0.1:8787/mp3", StartMusic.startUrl(true, 8787)); eq("about:blank", StartMusic.startUrl(false, 8787)); eq("http://127.0.0.1:9000/mp3", StartMusic.startUrl(true, 9000)); });

    // ---- 待機（画面オフ）中の判断 ----
    check("S1 起きているときは休んでいない", () -> ok(!new Standby().isAsleep(), "初期"));
    check("S2 画面が消えたら休む・鳴っていたなら点いたら続きを鳴らす", () -> { Standby s = new Standby(); s.screenOff(true); ok(s.isAsleep(), "休む"); ok(s.screenOn(), "続き"); ok(!s.isAsleep(), "起きた"); });
    check("S3 止まっていたなら点いても鳴らさない", () -> { Standby s = new Standby(); s.screenOff(false); ok(!s.screenOn(), "鳴らした"); });
    check("S4 画面オフが2回来ても、最初の「鳴っていたか」を覚えている", () -> { Standby s = new Standby(); s.screenOff(true); s.screenOff(false); ok(s.screenOn(), "上書きされた"); });
    check("S5 画面オフ無しの画面オンでは鳴らさない・2回目のオンも鳴らさない", () -> { Standby s = new Standby(); ok(!s.screenOn(), "1"); s.screenOff(true); ok(s.screenOn(), "2"); ok(!s.screenOn(), "3"); });

    // ---- 見回り（掲示を前に戻す）: 画面が消えている間はしない ----
    check("P1 画面が消えていたら前に戻さない", () -> { ok(!AutoStart.shouldPatrolReturnAwake(true, false, false, 100, 0), "消灯中"); ok(AutoStart.shouldPatrolReturnAwake(true, false, true, 100, 0), "点灯中"); ok(!AutoStart.shouldPatrolReturnAwake(false, false, true, 100, 0), "設定オフ"); ok(!AutoStart.shouldPatrolReturnAwake(true, true, true, 100, 0), "見えている"); ok(!AutoStart.shouldPatrolReturnAwake(true, false, true, 100, 200), "設定画面中"); });

    // ---- /api/startmusic ----
    final class Mem implements PinPairing.TokenStore { List<String> t = new ArrayList<>(); public List<String> load() { return t; } public void save(List<String> n) { t = n; } }
    final class Fr implements MusicHttp.Frames { public byte[] latestJpeg() { return null; } public String stateJson() { return "{}"; } }
    PinPairing pp = new PinPairing(new Mem(), new Random(3)); String tok = pp.pair(pp.pin(0), 0).token;
    MusicHttp h = new MusicHttp(pp, new CommandQueue(5), new Fr(), n -> null);
    Map<String, String> no = new HashMap<>(), yes = new HashMap<>(), ext = new HashMap<>(); no.put("host", "192.168.1.5:8787"); yes.putAll(no); yes.put("authorization", "Bearer " + tok); ext.putAll(yes); ext.put("host", "evil.example");
    check("W1 未接続は503", () -> { eq(503, go(h, "GET", "/api/startmusic", yes, "").status); eq(503, go(h, "POST", "/api/startmusic", yes, "value=off").status); });
    File wf = tmp(); StartMusic sm = new StartMusic(wf); sm.load(); h.setStartMusic(sm);
    check("W2 通行証なし401・外部403・方法違い405", () -> { eq(401, go(h, "GET", "/api/startmusic", no, "").status); eq(401, go(h, "POST", "/api/startmusic", no, "value=off").status); ok(sm.isOn(), "切り替わった"); eq(403, go(h, "POST", "/api/startmusic", ext, "value=off").status); eq(405, go(h, "PUT", "/api/startmusic", yes, "").status); });
    check("W3 GET は今の値", () -> { MusicHttp.Response r = go(h, "GET", "/api/startmusic", yes, ""); eq(200, r.status); ok(s(r).contains("\"start\":\"on\""), s(r)); });
    check("W4 オフ・オン・それ以外は400", () -> { MusicHttp.Response r = go(h, "POST", "/api/startmusic", yes, "value=off"); eq(200, r.status); ok(s(r).contains("\"start\":\"off\""), s(r)); ok(!sm.isOn(), "off"); StartMusic n = new StartMusic(wf); n.load(); ok(!n.isOn(), "保存されていない"); for (String v : new String[]{"", "value=", "value=1", "value=ON", "x=on"}) eq(400, go(h, "POST", "/api/startmusic", yes, v).status); ok(!sm.isOn(), "変わった"); eq(200, go(h, "POST", "/api/startmusic", yes, "value=on").status); ok(sm.isOn(), "on"); });
    check("W5 保存できなければ500で、今の値を返す", () -> { File d = tmp(); d.mkdirs(); MusicHttp g = new MusicHttp(pp, new CommandQueue(5), new Fr(), n -> null); StartMusic b = new StartMusic(d); b.load(); g.setStartMusic(b); MusicHttp.Response z = go(g, "POST", "/api/startmusic", yes, "value=off"); eq(500, z.status); ok(s(z).contains("\"start\":\"on\""), s(z)); });

    // ---- 店PC画面 ----
    String html = new String(Files.readAllBytes(Paths.get("app/src/main/assets/store.html")), StandardCharsets.UTF_8);
    check("V1 画面に切替がある", () -> { int i = html.indexOf("/*<startmusic>*/"), j = html.indexOf("/*</startmusic>*/"); ok(i > 0 && j > i, "目印"); String b = html.substring(i, j); ok(b.contains("/api/startmusic"), "api"); ok(!b.contains("innerHTML") && !b.contains("setInterval"), "block"); ok(html.contains("起動したら音楽を流す"), "文言"); });

    System.out.println("StartMusicTest: " + passed + " passed, " + failed + " failed");
    System.exit(failed == 0 ? 0 : 1);
  }
}
