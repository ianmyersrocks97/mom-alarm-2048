import {newGame, move, encode, decode, WIN_TIER, WIN_VALUE, SIZE} from './board.js';
import {mountComputer} from './computer.js';

const $ = id => document.getElementById(id);
const native = window.MomAlarmNative;

// ---- native bridge: small versioned request/response contract (context, persist, solved, lost, setAlarm, permissions) ----
const waiting = new Map();
let seq = 0;
if (native) native.onmessage = e => { const r = JSON.parse(e.data); waiting.get(r.id)?.(r); waiting.delete(r.id); };
const call = (type, extra = {}) => new Promise(resolve => {
  if (!native) return resolve(devStub(type, extra)); // plain-browser preview only
  const id = ++seq; waiting.set(id, resolve);
  native.postMessage(JSON.stringify({v: 1, id, type, ...extra}));
});
const dev = {sched: null, free: {token: 'dev', snapshot: null, score: 0, moves: 0}};
function devStub(type, m) {
  if (type === 'setAlarm') dev.sched = {hour: m.hour, minute: m.minute, armed: true, nextDue: Date.now() + 864e5};
  if (type === 'persist' && !m.occId) dev.free = {token: 'dev', snapshot: m.snapshot, score: m.score, moves: m.moves};
  return {ok: true, ctx: {tier: WIN_TIER, value: WIN_VALUE, notify: true, exact: true, sched: dev.sched, free: dev.free}};
}

let ctx = null, mode = 'menu', game = null, sess = null, busy = Promise.resolve();
const show = name => { for (const s of ['menu', 'time', 'play']) $(s).hidden = s !== name; };
const pad = n => String(n).padStart(2, '0');

function paintMenu() {
  const s = ctx.sched, st = $('status');
  if (!s) st.textContent = 'No alarm set. Free play is always open.';
  else {
    const t = `${pad(s.hour)}:${pad(s.minute)}`;
    st.textContent = s.armed ? `Armed: daily at ${t} (device time).` : `Set for ${t} but NOT armed. Open Set alarm to fix permissions.`;
  }
  $('alarmgo').hidden = !ctx.alarm;
  $('start').textContent = ctx.alarm ? 'Free play' : 'Start';
}

function paintTime() {
  const s = ctx.sched;
  if (s) $('when').value = `${pad(s.hour)}:${pad(s.minute)}`;
  const why = !ctx.notify ? 'Notifications are blocked.' : !ctx.exact ? 'Exact alarms are not allowed.' : '';
  $('perm').hidden = !why;
  $('armstate').textContent = !s ? 'Not set yet.' : s.armed ? `Armed. Next: ${new Date(s.nextDue).toLocaleString()}` : `Not armed. ${why}`;
}

async function refreshCtx() {
  const r = await call('context');
  if (r.ok) ctx = r.ctx;
  return ctx;
}

/** Called by native on resume / notification tap / permission return. An active alarm always wins over free play (free state is already persisted). */
window.momRefresh = async () => {
  await refreshCtx();
  // Every context call re-issues native tokens: keep the live session on the fresh one, or its next persist/solve would be rejected as stale.
  if (mode === 'alarm' && ctx.alarm && sess?.boardId === ctx.alarm.boardId) sess.token = ctx.alarm.token;
  else if (mode === 'free') sess.token = ctx.free.token;
  if (ctx.alarm && mode !== 'alarm' && mode !== 'won') return enter('alarm');
  if (!ctx.alarm && mode === 'alarm') { $('msg').textContent = ''; return goMenu(); }
  if (mode === 'menu') paintMenu(); else if (mode === 'time') paintTime();
};
window.momBack = () => { if (mode === 'menu') return false; goMenu(); return true; };

function goMenu() { mode = 'menu'; paintMenu(); show('menu'); }

function persist() {
  const s = sess;
  busy = busy.then(() => call('persist', {occId: s.occId, boardId: s.boardId, token: s.token, snapshot: encode(game), score: game.score, moves: game.moves}))
    .then(r => { if (!r.ok && r.err === 'stale') return window.momRefresh(); });
  return busy;
}

async function enter(kind) {
  if (!ctx) await refreshCtx();
  const src = kind === 'alarm' ? ctx.alarm : ctx.free;
  if (!src) return goMenu();
  mode = kind;
  sess = kind === 'alarm' ? {occId: src.occId, boardId: src.boardId, token: src.token} : {occId: null, boardId: null, token: src.token};
  game = (src.snapshot && decode(src.snapshot)) || null;
  if (!game) { game = newGame(); await persist(); } // persist a fresh board at once so a recreated Activity restores THIS board
  else { game.score = src.score || game.score; game.moves = src.moves || game.moves; }
  $('mode').textContent = kind === 'alarm' ? 'ALARM' : 'FREE PLAY';
  $('msg').textContent = kind === 'alarm' ? 'Merge a 2048 tile to silence it.' : 'Free play. Never touches the alarm.';
  show('play'); draw();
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
  if (game.over) { if (mode === 'free') { game = newGame(); await persist(); $('msg').textContent = 'New free board.'; draw(); } return; }
  const r = move(game, dir);
  if (!r.changed) return;
  game = r.game; draw();
  await persist();
  if (r.won) {
    if (mode === 'alarm') {
      const res = await call('solved', {occId: sess.occId, boardId: sess.boardId, token: sess.token, tier: WIN_TIER, value: WIN_VALUE});
      if (res.ok) { mode = 'won'; await refreshCtx(); $('msg').textContent = '2048! Alarm silenced until tomorrow.'; setTimeout(() => { if (mode === 'won') goMenu(); }, 2500); }
      else { $('msg').textContent = 'Alarm changed under you.'; window.momRefresh(); }
    } else $('msg').textContent = '2048! Free play: your alarm is unaffected.';
  } else if (game.over) {
    if (mode === 'alarm') {
      const res = await call('lost', {occId: sess.occId, boardId: sess.boardId, token: sess.token});
      if (res.ok) { ctx = res.ctx; $('msg').textContent = 'No moves. New board, same alarm.'; setTimeout(() => enter('alarm'), 1200); } // same occurrence, fresh attempt
    } else $('msg').textContent = 'No moves. Tap the board for a new one.';
  }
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

$('start').onclick = () => enter('free');
$('alarmgo').onclick = () => enter('alarm');
$('setalarm').onclick = () => { mode = 'time'; paintTime(); show('time'); };
$('timeback').onclick = goMenu;
$('playback').onclick = goMenu; // leaving never completes anything
$('perm').onclick = () => call('permissions');
$('save').onclick = async () => {
  const [h, m] = $('when').value.split(':').map(Number);
  if (!Number.isInteger(h) || !Number.isInteger(m)) return;
  const r = await call('setAlarm', {hour: h, minute: m});
  if (r.ok) ctx = r.ctx;
  paintTime();
  if (!ctx.notify || !ctx.exact) call('permissions'); // permission flow starts right after the first save
};

function size(lw, lh) {
  $('app').style.setProperty('--bs', Math.max(96, Math.min(lw - 44 - 16, lh - 44 - 66)) + 'px');
}
function boot() {
  $('app').style.setProperty('--bs', '150px');
  mountComputer($('stage'), $('screen'), $('glass'), (lw, lh) => size(lw, lh)).then(r => { if (!r.ok) { document.body.classList.add('flat'); size(300, 260); } });
  refreshCtx().then(() => { ctx.alarm ? enter('alarm') : goMenu(); });
}
boot();
