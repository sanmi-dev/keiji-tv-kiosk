// 音楽ブラウザのループ見張り。数秒ごとに kjLoopTick(window, Date.now(), 操作からの経過ms) を呼ぶ。
// 戻り値: 'none' | 'replay' | 'resume' | 'restart-list'
function kjLoopTick(win, nowMs, msSinceUserCmd) {
  try {
    // 確実に特別な画面（エラー・確認・同意・ログイン等）のときは、再生も頭出しもしない（不明なら従来どおり）
    if (kjIsSpecialPage(win)) return 'none';
    // 待機中（画面オフ）は鳴らし直さない。解けたら止まった時刻を数え直す
    if (win.__kjSuspend === true) {
      if (win.__kjLoop) { win.__kjLoop.pausedAt = null; win.__kjLoop.endedAt = null; win.__kjLoop.endedUrl = null; }
      return 'none';
    }
    var doc = win.document;
    var media = doc.querySelector('video.html5-main-video') || doc.querySelector('video') || doc.querySelector('audio');
    if (!media) return 'none';
    var st = win.__kjLoop;
    if (!st) { st = win.__kjLoop = { pausedAt: null, intentional: false, endedAt: null, endedUrl: null, first: {} }; }
    var href = String(win.location.href);
    var param = function (name) {
      var m = new RegExp('[?&]' + name + '=([^&#]*)').exec(href);
      return m ? m[1] : null;
    };
    var list = param('list'), v = param('v'), index = param('index');
    var firstV = null;
    if (list) {
      var key = 'kjFirst:' + list;
      var stored = null, ss = null;
      try { ss = win.sessionStorage; if (ss) stored = ss.getItem(key); } catch (e) { ss = null; }
      if (!stored) stored = st.first[list] || null;
      if (v && (!stored || index === '1')) {
        stored = v;
        st.first[list] = v;
        try { if (ss) ss.setItem(key, v); } catch (e2) { }
      }
      firstV = stored;
    }
    var safePlay = function () {
      try {
        var p = media.play();
        if (p && typeof p.catch === 'function') p.catch(function () { });
      } catch (e3) { }
    };
    if (media.ended) {
      st.pausedAt = null; st.intentional = false;
      if (st.endedAt === null || st.endedUrl !== href) {
        st.endedAt = nowMs; st.endedUrl = href;
        return 'none';
      }
      if (nowMs - st.endedAt >= 8000) {
        st.endedAt = null; st.endedUrl = null;
        if (list && firstV) {
          win.location.href = (String(win.location.href).match(/^https?:\/\/[^\/]+/) || ['https://www.youtube.com'])[0] + '/watch?v=' + firstV + '&list=' + list + '&index=1';
          return 'restart-list';
        }
        try { media.currentTime = 0; } catch (e4) { }
        safePlay();
        return 'replay';
      }
      return 'none';
    }
    st.endedAt = null; st.endedUrl = null;
    if (media.paused) {
      if (st.pausedAt === null) {
        st.pausedAt = nowMs;
        st.intentional = msSinceUserCmd < 15000;
        return 'none';
      }
      if (!st.intentional && nowMs - st.pausedAt >= 8000) {
        st.pausedAt = null;
        safePlay();
        return 'resume';
      }
      return 'none';
    }
    st.pausedAt = null; st.intentional = false;
    return 'none';
  } catch (e) {
    return 'none';
  }
}

// ---- 音楽停止の記録用の観測（読むだけ。クリック等は一切しない） ----
function kjVisible(win, e) {
  try {
    if (!e) return false;
    var r = e.getClientRects ? e.getClientRects() : null;
    if (r && r.length === 0) return false;
    var cs = win.getComputedStyle ? win.getComputedStyle(e) : null;
    if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) return false;
    return true;
  } catch (e1) { return false; }
}
// 見つかった枠を全件見て、1つでも見えていれば true
function kjAnyVisible(win, list) {
  try {
    if (!list) return false;
    for (var i = 0; i < list.length; i++) if (kjVisible(win, list[i])) return true;
    return false;
  } catch (e) { return false; }
}
// 'ok' | 'consent' | 'login' | 'age' | 'error' | 'dialog' | 'confirm' | 'unknown'
function kjPageKind(win) {
  try {
    var doc = win.document, loc = win.location;
    var host = String(loc.hostname || '').toLowerCase(), path = String(loc.pathname || '');
    if (host === 'consent.youtube.com' || host === 'consent.google.com') return 'consent';
    if (host === 'accounts.google.com' || host === 'accounts.youtube.com') return 'login';
    if (/(^|\.)google\.[a-z.]+$/.test(host) && path.indexOf('/sorry') === 0) return 'confirm';
    if (path.indexOf('/verify_age') === 0 || path.indexOf('/age_verify') === 0) return 'age';
    var player = doc.querySelector('.html5-video-player');
    if (kjAnyVisible(win, doc.querySelectorAll('.ytp-error'))) return 'error';
    if (kjAnyVisible(win, doc.querySelectorAll('yt-confirm-dialog-renderer, ytd-enforcement-message-view-model'))) return 'dialog';
    if (player) return 'ok';
    if (host === '127.0.0.1' || host === 'localhost') return 'ok';
    return 'unknown';
  } catch (e) { return 'unknown'; }
}
function kjIsSpecialPage(win) {
  try {
    var k = kjPageKind(win);
    return k === 'error' || k === 'dialog' || k === 'consent' || k === 'login' || k === 'age' || k === 'confirm';
  } catch (e) { return false; }
}
// 'v1|tick|page|media|paused|ended|seeking|pos|dur|ready|net|err|muted|vol|ad|site|vid|list|index|intent|live'（21項目・'|' を含まない）
function kjProbe(win, tick) {
  var t = (tick === 'replay' || tick === 'resume' || tick === 'restart-list') ? tick : 'none';
  try {
    var doc = win.document, loc = win.location;
    var host = String(loc.hostname || '').toLowerCase(), path = String(loc.pathname || '');
    var search = typeof loc.search === 'string' ? loc.search : '';
    var param = function (name, re) {
      var m = new RegExp('[?&]' + name + '=([^&#]*)').exec(search);
      return m && re.test(m[1]) ? m[1] : '?';
    };
    var flag = function (b) { return b ? '1' : '0'; };
    var num = function (x, max) {
      x = Number(x);
      return (isFinite(x) && x >= 0 && x < max) ? String(Math.round(x * 10) / 10) : '?';
    };
    var digit = function (x) { x = Number(x); return (x >= 0 && x <= 9 && x === Math.floor(x)) ? String(x) : '?'; };
    var yt = (host === 'www.youtube.com' || host === 'm.youtube.com' || host === 'music.youtube.com') && path === '/watch';
    var site = yt ? 'yt' : (host === '127.0.0.1' || host === 'localhost') ? 'mp3' : 'other';
    var page = kjPageKind(win);
    var media = doc.querySelector('video.html5-main-video') || doc.querySelector('video') || doc.querySelector('audio');
    var player = doc.querySelector('.html5-video-player');
    var ad = '?';
    if (player) {
      var c = player.classList;
      ad = (c && (c.contains('ad-showing') || c.contains('ad-interrupting'))) ? '1' : '0';
    }
    var st = win.__kjLoop;
    var intent = !media ? '?' : !media.paused ? '0' : st ? (st.intentional ? '1' : '0') : '?';
    var live = '?';
    if (player) {
      live = (kjAnyVisible(win, doc.querySelectorAll('.ytp-live')) || (player.classList && player.classList.contains('ytp-live'))) ? '1' : '0';
    }
    var f = ['v1', t, page];
    if (media) {
      f.push('1', flag(media.paused), flag(media.ended), flag(media.seeking), num(media.currentTime, 1e9), num(media.duration, 1e9),
        digit(media.readyState), digit(media.networkState), media.error ? digit(media.error.code) : '0', flag(media.muted),
        num(media.volume, 1.01));
    } else {
      f.push('0', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?');
    }
    f.push(ad, site,
      yt ? param('v', /^[A-Za-z0-9_-]{11}$/) : '?',
      yt ? param('list', /^[A-Za-z0-9_-]{1,64}$/) : '?',
      yt ? param('index', /^[0-9]{1,4}$/) : '?',
      intent, live);
    for (var i = 0; i < f.length; i++) f[i] = String(f[i]).replace(/[|\s]/g, '');
    return f.length === 21 ? f.join('|') : ['v1', t, 'unknown', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?', 'other', '?', '?', '?', '?', '?'].join('|');
  } catch (e) {
    return ['v1', t, 'unknown', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?', '?', 'other', '?', '?', '?', '?', '?'].join('|');
  }
}
