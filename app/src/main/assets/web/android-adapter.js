// Android implementation of the settings adapter (CONTRACT, "Settings adapter"). `ui/settings.js` consumes only this object.
// Transport: the origin-restricted WebMessageListener `MomAlarmNative` (bundled origin, main frame). Every op is validated natively; nothing here
// can run arbitrary native code, and none of it can complete an occurrence except the validated board/emergency ops app.js uses.
const native = window.MomAlarmNative;
const waiting = new Map();
let seq = 0;
let fallback = null; // plain-browser preview only: app.js installs a stub

if (native) native.onmessage = e => { const r = JSON.parse(e.data); waiting.get(r.id)?.(r); waiting.delete(r.id); };

/** One request/response round trip. Resolves {ok:false, err:'no_native'} when not inside the APK. */
export const call = (type, extra = {}) => new Promise(resolve => {
  if (!native) return resolve(fallback ? fallback(type, extra) : {ok: false, err: 'no_native'});
  const id = ++seq; waiting.set(id, resolve);
  native.postMessage(JSON.stringify({v: 1, id, type, ...extra}));
});
export const setFallback = f => { fallback = f; };

const listeners = {change: new Set(), snapshot: new Set(), capability: new Set()};
const emit = (evt, v) => listeners[evt]?.forEach(cb => { try { cb(v); } catch (_) { /* a listener must never break the adapter */ } });

let saveState = 'idle', saveTimer = 0;
let snap = {occId: null, rev: 0, stage: null, emotion: 'happy', intensity: 0.3, iconId: 'stage1', offAllowed: true, unlockAt: null, nextDue: null,
  capabilities: {}, saveState: 'idle', reducedMotion: false, highContrast: false, pendingSync: false};

async function pull() {
  const r = await call('snapshot');
  if (r.ok) { snap = {...r.data, saveState}; emit('snapshot', snap); }
}
const setSave = s => { saveState = s; snap = {...snap, saveState: s}; emit('snapshot', snap); clearTimeout(saveTimer); if (s === 'saved') saveTimer = setTimeout(() => setSave('idle'), 1500); };

// Native calls this after resume / permission return / state changes.
window.momEvent = evt => {
  if (evt === 'capability') adapter.capabilities().then(c => emit('capability', c));
  else pull().then(() => { if (evt === 'change') emit('change'); });
};
setInterval(() => { if (!document.hidden && native) pull(); }, 2000);
pull();

const fail = (r, extra = {}) => r.err === 'locked' ? {ok: false, error: 'locked', remainingMs: r.remainingMs}
  : r.err === 'invalid' ? {ok: false, error: 'invalid', ...(r.field ? {field: r.field} : {}), ...extra} : {ok: false, error: 'storage'};

const asValue = (kind, v) => typeof v === 'object' && v ? v
  : kind === 'sound' ? {id: v} : kind === 'vibrate' ? {pattern: v} : kind === 'torch' ? {mode: v} : kind === 'speak' ? {text: String(v ?? '')} : {};

export const adapter = {
  platform: 'android',
  async list() { const r = await call('list'); return r.ok ? r.data : []; },
  async save(reminder) {
    setSave('saving');
    const r = await call('save', {reminder});
    if (r.ok) { setSave('saved'); pull(); emit('change'); return {ok: true, reminder: r.data.reminder}; }
    setSave('error');
    return fail(r);
  },
  async remove(id) { const r = await call('remove', {rid: id}); if (r.ok) { pull(); emit('change'); return {ok: true}; } return fail(r); },
  async setEnabled(id, on) { const r = await call('setEnabled', {rid: id, on: !!on}); if (r.ok) { pull(); emit('change'); return {ok: true}; } return fail(r); },
  async capabilities() { const r = await call('caps'); return r.ok ? r.data : {}; },
  /** Opens that capability's own grant only, then returns its state (it may still be `permission` until the person returns from the OS screen; `capability` fires then). */
  async request(capId) { const r = await call('request', {cap: capId}); return r.ok ? r.data : {state: 'error', reason: r.err || 'failed'}; },
  async audition(kind, value) { await call('audition', {kind, value: asValue(kind, value)}); },
  async stopAudition() { await call('auditionStop'); },
  snapshot: () => snap,
  on(evt, cb) { const s = listeners[evt]; if (!s) return () => {}; s.add(cb); return () => s.delete(cb); },
  /** The UI enforces the ~3 s hold (adapter passes heldMs); native refuses a claim shorter than 2.5 s and only ends an ACTIVE occurrence. */
  async emergencyStop(occId, heldMs = 3000) { const r = await call('emergency', {occId, heldMs}); if (r.ok) { pull(); emit('change'); } return !!r.ok; },
  async history() { const r = await call('history'); return r.ok ? r.data : []; },
  /** The WebView cannot download a Blob, so the file goes out through the system file picker (SAF) here; the UI's own Blob link is then a harmless no-op. A cancelled picker rejects. */
  async exportData() {
    const r = await call('export');
    if (!r.ok) throw new Error('export');
    const f = await call('exportFile');
    if (!(f.ok && f.data.saved)) throw new Error('cancelled');
    return r.data.text;
  },
  async importData(text) { const r = await call('import', {text}); return r.ok ? r.data : {ok: false, error: 'invalid'}; },
  /** Android extras: save / load the backup through the system file picker (SAF). */
  async importFile() { const r = await call('importFile'); return r.ok ? r.data : {ok: false, error: r.err || 'cancelled'}; },
  async checkUpdate() { const r = await call('checkUpdate'); return r.ok ? r.data : {state: 'error'}; },
  async applyUpdate() { await call('applyUpdate'); },
  async getPrefs() { const r = await call('getPrefs'); return r.ok ? r.data : {reducedMotion: false, highContrast: false}; },
  async setPrefs(p) { const r = await call('setPrefs', {reducedMotion: !!p.reducedMotion, highContrast: !!p.highContrast}); if (r.ok) pull(); return r.ok ? r.data : p; },
  /** Opens the 2048 board; occurrence-bound when occId. The host page defines window.momPlay. */
  playChallenge(occId) { window.momPlay?.(occId); },
  /** Lane A2's narrow ops (enroll/enrolled/verify QR+NFC+motion, overlay, webhook, refresh): extras('webhook.get'), extras('enroll', {kind:'nfc'}) ... */
  async extras(op, args = {}) { const r = await call('extras.' + op, {args}); return r.ok ? r.data : {ok: false, error: r.err || 'failed'}; },
  /** Android extras. */
  async snooze(occId) { const r = await call('snooze', {occId}); return r.ok ? r.data.until : 0; },
  async diagnose(id) { const r = await call('diagnose', {rid: id}); return r.ok ? r.data.started : []; },
};
window.momAdapter = adapter;
