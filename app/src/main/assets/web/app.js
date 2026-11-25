import {newGame, move, encode, decode, WIN_TIER, WIN_VALUE, SIZE} from './board.js';
import {mountComputer} from './computer.js';

const $ = id => document.getElementById(id);
const native = window.MomAlarmNative;

// ---- native bridge: small versioned request/response contract (context, persist, ack, solved, taskDone, stop, lost, arm, preview, permissions) ----
const waiting = new Map();
let seq = 0;
if (native) native.onmessage = e => { const r = JSON.parse(e.data); waiting.get(r.id)?.(r); waiting.delete(r.id); };
const call = (type, extra = {}) => new Promise(resolve => {
  if (!native) return resolve(devStub(type, extra)); // plain-browser preview only
  const id = ++seq; waiting.set(id, resolve);
  native.postMessage(JSON.stringify({v: 1, id, type, ...extra}));
});
const dev = {sched: null, free: {token: 'dev', snapshot: null, score: 0, moves: 0}};
const DEV_SOUNDS = [['adhd_air_horn', 'Air Horn'], ['adhd_train_horn', 'Train Horn'], ['adhd_industrial_buzzer', 'Industrial Buzzer'], ['adhd_crash_alarm', 'Crash Alarm']].map(([id, name]) => ({id, name}));
function devStub(type, m) {
  if (type === 'arm') dev.sched = {hour: m.hour, minute: m.minute, armed: true, nextDue: Date.now() + 864e5, cfg: m.cfg, confirmedAt: Date.now(), legacy: false};
  if (type === 'persist' && !m.occId) dev.free = {token: 'dev', snapshot: m.snapshot, score: m.score, moves: m.moves};
  return {ok: true, ctx: {tier: WIN_TIER, value: WIN_VALUE, notify: true, exact: true, fullScreenOk: true, sounds: DEV_SOUNDS, sched: dev.sched, free: dev.free}};
}

let ctx = null, mode = 'menu', game = null, sess = null, busy = Promise.resolve(), puzzleDone = false, lw = 300, lh = 260, previewing = null, previewTimer = 0;
const show = name => { for (const s of ['menu', 'time', 'play']) $(s).hidden = s !== name; };
const pad = n => String(n).padStart(2, '0');

function paintMenu() {
  const s = ctx.sched, st = $('status');
  if (!s) st.textContent = 'No alarm set. Free play is always open.';
  else {
    const t = `${pad(s.hour)}:${pad(s.minute)}`;
    const snd = ctx.sounds?.find(x => x.id === s.cfg?.sound)?.name;
    st.textContent = s.legacy ? `Alarm at ${t} runs as silent notices. Open Set alarm to pick a sound and arm it.`
      : s.armed ? `Armed: daily at ${t}, ${snd || 'no sound'}${s.cfg?.task ? `, task: ${s.cfg.task}` : ''}.` : `Set for ${t} but NOT armed. Open Set alarm to fix permissions.`;
  }
  $('alarmgo').hidden = !ctx.alarm;
  $('start').textContent = ctx.alarm ? 'Free play' : 'Start';
}

const onOff = b => b ? 'ON' : 'OFF';
/** Live permission/arming status. Safe to repaint any time (never touches what the person is editing). */
function paintTime() {
  const s = ctx.sched;
  const why = !ctx.notify ? 'Notifications are blocked.' : !ctx.exact ? 'Exact alarms are not allowed.' : '';
  $('perm').hidden = !why;
  $('perms').textContent = `Notifications ${onOff(ctx.notify)} - Exact alarms ${onOff(ctx.exact)} - Full-screen ${onOff(ctx.fullScreenOk)}`;
  $('fsallow').hidden = !$('fullScreen').checked || ctx.fullScreenOk;
  $('armstate').textContent = !s ? 'Not set yet.' : s.legacy ? 'Needs your review: pick a sound and arm it.'
    : s.armed ? `Armed. Next: ${new Date(s.nextDue).toLocaleString()}` : `Not armed. ${why}`;
}

/** Fill the form from the armed alarm. A new alarm (or one migrated without a sound) starts with NO sound selected. */
function openTime() {
  const s = ctx.sched, c = s?.cfg;
  $('when').value = s ? `${pad(s.hour)}:${pad(s.minute)}` : '07:00';
  $('task').value = c?.task || '';
  $('followUps').checked = !!c?.followUps && !s?.legacy;
  $('intensity').value = String(c?.intensity || 3);
  $('tandem').checked = !!c?.tandem; $('vibrate').checked = !!c?.vibrate; $('fullScreen').checked = !!c?.fullScreen;
  const box = $('sounds');
  box.querySelectorAll('.snd').forEach(n => n.remove());
  for (const x of ctx.sounds || []) {
    const row = document.createElement('div'); row.className = 'snd';
    const lab = document.createElement('label');
    const r = document.createElement('input'); r.type = 'radio'; r.name = 'snd'; r.value = x.id; r.checked = x.id === c?.sound;
    r.onchange = () => { stopPreview(); $('save').disabled = false; };
    lab.append(r, ' ' + x.name);
    const pv = document.createElement('button'); pv.type = 'button'; pv.className = 'alt'; pv.textContent = '\u25B6'; pv.dataset.id = x.id;
    pv.setAttribute('aria-label', `Preview ${x.name}`);
    pv.onclick = () => togglePreview(x.id);
    row.append(lab, pv); box.append(row);
  }
  $('save').disabled = !c?.sound;
  paintTime();
}

/** Plays only on tap; a second tap on the playing sound stops it. */
async function togglePreview(id) {
  const same = previewing === id;
  await stopPreview();
  if (same) return;
  const r = await call('preview', {sound: id});
  if (!r.ok) return;
  previewing = id;
  document.querySelector(`#sounds button[data-id="${id}"]`).textContent = '\u25A0';
  previewTimer = setTimeout(stopPreview, 8000); // longest clip is 7.4 s; native also stops on pause
}
async function stopPreview() {
  clearTimeout(previewTimer);
  if (previewing) { previewing = null; document.querySelectorAll('#sounds button').forEach(b => { b.textContent = '\u25B6'; }); await call('previewStop'); }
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
  if (mode === 'menu') paintMenu(); else if (mode === 'time') paintTime(); else if (mode === 'alarm') paintActs();
};
window.momBack = () => { if (mode === 'menu') return false; goMenu(); return true; };

function goMenu() { stopPreview(); mode = 'menu'; paintMenu(); show('menu'); }

/** Stop is always there on an alarm; Task done only after the puzzle on a task-labelled alarm. */
function paintActs() {
  const a = mode === 'alarm' && ctx?.alarm;
  $('acts').hidden = !a; $('taskdone').hidden = !(a && ctx.alarm.task && puzzleDone);
  relayout();
}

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
  puzzleDone = kind === 'alarm' && !!src.puzzleSolved;
  game = (src.snapshot && decode(src.snapshot)) || null;
  if (!game) { game = newGame(); await persist(); } // persist a fresh board at once so a recreated Activity restores THIS board
  else { game.score = src.score || game.score; game.moves = src.moves || game.moves; }
  $('mode').textContent = kind === 'alarm' ? 'ALARM' : 'FREE PLAY';
  $('msg').textContent = kind === 'alarm' ? (puzzleDone ? `Puzzle done. Tap Task done${src.task ? `: ${src.task}` : ''}.` : (src.task ? `${src.task}. Merge a 2048 tile, then check it off.` : 'Merge a 2048 tile to silence it.')) : 'Free play. Never touches the alarm.';
  show('play'); draw(); paintActs();
  acked = false; // the first touch below acknowledges (sound stops, follow-ups wait); it is never a completion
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
  if (mode === 'alarm' && puzzleDone) return; // merged already: only Task done / Stop remain
  if (game.over) { if (mode === 'free') { game = newGame(); await persist(); $('msg').textContent = 'New free board.'; draw(); } return; }
  const r = move(game, dir);
  if (!r.changed) return;
  game = r.game; draw();
  await persist();
  if (r.won) {
    if (mode === 'alarm') {
      const res = await call('solved', {occId: sess.occId, boardId: sess.boardId, token: sess.token, tier: WIN_TIER, value: WIN_VALUE});
      if (res.ok && res.ctx?.alarm?.puzzleSolved) { // task-labelled alarm: the merge is only the puzzle half
        ctx = res.ctx; sess.token = ctx.alarm.token; puzzleDone = true;
        $('msg').textContent = `2048! Now confirm the real thing${ctx.alarm.task ? `: ${ctx.alarm.task}` : ''}.`; paintActs();
      } else if (res.ok) { mode = 'won'; $('acts').hidden = true; await refreshCtx(); $('msg').textContent = '2048! Alarm silenced until tomorrow.'; setTimeout(() => { if (mode === 'won') goMenu(); }, 2500); }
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
$('setalarm').onclick = () => { mode = 'time'; openTime(); show('time'); };
$('timeback').onclick = goMenu;
$('playback').onclick = goMenu; // leaving never completes anything
$('perm').onclick = () => call('permissions');
$('fsallow').onclick = () => call('fullScreen');
$('fullScreen').onchange = () => paintTime();
let acked = true;
$('screen').addEventListener('pointerdown', () => { // a touch on the alarm screen = you are looking at it. A full-screen launch alone is not.
  if (mode === 'alarm' && !acked && sess) { acked = true; call('ack', {occId: sess.occId, boardId: sess.boardId, token: sess.token}); }
}, true);
let stopArmed = 0;
$('stop').onclick = async () => { // Stop ends this campaign as incomplete; two taps so a stray touch cannot do it
  if (!stopArmed) { $('stop').textContent = 'Tap again to stop'; stopArmed = setTimeout(() => { stopArmed = 0; $('stop').textContent = 'Stop alarm'; }, 4000); return; }
  clearTimeout(stopArmed); stopArmed = 0; $('stop').textContent = 'Stop alarm';
  const r = await call('stop', {occId: sess.occId, boardId: sess.boardId, token: sess.token});
  if (r.ok) { ctx = r.ctx; $('msg').textContent = ''; goMenu(); $('status').textContent = 'Alarm stopped. Not completed. Tomorrow is still scheduled.'; } else window.momRefresh();
};
$('taskdone').onclick = async () => {
  const r = await call('taskDone', {occId: sess.occId, boardId: sess.boardId, token: sess.token});
  if (r.ok) { ctx = r.ctx; mode = 'won'; $('acts').hidden = true; $('msg').textContent = 'Checked off. Alarm silenced until tomorrow.'; setTimeout(() => { if (mode === 'won') goMenu(); }, 2500); } else window.momRefresh();
};
$('save').onclick = async () => {
  const [h, m] = $('when').value.split(':').map(Number);
  const sound = document.querySelector('#sounds input:checked')?.value;
  if (!Number.isInteger(h) || !Number.isInteger(m) || !sound) return; // a sound is always an active choice
  await stopPreview();
  const cfg = {sound, intensity: Number($('intensity').value), followUps: $('followUps').checked, vibrate: $('vibrate').checked,
    tandem: $('tandem').checked, fullScreen: $('fullScreen').checked, task: $('task').value.trim() || null};
  const r = await call('arm', {hour: h, minute: m, cfg}); // native shows the full "Arm this alarm" summary; Back changes nothing
  if (r.ok) ctx = r.ctx; else $('armstate').textContent = r.err === 'cancelled' ? 'Not armed. Nothing changed.' : 'Could not arm that.';
  if (r.ok) paintTime();
  if (r.ok && (!ctx.notify || !ctx.exact)) call('permissions'); // permission flow starts right after the first arm
};

function size(w, h) { lw = w; lh = h; relayout(); }
function relayout() { // the Stop / Task done row costs board height only while it is shown
  $('app').style.setProperty('--bs', Math.max(96, Math.min(lw - 44 - 16, lh - 44 - 66 - ($('acts').hidden ? 0 : 36))) + 'px');
}
function boot() {
  $('app').style.setProperty('--bs', '150px');
  mountComputer($('stage'), $('screen'), $('glass'), (lw, lh) => size(lw, lh)).then(r => { if (!r.ok) { document.body.classList.add('flat'); size(300, 260); } });
  refreshCtx().then(() => { ctx.alarm ? enter('alarm') : goMenu(); });
}
boot();
