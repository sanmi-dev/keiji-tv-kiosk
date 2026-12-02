// テレビ本体情報の報告（mode=tvinfo）の純粋部分のテスト。Android に依存しない。
// 実行: bash C:/Users/sanmi/claude-tmp/kt-test.sh TvInfoTest app/src/main/java/org/screenlite/webkiosk/music/TvInfo.java
import org.screenlite.webkiosk.music.TvInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class TvInfoTest {
  static int failed = 0, passed = 0;
  static void eq(String label, Object e, Object a) {
    if (Objects.equals(e, a)) { passed++; System.out.println("PASS " + label); }
    else { failed++; System.out.println("FAIL " + label + " expected=" + e + " actual=" + a); }
  }
  static void ok(String label, boolean c) { eq(label, true, c); }
  static String hmac(byte[] key, String msg) throws Exception {
    Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key, "HmacSHA256"));
    StringBuilder sb = new StringBuilder();
    for (byte x : mac.doFinal(msg.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", x & 0xff));
    return sb.toString();
  }
  static final long MB = 1024L * 1024L;
  static TvInfo sample() {
    return new TvInfo("Sony", "BRAVIA 4K", "12", 31, new String[] {"arm64-v8a", "armeabi-v7a"}, 2048 * MB, 900 * MB, 4096 * MB);
  }
  public static void main(String[] a) throws Exception {
    byte[] key = new byte[32]; java.util.Arrays.fill(key, (byte) 7);
    String fixed = "tvinfo|002|devABCDEFGHIJKLMNOP|1763190000000|Sony|BRAVIA 4K|12|31|arm64-v8a,armeabi-v7a|2048|900|4096";
    eq("署名文字列は本部テスト T2 と同じ", fixed, sample().message("002", "devABCDEFGHIJKLMNOP", 1763190000000L));
    eq("署名は HMAC-SHA256", hmac(key, fixed), sample().sign(key, "002", "devABCDEFGHIJKLMNOP", 1763190000000L));
    eq("送信本文", "mode=tvinfo&store=002&device=devABCDEFGHIJKLMNOP&ts=1763190000000&mk=Sony&md=BRAVIA+4K&av=12&sdk=31&abi=arm64-v8a%2Carmeabi-v7a&rt=2048&ra=900&sa=4096&sig=ab",
        sample().formBody("002", "devABCDEFGHIJKLMNOP", 1763190000000L, "ab"));

    eq("区切り文字や日本語は _ にする", "A_B___", TvInfo.cleanText("A|Bテレビ", 32));
    eq("HTML 記号も _", "_b_", TvInfo.cleanText("<b>", 32));
    eq("使える記号は残す", "M-1 (v2.0)/a_b+c", TvInfo.cleanText("M-1 (v2.0)/a_b+c", 64));
    eq("前後の空白を消す", "ABC", TvInfo.cleanText("  ABC  ", 32));
    eq("切った後の末尾空白も消す", "ABC", TvInfo.cleanText("ABC DEF", 4));
    eq("上限で切る", 64, TvInfo.cleanText("x".repeat(100), 64).length());
    eq("null は空", "", TvInfo.cleanText(null, 32));
    eq("サロゲートペアも安全な文字になる", "__", TvInfo.cleanText("😀", 32));

    eq("MB へ切り捨て", "1", TvInfo.mb(MB + MB - 1));
    eq("0 は 0", "0", TvInfo.mb(0));
    eq("負数は不明", "", TvInfo.mb(-1));
    eq("8桁を超える値は不明", "", TvInfo.mb(100_000_000L * MB));

    TvInfo bad = new TvInfo(null, "A|B", null, 0, null, -1, -1, -1);
    eq("取得失敗は空のまま送れる", "tvinfo|002|d|5||A_B||||||", bad.message("002", "d", 5));
    TvInfo abi = new TvInfo("M", "N", "1", 1000, new String[] {"ARM|x", null, "arm64-v8a", "x86", "x86_64", "armeabi-v7a", "armeabi", "mips", "mips64", "riscv64"}, 0, 0, 0);
    String m = abi.message("s", "d", 1);
    String abiField = m.split("\\|", -1)[8];
    ok("CPU は小文字英数と _ - だけ・48字以内", abiField.matches("[a-z0-9_,-]{0,48}") && !abiField.contains("ARM"));
    ok("途中で切れた CPU 名を残さない", abiField.isEmpty() || java.util.Arrays.asList("arm64-v8a","x86","x86_64","armeabi-v7a","armeabi","mips","mips64","riscv64").containsAll(java.util.Arrays.asList(abiField.split(","))));
    eq("範囲外の SDK は不明", "", m.split("\\|", -1)[7]);

    String hub = new String(Files.readAllBytes(Paths.get("app/src/main/java/org/screenlite/webkiosk/app/MusicHub.kt")), StandardCharsets.UTF_8);
    int r = hub.indexOf("private fun registerOnce()"), rEnd = hub.indexOf("private fun reportInfoOnce()");
    ok("MusicHub に本体情報の送信がある", rEnd > 0);
    ok("既存の登録処理に本体情報を混ぜない", r > 0 && !(rEnd > r ? hub.substring(r, rEnd) : hub.substring(r)).contains("TvInfo"));
    ok("本体情報は1時間ごとの別スケジュール", hub.matches("(?s).*scheduleWithFixedDelay\\(\\{ reportInfoOnce\\(\\) \\}, \\d+, 3600, TimeUnit\\.SECONDS\\).*"));
    if (rEnd > 0) {
      String body = hub.substring(rEnd);
      ok("例外も Error も外へ投げない", body.contains("catch (t: Throwable)"));
      for (String no : new String[] {"getUrl", "DEVICE_NAME", "ANDROID_ID", "SERIAL", "getSerial", "MacAddress", "hardwareAddress"})
        ok("送らない情報を読まない: " + no, !body.contains(no));
    }
    System.out.println(failed == 0 ? "ALL PASS (" + passed + ")" : failed + " FAILED / " + passed + " passed");
    if (failed > 0) System.exit(1);
  }
}
