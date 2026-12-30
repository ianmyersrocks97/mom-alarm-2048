import {HOLD_MS} from './stages.js';

// A press belongs to one visible occurrence and one physical key or pointer.
export function bindHold(button, occurrence, finish) {
  const events = new AbortController();
  const listen = (el, name, handler) => el.addEventListener(name, handler, {signal: events.signal});
  let press = null, timer = 0, sending = false;
  function cancel() {
    clearTimeout(timer);
    const old = press;
    press = null;
    button.classList.remove('holding');
    delete button.dataset.seconds;
    if (old?.pointer != null && button.hasPointerCapture(old.pointer)) button.releasePointerCapture(old.pointer);
  }
  function update() {
    if (!press || !button.getClientRects().length || document.hidden || occurrence() !== press.id) return cancel();
    const held = Math.floor(performance.now() - press.start);
    if (held < HOLD_MS) {
      button.dataset.seconds = Math.ceil((HOLD_MS - held) / 1000);
      timer = setTimeout(update, Math.min(1000, HOLD_MS - held));
      return;
    }
    const {id} = press;
    cancel();
    sending = true;
    Promise.resolve().then(() => finish(id, held)).finally(() => { sending = false; });
  }
  function start(event) {
    event.preventDefault();
    const id = occurrence();
    if (!id || press || sending || document.hidden || event.repeat) return;
    if (event.pointerId != null) {
      if (event.button !== 0 || !event.isPrimary) return;
      try { button.setPointerCapture(event.pointerId); } catch { return; }
    }
    press = {id, start: performance.now(), pointer: event.pointerId, key: event.key};
    button.classList.add('holding');
    update();
  }
  listen(button, 'pointerdown', start);
  listen(button, 'pointermove', e => {
    if (press?.pointer !== e.pointerId) return;
    const r = button.getBoundingClientRect();
    if (e.clientX < r.left || e.clientX >= r.right || e.clientY < r.top || e.clientY >= r.bottom) cancel();
  });
  for (const event of ['pointerup','pointercancel','lostpointercapture','pointerleave']) {
    listen(button, event, e => { if (press?.pointer === e.pointerId) cancel(); });
  }
  listen(button, 'keydown', e => { if (e.key === ' ' || e.key === 'Enter') start(e); });
  listen(button, 'keyup', e => { if (press?.key === e.key) cancel(); });
  for (const event of ['contextmenu', 'click']) listen(button, event, e => e.preventDefault());
  listen(button, 'blur', cancel);
  listen(window, 'blur', cancel);
  listen(window, 'pagehide', cancel);
  listen(document, 'visibilitychange', cancel);
  return {cancel, destroy() { cancel(); events.abort(); }};
}
