import {newGame, move, encode, decode, WIN_TIER, WIN_VALUE, SIZE} from './board.js';
import {mountComputer} from './computer.js';

import {adapter, call, setFallback} from './android-adapter.js';

const $ = id => document.getElementById(id);
const native = window.MomAlarmNative;

// ---- plain-browser preview only: a tiny in-memory stand-in so the page renders outside the APK ----
const dev = {free: {token: 'dev', snapshot: null, score: 0, moves: 0}, list: []};
setFallback((type, m) => {
  if (type === 'list') return {ok: true, data: dev.list};
  if (type === 'save') { const r = {...m.reminder, _next: Date.now() + 864e5, _armed: true}; dev.list = [...dev.list.filter(x => x.id !== r.id), r]; return {ok: true, data: {reminder: r}}; }
  if (type === 'persist' && !m.occId) dev.free = {token: 'dev', snapshot: m.snapshot, score: m.score, moves: m.moves};
  return {ok: true, ctx: {stage: 1, tier: WIN_TIER, value: WIN_VALUE, alarms: [], free: dev.free}, data: {}};
});

const SOUNDS = [['air-horn', 'Air Horn'], ['train-horn', 'Train Horn'], ['buzzer', 'Industrial Buzzer'], ['crash', 'Crash Alarm']];

let ctx = null, mode = 'menu', game = null, sess = null, busy = Promise.resolve(), unlockAt = 0, lw = 300, lh = 260, previewing = null, previewTimer = 0;
let rems = [], editing = null, caps = {}, sndTouched = false;
const show = name => { for (const s of ['menu', 'time', 'play']) $(s).hidden = s !== name; };
const pad = n => String(n).padStart(2, '0');
const nice = r => r.title || 'Reminder';
const mmss = ms => { const s = Math.ceil(ms / 1000); return `${Math.floor(s / 60)}:${pad(s % 60)}`; };

/** Simple list of reminders (the wordless settings UI replaces this in round 2) + one button per ringing alarm. */
async function paintMenu() {
  rems = await adapter.list();
  const alarms = ctx?.alarms || [];
  $('status').textContent = rems.length ? '' : 'No reminders yet. Free play is always open.';
  $('alarms').replaceChildren(...alarms.map(a => {
    const b = document.createElement('button'); b.type = 'button'; b.id = 'alarm-' + a.occId; b.textContent = `ALARM! ${a.title || 'Reminder'} (stage ${a.stage})`;
    b.className = 'alarmgo'; b.onclick = () => enter('alarm', a.occId); return b;
  }));
  $('rlist').replaceChildren(...rems.map(r => {
    const b = document.createElement('button'); b.type = 'button'; b.className = 'alt rem'; b.dataset.id = r.id;
    const st = !r.enabled ? 'OFF' : !r._live ? 'needs review' : r._armed && r._next ? new Date(r._next).toLocaleString() : 'not armed';
    b.textContent = `${r.time}  ${nice(r)}  - ${st}`;
    b.onclick = () => { mode = 'time'; openTime(r.id); show('time'); };
    return b;
  }));
  $('start').textContent = 'Free play';
}

const onOff = st => st === 'active' ? 'ON' : st === 'unsupported' ? 'n/a' : 'OFF';
/** Live permission/arming status. Safe to repaint any time (never touches what the person is editing). */
async function paintTime() {
  caps = await adapter.capabilities();
  const bad = ['notify', 'exactAlarm'].find(k => caps[k] && caps[k].state !== 'active');
  $('perm').hidden = !bad; $('perm').dataset.cap = bad || '';
  $('perms').textContent = `Notifications ${onOff(caps.notify?.state)} - Exact alarms ${onOff(caps.exactAlarm?.state)} - Full-screen ${onOff(caps.fullScreen?.state)}`;
  $('fsallow').hidden = !$('fullScreen').checked || caps.fullScreen?.state === 'active';
  paintOff();
  const r = editing && rems.find(x => x.id === editing.id);
  $('armstate').textContent = !r ? 'Not set yet.' : !r.enabled ? 'Turned off.' : !r._live ? 'Needs your review: pick a sound and arm it.'
    : r._armed ? `Armed. Next: ${r._next ? new Date(r._next).toLocaleString() : 'none'}` : 'Not armed. Check the permissions above.';
}

/** Turn off / delete: locked (with a countdown) while an escalating occurrence of THIS reminder is younger than 9:00 from its due time; native enforces the same rule. */
function paintOff() {
  const r = editing && rems.find(x => x.id === editing.id);
  const left = r?._unlockAt ? r._unlockAt - Date.now() : 0;
  $('off').hidden = !r; $('del').hidden = !r;
  $('off').textContent = r && !r.enabled ? 'Turn on' : 'Turn off alarm';
  $('off').disabled = left > 0; $('del').disabled = left > 0;
  $('offmsg').textContent = left > 0 ? `Turn off, delete and changing the time unlock in ${mmss(left)}. Emergency stop works any time.` : '';
  $('emerg2').hidden = !ctx?.alarm;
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
  if (r.ctx.active !== (ctx?.alarms?.length ?? 0) && mode === 'menu') { await refreshCtx(); paintMenu(); } // an alarm started or ended while the list is open
  if (mode === 'time') { rems = await adapter.list(); paintOff(); }
}
setInterval(tick, 2000);

/** Fill the form from the reminder (or a blank one). A new reminder starts with NO sound selected. */
function openTime(id) {
  editing = id ? JSON.parse(JSON.stringify(rems.find(x => x.id === id))) : {};
  const e = editing, st = e.sound?.stage || ['', '', '', ''];
  const same = st.every(x => x && x === st[0]);
  sndTouched = false; $('review').hidden = true;
  $('when').value = e.time || '07:00';
  $('task').value = e.title || '';
  $('followUps').checked = e.escalate ?? true;
  $('vibrate').checked = !!e.vibrate && e.vibrate.pattern !== 'off'; $('fullScreen').checked = e.present?.fullScreen ?? true;
  const box = $('sounds');
  box.querySelectorAll('.snd').forEach(n => n.remove());
  for (const [sid, name] of SOUNDS) {
    const row = document.createElement('div'); row.className = 'snd';
    const lab = document.createElement('label');
    const r = document.createElement('input'); r.type = 'radio'; r.name = 'snd'; r.value = sid; r.checked = same && sid === st[0];
    r.onchange = () => { sndTouched = true; stopPreview(); $('save').disabled = false; };
    lab.append(r, ' ' + name);
    const pv = document.createElement('button'); pv.type = 'button'; pv.className = 'alt'; pv.textContent = '▶'; pv.dataset.id = sid;
    pv.setAttribute('aria-label', `Preview ${name}`);
    pv.onclick = () => togglePreview(sid);
    row.append(lab, pv); box.append(row);
  }
  $('save').disabled = !st.every(x => x);
  paintTime();
}

/** Plays only on tap; a second tap on the playing sound stops it. */
async function togglePreview(id) {
  const same = previewing === id;
  await stopPreview();
  if (same) return;
  await adapter.audition('sound', id);
  previewing = id;
  document.querySelector(`#sounds button[data-id="${id}"]`).textContent = '■';
  previewTimer = setTimeout(stopPreview, 8000); // longest clip is 7.4 s; native also stops on pause
}
async function stopPreview() {
  clearTimeout(previewTimer);
  if (previewing) { previewing = null; document.querySelectorAll('#sounds button').forEach(b => { b.textContent = '▶'; }); await adapter.stopAudition(); }
}

async function refreshCtx(occ) {
  const r = await call('context', occ ? {occId: occ} : {});
  if (r.ok) { ctx = r.ctx; unlockAt = ctx.unlockAt || 0; paintLogo(ctx.stage || 1); }
  return ctx;
}

/** Called by native on resume / notification tap / permission return. An active alarm always wins over free play (free state is already persisted). */
window.momRefresh = async () => {
  await refreshCtx(mode === 'alarm' ? sess?.occId : null);
  // Every context call re-issues the token of the alarm shown: keep the live session on the fresh one, or its next persist/solve would be rejected as stale.
  if (mode === 'alarm' && ctx.alarm && sess?.boardId === ctx.alarm.boardId) sess.token = ctx.alarm.token;
  else if (mode === 'free') sess.token = ctx.free.token;
  if (ctx.settings) { mode = 'menu'; await paintMenu(); return show('menu'); } // the stage 4 "Reminder settings" action
  if (ctx.alarm && mode !== 'alarm' && mode !== 'won') return enter('alarm');
  if (!ctx.alarm && mode === 'alarm') { $('msg').textContent = ''; return goMenu(); }
  if (mode === 'menu') paintMenu(); else if (mode === 'time') paintTime(); else if (mode === 'alarm') paintActs();
};
window.momPlay = occ => { if (occ) enter('alarm', occ); else enter('free'); };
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

async function enter(kind, occ) {
  if (!ctx || occ) await refreshCtx(occ);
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
$('setalarm').onclick = () => { mode = 'time'; openTime(); show('time'); };
$('timeback').onclick = goMenu;
$('playback').onclick = goMenu; // leaving never completes anything
$('perm').onclick = async () => { await adapter.request($('perm').dataset.cap || 'notify'); };
$('fsallow').onclick = () => adapter.request('fullScreen');
adapter.on('capability', () => { if (mode === 'time') paintTime(); });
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
      if (r.ok) { ctx = r.ctx; unlockAt = 0; goMenu(); $('status').textContent = 'Emergency stop: this reminder was ended. Its next occurrence is still scheduled.'; } else window.momRefresh();
    }, 100);
  });
  for (const ev of ['pointerup', 'pointercancel', 'pointerleave']) btn.addEventListener(ev, cancel);
}
holdToStop($('stop')); holdToStop($('emerg2'));
$('off').onclick = async () => {
  const r = editing?.id && rems.find(x => x.id === editing.id);
  if (!r) return;
  const x = await adapter.setEnabled(r.id, !r.enabled);
  if (x.ok) { goMenu(); $('status').textContent = r.enabled ? 'Alarm turned off. Your reminder is kept; turn it on any time.' : 'Alarm turned on.'; }
  else if (x.error === 'locked') { rems = await adapter.list(); paintOff(); }
};
$('del').onclick = async () => {
  const r = editing?.id && rems.find(x => x.id === editing.id);
  if (!r) return;
  const x = await adapter.remove(r.id);
  if (x.ok) goMenu(); else if (x.error === 'locked') { rems = await adapter.list(); paintOff(); }
};

/** The reminder record the form describes, built on the one being edited so fields this simple UI does not show are preserved. */
function formRecord() {
  const base = editing || {}, r = {...base};
  for (const k of Object.keys(r)) if (k.startsWith('_')) delete r[k];
  const pick = document.querySelector('#sounds input:checked')?.value;
  r.time = $('when').value; r.title = $('task').value.trim(); r.escalate = $('followUps').checked;
  r.sound = {...(base.sound || {}), stage: sndTouched || !base.sound ? [pick, pick, pick, pick] : base.sound.stage};
  const vp = base.vibrate?.pattern && base.vibrate.pattern !== 'off' ? base.vibrate.pattern : 'pulse';
  r.vibrate = {strength: 100, ...(base.vibrate || {}), pattern: $('vibrate').checked ? vp : 'off'};
  r.present = {...(base.present || {}), fullScreen: $('fullScreen').checked};
  r.rev = (base.rev || 0) + 1;
  return r;
}
$('save').onclick = async () => { // step 1: review. Nothing is saved or armed until the person confirms THIS revision.
  const r = formRecord();
  if (!/^\d\d:\d\d$/.test(r.time) || !r.sound.stage.every(x => x)) return; // a sound is always an active choice
  await stopPreview();
  const names = Object.fromEntries(SOUNDS);
  $('sum').textContent = [`Time: ${r.time}, repeats ${r.recur?.kind || 'daily'} (device time)`, `Reminder text: ${r.title || 'none (shows as "Your reminder")'}`, `Sound: ${names[r.sound.stage[0]]}`,
    r.escalate ? 'Escalating alerts: ON (due time, then 5 min, 3 min, 1 min, then every 30 s until you finish a game of 2048). Turn off and changing the time stay locked for the first 9 min; Emergency stop (hold ~3 s) always works.' : 'Escalating alerts: off (one notice only)',
    `Vibration: ${r.vibrate.pattern === 'off' ? 'off' : 'ON'}`, `Full-screen alarm: ${r.present.fullScreen ? 'ON' : 'off'}`].join('\n');
  $('review').hidden = false; $('review').dataset.rec = JSON.stringify(r);
};
$('revback').onclick = () => { $('review').hidden = true; };
$('confirm').onclick = async () => { // step 2: the confirmation travels with the record (confirmed.rev == rev)
  const r = JSON.parse($('review').dataset.rec);
  r.confirmed = {rev: r.rev, at: Date.now()};
  const x = await adapter.save(r);
  $('review').hidden = true;
  if (x.ok) { editing = x.reminder; rems = await adapter.list(); paintTime(); const c = await adapter.capabilities(); if (c.notify?.state !== 'active') adapter.request('notify'); else if (c.exactAlarm?.state !== 'active') adapter.request('exactAlarm'); }
  else if (x.error === 'locked') { $('armstate').textContent = `The time can't change yet: it unlocks in ${mmss(x.remainingMs)}.`; rems = await adapter.list(); paintOff(); }
  else $('armstate').textContent = `Could not save that${x.field ? ' (' + x.field + ')' : ''}.`;
};

function size(w, h) { lw = w; lh = h; relayout(); }
function relayout() { // the Stop / Task done row costs board height only while it is shown
  $('app').style.setProperty('--bs', Math.max(96, Math.min(lw - 44 - 16, lh - 44 - 66 - ($('acts').hidden ? 0 : 36))) + 'px');
}
function boot() {
  $('app').style.setProperty('--bs', '150px');
  mountComputer($('stage'), $('screen'), $('glass'), (lw, lh) => size(lw, lh)).then(r => { if (!r.ok) { document.body.classList.add('flat'); size(300, 260); } });
  refreshCtx().then(() => { if (ctx.alarm) enter('alarm'); else goMenu(); });
}
boot();
