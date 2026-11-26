import {newGame, move, encode, decode, WIN_TIER, WIN_VALUE, SIZE} from './board.js';
import {mountComputer} from './computer.js';

const $ = id => document.getElementById(id);
const native = window.MomAlarmNative;

// ---- native bridge: small versioned request/response contract (context, stage, persist, ack, solved, emergency, lost, turnOff, arm, preview, permissions) ----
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
  if (type === 'stage') return {ok: true, ctx: {stage: 1, unlockAt: 0}};
  if (type === 'arm') dev.sched = {hour: m.hour, minute: m.minute, armed: true, enabled: true, nextDue: Date.now() + 864e5, cfg: m.cfg, confirmedAt: Date.now(), legacy: false};
  if (type === 'persist' && !m.occId) dev.free = {token: 'dev', snapshot: m.snapshot, score: m.score, moves: m.moves};
  return {ok: true, ctx: {stage: 1, tier: WIN_TIER, value: WIN_VALUE, notify: true, exact: true, fullScreenOk: true, sounds: DEV_SOUNDS, sched: dev.sched, free: dev.free}};
}

let ctx = null, mode = 'menu', game = null, sess = null, busy = Promise.resolve(), unlockAt = 0, lw = 300, lh = 260, previewing = null, previewTimer = 0;
const show = name => { for (const s of ['menu', 'time', 'play']) $(s).hidden = s !== name; };
const pad = n => String(n).padStart(2, '0');

function paintMenu() {
  const s = ctx.sched, st = $('status');
  if (!s) st.textContent = 'No alarm set. Free play is always open.';
  else {
    const t = `${pad(s.hour)}:${pad(s.minute)}`;
    const snd = ctx.sounds?.find(x => x.id === s.cfg?.sound)?.name;
    st.textContent = !s.enabled ? `Alarm at ${t} is OFF. Open Set alarm and arm it to turn it back on.` : s.legacy ? `Alarm at ${t} runs as silent notices. Open Set alarm to pick a sound and arm it.`
      : s.armed ? `Armed: daily at ${t}, ${snd || 'no sound'}${s.cfg?.task ? `, \u201C${s.cfg.task}\u201D` : ''}${s.cfg?.followUps ? ', escalating' : ''}.` : `Set for ${t} but NOT armed. Open Set alarm to fix permissions.`;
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
  paintOff();
  $('armstate').textContent = !s ? 'Not set yet.' : !s.enabled ? 'Turned off. Review & arm to turn it back on.' : s.legacy ? 'Needs your review: pick a sound and arm it.'
    : s.armed ? `Armed. Next: ${new Date(s.nextDue).toLocaleString()}` : `Not armed. ${why}`;
}

const mmss = ms => { const s = Math.ceil(ms / 1000); return `${Math.floor(s / 60)}:${pad(s % 60)}`; };
/** Turn off alarm: locked (with a countdown) while an escalating occurrence is younger than 9:00 from its due time; native enforces the same rule. */
function paintOff() {
  const s = ctx.sched, left = unlockAt - Date.now();
  $('off').hidden = !s || !s.enabled;
  $('off').disabled = left > 0;
  $('offmsg').textContent = left > 0 ? `Turn off alarm and changing the time unlock in ${mmss(left)}. Emergency stop works any time.` : '';
  $('emerg2').hidden = !ctx.alarm;
}
/** The one in-app logo (menu + game header) always shows the app-wide stage; the countdown ticks with it. */
function paintLogo(stage) {
  for (const i of document.querySelectorAll('.logo')) { i.src = `stage/stage${stage}.png`; i.alt = `Reminder stage ${stage} of 4`; }
}
async function tick() {
  if (document.hidden || !native) return;
  const r = await call('stage');
  if (!r.ok) return;
  paintLogo(r.ctx.stage); unlockAt = r.ctx.unlockAt;
  if (ctx && mode === 'time') paintOff();
}
setInterval(tick, 2000);

/** Fill the form from the armed alarm. A new alarm (or one migrated without a sound) starts with NO sound selected. */
function openTime() {
  const s = ctx.sched, c = s?.cfg;
  $('when').value = s ? `${pad(s.hour)}:${pad(s.minute)}` : '07:00';
  $('task').value = c?.task || '';
  $('followUps').checked = !!c?.followUps && !s?.legacy;
  $('vibrate').checked = !!c?.vibrate; $('fullScreen').checked = !!c?.fullScreen;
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
  if (r.ok) { ctx = r.ctx; unlockAt = ctx.unlockAt || 0; paintLogo(ctx.stage || 1); }
  return ctx;
}

/** Called by native on resume / notification tap / permission return. An active alarm always wins over free play (free state is already persisted). */
window.momRefresh = async () => {
  await refreshCtx();
  // Every context call re-issues native tokens: keep the live session on the fresh one, or its next persist/solve would be rejected as stale.
  if (mode === 'alarm' && ctx.alarm && sess?.boardId === ctx.alarm.boardId) sess.token = ctx.alarm.token;
  else if (mode === 'free') sess.token = ctx.free.token;
  if (ctx.settings) { mode = 'time'; openTime(); return show('time'); } // the stage 4 "Reminder settings" action
  if (ctx.alarm && mode !== 'alarm' && mode !== 'won') return enter('alarm');
  if (!ctx.alarm && mode === 'alarm') { $('msg').textContent = ''; return goMenu(); }
  if (mode === 'menu') paintMenu(); else if (mode === 'time') paintTime(); else if (mode === 'alarm') paintActs();
};
window.momBack = () => { if (mode === 'menu') return false; goMenu(); return true; };

function goMenu() { stopPreview(); mode = 'menu'; paintMenu(); show('menu'); }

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
/** Emergency stop: a deliberate ~3 s hold, available at every stage (game screen and Settings). Ends THIS occurrence only; the reminder stays on. */
function holdToStop(btn) {
  const label = btn.textContent; let t0 = 0, timer = 0;
  const cancel = () => { clearInterval(timer); timer = 0; btn.textContent = label; };
  btn.addEventListener('pointerdown', e => {
    e.preventDefault(); t0 = Date.now();
    timer = setInterval(async () => {
      const held = Date.now() - t0;
      if (held < 3000) { btn.textContent = `Hold... ${Math.ceil((3000 - held) / 1000)}`; return; }
      cancel();
      const a = ctx?.alarm;
      if (!a) return;
      const r = await call('emergency', {occId: a.occId, boardId: a.boardId, token: a.token, heldMs: held});
      if (r.ok) { ctx = r.ctx; unlockAt = 0; goMenu(); $('status').textContent = 'Emergency stop: this reminder was ended. Tomorrow is still scheduled.'; } else window.momRefresh();
    }, 100);
  });
  for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) btn.addEventListener(ev, cancel);
}
holdToStop($('stop')); holdToStop($('emerg2'));
$('off').onclick = async () => {
  const r = await call('turnOff');
  if (r.ok) { ctx = r.ctx; unlockAt = 0; goMenu(); $('status').textContent = 'Alarm turned off. Your reminder text is kept; arm it again any time.'; }
  else if (r.err === 'locked') { unlockAt = Date.now() + r.remainingMs; paintOff(); }
  else window.momRefresh();
};
$('save').onclick = async () => {
  const [h, m] = $('when').value.split(':').map(Number);
  const sound = document.querySelector('#sounds input:checked')?.value;
  if (!Number.isInteger(h) || !Number.isInteger(m) || !sound) return; // a sound is always an active choice
  await stopPreview();
  const cfg = {sound, followUps: $('followUps').checked, vibrate: $('vibrate').checked,
    fullScreen: $('fullScreen').checked, task: $('task').value.trim() || null};
  const r = await call('arm', {hour: h, minute: m, cfg}); // native shows the full "Arm this alarm" summary; Back changes nothing
  if (r.ok) ctx = r.ctx;
  else if (r.err === 'locked') { unlockAt = Date.now() + r.remainingMs; $('armstate').textContent = `The time can't change yet: it unlocks in ${mmss(r.remainingMs)}.`; paintOff(); return; }
  else $('armstate').textContent = r.err === 'cancelled' ? 'Not armed. Nothing changed.' : 'Could not arm that.';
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
  refreshCtx().then(() => { if (ctx.settings) { mode = 'time'; openTime(); show('time'); } else ctx.alarm ? enter('alarm') : goMenu(); });
}
boot();
