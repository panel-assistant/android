/** An explicitly injected document channel; importing or creating it installs no listener. */
export function createEntityObserverNativePort({document, post, timeoutMs = 1900}) {
  const exact = (value, keys) => value !== null && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).sort().join() === [...keys].sort().join();
  const printable = (value, max) => typeof value === 'string' && value.length > 0 && value.length <= max && /^[\x20-\x7e]+$/.test(value);
  const cohortIds = ids => Array.isArray(ids) && ids.length >= 1 && ids.length <= 250 &&
    new Set(ids).size === ids.length && Array.from(ids).every(id =>
      typeof id === 'string' && id.length <= 255 && /^[a-z0-9_]+\.[a-z0-9_]+$/.test(id));
  const scalar = (value, max) => {
    if (typeof value !== 'string' || value.length > max) return false;
    for (let at = 0; at < value.length; at++) {
      const ch = value.charCodeAt(at);
      if (ch >= 0xd800 && ch <= 0xdbff) {
        const next = value.charCodeAt(++at);
        if (!(next >= 0xdc00 && next <= 0xdfff)) return false;
      } else if (ch >= 0xdc00 && ch <= 0xdfff) return false;
    }
    return true;
  };
  if (!printable(document, 128) || typeof post !== 'function' || !Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 1900) {
    throw Error('Invalid entity observer channel');
  }
  const pending = new Map(), errors = new Set(['invalid_request', 'closed', 'busy', 'timeout', 'failed']);
  let sequence = 0, closed = false;
  const envelope = (id, method, params) => JSON.stringify({v: 1, document, id, method, params});
  const error = category => Error(`entity_observer_${category}`);
  function close(category = 'closed') {
    if (closed) return;
    closed = true;
    if (sequence < Number.MAX_SAFE_INTEGER) {
      // Disposal retains this document token; it never asks for a newer native port.
      try { Promise.resolve(post(envelope(++sequence, 'close', {}))).catch(() => {}); } catch {}
    }
    for (const entry of pending.values()) { clearTimeout(entry.timer); entry.reject(error(category)); }
    pending.clear();
  }
  function valid(method, params) {
    if (method === 'begin') return exact(params, ['request', 'dashboard', 'view']) && printable(params.request, 128) &&
      typeof params.dashboard === 'string' && /^[a-z0-9_-]{1,64}$/.test(params.dashboard) && scalar(params.view, 255);
    if (method === 'capture') return exact(params, ['handle', 'source']) && printable(params.handle, 256) &&
      exact(params.source, ['version', 'hash']) && params.source.version === 'pa-lovelace-source-v1' &&
      typeof params.source.hash === 'string' && /^[a-f0-9]{64}$/.test(params.source.hash);
    if (method === 'callback') return exact(params, ['handle', 'raw']) && printable(params.handle, 256) && typeof params.raw === 'string';
    if (method === 'cohort') return exact(params, ['handle', 'slot', 'generation', 'library', 'ids']) &&
      printable(params.handle, 256) && params.slot === '/views/0/cards/0' &&
      Number.isSafeInteger(params.generation) && params.generation > 0 &&
      typeof params.library === 'string' && /^[a-f0-9]{64}$/.test(params.library) && cohortIds(params.ids);
    if (method === 'sourceError') return (exact(params, ['handle']) || exact(params, ['handle', 'error'])) &&
      printable(params.handle, 256) && (!Object.hasOwn(params, 'error') || scalar(params.error, 256));
    return false;
  }
  function timeout(id) {
    const entry = pending.get(id);
    if (!entry) return;
    if (entry.method !== 'begin') return close('timeout');
    pending.delete(id);
    clearTimeout(entry.timer);
    entry.reject(error('timeout'));
  }
  function call(method, params) {
    if (closed) return Promise.reject(error('closed'));
    if (pending.size >= 8) return Promise.reject(error('busy'));
    if (sequence >= Number.MAX_SAFE_INTEGER) return Promise.reject(error('closed'));
    let raw, id;
    try {
      if (!valid(method, params)) throw error('invalid_request');
      id = sequence + 1;
      raw = envelope(id, method, params);
      if (raw.length > 400000) throw error('invalid_request');
    } catch { return Promise.reject(error('invalid_request')); }
    sequence = id;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => timeout(id), timeoutMs);
      pending.set(id, {method, resolve, reject, timer});
      try { Promise.resolve(post(raw)).catch(() => { if (pending.has(id)) close('failed'); }); }
      catch { close('failed'); }
    });
  }
  function receive(raw) {
    if (closed || typeof raw !== 'string' || raw.length > 8192) return false;
    let reply;
    try { reply = JSON.parse(raw); } catch { return false; }
    if (reply?.document !== document || !Number.isSafeInteger(reply.id) || reply.id <= 0 || !pending.has(reply.id)) return false;
    const entry = pending.get(reply.id);
    const result = exact(reply, ['v', 'document', 'id', 'result']) &&
      (reply.result === null || typeof reply.result === 'object' && !Array.isArray(reply.result));
    const refusal = exact(reply, ['v', 'document', 'id', 'error']) && errors.has(reply.error);
    if (reply.v !== 1 || !result && !refusal) { close('invalid_request'); return true; }
    if (refusal) {
      if (reply.error === 'timeout') timeout(reply.id);
      else close(reply.error);
      return true;
    }
    pending.delete(reply.id); clearTimeout(entry.timer); entry.resolve(reply.result);
    return true;
  }
  const native = Object.freeze({
    begin: params => call('begin', params), capture: params => call('capture', params),
    callback: params => call('callback', params), cohort: params => call('cohort', params),
    sourceError: params => call('sourceError', params),
  });
  return Object.freeze({native, receive, close: () => close()});
}
