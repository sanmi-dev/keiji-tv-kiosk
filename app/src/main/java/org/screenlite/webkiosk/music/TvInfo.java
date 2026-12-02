package org.screenlite.webkiosk.music;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
/** 本部GASへ送るテレビ本体情報（mode=tvinfo）の本文と署名。取得できない項目は空文字で送る。 */
public final class TvInfo {
    private static final long MB = 1024L * 1024L;
    private static final long MAX_MB = 99_999_999L;
    private static final int MAX_ABI = 48;
    private static final Pattern ABI = Pattern.compile("[a-z0-9_-]+");

    private final String mk, md, av, sdk, abi, rt, ra, sa;

    public TvInfo(String maker, String model, String android, int sdkInt, String[] abis, long totalMem, long availMem, long storageAvail) {
        mk = cleanText(maker, 32);
        md = cleanText(model, 64);
        av = cleanText(android, 16);
        sdk = sdkInt >= 1 && sdkInt <= 999 ? String.valueOf(sdkInt) : "";
        abi = cleanAbis(abis);
        rt = mb(totalMem);
        ra = mb(availMem);
        sa = mb(storageAvail);
    }

    /** 使える文字以外を _ にし、前後の空白を除いて上限で切る。 */
    public static String cleanText(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length() && sb.length() < max; i++) {
            char c = t.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || " ._+()/-".indexOf(c) >= 0;
            sb.append(ok ? c : '_');
        }
        return sb.toString().trim();
    }

    /** バイト数を MB（切り捨て）の文字列にする。負数や8桁を超える値は不明（空）。 */
    public static String mb(long bytes) {
        if (bytes < 0) return "";
        long v = bytes / MB;
        return v > MAX_MB ? "" : String.valueOf(v);
    }

    /** 形式に合う CPU 名だけを、途中で切らずに上限まで並べる。 */
    private static String cleanAbis(String[] abis) {
        if (abis == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String a : abis) {
            if (a == null || !ABI.matcher(a).matches()) continue;
            int next = sb.length() + (sb.length() > 0 ? 1 : 0) + a.length();
            if (next > MAX_ABI) break;
            if (sb.length() > 0) sb.append(',');
            sb.append(a);
        }
        return sb.toString();
    }

    public String message(String store, String deviceId, long ts) {
        return "tvinfo|" + store + "|" + deviceId + "|" + ts + "|" + mk + "|" + md + "|" + av + "|" + sdk + "|" + abi + "|" + rt + "|" + ra + "|" + sa;
    }

    public String sign(byte[] key, String store, String deviceId, long ts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] d = mac.doFinal(message(store, deviceId, ts).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    public String formBody(String store, String deviceId, long ts, String sig) {
        return "mode=tvinfo&store=" + enc(store) + "&device=" + enc(deviceId) + "&ts=" + ts
            + "&mk=" + enc(mk) + "&md=" + enc(md) + "&av=" + enc(av) + "&sdk=" + enc(sdk) + "&abi=" + enc(abi)
            + "&rt=" + enc(rt) + "&ra=" + enc(ra) + "&sa=" + enc(sa) + "&sig=" + enc(sig);
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }
}
