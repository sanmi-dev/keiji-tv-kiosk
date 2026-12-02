package org.screenlite.webkiosk.app;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import org.json.JSONObject;
import org.screenlite.webkiosk.data.MusicResume;
import org.screenlite.webkiosk.data.StartupConfig;
import org.screenlite.webkiosk.music.AdLog;
import org.screenlite.webkiosk.music.CommandQueue;
import org.screenlite.webkiosk.music.MusicHttp;
import org.screenlite.webkiosk.music.StallWatch;
import org.screenlite.webkiosk.music.StopBook;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 掲示の下に置く音楽用ブラウザ。テレビ内サーバーが受けた操作（CommandQueue）を適用し、画面の JPEG を作る。 */
public final class RemoteMusicView extends WebView implements MusicHttp.Frames {
    private static final long APPLY_MS = 300, CAPTURE_MS = 1000;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile CommandQueue queue = null;
    private volatile int port = 8787;
    private volatile boolean closed = false;
    private static final String KEY_LAST = "last_music_url";
    private android.content.SharedPreferences prefs;
    private volatile boolean pendingMp3 = false;
    private String lastSaved = null;
    private volatile boolean pinShown = false;
    private volatile byte[] jpeg = null;
    private volatile String state = "{}";
    private String pageError = "";
    private long lastCapture = 0;
    private static final long WATCH_MS = 5000;
    private String watchScript = null;
    private long lastWatch = 0;
    private long lastUserCmd = -1;
    private volatile int scrollY = 0, scrollH = 0, clientH = 0;
    // 起動直後などでページを開けなかったときの開き直し（UI スレッドだけで読み書き）
    private String lastRequested = null;
    private String failedUrl = null;
    private boolean loadFailed = false;
    private boolean retryPending = false;
    private int retryAttempt = 0;
    private final Runnable retryTask = this::retryNow;
    private ConnectivityManager cm = null;
    private ConnectivityManager.NetworkCallback netCallback = null;
    // 音楽停止の記録と停滞の見張り（UI スレッドだけで読み書き。flush は別スレッド）
    private volatile StopBook stopBook = null;
    private static final String FAILED_PAGE = "v1|none|unknown|?|?|?|?|?|?|?|?|?|?|?|?|other|?|?|?|?|?";
    private final StallWatch stallWatch = new StallWatch();
    // 起動時に音楽を流すか・テレビ待機（画面オフ）中の扱い
    private volatile org.screenlite.webkiosk.music.StartMusic startMusic = null;
    private final org.screenlite.webkiosk.data.Standby standby = new org.screenlite.webkiosk.data.Standby();
    private volatile boolean suspended = false;
    private android.content.BroadcastReceiver screenReceiver = null;
    private static final String MEDIA_JS = "var m=document.querySelector('video.html5-main-video')||document.querySelector('video')||document.querySelector('audio');";
    // 画面オフ: 鳴っていたかを返し、休止の目印を立ててから止める
    private static final String SUSPEND_JS = "(function(){try{" + MEDIA_JS + "var p=!!(m&&!m.paused&&!m.ended);window.__kjSuspend=true;var a=document.querySelectorAll('video,audio');for(var i=0;i<a.length;i++){try{a[i].pause()}catch(e){}}return p}catch(e){return false}})()";
    private static final String PAUSE_JS = "(function(){try{window.__kjSuspend=true;var a=document.querySelectorAll('video,audio');for(var i=0;i<a.length;i++){try{a[i].pause()}catch(e){}}}catch(e){}})()";
    private static final String WAKE_JS = "(function(){try{window.__kjSuspend=false}catch(e){}})()";
    private static final String WAKE_PLAY_JS = "(function(){try{window.__kjSuspend=false;" + MEDIA_JS + "if(m){var r=m.play();if(r&&typeof r.catch==='function')r.catch(function(){})}}catch(e){}})()";
    private ScheduledExecutorService flusher = null;
    private final AtomicBoolean flushQueued = new AtomicBoolean(false);
    private int seenChanges = 0;
    // 広告の記録と、スキップボタンを押す設定（書き込みは flusher を共用）
    private volatile AdLog adLog = null;
    private String skipScript = null;
    private final AtomicBoolean adFlushQueued = new AtomicBoolean(false);
    private int seenAdChanges = 0;
    private static final java.util.regex.Pattern SKIP_TAIL = java.util.regex.Pattern.compile("#(none|off|wait|pressed|ng)\"$");
    private String lastWhy = null;
    private int pageGen = 0, cmdSeq = 0;
    private boolean probeBusy = false;
    private long probeSentAt = 0, lastCmdMono = -1;
    private String lastCmdName = "none";
    // YouTube のスマホ版は WebView.scrollBy では動かないので、ページの中でスクロールさせる
    private static final String DOC_JS = "var d=document.scrollingElement||document.body;";
    private static final String POS_JS = "(function(){try{" + DOC_JS + "return [Math.round(d.scrollTop),Math.round(d.scrollHeight),Math.round(d.clientHeight||window.innerHeight)].join(',')}catch(e){return ''}})()";

    @SuppressLint("SetJavaScriptEnabled")
    public RemoteMusicView(Context context) {
        super(context);
        getSettings().setJavaScriptEnabled(true);
        getSettings().setDomStorageEnabled(true);
        getSettings().setMediaPlaybackRequiresUserGesture(false);
        getSettings().setAllowFileAccess(false);
        getSettings().setAllowContentAccess(false);
        getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        getSettings().setUseWideViewPort(true);
        getSettings().setLoadWithOverviewMode(true);
        if (android.os.Build.VERSION.SDK_INT >= 23) getSettings().setOffscreenPreRaster(true);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true);
        setWebChromeClient(new WebChromeClient());
        setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                return !("http".equals(scheme) || "https".equals(scheme) || "about".equals(scheme));
            }
            @Override public void onPageStarted(WebView view, String url, Bitmap favicon) {
                loadFailed = false;
                pageGen++; probeBusy = false;
                noteAdBlank(SystemClock.uptimeMillis());
                if (MusicResume.shouldRetry(url)) lastRequested = url;
            }
            @Override public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                // 読み込みに失敗したページ（エラー表示）は「最後の音楽ページ」として覚えない
                if (suspended) { try { evaluateJavascript(PAUSE_JS, null); } catch (Exception ignored) { } }
                if (loadFailed) return;
                if (retryAttempt > 0) { retryAttempt = 0; pageError = ""; }
                remember(url);
            }
            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) { if (!loadFailed) remember(url); }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (!request.isForMainFrame()) return;
                try {
                    mark("load_error", String.valueOf(error.getErrorCode()));
                } catch (Exception ignored) { }
                pageError = error.getDescription().toString();
                // 開こうとしていたページ（エラー表示のページではない）を覚えて、時間をおいて開き直す
                String u = request.getUrl() == null ? null : request.getUrl().toString();
                failedUrl = MusicResume.shouldRetry(u) ? u : lastRequested;
                loadFailed = true;
                scheduleRetry();
            }
        });
        try (java.io.InputStream in = context.getAssets().open("loop-watch.js")) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(); byte[] chunk = new byte[4096]; int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            watchScript = buf.toString("UTF-8");
        } catch (Exception e) { watchScript = null; }
        try (java.io.InputStream in = context.getAssets().open("skip-ad.js")) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(); byte[] chunk = new byte[4096]; int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            skipScript = buf.toString("UTF-8");
        } catch (Exception e) { skipScript = null; }
        prefs = context.getSharedPreferences("music", Context.MODE_PRIVATE);
        String saved = null;
        try { saved = prefs.getString(KEY_LAST, null); } catch (Exception ignored) { }
        // 1.2.6: 電源オンはいつも MP3。ページはテレビ内サーバーのポートが決まってから開く（決まらなければ10秒後に既定ポートで開く）
        pendingMp3 = true;
        ui.postDelayed(this::openPendingMp3, 10000);
        ui.postDelayed(this::tick, APPLY_MS);
        watchNetwork(context);
        watchScreen(context);
    }

    /** 画面オフ（テレビ待機）の間は音を出さず、見張りも休ませる。 */
    private void watchScreen(Context context) {
        try {
            screenReceiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context c, android.content.Intent intent) {
                    String a = intent == null ? null : intent.getAction();
                    if (android.content.Intent.ACTION_SCREEN_OFF.equals(a)) ui.post(RemoteMusicView.this::onScreenOff);
                    else if (android.content.Intent.ACTION_SCREEN_ON.equals(a)) ui.post(RemoteMusicView.this::onScreenOn);
                }
            };
            android.content.IntentFilter f = new android.content.IntentFilter();
            f.addAction(android.content.Intent.ACTION_SCREEN_OFF);
            f.addAction(android.content.Intent.ACTION_SCREEN_ON);
            androidx.core.content.ContextCompat.registerReceiver(context, screenReceiver, f, androidx.core.content.ContextCompat.RECEIVER_EXPORTED);
        } catch (Exception e) { screenReceiver = null; }
    }

    private void onScreenOff() {
        if (closed) return;
        suspended = true;
        try {
            evaluateJavascript(SUSPEND_JS, v -> { try { if (suspended) standby.screenOff("true".equals(v)); } catch (Exception ignored) { } });
        } catch (Exception e) { standby.screenOff(false); }
    }

    private void onScreenOn() {
        if (closed) return;
        suspended = false;
        try {
            boolean play = standby.screenOn();
            evaluateJavascript(play ? WAKE_PLAY_JS : WAKE_JS, null);
        } catch (Exception ignored) { }
        if (loadFailed && !retryPending) scheduleRetry();
    }

    /** 起動時に音楽を流す設定をつなぐ。UI スレッドで呼ぶ（起動のページを開く前）。 */
    public void setStartMusic(org.screenlite.webkiosk.music.StartMusic s) { startMusic = s; }

    private boolean startOn() {
        org.screenlite.webkiosk.music.StartMusic s = startMusic;
        return s == null || s.isOn();
    }

    /** ネットがつながった合図で、開けなかったページをすぐ開き直す。 */
    private void watchNetwork(Context context) {
        try {
            cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { ui.post(RemoteMusicView.this::retryOnNetwork); }
            };
            if (android.os.Build.VERSION.SDK_INT >= 24) {
                cm.registerDefaultNetworkCallback(netCallback);
            } else {
                NetworkRequest req = new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
                cm.registerNetworkCallback(req, netCallback);
            }
        } catch (Exception e) { netCallback = null; }
    }

    private void scheduleRetry() {
        if (closed || retryPending || !MusicResume.shouldRetry(failedUrl)) return;
        retryAttempt++;
        retryPending = true;
        ui.postDelayed(retryTask, MusicResume.retryDelayMs(retryAttempt));
    }

    private void retryNow() {
        retryPending = false;
        if (suspended) return;
        if (closed || !loadFailed || !MusicResume.shouldRetry(failedUrl)) return;
        loadUrl(failedUrl);
    }

    private void retryOnNetwork() {
        if (suspended) return;
        if (closed || !loadFailed || !MusicResume.shouldRetry(failedUrl)) return;
        ui.removeCallbacks(retryTask);
        retryPending = false;
        loadUrl(failedUrl);
    }

    /** PC からページを変える操作が来たら、開き直しの予約をやめてそちらを優先する。 */
    private void cancelRetry() {
        ui.removeCallbacks(retryTask);
        retryPending = false;
        retryAttempt = 0;
        loadFailed = false;
        failedUrl = null;
    }

    /** テレビ内サーバーの操作の列と実際の待受ポートをつなぐ。 */
    public void attach(CommandQueue q, int actualPort) { queue = q; port = actualPort; ui.post(this::openPendingMp3); ui.post(this::fixMp3Port); }

    /** 既定ポートで先に開いたMP3ページが、実際のポートと違えば開き直す。 */
    private void fixMp3Port() {
        if (closed || !startOn()) return;
        String u = getUrl();
        if (MusicResume.MP3.equals(MusicResume.toSaved(u)) && !u.startsWith("http://127.0.0.1:" + port + "/")) {
            loadUrl(MusicResume.startUrl(MusicResume.MP3, StartupConfig.MUSIC_HOME, port));
        }
    }

    private void openPendingMp3() {
        if (closed || !pendingMp3) return;
        pendingMp3 = false;
        // 「起動したら音楽を流す」がオフなら、MP3 を開かず about:blank のままにする
        if (!startOn()) return;
        loadUrl(MusicResume.startUrl(MusicResume.MP3, StartupConfig.MUSIC_HOME, port));
    }

    /** 最後に流していた音楽ページを覚える（起動時・朝の電源オンでそこから再開する）。 */
    private void remember(String url) {
        String v = MusicResume.toSaved(url);
        if (v == null || v.equals(lastSaved)) return;
        lastSaved = v;
        try { prefs.edit().putString(KEY_LAST, v).apply(); } catch (Exception ignored) { }
    }
    public void setPinShown(boolean shown) { pinShown = shown; }

    @Override public byte[] latestJpeg() { return jpeg; }
    @Override public String stateJson() { return state; }

    private void tick() {
        if (closed) return;
        try {
            CommandQueue q = queue;
            if (q != null) {
                List<CommandQueue.Command> list = q.drain();
                for (CommandQueue.Command c : list) {
                    noteUserCmd(c.action);
                    try { apply(c); } catch (Exception e) { pageError = "操作を反映できません: " + e.getClass().getSimpleName(); }
                }
            }
            saveAdIfChanged();
            long now = SystemClock.uptimeMillis();
            if (now - lastCapture >= CAPTURE_MS) { lastCapture = now; capture(); }
            if (watchScript != null && !suspended && now - lastWatch >= WATCH_MS) {
                lastWatch = now;
                String u = getUrl();
                if (u != null && (u.startsWith("http://") || u.startsWith("https://"))) {
                    long since = lastUserCmd < 0 ? 1000000000L : now - lastUserCmd;
                    probe(since, now);
                } else { noteBlank(now); noteAdBlank(now); }
                readScroll();
            }
        } catch (Exception ignored) {
        } finally {
            if (!closed) ui.postDelayed(this::tick, APPLY_MS);
        }
    }

    private void capture() {
        try {
            state = new JSONObject().put("url", getUrl() == null ? "" : getUrl())
                .put("title", getTitle() == null ? "" : getTitle()).put("error", pageError).put("pin", pinShown)
                .put("scrollY", scrollY).put("scrollHeight", scrollH).put("clientHeight", clientH)
                .put("update", UpdateManager.getStatus()).put("newer", UpdateManager.getNewerCode()).put("autoReturn", AutoReturnSetting.get(getContext())).put("version", org.screenlite.webkiosk.BuildConfig.VERSION_CODE).toString();
        } catch (Exception ignored) { }
        int w = getWidth(), h = getHeight();
        if (w < 1 || h < 1) return;
        int width = Math.min(w, 1280), height = Math.max(1, h * width / w);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565);
        try {
            Canvas canvas = new Canvas(bitmap); canvas.scale((float) width / w, (float) height / h); canvas.translate(-getScrollX(), -getScrollY()); draw(canvas);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); bitmap.compress(Bitmap.CompressFormat.JPEG, 65, bytes);
            byte[] b = bytes.toByteArray();
            if (b.length < 1024 * 1024) jpeg = b;
        } finally { bitmap.recycle(); }
    }

    private void apply(CommandQueue.Command c) {
        pageError = "";
        switch (c.action) {
            case "click": case "key": case "text": case "scroll": case "scrollTo": case "navigate": case "back": case "forward": case "reload":
                lastUserCmd = SystemClock.uptimeMillis(); break;
            default: break;
        }
        switch (c.action) {
            case "navigate": case "cast": case "preset": case "stop": case "back": case "forward": case "reload":
                cancelRetry(); break;
            default: break;
        }
        switch (c.action) {
            case "navigate": {
                Uri u = Uri.parse(c.value);
                if ("http".equals(u.getScheme()) || "https".equals(u.getScheme())) loadUrl(c.value);
                break;
            }
            case "cast":
                // 開いた直後に止まっている動画は loop-watch に再生させたいので、直前の操作の時刻を消して「人が止めた」と見なされないようにする
                lastUserCmd = -1;
                if (CommandQueue.okCast(c.value)) loadUrl(c.value);
                break;
            case "autoReturn": AutoReturnSetting.set(getContext(), "on".equals(c.value)); break;
            case "preset":
                // cast と同じく、開いた直後に止まっている曲は loop-watch に再生させる（「人が止めた」と見なさない）
                lastUserCmd = -1;
                if ("youtube".equals(c.value)) loadUrl(StartupConfig.MUSIC_HOME);
                else if ("mp3".equals(c.value)) loadUrl("http://127.0.0.1:" + port + "/mp3");
                break;
            case "stop": loadUrl("about:blank"); break;
            case "back": if (canGoBack()) goBack(); break;
            case "forward": if (canGoForward()) goForward(); break;
            case "reload": reload(); break;
            case "click": {
                requestFocus(); long at = SystemClock.uptimeMillis();
                float x = (float) c.x * getWidth(), y = (float) c.y * getHeight();
                MotionEvent down = MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, x, y, 0);
                MotionEvent up = MotionEvent.obtain(at, at + 70, MotionEvent.ACTION_UP, x, y, 0);
                dispatchTouchEvent(down); dispatchTouchEvent(up); down.recycle(); up.recycle(); break;
            }
            case "scroll":
                evaluateJavascript("(function(){try{" + DOC_JS + "if(typeof d.scrollBy==='function')d.scrollBy(0," + c.dy + ");else window.scrollBy(0," + c.dy + ")}catch(e){}})()", v -> readScroll());
                break;
            case "scrollTo":
                evaluateJavascript("(function(){try{" + DOC_JS + "var t=Math.max(0,d.scrollHeight-(d.clientHeight||window.innerHeight))*" + c.y + ";if(typeof d.scrollTo==='function')d.scrollTo(0,t);else window.scrollTo(0,t)}catch(e){}})()", v -> readScroll());
                break;
            case "checkUpdate": UpdateManager.requestCheck(); break;
            case "text": {
                requestFocus();
                InputConnection connection = onCreateInputConnection(new EditorInfo());
                if (connection == null || !connection.commitText(c.value, 1)) pageError = "先にサイトの文字入力欄をクリックしてください";
                break;
            }
            case "key": {
                int code;
                switch (c.value) {
                    case "Enter": code = KeyEvent.KEYCODE_ENTER; break;
                    case "Backspace": code = KeyEvent.KEYCODE_DEL; break;
                    case "Tab": code = KeyEvent.KEYCODE_TAB; break;
                    case "Space": code = KeyEvent.KEYCODE_SPACE; break;
                    case "ArrowUp": code = KeyEvent.KEYCODE_DPAD_UP; break;
                    case "ArrowDown": code = KeyEvent.KEYCODE_DPAD_DOWN; break;
                    case "ArrowLeft": code = KeyEvent.KEYCODE_DPAD_LEFT; break;
                    case "ArrowRight": code = KeyEvent.KEYCODE_DPAD_RIGHT; break;
                    case "PageUp": code = KeyEvent.KEYCODE_PAGE_UP; break;
                    case "PageDown": code = KeyEvent.KEYCODE_PAGE_DOWN; break;
                    case "Home": code = KeyEvent.KEYCODE_MOVE_HOME; break;
                    case "End": code = KeyEvent.KEYCODE_MOVE_END; break;
                    case "Delete": code = KeyEvent.KEYCODE_FORWARD_DEL; break;
                    default: code = KeyEvent.KEYCODE_ESCAPE;
                }
                dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code)); dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code)); break;
            }
            default: break;
        }
    }

    // ===== 音楽停止の記録 =====
    /** 記録の置き場をつなぐ。UI スレッドで呼ぶ。 */
    public void setStopBook(StopBook book) { stopBook = book; saveIfChanged(); }

    /** 広告の記録と設定をつなぐ。UI スレッドで呼ぶ。 */
    public void setAdLog(AdLog log) { adLog = log; saveAdIfChanged(); }

    private void noteUserCmd(String action) {
        try {
            // autoReturn・checkUpdate は裏方の指示（人が動画を操作したわけではない）
            if ("autoReturn".equals(action) || "checkUpdate".equals(action)) return;
            long now = SystemClock.uptimeMillis();
            cmdSeq++; lastCmdMono = now; lastCmdName = action == null ? "none" : action;
            noteCmd(action, now);
            stallWatch.onUserCmd(now, action);
        } catch (Exception ignored) { }
    }

    /** 見張りを投げる。前の返事待ちのときは重ねず、返事なしとして数える。 */
    private void probe(long since, long now) {
        try {
            if (probeBusy && now - probeSentAt < 60000) { noteNoReply(now); handleOut(stallWatch.onNoReply(now), cmdSeq); return; }
            probeBusy = true; probeSentAt = now;
            final int gen = pageGen, seq = cmdSeq;
            evaluateJavascript(watchScript + "\n;(function(){var t=kjLoopTick(window, Date.now(), " + since + ");var p=kjProbe(window, t);" + skipJs() + "return p})();", v -> onProbe(gen, seq, v));
        } catch (Exception e) { probeBusy = false; noteNoReply(now); }
    }

    /** 見張りの後に動かす部分。結果は見張りの返事の後ろに #語 で付ける（読めない・例外なら付けず、見張りの返事だけになる）。 */
    private String skipJs() {
        if (skipScript == null) return "";
        AdLog a = adLog;
        boolean on = a != null && a.isEnabled();
        return "try{var k=(function(){" + skipScript + "\nreturn kjSkipTick(window, " + (on ? "true" : "false") + ")})();"
            + "if(typeof p==='string'&&/^(none|off|wait|pressed|ng)$/.test(k))return p+'#'+k}catch(e){}";
    }

    private void onProbe(int gen, int seq, String answer) {
        // 前のページや shutdown 後の遅れた返事は捨てる
        if (closed || gen != pageGen) return;
        probeBusy = false;
        // 後ろに付いたスキップの結果を外す。raw は付ける前の返事と同じ
        String raw = answer, skip = null;
        java.util.regex.Matcher tail = SKIP_TAIL.matcher(answer == null ? "" : answer);
        if (tail.find()) { skip = tail.group(1); raw = answer.substring(0, tail.start()) + "\""; }
        noteAd(raw, skip);
        try {
            String host = null;
            try { host = Uri.parse(getUrl()).getHost(); } catch (Exception ignored) { }
            StallWatch.Sample s = StallWatch.Sample.parse(raw);
            long now = SystemClock.uptimeMillis();
            boolean online = isOnline(), visible = isShown() && getWindowVisibility() == View.VISIBLE;
            noteSample(s, online, visible, now);
            StallWatch.Out o = stallWatch.onTick(s, host == null ? null : host.toLowerCase(java.util.Locale.ROOT), now, online, visible, retryPending);
            // 開き直さなかった理由は、変わったときだけ書き添える
            if (o.why != null && !o.why.equals(lastWhy)) mark("skip", o.why);
            lastWhy = o.why;
            handleOut(o, seq);
        } catch (Exception ignored) { }
    }

    private void handleOut(StallWatch.Out o, int seq) {
        try {
            for (StallWatch.Event e : o.events) mark(e.kind, "");
            if (o.reopenUrl != null && !suspended) reopen(o.reopenUrl, seq);
        } catch (Exception ignored) { }
    }

    /** 開く直前に、動画・状態・人の操作を確かめ直してから開く。 */
    private void reopen(String url, int seq) {
        String want = videoId(url);
        boolean opened = false;
        String why = null;   // 見送った理由: video user retry closed error
        if (closed) why = "closed";
        else if (retryPending) why = "retry";
        else if (seq != cmdSeq) why = "user";
        else if (want == null || !want.equals(videoId(getUrl()))) why = "video";
        else {
            try { loadUrl(url); opened = true; } catch (Exception e) { why = "error"; }
        }
        // 開いたかどうかを返す（開いたときだけ回数・結果待ちに数える。見送りは理由つきで skip を記録）
        for (StallWatch.Event e : stallWatch.confirmReopen(opened, SystemClock.uptimeMillis(), why).events) {
            mark(e.kind, "skip".equals(e.kind) ? (why == null ? "error" : why) : "");
        }
    }

    private static String videoId(String url) {
        if (url == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[?&]v=([A-Za-z0-9_-]{11})(?:[&#]|$)").matcher(url);
        return m.find() ? m.group(1) : null;
    }

    private boolean isOnline() {
        try {
            ConnectivityManager c = cm;
            if (c == null) return false;
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                Network n = c.getActiveNetwork();
                NetworkCapabilities caps = n == null ? null : c.getNetworkCapabilities(n);
                return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            }
            android.net.NetworkInfo ni = c.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) { return false; }
    }

    // 記録はメモリだけ。失敗しても音楽と掲示には影響させない
    private StopBook.Info info(long now) {
        int mem = -1; boolean low = false;
        try {
            ActivityManager am = (ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            mem = (int) (mi.availMem / (1024 * 1024)); low = mi.lowMemory;
        } catch (Exception ignored) { }
        return new StopBook.Info(mem, low, lastCmdName, lastCmdMono < 0 ? -1 : (int) Math.max(0, (now - lastCmdMono) / 1000));
    }

    private void noteSample(StallWatch.Sample s, boolean online, boolean visible, long now) {
        StopBook b = stopBook;
        if (b == null) return;
        try {
            // 読み込みに失敗したエラー表示は、別のページへ移ったのではない（中身は不明として扱う）
            StallWatch.Sample t = s != null && loadFailed ? StallWatch.Sample.parse(FAILED_PAGE) : s;
            b.onSample(t, online, visible, now, System.currentTimeMillis(), info(now));
            saveIfChanged();
        } catch (Exception ignored) { }
    }

    private void noteNoReply(long now) {
        StopBook b = stopBook;
        if (b == null) return;
        try { b.onNoReply(now, System.currentTimeMillis(), info(now)); saveIfChanged(); } catch (Exception ignored) { }
    }

    private void noteCmd(String action, long now) {
        StopBook b = stopBook;
        if (b == null) return;
        try { b.onCmd(action, now, System.currentTimeMillis()); saveIfChanged(); } catch (Exception ignored) { }
    }

    /** 空白など、見張りを送らないページ。 */
    private void noteBlank(long now) {
        StopBook b = stopBook;
        if (b == null) return;
        try { b.onBlank(now, System.currentTimeMillis()); saveIfChanged(); } catch (Exception ignored) { }
    }

    private void noteAd(String raw, String skip) {
        AdLog a = adLog;
        if (a == null) return;
        try { a.onSample(StallWatch.Sample.parse(raw), skip, SystemClock.uptimeMillis(), System.currentTimeMillis()); } catch (Exception ignored) { }
    }

    private void noteAdBlank(long now) {
        AdLog a = adLog;
        if (a == null) return;
        try { a.onBlank(now, System.currentTimeMillis()); } catch (Exception ignored) { }
    }

    private void mark(String kind, String value) {
        StopBook b = stopBook;
        if (b == null) return;
        try { b.mark(kind, value, System.currentTimeMillis()); saveIfChanged(); } catch (Exception ignored) { }
    }

    /** 広告の記録・設定に変化があれば、同じ書き込みスレッドに頼む。 */
    private void saveAdIfChanged() {
        final AdLog a = adLog;
        if (a == null || closed) return;
        try {
            int c = a.changes();
            if (c == seenAdChanges) return;
            seenAdChanges = c;
            if (!adFlushQueued.compareAndSet(false, true)) return;
            if (flusher == null) flusher = Executors.newSingleThreadScheduledExecutor();
            scheduleAdFlush(a, 1);
        } catch (Exception ignored) { adFlushQueued.set(false); }
    }

    private void scheduleAdFlush(final AdLog log, long delaySec) {
        flusher.schedule(() -> {
            adFlushQueued.set(false);
            if (!log.flush() && adFlushQueued.compareAndSet(false, true)) {
                try { scheduleAdFlush(log, 30); } catch (Exception e) { adFlushQueued.set(false); }
            }
        }, delaySec, TimeUnit.SECONDS);
    }

    /** 記録に変化があれば書き込みを頼む（書くのは専用スレッドで少し後に）。 */
    private void saveIfChanged() {
        final StopBook b = stopBook;
        if (b == null || closed) return;
        try {
            int c = b.changes();
            if (c == seenChanges) return;
            seenChanges = c;
            if (!flushQueued.compareAndSet(false, true)) return;
            if (flusher == null) flusher = Executors.newSingleThreadScheduledExecutor();
            scheduleFlush(b, 3);
        } catch (Exception ignored) { flushQueued.set(false); }
    }

    /** 書き込みは別スレッドで。失敗したら30秒後にもう一度。 */
    private void scheduleFlush(final StopBook book, long delaySec) {
        flusher.schedule(() -> {
            // 先に下ろす（書いている間の変化は次の書き込みで拾う）
            flushQueued.set(false);
            if (!book.flush() && flushQueued.compareAndSet(false, true)) {
                try { scheduleFlush(book, 30); } catch (Exception e) { flushQueued.set(false); }
            }
        }, delaySec, TimeUnit.SECONDS);
    }

    private void readScroll() {
        String u = getUrl();
        if (closed || u == null || !(u.startsWith("http://") || u.startsWith("https://"))) { scrollY = 0; scrollH = 0; clientH = 0; return; }
        evaluateJavascript(POS_JS, v -> {
            try {
                String[] p = (v == null ? "" : v.replace("\"", "")).split(",");
                if (p.length == 3) { scrollY = Integer.parseInt(p[0]); scrollH = Integer.parseInt(p[1]); clientH = Integer.parseInt(p[2]); }
            } catch (Exception ignored) { }
        });
    }

    public void shutdown() {
        closed = true;
        ui.removeCallbacksAndMessages(null);
        if (screenReceiver != null) {
            try { getContext().unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
            screenReceiver = null;
        }
        if (cm != null && netCallback != null) {
            try { cm.unregisterNetworkCallback(netCallback); } catch (Exception ignored) { }
            netCallback = null;
        }
        // 進行中の停止も書き出してから終わる（待たない）
        try {
            final StopBook book = stopBook;
            if (book != null) {
                if (flusher == null) flusher = Executors.newSingleThreadScheduledExecutor();
                flusher.execute(() -> book.flush());
            }
        } catch (Exception ignored) { }
        try {
            final AdLog log = adLog;
            if (log != null) {
                noteAdBlank(SystemClock.uptimeMillis());
                if (flusher == null) flusher = Executors.newSingleThreadScheduledExecutor();
                flusher.execute(() -> log.flush());
            }
        } catch (Exception ignored) { }
        try { if (flusher != null) flusher.shutdown(); } catch (Exception ignored) { }
        stopLoading(); loadUrl("about:blank"); destroy();
    }
}
