// 音楽停止の観測 kjProbe と、特別な画面で再生を呼ばないことのテスト。実行: node tests/stop-probe.test.js
// kjProbe(win, tick) は '|' 区切り21項目:
// v1|tick|page|media|paused|ended|seeking|pos|dur|ready|net|err|muted|vol|ad|site|vid|list|index|intent|live
// page: ok/consent/login/age/error/dialog/confirm/unknown  真偽: 1/0/?  ad: 1/0/?  site: yt/mp3/other  取れない値は ?
const fs = require('fs'), path = require('path');
const src = fs.readFileSync(path.join(__dirname, '..', 'app/src/main/assets/loop-watch.js'), 'utf8');
const api = new Function(src + '\nreturn {tick:kjLoopTick, probe: typeof kjProbe==="function"?kjProbe:function(){return ""}};')();
let passed = 0, failed = 0;
function check(l, f) { try { f(); passed++; console.log('PASS ' + l); } catch (e) { failed++; console.log('FAIL ' + l + ' -> ' + e.message); } }
function eq(e, a) { if (e !== a) throw new Error('expected=' + e + ' actual=' + a); }
const K = 'v1 tick page media paused ended seeking pos dur ready net err muted vol ad site vid list index intent live'.split(' ');
const P = (w) => { const a = String(api.probe(w, 'none')).split('|'); eq(21, a.length); return Object.fromEntries(K.map((k, i) => [k, a[i]])); };
const V = 'RY11iULaX7E';
function el(visible, cls) { return { getClientRects: () => (visible ? [1] : []), offsetParent: visible ? {} : null, classList: { contains: (c) => (cls || '').split(' ').includes(c) } }; }
function video(o) { const m = Object.assign({ paused: false, ended: false, seeking: false, currentTime: 12.5, duration: 200, readyState: 2, networkState: 2, error: null, muted: false, volume: 1, plays: 0 }, o); m.play = () => { m.plays++; return Promise.resolve(); }; return m; }
// els: セレクタの一部 → 要素
function win(href, m, els) {
  const u = new URL(href);
  const all = (sel) => { const r = []; if (m && /(^|[\s,])video/.test(sel)) r.push(m); for (const k in (els || {})) if (sel.includes(k)) r.push(els[k]); return r; };
  return { location: { href, hostname: u.hostname, pathname: u.pathname, search: u.search, protocol: u.protocol }, document: { querySelector: (s) => all(s)[0] || null, querySelectorAll: all, title: 'ひみつの題名' }, getComputedStyle: () => ({ display: 'block', visibility: 'visible' }), sessionStorage: { getItem: () => null, setItem: () => {} } };
}
const W = 'https://www.youtube.com/watch?v=' + V;
const player = (c) => ({ 'html5-video-player': el(true, 'html5-video-player ' + (c || '')) });
check('ふつうの再生', () => { const p = P(win(W + '&list=PLx&index=3&si=zzz', video(), player())); eq('v1', p.v1); eq('ok', p.page); eq('1', p.media); eq('0', p.paused); eq('12.5', p.pos); eq('2', p.ready); eq('0', p.ad); eq('yt', p.site); eq(V, p.vid); eq('PLx', p.list); eq('3', p.index); });
check('広告中', () => eq('1', P(win(W, video(), player('ad-showing'))).ad));
check('プレーヤーが見つからなければ広告は判定不能', () => eq('?', P(win(W, video(), {})).ad));
check('プレーヤーが見つからなければ画面は不明', () => eq('unknown', P(win(W, video(), {})).page));
check('見えているエラー枠', () => eq('error', P(win(W, video(), Object.assign(player(), { 'ytp-error': el(true) }))).page));
check('隠れたエラー枠は誤判定しない', () => eq('ok', P(win(W, video(), Object.assign(player(), { 'ytp-error': el(false) }))).page));
check('見えている確認の枠', () => eq('dialog', P(win(W, video(), Object.assign(player(), { 'yt-confirm-dialog-renderer': el(true) }))).page));
check('同意', () => eq('consent', P(win('https://consent.youtube.com/m?x=1', null)).page));
check('ログイン', () => eq('login', P(win('https://accounts.google.com/signin', null)).page));
check('確認（ボット）', () => eq('confirm', P(win('https://www.google.com/sorry/index?q=himitsu', null)).page));
check('動画なし', () => { const p = P(win(W, null, player())); eq('0', p.media); eq('?', p.pos); });
check('エラー番号だけ', () => eq('2', P(win(W, video({ error: { code: 2, message: 'https://x/?himitsu' } }), player())).err));
check('ライブは長さ Infinity を ? にする', () => eq('?', P(win(W, video({ duration: Infinity }), player())).dur));
check('MP3ページ', () => eq('mp3', P(win('http://127.0.0.1:8787/mp3', video())).site));
check('似たホストは other・ID を出さない', () => { const p = P(win('https://www.youtube.com.evil.example/watch?v=' + V, video())); eq('other', p.site); eq('?', p.vid); });
check('不正なID・区切り文字を混ぜた list は ?', () => { const p = P(win('https://www.youtube.com/watch?v=abc&list=a%7Cb', video(), player())); eq('?', p.vid); eq('?', p.list); });
check('題名・検索語・si は出ない', () => { const s = api.probe(win('https://www.google.com/search?q=himitsu&si=zzz', null), 'none'); if (!s || /himitsu|zzz|ひみつ/.test(s)) throw new Error(s || '空'); });
check('例外でも落ちない', () => { const s = api.probe({ get document() { throw new Error('x'); }, location: {} }, 'none'); if (typeof s !== 'string' || s.split('|').length !== 21) throw new Error(String(s)); });
const tick2 = (w) => { api.tick(w, 0, 1e9); return api.tick(w, 9000, 1e9); };
for (const [n, e] of [['エラー', 'ytp-error'], ['確認', 'yt-confirm-dialog-renderer']]) {
  check(n + '画面が確実なら自動再開しない', () => { const m = video({ paused: true }); eq('none', tick2(win(W, m, Object.assign(player(), { [e]: el(true) })))); eq(0, m.plays); });
  check(n + '画面が確実なら頭からの再生もしない', () => { const m = video({ paused: true, ended: true }); eq('none', tick2(win(W, m, Object.assign(player(), { [e]: el(true) })))); eq(0, m.plays); });
}
check('画面が不明なら従来どおり再開', () => { const m = video({ paused: true }); eq('resume', tick2(win(W, m, {}))); eq(1, m.plays); });
check('intent: 操作直後の停止は 1、それ以外は 0', () => { const a = win(W, video({ paused: true }), player()); api.tick(a, 0, 1000); eq('1', P(a).intent); const b = win(W, video({ paused: true }), player()); api.tick(b, 0, 1e9); eq('0', P(b).intent); });
check('live: 見えているライブの印', () => { eq('1', P(win(W, video(), Object.assign(player(), { 'ytp-live': el(true) }))).live); eq('0', P(win(W, video(), player())).live); eq('?', P(win(W, video(), {})).live); });
check('2つ目の枠が見えていれば確認画面', () => { const w = win(W, video(), player()); const q = w.document.querySelectorAll; w.document.querySelectorAll = (s) => s.includes('yt-confirm-dialog-renderer') ? [el(false), el(true)] : q(s); w.document.querySelector = (s) => w.document.querySelectorAll(s)[0] || null; eq('dialog', P(w).page); });
console.log(failed ? failed + ' FAILED' : 'ALL PASS (' + passed + ')');
process.exit(failed ? 1 : 0);
