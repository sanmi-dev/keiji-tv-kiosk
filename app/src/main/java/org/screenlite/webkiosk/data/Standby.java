package org.screenlite.webkiosk.data;

/** テレビ待機（画面オフ）中の判断（Android 非依存）。最初の画面オフ時に鳴っていたかを覚え、画面オンで返す。 */
public final class Standby {
    private boolean asleep = false, wasPlaying = false;

    public synchronized void screenOff(boolean playing) {
        if (!asleep) { asleep = true; wasPlaying = playing; }
    }

    /** 画面オン。待機前に鳴っていたなら true（状態は戻す）。オフ無しなら false。 */
    public synchronized boolean screenOn() {
        boolean r = asleep && wasPlaying;
        asleep = false; wasPlaying = false;
        return r;
    }

    public synchronized boolean isAsleep() { return asleep; }
}
