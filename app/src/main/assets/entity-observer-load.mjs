/**
 * Installs only with explicit dependencies. codec(raw) must snapshot canonical source bytes
 * synchronously before its first await; it returns the pa-lovelace-source-v1 identity.
 * Native begin/capture results admit local diagnostic ownership. A server context
 * is optional and never inferred from the diagnostic load handle.
 */
export function installEntityObserverLoad(options) {
  const {host, panelPrototype: proto, codec, native, viewForLoad,
    onProjection = () => {}, observerTimeoutMs = 2000, mountedEntityCardWitness = false} = options;
  if (!host || !proto || typeof codec !== 'function' || typeof viewForLoad !== 'function' ||
      !['begin', 'capture', 'callback', 'sourceError'].every(key => typeof native?.[key] === 'function') ||
      !Number.isFinite(observerTimeoutMs) || observerTimeoutMs <= 0 || observerTimeoutMs > 2000) {
    throw Error('Invalid entity observer dependencies');
  }
  const fetch = proto._fetchConfig, publish = proto._setLovelaceConfig;
  if (typeof fetch !== 'function' || typeof publish !== 'function') throw Error('Lovelace loader unavailable');
  const installation = Symbol.for('panel-assistant.entity-observer-load');
  if (Object.hasOwn(proto, installation)) return proto[installation];
  const fetchDescriptor = Object.getOwnPropertyDescriptor(proto, '_fetchConfig');
  const publishDescriptor = Object.getOwnPropertyDescriptor(proto, '_setLovelaceConfig');
  const connections = new Map(), responses = new WeakMap(), messages = new WeakSet(), tokens = new WeakMap();
  const encoder = new (host.TextEncoder ?? TextEncoder)();
  const validId = id => typeof id === 'string' && id.length <= 255 && /^[a-z0-9_]+\.[a-z0-9_]+$/.test(id);
  const sourceValid = source => source?.version === 'pa-lovelace-source-v1' && /^[a-f0-9]{64}$/.test(source.hash);
  const restore = (target, key, descriptor) => descriptor ? Object.defineProperty(target, key, descriptor) : delete target[key];
  let active = true, sequence = 0, current = null, scope = null, arm = null, stopCollector = null, flushCollector = null, queued = 0, drain = Promise.resolve();
  let bins = new Map(), readCount = 0, idCount = 0, signalStop;
  let rendering = null, restoreEntityRender;
  let loadBoundary = false;
  let losses = Object.freeze({callbacks: 0, accessed: 0, missing: 0, last: null});
  const stopped = new Promise(resolve => { signalStop = resolve; });
  const inflight = new Set();

  function retire(load, reason) {
    if (!load) return;
    load.clean = false;
    if (!load.ready || load.retired) return;
    load.retired = true;
    // A late response may only retire its exact handle, never bind to a successor.
    Promise.resolve().then(() => native.sourceError({handle: load.ready.handle, error: reason})).catch(() => {});
  }
  function stop(reason = 'observer_stopped') {
    if (!active) return;
    active = false; signalStop();
    retire(current, reason);
    for (const load of inflight) retire(load, reason);
    bins.clear(); readCount = idCount = 0;
    try { stopCollector?.(); } catch {}
    const cleanup = action => { try { action(); } catch {} };
    cleanup(() => { if (proto._fetchConfig === fetchWrapper) restore(proto, '_fetchConfig', fetchDescriptor); });
    cleanup(() => { if (proto._setLovelaceConfig === publishWrapper) restore(proto, '_setLovelaceConfig', publishDescriptor); });
    cleanup(() => restoreEntityRender?.());
    for (const [connection, entry] of connections) cleanup(() => {
      if (connection.sendMessagePromise === entry.wrapper) restore(connection, 'sendMessagePromise', entry.descriptor);
    });
  }
  const fail = error => stop(error instanceof Error ? error.message : 'observer_error');
  async function bounded(value) {
    let timer;
    try {
      const result = await Promise.race([
        Promise.resolve(value).then(value => ({value}), error => ({error})),
        stopped.then(() => ({error: Error('observer_stopped')})),
        new Promise(resolve => { timer = setTimeout(() => resolve({error: Error('observer_timeout')}), observerTimeoutMs); }),
      ]);
      if (result.error) throw result.error;
      return result.value;
    } finally { clearTimeout(timer); }
  }
  function clean(load) {
    if (!active || !load?.clean || current !== load) return false;
    const panel = load.panel;
    if (host.document.querySelector('home-assistant') !== load.root || load.root.hass?.connection !== load.connection ||
        panel.isConnected === false || panel.urlPath !== load.path || panel.hass?.connection !== load.connection ||
        host.location.pathname !== load.route || panel.lovelace?.editMode || panel._panelState === 'yaml-editor' ||
        (load.published && panel.lovelace?.rawConfig !== load.raw)) {
      retire(load, 'load_lifetime_changed'); return false;
    }
    return true;
  }
  const composedParent = node => node.assignedSlot ?? node.parentElement ?? node.getRootNode()?.host;
  function inActiveView(card, load) {
    if (!card.isConnected || !load?.published || !clean(load)) return false;
    let view = composedParent(card);
    while (view && view !== load.panel && view.localName !== 'hui-view') view = composedParent(view);
    if (view?.localName !== 'hui-view' || view.lovelace !== load.panel.lovelace) return false;
    const container = view.parentElement;
    const root = container?.getRootNode()?.host;
    if (container?.localName !== 'hui-view-container' || container.lastElementChild !== view ||
        root?.localName !== 'hui-root' || root.lovelace !== view.lovelace ||
        root._viewRoot !== container || root._curView !== view.index) return false;
    for (let node = composedParent(root); node; node = composedParent(node)) if (node === load.panel) return true;
    return false;
  }
  function installEntityRender() {
    if (!active || restoreEntityRender) return;
    const cardProto = host.customElements?.get('hui-entity-card')?.prototype;
    const descriptor = cardProto && Object.getOwnPropertyDescriptor(cardProto, 'render');
    if (typeof descriptor?.value !== 'function') throw Error('mounted_entity_render_unavailable');
    function render(...args) {
      const previous = rendering, load = current, hass = this.hass, id = this._config?.entity;
      const candidate = validId(id) && hass?.connection === load?.connection && inActiveView(this, load)
        ? {load, id, states: hass.states, bin: null} : null;
      rendering = candidate;
      try {
        const result = Reflect.apply(descriptor.value, this, args);
        if (candidate?.bin && bins.get(load.owner) === candidate.bin && !result?.then &&
            this._config?.entity === id && this.hass?.connection === load.connection &&
            this.hass.states === candidate.states && inActiveView(this, load)) {
          candidate.bin.rendered.add(id);
        }
        return result;
      } finally { rendering = previous; }
    }
    Object.defineProperty(cardProto, 'render', {...descriptor, value: render});
    restoreEntityRender = () => { if (cardProto.render === render) restore(cardProto, 'render', descriptor); };
  }
  function bind(collectorArm, collectorStop, collectorFlush) {
    if (typeof collectorArm !== 'function' || arm) throw Error('Collector already bound or unavailable');
    if (collectorStop !== undefined && typeof collectorStop !== 'function') throw Error('Invalid collector stop');
    if (collectorFlush !== undefined && typeof collectorFlush !== 'function') throw Error('Invalid collector flush');
    arm = collectorArm; stopCollector = collectorStop; flushCollector = collectorFlush;
    if (!active) stopCollector?.();
  }
  function owner(root, hass) {
    if (!active) return null;
    const token = Object.freeze({});
    if (current && root === current.root && hass?.connection === current.connection && clean(current)) tokens.set(token, current);
    return token;
  }
  function read(token, id, present, operation, states, state) {
    if (!active) return;
    try {
      if (!validId(id) || typeof present !== 'boolean' || ++readCount > 65536) throw Error('Invalid or excessive reads');
      const load = token && tokens.get(token);
      // Snapshot eligibility at the read. A later capture cannot bless an earlier read.
      const captured = load?.owner ?? null;
      const eligible = clean(load) && captured !== null;
      let bin = bins.get(captured);
      if (!bin) {
        if (bins.size >= 16) throw Error('Too many read owners');
        bin = {owner: captured, eligible: true, accessed: Object.create(null), missing: new Set()}; bins.set(captured, bin);
        if (mountedEntityCardWitness === true && captured !== null) bin.rendered = new Set();
      }
      bin.eligible &&= eligible;
      if (present) {
        if (!Object.hasOwn(bin.accessed, id) && ++idCount > 8192) throw Error('Too many observed ids');
        bin.accessed[id] = (bin.accessed[id] ?? 0) + 1;
        if (rendering && eligible && operation === 'get' && rendering.load === load &&
            rendering.id === id && rendering.states === states && state?.entity_id === id) rendering.bin = bin;
      } else {
        if (!bin.missing.has(id) && ++idCount > 8192) throw Error('Too many observed ids');
        bin.missing.add(id);
      }
    } catch (error) { fail(error); }
  }
  function flush(raw) {
    if (!active) return;
    const batch = [...bins.values()]; bins = new Map(); readCount = idCount = 0;
    try {
      if (typeof raw !== 'string' || raw.length > 66560) throw Error('Callback exceeds bridge limit');
      const message = JSON.parse(raw), payload = message?.payload;
      if (Object.keys(message).sort().join() !== 'payload,type' || message.type !== 'entityLearningAccesses' ||
          !payload || Object.keys(payload).sort().join() !== 'accessed,missing' || !payload.accessed ||
          typeof payload.accessed !== 'object' || Array.isArray(payload.accessed) || !Array.isArray(payload.missing)) {
        throw Error('Unsupported entity callback');
      }
      // Validate even unowned callbacks: loss custody must not conceal a broken collector.
      const accessed = Object.create(null), missing = new Set();
      for (const bin of batch) {
        for (const [id, count] of Object.entries(bin.accessed)) accessed[id] = (accessed[id] ?? 0) + count;
        for (const id of bin.missing) missing.add(id);
      }
      const entries = Object.entries(payload.accessed);
      if (entries.length !== Object.keys(accessed).length || entries.some(([id, count]) => !validId(id) ||
          !Number.isSafeInteger(count) || count <= 0 || accessed[id] !== count) || payload.missing.length !== missing.size ||
          new Set(payload.missing).size !== payload.missing.length || payload.missing.some(id => !validId(id) || !missing.has(id))) {
        throw Error('Read projection differs from callback');
      }
      const projections = Object.freeze(batch.map(bin => Object.freeze({owner: bin.owner,
        lifetime_clean: bin.eligible, accessed: Object.freeze({...bin.accessed}), missing: Object.freeze([...bin.missing]),
        ...(bin.rendered ? {rendered: Object.freeze([...bin.rendered])} : {})})));
      const projection = Object.freeze({raw, utf8Bytes: encoder.encode(raw).length, owners: projections,
        audit_eligible: false, complete: false});
      onProjection(projection);
      const qualified = batch.length === 1 && batch[0].owner && batch[0].eligible;
      if (loadBoundary || !qualified) {
        const add = (left, right) => Math.min(Number.MAX_SAFE_INTEGER, left + right);
        // Retain one bounded raw receipt; cumulative counters also account for replaced receipts.
        losses = Object.freeze({callbacks: add(losses.callbacks, 1),
          accessed: add(losses.accessed, entries.reduce((sum, [, count]) => sum + count, 0)),
          missing: add(losses.missing, missing.size),
          last: Object.freeze({reason: qualified ? 'superseded_load_reads' : 'unqualified_read_ownership', ...projection})});
        if (current?.owner && batch.some(bin => bin.owner === current.owner)) retire(current, 'unqualified_read_ownership');
        return;
      }
      const bin = batch[0];
      const load = current;
      if (!clean(load) || load.owner !== bin.owner || queued >= 8) throw Error('Callback owner ended or queue full');
      queued++;
      drain = drain.then(async () => {
        try {
          if (!clean(load)) throw Error('Queued callback owner ended');
          const result = await bounded(native.callback({handle: bin.owner.handle, raw}));
          if (!clean(load) || result?.accepted !== true) throw Error('Callback refused or late');
        } catch (error) { fail(error); }
        finally { queued--; }
      });
    } catch (error) { fail(error); }
  }
  function wrapConnection(connection) {
    if (connections.has(connection)) {
      if (connection.sendMessagePromise !== connections.get(connection).wrapper) throw Error('Config method changed');
      return;
    }
    if (!connection || typeof connection.sendMessagePromise !== 'function' || connections.size >= 16) throw Error('Config connection unavailable');
    const original = connection.sendMessagePromise, descriptor = Object.getOwnPropertyDescriptor(connection, 'sendMessagePromise');
    function wrapper(...args) {
      const message = args[0], load = scope;
      if (!active || !load || this !== load.connection || message?.type !== 'lovelace/config' || messages.has(message)) {
        return Reflect.apply(original, this, args);
      }
      if (load.requested || message.url_path !== load.path || (message.force === undefined ? false : message.force) !== load.force) {
        retire(load, 'ambiguous_config_request');
        return Reflect.apply(original, this, args);
      }
      load.requested = true; messages.add(message);
      const receiver = this;
      return (async () => {
        try {
          if (clean(load)) {
            const begin = Promise.resolve(native.begin({request: load.request, dashboard: load.dashboard, view: load.view})).then(ready => {
              if (typeof ready?.handle === 'string' && ready.handle.length > 0 && ready.handle.length <= 256) load.ready = {handle: ready.handle};
              if (!clean(load)) { retire(load, 'late_begin'); throw Error('Late begin result'); }
              if (ready?.request !== load.request || typeof ready.handle !== 'string' || !ready.handle ||
                  ready.handle.length > 256 || typeof ready.nonce !== 'string' || !ready.nonce || ready.nonce.length > 256 ||
                  !(Number.isSafeInteger(ready.life) && ready.life >= 0 || typeof ready.life === 'string' && ready.life.length > 0 && ready.life.length <= 256) ||
                  (ready.context !== undefined && (typeof ready.context !== 'string' || !ready.context || ready.context.length > 4096))) {
                throw Error('Invalid begin result');
              }
              load.ready = Object.freeze({handle: ready.handle, nonce: ready.nonce, life: ready.life,
                ...(ready.context === undefined ? {} : {context: ready.context})});
              return load.ready;
            });
            await bounded(begin);
          }
        } catch (error) { fail(error); }
        let raw;
        try { raw = await Reflect.apply(original, receiver, args); }
        catch (error) { fail(Error('config_request_failed')); throw error; }
        finally { messages.delete(message); }
        if (active) {
          try {
            await bounded((async () => {
              if (!clean(load) || !load.ready) throw Error('Source capture without ownership');
              load.raw = raw;
              // The injected codec snapshots the actual response before its first await.
              const identity = await codec(raw);
              if (!sourceValid(identity) || !clean(load)) throw Error('Invalid or late captured source');
              const source = Object.freeze({version: identity.version, hash: identity.hash});
              const result = await native.capture({handle: load.ready.handle, source});
              if (!clean(load) || result?.accepted !== true || result.handle !== load.ready.handle) throw Error('Captured source refused');
              load.source = source;
              load.owner = Object.freeze({handle: load.ready.handle, nonce: load.ready.nonce, life: load.ready.life,
                dashboard: load.dashboard, view: load.view, source, audit_eligible: false, complete: false});
              if (!raw || typeof raw !== 'object' || responses.has(raw)) throw Error('Ambiguous config response');
              responses.set(raw, load);
            })());
          } catch (error) { fail(error); }
        }
        return raw;
      })();
    }
    connections.set(connection, {descriptor, wrapper});
    Object.defineProperty(connection, 'sendMessagePromise', {configurable: true, writable: true,
      enumerable: descriptor?.enumerable ?? false, value: wrapper});
  }
  function fetchWrapper(...args) {
    if (!active) return Reflect.apply(fetch, this, args);
    const previous = scope;
    let load;
    try {
      if (!arm || inflight.size >= 16 || sequence >= Number.MAX_SAFE_INTEGER) throw Error('Collector not armed or too many loads');
      // Drain the old collector while its read-time ownership is still intact, before a new load.
      loadBoundary = true;
      try {
        const flushed = flushCollector?.();
        if (flushed && typeof flushed.then === 'function') throw Error('Collector flush must be synchronous');
      } finally { loadBoundary = false; }
      if (!active) throw Error('Collector stopped at load boundary');
      if (current) retire(current, 'new_config_load');
      const route = host.location.pathname, path = this.urlPath, dashboard = path || 'lovelace';
      const view = viewForLoad({panel: this, dashboard, route});
      if (typeof dashboard !== 'string' || typeof view !== 'string' || view.length > 255) throw Error('Invalid dashboard view');
      load = {panel: this, root: host.document.querySelector('home-assistant'), path, dashboard, view, route,
        connection: this.hass?.connection, force: args[0] === undefined ? false : args[0], request: `entity-load-${++sequence}`,
        clean: true, requested: false, published: false, ready: null, raw: null, source: null, owner: null};
      if (!load.root || load.root.hass?.connection !== load.connection) throw Error('Root connection mismatch');
      if (inflight.size) { retire(load, 'overlapping_config_load'); for (const older of inflight) retire(older, 'overlapping_config_load'); }
      current = load; inflight.add(load); scope = load;
      wrapConnection(load.connection);
      const result = arm(load.root, load.root.hass, true);
      if (result && typeof result.then === 'function') throw Error('Collector arm must be synchronous');
    } catch (error) { fail(error); }
    try { return Reflect.apply(fetch, this, args); }
    finally {
      scope = previous;
      if (load && !load.requested) { retire(load, 'preexisting_config_preload'); inflight.delete(load); }
    }
  }
  function publishWrapper(...args) {
    const raw = args[1], load = raw && typeof raw === 'object' ? responses.get(raw) : null;
    if (load && (this.lovelace?.editMode || this._panelState === 'yaml-editor')) retire(load, 'editor_config');
    let result;
    try { result = Reflect.apply(publish, this, args); }
    catch (error) { fail(Error('config_publication_failed')); throw error; }
    if (active && load) {
      inflight.delete(load);
      if (load.panel !== this || this.lovelace?.rawConfig !== raw || load.published || !clean(load)) retire(load, 'config_publication_changed');
      else load.published = true;
    }
    return result;
  }
  const port = Object.freeze({bind, owner, read, flush, drop: () => stop('collector_loss'), stop,
    get active() { return active; }, get losses() { return losses; }, async settled() { await drain; }});
  try {
    Object.defineProperty(proto, '_fetchConfig', {configurable: true, writable: true,
      enumerable: fetchDescriptor?.enumerable ?? false, value: fetchWrapper});
    Object.defineProperty(proto, '_setLovelaceConfig', {configurable: true, writable: true,
      enumerable: publishDescriptor?.enumerable ?? false, value: publishWrapper});
    Object.defineProperty(proto, installation, {configurable: true, value: port});
    if (mountedEntityCardWitness === true) {
      if (host.customElements?.get('hui-entity-card')) installEntityRender();
      else host.customElements.whenDefined('hui-entity-card').then(installEntityRender).catch(fail);
    }
  } catch (error) { fail(error); }
  return port;
}
