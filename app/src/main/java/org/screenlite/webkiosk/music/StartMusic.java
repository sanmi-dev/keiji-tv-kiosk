package org.screenlite.webkiosk.music;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** 「起動したら音楽を流す」のオン/オフ（Android 非依存・スレッド安全）。既定はオン。 */
public final class StartMusic {
    private final File file;
    private boolean on = true;

    public StartMusic(File file) { this.file = file; }

    public synchronized void load() {
        try {
            if (file == null || !file.isFile() || file.length() > 64) return;
            byte[] b = new byte[(int) file.length()];
            try (FileInputStream in = new FileInputStream(file)) {
                int n = 0, k;
                while (n < b.length && (k = in.read(b, n, b.length - n)) > 0) n += k;
            }
            on = !"start=off".equals(new String(b, StandardCharsets.UTF_8).trim());
        } catch (Throwable t) { on = true; }
    }

    public synchronized boolean isOn() { return on; }

    /** 保存できてから値を変える。失敗なら値は変えず false。 */
    public synchronized boolean setSaved(boolean value) {
        File tmp = null;
        try {
            if (file == null || file.isDirectory()) return false;
            File dir = file.getAbsoluteFile().getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) return false;
            tmp = new File(dir, file.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(("start=" + (value ? "on" : "off")).getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                File old = new File(dir, file.getName() + ".old");
                if (file.isFile()) { old.delete(); if (!file.renameTo(old)) { tmp.delete(); return false; } }
                if (!tmp.renameTo(file)) { if (old.isFile()) old.renameTo(file); tmp.delete(); return false; }
                old.delete();
            }
            on = value;
            return true;
        } catch (Throwable t) {
            try { if (tmp != null) tmp.delete(); } catch (Throwable ignore) { }
            return false;
        }
    }

    public static String startUrl(boolean on, int port) {
        return on ? "http://127.0.0.1:" + port + "/mp3" : "about:blank";
    }
}
