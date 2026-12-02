// 待機中（画面オフ）は loop-watch が鳴らし直さないことのテスト。
// 実行: node tests/standby-loop.test.js
// 仕様: win.__kjSuspend === true の間、kjLoopTick は 'none' を返し play() を呼ばない。解除されたら従来どおり。
const fs = require('fs');
const path = require('path');
const src = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'loop-watch.js'), 'utf8');
const kjLoopTick = new Function(src + '\nreturn kjLoopTick;')();

let passed = 0, failed = 0;
function check(label, fn) {
  try { fn(); passed++; console.log('PASS ' + label); }
  catch (e) { failed++; console.log('FAIL ' + label + '  -> ' + e.message); }
}
function eq(e, a, m) { if (e !== a) throw new Error((m || '') + ' expected=' + e + ' actual=' + a); }
function media(o) {
  const m = Object.assign({ paused: false, ended: false, currentTime: 50, plays: 0 }, o);
  m.play = function () { m.plays++; m.paused = false; m.ended = false; return Promise.resolve(); };
  return m;
}
function win(href, m) {
  const store = {};
  return {
    location: { href },
    document: { querySelector: (sel) => (m && sel === m.tag ? m : null) },
    sessionStorage: { getItem: (k) => (k in store ? store[k] : null), setItem: (k, v) => { store[k] = String(v); } }
  };
}
const FAR = 1e9;

check('待機中は勝手に止まっても鳴らし直さない', () => {
  const m = media({ tag: 'audio', paused: true }); const w = win('http://127.0.0.1:8787/mp3', m); w.__kjSuspend = true;
  for (let t = 0; t <= 60000; t += 3000) eq('none', kjLoopTick(w, t, FAR));
  eq(0, m.plays);
});
check('待機中は曲が終わっても頭から鳴らさない', () => {
  const m = media({ tag: 'video', ended: true, paused: true }); const w = win('https://www.youtube.com/watch?v=A', m); w.__kjSuspend = true;
  for (let t = 0; t <= 60000; t += 3000) eq('none', kjLoopTick(w, t, FAR));
  eq(0, m.plays);
});
check('待機が解けたら、解けた時から数えて従来どおり8秒後に鳴らし直す', () => {
  const m = media({ tag: 'audio', paused: true }); const w = win('http://127.0.0.1:8787/mp3', m); w.__kjSuspend = true;
  kjLoopTick(w, 0, FAR); kjLoopTick(w, 30000, FAR);
  w.__kjSuspend = false;
  eq('none', kjLoopTick(w, 31000, FAR));
  eq('none', kjLoopTick(w, 35000, FAR));
  eq('resume', kjLoopTick(w, 39000, FAR)); eq(1, m.plays);
});
check('__kjSuspend が無いページは従来どおり', () => {
  const m = media({ tag: 'audio', paused: true }); const w = win('http://127.0.0.1:8787/mp3', m);
  eq('none', kjLoopTick(w, 0, FAR)); eq('resume', kjLoopTick(w, 8000, FAR));
});

console.log('standby-loop: ' + passed + ' passed, ' + failed + ' failed');
process.exit(failed ? 1 : 0);
