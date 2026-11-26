import {newGame, move, encode, decode, WIN_TIER, WIN_VALUE, SIZE} from './board.js';
import {mountComputer} from './computer.js';
import {adapter, call, setFallback} from './android-adapter.js';
import {HOLD_MS} from './stages.js';
import {icon} from './ui/glyphs.js';

const $ = id => document.getElementById(id);
$('playback').innerHTML = icon('back'); $('stop').innerHTML = icon('octagon');   // wordless play screen; names stay in aria-label
const native = window.MomAlarmNative;

// ---- plain-browser preview only: a tiny in-memory stand-in so the page renders outside the APK ----
const dev = {free: {token: 'dev', snapshot: null, score: 0, moves: 0}};
setFallback((type, m) => {
  if (type === 'persist' && !m.occId) dev.free = {token: 'dev', snapshot: m.snapshot, score: m.score, moves: m.moves};
  return {ok: true, ctx: {stage: 1, tier: WIN_TIER, value: WIN_VALUE, alarms: [], free: dev.free}, data: []};
});

let ctx = null, mode = 'menu', game = null, sess = null, busy = Promise.resolve(), unlockAt = 0, lw = 300, lh = 260, leftPlayAt = 0, settingsUi = null;

/**
 * Two views. "menu" = the wordless settings UI (lane V, `ui/`) full-bleed over everything, with MOM's face behind it; it consumes only the contract adapter.
 * "play" = the 2048 board in the 3D computer's screen (free play, or an occurrence-bound alarm board with the 3 s hold emergency stop).
 */
const show = name => { $('settings').hidden = name !== 'menu'; $('play').hidden = name !== 'play'; $('screen').style.visibility = name === 'play' ? 'visible' : 'hidden'; };

/** The one in-app logo (game header) always shows the app-wide stage. */
function paintLogo(stage) {
  for (const i of document.querySelectorAll('.logo')) { i.src = `stage/stage${stage}.png`; i.alt = `Reminder stage ${stage} of 4`; }
}
async function tick() {
  if (document.hidden || !native) return;
  const r = await call('stage');
  if (!r.ok) return;
  paintLogo(r.ctx.stage); unlockAt = r.ctx.unlockAt;
}
setInterval(tick, 2000);

async function refreshCtx(occ) {
  const r = await call('context', occ ? {occId: occ} : {});
  if (r.ok) { ctx = r.ctx; unlockAt = ctx.unlockAt || 0; paintLogo(ctx.stage || 1); }
  return ctx;
}

/** Called by native on resume / notification tap / full-screen launch. An active alarm wins over the settings view (free state is already persisted). */
window.momRefresh = async () => {
  await refreshCtx(mode === 'alarm' ? sess?.occId : null);
  // Every context call re-issues the token of the alarm shown: keep the live session on the fresh one, or its next persist/solve would be rejected as stale.
  if (mode === 'alarm' && ctx.alarm && sess?.boardId === ctx.alarm.boardId) sess.token = ctx.alarm.token;
  else if (mode === 'free') sess.token = ctx.free.token;
  if (ctx.alarm && mode === 'menu' && Date.now() - leftPlayAt > 30000) return enter('alarm'); // direct board, unless the person just left it on purpose
  if (!ctx.alarm && mode === 'alarm') { $('msg').textContent = ''; return goMenu(); }
  if (mode === 'alarm') paintActs();
};
/** The settings UI's "play" action: the occurrence-bound board, or free play. */
window.momPlay = occ => { if (occ) enter('alarm', occ); else enter('free'); };
window.momBack = () => { if (mode === 'menu') return false; goMenu(); return true; };

function goMenu() { if (mode === 'alarm' || mode === 'free' || mode === 'won') leftPlayAt = Date.now(); mode = 'menu'; show('menu'); adapter.snapshot(); settingsUi?.refresh?.(); }

/** The Emergency stop row is always there on an alarm. */
function paintActs() {
  $('acts').hidden = !(mode === 'alarm' && ctx?.alarm);
  relayout();
}

function persist() {
  const s = sess;
  busy = busy.then(() => call('persist', {occId: s.occId, boardId: s.boardId, token: s.token, snapshot: encode(game), score: game.score, moves: game.moves}))
    .then(r => { if (!r.ok && r.err === 'stale') return window.momRefresh(); });
  return busy;
}

async function enter(kind, occ) {
  if (!ctx || occ) await refreshCtx(occ);
  const src = kind === 'alarm' ? ctx.alarm : ctx.free;
  if (!src) return goMenu();
  mode = kind;
  sess = kind === 'alarm' ? {occId: src.occId, boardId: src.boardId, token: src.token} : {occId: null, boardId: null, token: src.token};
  game = (src.snapshot && decode(src.snapshot)) || null;
  if (!game) { game = newGame(); await persist(); } // persist a fresh board at once so a recreated Activity restores THIS board
  else { game.score = src.score || game.score; game.moves = src.moves || game.moves; }
  $('mode').innerHTML = icon(kind === 'alarm' ? 'bell' : 'board2048');
  $('msg').textContent = kind === 'alarm' ? 'Play 2048 to the end (win or lose) to dismiss this reminder.' : 'Free play. Never touches the alarm.';
  show('play'); draw(); paintActs();
  acked = false; // the first touch below silences the current sound; it never dismisses anything
  if (kind === 'alarm' && game.over) await finishLoss(); // a restored board with no moves left is a genuine loss
}

function draw() {
  const b = $('board');
  b.replaceChildren(...game.board.flat().map(t => {
    const d = document.createElement('div'); d.className = 'cell';
    if (t) { d.dataset.t = t; d.style.setProperty('--t', t); d.textContent = '$' + 2 ** (t - 1); }
    return d;
  }));
  $('score').textContent = '$' + game.score.toLocaleString();
}

async function step(dir) {
  if (mode !== 'alarm' && mode !== 'free') return;
  if (game.over) { if (mode === 'alarm') return finishLoss(); if (mode === 'free') { game = newGame(); await persist(); $('msg').textContent = 'New free board.'; draw(); } return; }
  const r = move(game, dir);
  if (!r.changed) return;
  game = r.game; draw();
  await persist();
  if (r.won) {
    if (mode === 'alarm') {
      const res = await call('solved', {occId: sess.occId, boardId: sess.boardId, token: sess.token, tier: WIN_TIER, value: WIN_VALUE});
      if (res.ok) dismissed('2048! This reminder is dismissed; tomorrow stays scheduled.');
      else { $('msg').textContent = 'Alarm changed under you.'; window.momRefresh(); }
    } else $('msg').textContent = '2048! Free play: your alarm is unaffected.';
  } else if (game.over) {
    if (mode === 'alarm') await finishLoss(); else $('msg').textContent = 'No moves. Tap the board for a new one.';
  }
}

/** Native re-checks the persisted board (full AND no move in any direction) before it dismisses anything. */
async function finishLoss() {
  const res = await call('lost', {occId: sess.occId, boardId: sess.boardId, token: sess.token});
  if (res.ok) dismissed('No moves left. This reminder is dismissed; tomorrow stays scheduled.');
  else window.momRefresh();
}
function dismissed(text) {
  mode = 'won'; $('acts').hidden = true; refreshCtx(); $('msg').textContent = text;
  setTimeout(() => { if (mode === 'won') goMenu(); }, 2500);
}

// ---- input: swipes/arrows act on the board only; nothing here rotates or scrolls the computer ----
const board = $('board');
let down = null;
board.addEventListener('pointerdown', e => { down = [e.clientX, e.clientY]; board.setPointerCapture?.(e.pointerId); });
board.addEventListener('pointerup', e => {
  if (!down) return;
  const dx = e.clientX - down[0], dy = e.clientY - down[1]; down = null;
  if (Math.abs(dx) < 24 && Math.abs(dy) < 24) { if (game?.over) step('left'); return; }
  step(Math.abs(dx) > Math.abs(dy) ? (dx > 0 ? 'right' : 'left') : (dy > 0 ? 'down' : 'up'));
});
board.addEventListener('pointercancel', () => { down = null; });
addEventListener('keydown', e => {
  const d = {ArrowLeft: 'left', ArrowRight: 'right', ArrowUp: 'up', ArrowDown: 'down'}[e.key];
  if (d && !$('play').hidden) { e.preventDefault(); step(d); }
});

$('playback').onclick = goMenu; // leaving never completes anything
let acked = true;
$('screen').addEventListener('pointerdown', () => { // a touch on the alarm screen = you are looking at it. A full-screen launch alone is not.
  if (mode === 'alarm' && !acked && sess) { acked = true; call('ack', {occId: sess.occId, boardId: sess.boardId, token: sess.token}); }
}, true);
/** Emergency stop: a deliberate ~3 s hold, available at every stage (game screen and Settings). Ends THIS occurrence only; the reminder stays on. */
function holdToStop(btn) {
  const label = btn.textContent; let t0 = 0, timer = 0;
  const cancel = () => { clearInterval(timer); timer = 0; btn.textContent = label; };
  btn.addEventListener('pointerdown', e => {
    e.preventDefault(); t0 = Date.now();
    timer = setInterval(async () => {
      const held = Date.now() - t0;
      if (held < HOLD_MS) { btn.textContent = `Hold... ${Math.ceil((HOLD_MS - held) / 1000)}`; return; }
      cancel();
      const a = ctx?.alarm;
      if (!a) return;
      if (await adapter.emergencyStop(a.occId, held)) { await refreshCtx(); goMenu(); } else window.momRefresh();
    }, 100);
  });
  for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) btn.addEventListener(ev, cancel);
}
holdToStop($('stop'));
function size(w, h) { lw = w; lh = h; relayout(); }
function relayout() { // the Stop / Task done row costs board height only while it is shown
  $('app').style.setProperty('--bs', Math.max(96, Math.min(lw - 44 - 16, lh - 44 - 66 - ($('acts').hidden ? 0 : 36))) + 'px');
}
function boot() {
  $('app').style.setProperty('--bs', '150px');
  mountComputer($('stage'), $('screen'), $('glass'), (lw, lh) => size(lw, lh)).then(r => { if (!r.ok) { document.body.classList.add('flat'); size(300, 260); } });
  import('./ui/settings.js').then(m => { settingsUi = m.mountSettings($('settings'), adapter); }).catch(e => console.log('settings ui failed: ' + e));
  refreshCtx().then(() => { if (ctx.alarm) enter('alarm'); else goMenu(); });
}
boot();
