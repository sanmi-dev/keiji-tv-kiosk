// YouTube が出した、見えていて押せるスキップボタンを1回だけ押す（利用者の代わりのクリック1回。それ以外は何もしない）。
// 戻り値: 'none'（広告でない/対象外）|'off'|'wait'（広告中・押せるボタンなし）|'pressed'（今押した）|'ng'（押したのに同じボタンがまだ出ている）
function kjSkipTick(win, enabled) {
  try {
    var loc = win.location, doc = win.document;
    if (loc.protocol !== 'https:' || loc.pathname !== '/watch' || !/^(www|m|music)\.youtube\.com$/.test(String(loc.hostname))) return 'none';
    var st = win.__kjSkip;
    if (!st) st = win.__kjSkip = { btn: null, times: [] };
    var player = doc.querySelector('.html5-video-player');
    if (!player || !player.classList.contains('ad-showing')) { st.btn = null; return 'none'; }

    var style = function (e) { return win.getComputedStyle(e); };
    var box = function (e) {
      if (e.getClientRects().length === 0) return false;
      var r = e.getBoundingClientRect(), cs = style(e);
      return r.width > 0 && r.height > 0 && 'none' !== cs.display && 'visible' === cs.visibility;
    };
    // 画面に見えている（自分か親が透明なら見えていない）
    var shown = function (e) {
      if (!player.contains(e) || !box(e)) return false;
      for (var p = e; p && p !== player; p = p.parentElement) if (!(parseFloat(style(p).opacity) > 0)) return false;
      return true;
    };
    var pressable = function (e) {
      if (e.tagName !== 'BUTTON' || e.disabled || e.getAttribute('aria-disabled') === 'true') return false;
      if (style(e).pointerEvents === 'none' || (e.matches && e.matches(':disabled')) || (e.closest && e.closest('[inert]'))) return false;
      // 画面の外や、ほかのものの下に隠れているボタンは押さない
      if (doc.elementFromPoint) {
        var r = e.getBoundingClientRect(), top = doc.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
        if (!top || (top !== e && !e.contains(top))) return false;
      }
      return true;
    };
    var found = player.querySelectorAll('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern'), list = [], i;
    for (i = 0; i < found.length; i++) if (shown(found[i])) list.push(found[i]);
    // 押したボタンが一度消えたら、次に出たものは新しいボタン
    if (st.btn && list.indexOf(st.btn) < 0) st.btn = null;
    if (enabled !== true) return 'off';

    var dialogs = doc.querySelectorAll('yt-confirm-dialog-renderer, ytd-enforcement-message-view-model');
    for (i = 0; i < dialogs.length; i++) if (box(dialogs[i])) return 'wait';
    var media = doc.querySelector('video.html5-main-video') || doc.querySelector('video');
    if (media && media.paused && win.__kjLoop && win.__kjLoop.intentional) return 'wait';
    if (st.btn) return 'ng';

    var now = Date.now(), recent = [];
    for (i = 0; i < st.times.length; i++) if (now - st.times[i] < 60000) recent.push(st.times[i]);
    st.times = recent;
    if (recent.length >= 3) return 'wait';
    for (i = 0; i < list.length; i++) {
      if (!pressable(list[i])) continue;
      // 先に覚える（押したときに例外が出ても押し直さない）
      st.btn = list[i]; st.times.push(now);
      try { list[i].click(); } catch (e1) { }
      return 'pressed';
    }
    return 'wait';
  } catch (e) { return 'none'; }
}
