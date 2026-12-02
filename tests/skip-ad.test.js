// 表示されたスキップボタンを1回だけ押す kjSkipTick のテスト。実行: node tests/skip-ad.test.js
// kjSkipTick(win, enabled) → 'none'（広告でない/対象外）|'off'|'wait'（広告中・押せるボタンなし）|'pressed'（今押した）|'ng'（押したのに同じボタンがまだ出ている）
// してよいのは button.click() を1回だけ。早送り・要素を消す/隠す・イベントの偽造・広告そのもののクリックはしない。
const fs = require('fs'), path = require('path');
const src = fs.readFileSync(path.join(__dirname, '..', 'app/src/main/assets/skip-ad.js'), 'utf8');
const skip = new Function(src + '\nreturn kjSkipTick;')();
let passed = 0, failed = 0;
function check(l, f) { try { f(); passed++; console.log('PASS ' + l); } catch (e) { failed++; console.log('FAIL ' + l + ' -> ' + e.message); } }
function eq(e, a) { if (e !== a) throw new Error('expected=' + e + ' actual=' + a); }
function btn(o) {
  const b = Object.assign({ tagName: 'BUTTON', disabled: false, vis: true, w: 80, h: 30, aria: null, style: {}, clicks: 0, inside: true, cls: 'ytp-skip-ad-button' }, o);
  b.getClientRects = () => (b.vis ? [1] : []); b.getBoundingClientRect = () => ({ width: b.vis ? b.w : 0, height: b.vis ? b.h : 0 });
  b.getAttribute = (k) => (k === 'aria-disabled' ? b.aria : null);
  b.click = () => { b.clicks++; if (b.onclick) b.onclick(); };
  b.dispatchEvent = () => { throw new Error('イベントの偽造'); };
  b.remove = () => { throw new Error('要素の削除'); };
  return b;
}
function win(o) {
  o = Object.assign({ href: 'https://www.youtube.com/watch?v=RY11iULaX7E', ad: true, btns: [], dialog: false, player: true }, o);
  const u = new URL(o.href);
  const v = { _t: 3, paused: !!o.paused, get currentTime() { return this._t; }, set currentTime(x) { throw new Error('早送り'); }, set playbackRate(x) { throw new Error('倍速'); }, play() { throw new Error('play'); } };
  const player = { classList: { contains: (c) => c === 'html5-video-player' || (c === 'ad-showing' && w.ad) }, getClientRects: () => [1], contains: (e) => e.inside, querySelectorAll: (s) => w.btns.filter((b) => s.includes(b.cls) && b.inside), querySelector: (s) => player.querySelectorAll(s)[0] || null };
  const dlg = { getClientRects: () => [1], getBoundingClientRect: () => ({ width: 9, height: 9 }), click() { throw new Error('確認画面を押した'); } };
  const all = (s) => { const r = []; if (/(^|[\s,])video/.test(s)) r.push(v); if (s.includes('html5-video-player') && w.player) r.push(player); if (w.dialog && s.includes('yt-confirm-dialog-renderer')) r.push(dlg); for (const b of w.btns) if (s.includes(b.cls)) r.push(b); return r; };
  const w = { ad: o.ad, btns: o.btns, dialog: o.dialog, player: o.player, location: { href: o.href, hostname: u.hostname, pathname: u.pathname, protocol: u.protocol, search: u.search }, document: { querySelector: (s) => all(s)[0] || null, querySelectorAll: all }, getComputedStyle: (e) => Object.assign({ display: 'block', visibility: 'visible', opacity: '1', pointerEvents: 'auto' }, e.style), fetch() { throw new Error('通信'); } };
  if (o.intent !== undefined) w.__kjLoop = { intentional: o.intent };
  return w;
}
for (const c of ['ytp-skip-ad-button', 'ytp-ad-skip-button', 'ytp-ad-skip-button-modern']) check('押せるボタンを1回押す ' + c, () => { const b = btn({ cls: c }); eq('pressed', skip(win({ btns: [b] }), true)); eq(1, b.clicks); });
for (const h of ['www', 'm', 'music']) check('対象のサイト ' + h, () => { const b = btn(); eq('pressed', skip(win({ href: 'https://' + h + '.youtube.com/watch?v=RY11iULaX7E', btns: [b] }), true)); });
check('オフなら押さない', () => { const b = btn(); eq('off', skip(win({ btns: [b] }), false)); eq(0, b.clicks); });
check('enabled が true そのもの以外はオフ', () => { for (const e of [undefined, null, 1, 'on', 'false']) { const b = btn(); eq('off', skip(win({ btns: [b] }), e)); eq(0, b.clicks); } });
check('広告でなければ、ボタンがあっても押さない', () => { const b = btn(); eq('none', skip(win({ ad: false, btns: [b] }), true)); eq(0, b.clicks); });
check('ボタンが無ければ待つ', () => eq('wait', skip(win({}), true)));
for (const [n, o] of [['隠れている', { vis: false }], ['大きさ0', { w: 0 }], ['disabled', { disabled: true }], ['aria-disabled', { aria: 'true' }], ['display none', { style: { display: 'none' } }], ['visibility hidden', { style: { visibility: 'hidden' } }], ['透明', { style: { opacity: '0' } }], ['押せない指定', { style: { pointerEvents: 'none' } }], ['プレーヤーの外', { inside: false }], ['ボタンでない', { tagName: 'A' }], ['ボタンでないdiv', { tagName: 'DIV' }]])
  check('押せない状態では押さない: ' + n, () => { const b = btn(o); eq('wait', skip(win({ btns: [b] }), true)); eq(0, b.clicks); });
check('秒読み中は待ち、押せるようになったら押す', () => { const b = btn({ disabled: true }), w = win({ btns: [b] }); eq('wait', skip(w, true)); b.disabled = false; eq('pressed', skip(w, true)); eq(1, b.clicks); });
check('効かなくても2回は押さない', () => { const b = btn(), w = win({ btns: [b] }); eq('pressed', skip(w, true)); for (let i = 0; i < 20; i++) eq('ng', skip(w, true)); eq(1, b.clicks); });
check('効いて広告が終わり、次の広告では また押す', () => { const b = btn(), w = win({ btns: [b] }); b.onclick = () => { w.ad = false; }; eq('pressed', skip(w, true)); eq('none', skip(w, true)); w.ad = true; w.btns = [btn()]; eq('pressed', skip(w, true)); eq(1, w.btns[0].clicks); });
check('続けて2本目の広告（ボタンが一度消えて出直す）でも押す', () => { const b = btn(), w = win({ btns: [b] }); eq('pressed', skip(w, true)); b.vis = false; eq('wait', skip(w, true)); b.vis = true; eq('pressed', skip(w, true)); eq(2, b.clicks); });
check('ボタンが作り直されても、同じ広告で押し続けない（1分に3回まで）', () => { const w = win({}); let n = 0; for (let i = 0; i < 12; i++) { const b = btn(); w.btns = [b]; skip(w, true); n += b.clicks; w.btns = []; skip(w, true); } if (n > 3) throw new Error('回数 ' + n); });
check('複数あっても押すのは1つ', () => { const a = btn(), b = btn({ cls: 'ytp-ad-skip-button' }); skip(win({ btns: [a, b] }), true); eq(1, a.clicks + b.clicks); });
check('確認の枠が見えていれば押さない', () => { const b = btn(); skip(win({ btns: [b], dialog: true }), true); eq(0, b.clicks); });
check('人が一時停止していれば押さない', () => { const b = btn(); skip(win({ btns: [b], paused: true, intent: true }), true); eq(0, b.clicks); });
for (const h of ['https://www.youtube.com.evil.example/watch?v=RY11iULaX7E', 'https://evil.example/watch?v=RY11iULaX7E', 'http://www.youtube.com/watch?v=RY11iULaX7E', 'http://127.0.0.1:8787/mp3', 'https://accounts.google.com/', 'https://consent.youtube.com/m', 'https://www.youtube.com/', 'https://www.youtube.com/shorts/abc'])
  check('対象外では押さない ' + h, () => { const b = btn(); eq('none', skip(win({ href: h, btns: [b] }), true)); eq(0, b.clicks); });
check('プレーヤーが無ければ何もしない', () => { const b = btn(); eq('none', skip(win({ player: false, btns: [b] }), true)); eq(0, b.clicks); });
check('例外でも落ちない', () => { eq('none', skip({ get document() { throw new Error('x'); }, location: {} }, true)); eq('none', skip(null, true)); });
check('押したとき例外でも落ちず、押し直さない', () => { const b = btn(), w = win({ btns: [b] }); b.onclick = () => { throw new Error('x'); }; skip(w, true); skip(w, true); eq(1, b.clicks); });
check('ソースに偽装・早送り・通信・隠す処理が無い', () => { for (const x of ['dispatchEvent', 'MouseEvent', 'TouchEvent', 'PointerEvent', 'currentTime', 'playbackRate', 'fetch(', 'XMLHttpRequest', '.remove(', 'display =', 'innerHTML', 'isTrusted', 'skipAd(', '.play(']) if (src.includes(x)) throw new Error(x); });
console.log(failed ? failed + ' FAILED' : 'ALL PASS (' + passed + ')');
process.exit(failed ? 1 : 0);
