import {newGame, move, encode, decode, WIN_TIER, WIN_VALUE, SIZE} from './board.js';
import {mountComputer} from './computer.js';
import {adapter, call, setFallback} from './android-adapter.js';
import {bindHold} from './hold-stop.js';
import {icon} from './ui/glyphs.js';
import {mountGameColors} from './ui/game-colors.js';
import {createGamePlay, mountSwitch} from './games/play.js';
import {getChoice} from './games/choice.js';

const $ = id => document.getElementById(id);
$('playback').innerHTML = icon('back'); $('stop').innerHTML = icon('octagon');   // wordless play screen; names stay in aria-label
const native = window.MomAlarmNative;

// ---- plain-browser preview only: a tiny in-memory stand-in so the page renders outside the APK ----
const dev = {free: {token: 'dev', snapshot: null, score: 0, moves: 0}};
setFallback((type, m) => {
  if (type === 'persist' && !m.occId) dev.free = {token: 'dev', snapshot: m.snapshot, score: m.score, moves: m.moves};
  return {ok: true, ctx: {stage: 1, tier: WIN_TIER, value: WIN_VALUE, alarms: [], free: dev.free}, data: []};
});

let ctx = null, mode = 'menu', game = null, sess = null, busy = Promise.resolve(), unlockAt = 0, leftPlayAt = 0, settingsUi = null, gc = null, comp = null, repT = 0, repI = 0;
const stopRepeat = () => { clearTimeout(repT); clearInterval(repI); repT = repI = 0; };
let gid = '2048', swc = null;   // the attempt's game; 2048 is the default and the fallback
const FREE = 'free', roundKey = () => mode === 'alarm' ? sess?.boardId : FREE;   // free play's rounds key (never an alarm attempt)
const app = $('app');
let returnFocus = null;
function syncKeys() {
  const play = !$('play').hidden;
  app.classList.toggle('playing', play);
  app.classList.toggle('editing', !!$('settings').querySelector('.ms-edit'));
  const enabled = dir => !play && !!settingsUi?.canTab(dir);
  keyEl('prev').setAttribute('aria-disabled', String(!enabled(-1)));
  keyEl('next').setAttribute('aria-disabled', String(!enabled(1)));
  comp?.setKeys?.(enabled(-1), enabled(1));
  comp?.layout?.();
}
function show(name) {
  const play = name === 'play', wasPlaying = !$('play').hidden;
  if (play && !wasPlaying) returnFocus = document.activeElement;
  stopRepeat(); playStop.cancel();
  $('play').hidden = !play;
  $('settings').classList.toggle('playing', play);
  settingsUi?.setPlaying(play);
  syncKeys();
  if (!play) {
    gc?.close(); gp.close();
    if (wasPlaying) (returnFocus?.isConnected ? returnFocus : keyEl('down')).focus({preventScroll:true});
  } else if (!wasPlaying) $('playback').focus({preventScroll:true});
  relayout();
}

/** Extra alarm games (brick, pong, ...): board area only. Terminal results go to native `gameDone`, which re-judges from finalState. */
const view = g => { gid = g; $('board').hidden = g !== '2048'; $('gbox').hidden = g === '2048'; $('play').classList.toggle('gm', g !== '2048'); gc?.close(); gc?.setGame(g); if (g !== '2048') $('score').textContent = ''; };   // the colour drawer follows the game on show
const finishPlayed = async r => {
  if (mode !== 'alarm' || !sess?.boardId) return false;
  const res = await call('gameDone', {occId: sess.occId, boardId: sess.boardId, token: sess.token, roundId: r.roundId, gameId: r.gameId, rulesVersion: r.rulesVersion, outcome: r.outcome, finalState: r.finalState});
  if (res.ok) { dismissed(r.outcome === 'won' ? 'Done. This reminder is dismissed; tomorrow stays scheduled.' : 'Out of tries. This reminder is dismissed; tomorrow stays scheduled.'); return true; }
  if (res.err === 'stale') window.momRefresh();   // rejected/stale: the alarm keeps ringing and the game stays up
  return false;
};
const gp = createGamePlay({box: $('gbox'), isLive: k => k === FREE || k === sess?.boardId, onResult: finishPlayed, onFallback: () => { if (mode === 'alarm' || mode === 'free') open2048(); }});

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
const stageTimer = setInterval(tick, 2000);

async function refreshCtx(occ) {
  const r = await call('context', occ ? {occId: occ} : {});
  if (r.ok) {
    if (ctx?.alarm?.occId !== r.ctx.alarm?.occId) playStop.cancel();
    ctx = r.ctx; unlockAt = ctx.unlockAt || 0; paintLogo(ctx.stage || 1); }
  return ctx;
}

/** Called by native on resume / notification tap / full-screen launch. An active alarm wins over the settings view (free state is already persisted). */
window.momRefresh = async () => {
  await refreshCtx(mode === 'alarm' ? sess?.occId : null);
  // Every context call re-issues the token of the alarm shown: keep the live session on the fresh one, or its next persist/solve would be rejected as stale.
  if (mode === 'alarm' && ctx.alarm) {
    if (sess?.occId !== ctx.alarm.occId || sess.boardId !== ctx.alarm.boardId) return enter('alarm');
    sess.token = ctx.alarm.token;
  }
  else if (mode === 'free') {
    if (ctx.alarm) return enter('alarm');
    sess.token = ctx.free.token;
  }
  if (ctx.alarm && mode === 'menu' && Date.now() - leftPlayAt > 30000) return enter('alarm'); // direct board, unless the person just left it on purpose
  if (!ctx.alarm && mode === 'alarm') { $('msg').textContent = ''; return goMenu(); }
  if (mode === 'alarm') paintActs();
};
/** The settings UI's "play" action: the occurrence-bound board, or free play. */
window.momPlay = occ => {
  const active = occ || adapter.snapshot().occId;
  return active ? enter('alarm', active) : enter('free');
};
function expand(on) {
  stopRepeat();
  app.classList.toggle('expanded', on);
  $('expand').setAttribute('aria-pressed', String(on));
  $('expand').setAttribute('aria-label', on ? 'Back to the cabinet' : 'Expand reminders');
  $('expand').firstElementChild.textContent = on ? '↩' : '⛶';
  comp?.layout?.();
}
$('expand').onclick = () => expand(!app.classList.contains('expanded'));
window.momBack = () => {
  if (gc?.isOpen()) { gc.close(); return true; }
  if (mode !== 'menu') { goMenu(); return true; }
  if (app.classList.contains('expanded')) { expand(false); return true; }
  return false;
};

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
  $('mode').innerHTML = icon(kind === 'alarm' ? 'bell' : 'board2048');
  $('msg').textContent = kind === 'alarm' ? 'Play the chosen game to the end (win or lose) to dismiss this reminder.' : 'Free play. Never touches the alarm.';
  show('play');
  const g = kind === 'alarm' ? gp.gameFor(sess.boardId, getChoice()) : '2048';
  if (g === '2048') await open2048(); else playGame(g);
}
const playGame = g => { view(g); paintActs(); gp.open(roundKey(), g); };
/** The 2048 board for this attempt (its own persisted board). Also the fallback when a game fails to load: never a fake loss. */
async function open2048() {
  gp.close();
  const src = mode === 'alarm' ? ctx?.alarm : ctx?.free;
  if (!src || !sess) return;
  game = (src.snapshot && decode(src.snapshot)) || null;
  if (!game) { game = newGame(); await persist(); } // persist a fresh board at once so a recreated Activity restores THIS board
  else { game.score = src.score || game.score; game.moves = src.moves || game.moves; }
  view('2048'); draw(); paintActs();
  if (mode === 'alarm' && game.over) await finishLoss(); // a restored board with no moves left is a genuine loss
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
  if ((mode !== 'alarm' && mode !== 'free') || gid !== '2048' || !game) return;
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
  mode = 'won'; settingsUi?.say?.('gameDone'); $('acts').hidden = true; refreshCtx(); $('msg').textContent = text;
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
// Touching or playing the alarm board never acknowledges or silences the alarm; only win/loss, emergency stop or settings-off end it.
/** Emergency stop: a deliberate ~3 s hold, available at every stage (game screen and Settings). Ends THIS occurrence only; the reminder stays on. */
const playStop = bindHold($('stop'), () =>
  mode === 'alarm' && ctx?.alarm?.occId === sess?.occId ? sess?.occId : null,
  async (occ, held) => {
    if (await adapter.emergencyStop(occ, held)) {
      await refreshCtx();
      if (sess?.occId === occ) goMenu();
    } else window.momRefresh();
  });
let ringing;
function onRinging(occ) {
  if (ringing === occ) return;
  ringing = occ;
  playStop.cancel();
  app.classList.toggle('ringing', !!occ);
  comp?.layout?.();
  if ((mode === 'free' && occ) || (mode === 'alarm' && occ !== sess?.occId)) window.momRefresh();
}
function relayout() {
  const w = app.clientWidth, h = app.clientHeight;
  const side = w >= 510 && h < w * .83;
  app.classList.toggle('side', side);
  app.classList.toggle('small', h < 238 || w < 248 ||
    parseFloat(getComputedStyle(document.documentElement).fontSize) > 18);
  const size = Math.min($('crt').clientWidth - 16, $('crt').clientHeight - 50 - 6 - 46);
  app.style.setProperty('--bs', Math.max(0, size) + 'px');
  comp?.layout?.();
}
const resize = new ResizeObserver(relayout);
resize.observe(app); resize.observe($('crt'));
const readout = $('readout');
const setClock = () => {
  if (document.hidden) return;
  const date = new Date();
  const [hh, mm] = [date.getHours(),date.getMinutes()].map(n => String(n).padStart(2, '0'));
  readout.textContent = hh + ':' + mm;
  readout.dateTime = hh + ':' + mm;
  readout.setAttribute('aria-label','Current time ' + readout.dateTime);
};
setClock();
const clock = setInterval(setClock, 30000);
document.addEventListener('visibilitychange', () => { stopRepeat(); setClock(); });
addEventListener('pagehide', event => {
  stopRepeat();
  if (event.persisted) return;
  resize.disconnect(); clearInterval(stageTimer); clearInterval(clock);
  playStop.destroy(); gp.close(); swc?.destroy?.(); gc?.destroy?.(); settingsUi?.destroy(); comp?.dispose();
});
// ---- console keys: up/down scroll the active scroller (tap 64 px, hold repeats after 350 ms); right keys step tabs. Never while the board shows. ----
const keyEl = k => document.querySelector(`[data-key="${k}"]`);
for (const b of document.querySelectorAll('button.ck')) {
  const press = () => b.classList.add('pressed');
  const release = () => b.classList.remove('pressed');
  b.addEventListener('pointerdown', press);
  b.addEventListener('keydown', e => { if (e.key === 'Enter' || e.key === ' ') press(); });
  for (const event of ['pointerup','pointercancel','lostpointercapture','pointerleave','keyup','blur']) b.addEventListener(event,release);
  window.addEventListener('blur',release);
  document.addEventListener('visibilitychange',release);
}
for (const [k, dir] of [['up', -1], ['down', 1]]) {
  const b = keyEl(k);
  b.addEventListener('pointerdown', e => {
    e.preventDefault(); if (!$('play').hidden || !settingsUi) return; stopRepeat();
    try { b.setPointerCapture(e.pointerId); } catch { return; }
    settingsUi.scrollStep(dir); repT = setTimeout(() => { repI = setInterval(() => { if (!settingsUi.scrollStep(dir)) stopRepeat(); }, 90); }, 350);
  });
  for (const ev of ['pointerup', 'pointercancel', 'lostpointercapture', 'pointerleave']) b.addEventListener(ev, stopRepeat);
  b.addEventListener('pointermove', e => {
    if (!b.hasPointerCapture(e.pointerId)) return;
    const r = b.getBoundingClientRect();
    if (e.clientX < r.left || e.clientX >= r.right || e.clientY < r.top || e.clientY >= r.bottom) stopRepeat();
  });
  b.addEventListener('contextmenu', e => e.preventDefault());
  b.addEventListener('click', e => { if (e.detail === 0 && $('play').hidden) settingsUi?.scrollStep(dir); });   // keyboard / assistive activation: one step
}
for (const [k, d] of [['prev', -1], ['next', 1]]) {
  const b = keyEl(k);
  b.addEventListener('pointerdown', e => e.preventDefault());
  b.addEventListener('click', () => { if ($('play').hidden) settingsUi?.tab(d); });
}
addEventListener('blur', stopRepeat);
function boot() {
  relayout();
  gc = mountGameColors($('play'), {onToggle: o => { if (gid !== '2048') o ? gp.pause() : gp.resume(); }});   // real-time games hold still while the drawer is open
  $('play').addEventListener('gc-change', () => gp.refresh());                                           // a swatch repaints a paused / idle game at once
  swc = mountSwitch($('play').querySelector('header'), {current: () => gid, onPick: g => {   // in-play switch: stage, deadline and ringing are untouched; the old round is destroyed (its callbacks go stale)
    const k = (mode === 'alarm' || mode === 'free') && roundKey();   // free play: a fixed key, never an alarm
    if (!k || g === gid) return;
    if (g === '2048') { gp.setGame(k, '2048'); open2048(); } else playGame(g);
  }});   // game-only colour panel: rail/handle + drawer inside the glass
  $('play').addEventListener('click', e => { const k = e.target.closest?.('.gc-root [data-k]')?.dataset.k; if (k) settingsUi?.say(k); }, true);   // MOM's subtitle for each colour control
  mountComputer($('stage'), {
    crt: $('crt'), up: keyEl('up'), down: keyEl('down'), prev: keyEl('prev'), next: keyEl('next')
  }).then(r => { comp = r; if (!r.ok) document.body.classList.add('flat'); syncKeys(); });
  import('./ui/settings.js').then(m => {
    settingsUi = m.mountSettings($('settings'), adapter, {
      embedded: true, readout, stopHost: $('keys'), onRinging, onGame: () => window.momPlay(null),
      onState: () => { stopRepeat(); syncKeys(); }
    });
    settingsUi.setPlaying(!$('play').hidden);
    syncKeys();
  }).catch(e => console.log('settings ui failed: ' + e));
  refreshCtx().then(() => { if (ctx.alarm) enter('alarm'); else goMenu(); });
}
boot();
