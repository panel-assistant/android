/**
 * Installs only with explicit dependencies. codec(raw) must snapshot canonical source bytes
 * synchronously before its first await; it returns the pa-lovelace-source-v1 identity.
 * Native begin/capture results admit local diagnostic ownership. A server context
 * is optional and never inferred from the diagnostic load handle.
 */
export function installEntityObserverLoad(options) {
  const {host, panelPrototype: proto, codec, native, viewForLoad,
    onProjection = () => {}, observerTimeoutMs = 2000, mountedEntityCardWitness = false,
    autoEntitiesDeviceGrid = false} = options;
  if (!host || !proto || typeof codec !== 'function' || typeof viewForLoad !== 'function' ||
      !['begin', 'capture', 'callback', 'sourceError'].every(key => typeof native?.[key] === 'function') ||
      (autoEntitiesDeviceGrid === true && mountedEntityCardWitness !== true) ||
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
  let rendering = null, restoreEntityRender, restoreAutoEntities;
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
    cleanup(() => restoreAutoEntities?.());
    for (const [connection, entry] of connections) cleanup(() => {
      if (connection.sendMessagePromise === entry.wrapper) restore(connection, 'sendMessagePromise', entry.descriptor);
    });
  }
  const fail = error => stop(error instanceof Error ? error.message : 'observer_error');
  // The native session behind a load's handle ends when Panel Assistant's socket resets, while the page
  // and its load stay; a load can also begin while no session exists. Such a load is bound to the next
  // session without a Core request: begin, then capture the source this load already loaded, which must
  // still be the one Panel Assistant serves. Until then each batch is a loss, as in any outage. The flushes
  // that ask are the 1st, 2nd, 4th, 8th and so on, so a server that keeps refusing is asked ever less often.
  const superseded = new WeakSet();
  async function rebind(load) {
    if (!active || !load?.source || !clean(load) || (load.owner && load.owner !== load.lost)) return;
    const tries = load.tries = (load.tries ?? 0) + 1;
    if (tries & (tries - 1)) return;
    const lost = load.owner;
    let ready, result;
    // The successor's refusal or failure is not this page's fault: the load stays unbound and a later flush asks again.
    try {
      ready = await bounded(native.begin({request: load.request, dashboard: load.dashboard, view: load.view}));
      if (!clean(load) || load.owner !== lost) return;
      if (ready?.request !== load.request || typeof ready.handle !== 'string' || !ready.handle || ready.handle.length > 256 ||
          typeof ready.nonce !== 'string' || !ready.nonce || ready.nonce.length > 256) return;
      result = await bounded(native.capture({handle: ready.handle, source: load.source}));
    } catch { return; }
    if (!active || !clean(load) || load.owner !== lost) return;
    load.ready = Object.freeze({handle: ready.handle, nonce: ready.nonce, life: ready.life});
    if (result?.accepted !== true || result.handle !== ready.handle) {
      // One refusal can be a receipt that expired with its session; a second running is a source Panel
      // Assistant no longer serves.
      if ((load.refusals = (load.refusals ?? 0) + 1) > 1) { load.owner = null; retire(load, 'rebind_source_refused'); }
      return;
    }
    if (lost) superseded.add(lost);
    load.refusals = 0;
    load.lost = null; load.tries = 0; load.rebound = true;
    load.owner = Object.freeze({handle: ready.handle, nonce: ready.nonce, life: ready.life,
      dashboard: load.dashboard, view: load.view, source: load.source, audit_eligible: false, complete: false});
  }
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
  // Lovelace replaces a bare dashboard route once with its default view, after the load has begun: the
  // first view its own hui-root shows, by path or else by index. That view is what the bare load renders,
  // so the load follows exactly that route; every other route change still retires it.
  function follow(route) {
    const load = current, from = load?.route;
    if (!active || !load?.clean || typeof route !== 'string' || host.location.pathname !== route ||
        !/^\/[^/]+$/.test(from) || !route.startsWith(from + '/') || !/^\/[^/]+$/.test(route.slice(from.length))) return false;
    const lovelace = load.panel.lovelace, root = load.panel.shadowRoot?.querySelector('hui-root');
    const views = lovelace?.config?.views, visible = root?._isVisible;
    if (root?.lovelace !== lovelace || !Array.isArray(views) || typeof visible !== 'function') return false;
    const index = views.findIndex(visible);
    let segment;
    try { segment = decodeURI(route.slice(from.length + 1)); } catch (error) { return false; }
    if (index < 0 || segment !== String(views[index].path || index)) return false;
    load.route = route;
    return clean(load);
  }
  const composedParent = node => node.assignedSlot ?? node.parentElement ?? node.getRootNode()?.host;
  // From Home Assistant 2027.1 a card sits in a loading overlay inside its hui-card.
  const cardWrapper = card => card?.parentElement?.localName === 'ha-skeleton-overlay' ? card.parentElement.parentElement : card?.parentElement;
  function activeView(card, load) {
    if (!card.isConnected || !load?.published || !clean(load)) return null;
    let view = composedParent(card);
    while (view && view !== load.panel && view.localName !== 'hui-view') view = composedParent(view);
    if (view?.localName !== 'hui-view' || view.lovelace !== load.panel.lovelace) return null;
    const container = view.parentElement;
    const root = container?.getRootNode()?.host;
    if (container?.localName !== 'hui-view-container' || container.lastElementChild !== view ||
        root?.localName !== 'hui-root' || root.lovelace !== view.lovelace ||
        root._viewRoot !== container || root._curView !== view.index) return null;
    for (let node = composedParent(root); node; node = composedParent(node)) if (node === load.panel) return view;
    return null;
  }
  // The release digest is an admission precondition. These prototype checks detect incompatible
  // runtime shapes; the transpiled wrappers do not authenticate the loaded resource bytes.
  const readPolicy = 'mounted_auto_entities_v1';
  const library = 'b7327b2fcd39f1fb859b60b53c869760d1d762ab4d4e4617b748971f528bd407';
  const slot = '/views/0/cards/0';
  const configured = new WeakMap();
  const ownKeys = (value, keys) => value && typeof value === 'object' && !Array.isArray(value) &&
    Object.keys(value).sort().join() === keys;
  function deviceSelector(config) {
    if (!ownKeys(config, 'card,card_param,filter,type') || config.type !== 'custom:auto-entities' ||
        config.card_param !== 'cards' || !ownKeys(config.card, 'type') || config.card.type !== 'grid' ||
        !ownKeys(config.filter, 'include') || !Array.isArray(config.filter.include) || config.filter.include.length !== 1) return null;
    const rule = config.filter.include[0];
    return ownKeys(rule, 'device,options') && typeof rule.device === 'string' && rule.device.length > 0 &&
      Array.from(rule.device).length <= 255 &&
      ownKeys(rule.options, 'type') && rule.options.type === 'entity' ? rule.device : null;
  }
  function outputIds(output) {
    if (!Array.isArray(output) || !output.length || output.length > 250) return null;
    const ids = [];
    for (const entry of output) {
      if (!ownKeys(entry, 'entity,type') || entry.type !== 'entity' || !validId(entry.entity)) return null;
      ids.push(entry.entity);
    }
    return new Set(ids).size === ids.length ? Object.freeze(ids) : null;
  }
  const sameIds = (left, right) => !!right && left?.length === right.length && right.every((id, index) => left[index] === id);
  function selectedProducer(producer, load) {
    const config = configured.get(producer);
    return config?.load === load && config.config === producer._config && clean(load) &&
      producer.localName === 'auto-entities' && producer.hass?.connection === load.connection &&
      deviceSelector(producer._config) === load.device;
  }
  function selectedView(producer, load) {
    const wrapper = cardWrapper(producer);
    if (wrapper?.localName !== 'hui-card' || wrapper.preview || wrapper._element !== producer ||
        wrapper.config !== load.directSlot || wrapper._elementConfig !== load.directSlot) return null;
    const view = activeView(producer, load);
    return view?.index === 0 && view._cards?.[0] === wrapper && view._config?.cards?.[0] === load.directSlot &&
      load.panel.lovelace.config.views?.[0]?.cards?.[0] === load.directSlot ? view : null;
  }
  function currentOutput(load, generation) {
    const {producer, config, output, ids} = generation;
    return load.generation === generation && producer._config === config && producer._entities === output &&
      selectedProducer(producer, load) && sameIds(outputIds(output), ids);
  }
  function currentGeneration(load, generation) {
    return currentOutput(load, generation) && selectedView(generation.producer, load);
  }
  function gridFor(generation) {
    const {producer, output, ids} = generation;
    const grid = producer.card;
    if (grid?.localName !== 'hui-grid-card' || !grid.isConnected || grid.parentElement !== producer ||
        Object.getPrototypeOf(grid) !== host.customElements.get('hui-grid-card')?.prototype ||
        !ownKeys(grid._config, 'cards,type') || grid._config.type !== 'grid' || grid._config.cards !== output ||
        !Array.isArray(grid._cards) || grid._cards.length !== ids.length || (generation.grid && generation.grid !== grid)) return null;
    return grid;
  }
  function matchesGridChild(card, wrapper, grid, root, generation, index) {
    return root?.children[index] === wrapper && wrapper?.localName === 'hui-card' && wrapper.isConnected &&
      wrapper.parentElement === root && !wrapper.preview && wrapper.config === generation.output[index] &&
      wrapper._elementConfig === wrapper.config && wrapper._element === card && card?.isConnected &&
      card.localName === 'hui-entity-card' && cardWrapper(card) === wrapper &&
      card._config?.entity === generation.ids[index] && card.hass?.connection === generation.producer.hass.connection &&
      grid._cards[index] === wrapper;
  }
  function completeGeneration(load, generation) {
    if (!generation.applied || !currentGeneration(load, generation)) return false;
    const grid = gridFor(generation);
    const root = grid?.shadowRoot?.getElementById('root');
    return root?.children.length === generation.ids.length && grid._cards.every((wrapper, index) => {
      const witness = generation.cards[index];
      return witness && witness.card.hass.states === witness.states && generation.producer.hass.states === witness.states &&
        matchesGridChild(witness.card, wrapper, grid, root, generation, index);
    });
  }
  const canOffer = (load, generation) => !load.selection && completeGeneration(load, generation);
  function offerGeneration(load, generation) {
    if (generation.offered || generation.queued || !flushCollector || !canOffer(load, generation)) return;
    generation.queued = true;
    // Finish the actual raw callback(s) before making a declaration of the mounted group.
    Promise.resolve().then(async () => {
      if (!canOffer(load, generation)) return;
      const flushed = flushCollector();
      if (flushed?.then) return;
      await drain;
      if (!canOffer(load, generation)) return;
      generation.offered = true;
      const result = await bounded(native.cohort({handle: load.ready.handle, slot, generation: generation.number,
        library, ids: generation.ids}));
      if (result?.accepted !== true || !completeGeneration(load, generation)) retire(load, 'mounted_generation_refused');
    }).catch(() => retire(load, 'mounted_generation_failed')).finally(() => { generation.queued = false; });
  }
  function invalidateGeneration(load, generation) {
    if (!generation || load.generation !== generation) return;
    load.generation = null;
    if (generation.offered) retire(load, 'mounted_generation_changed');
  }
  function recordGridRender(card, candidate) {
    const {load, id} = candidate;
    const generation = candidate.generation;
    if (!generation || !currentGeneration(load, generation)) return;
    const grid = gridFor(generation), index = generation.ids.indexOf(id);
    if (!grid || index < 0 || generation.producer.hass.states !== candidate.states || !matchesGridChild(card, cardWrapper(card), grid,
        grid.shadowRoot?.getElementById('root'), generation, index)) return;
    generation.grid = grid;
    generation.cards[index] = {card, states: candidate.states};
    offerGeneration(load, generation);
  }
  function installAutoEntities() {
    if (!active || restoreAutoEntities) return;
    const producerProto = host.customElements.get('auto-entities')?.prototype;
    if (!producerProto) return;
    const configure = Object.getOwnPropertyDescriptor(producerProto, 'setConfig');
    const select = Object.getOwnPropertyDescriptor(producerProto, 'update_entities');
    const apply = Object.getOwnPropertyDescriptor(producerProto, 'update_card');
    const methodSource = method => typeof method?.value === 'function' ? Function.prototype.toString.call(method.value) : '';
    if (!methodSource(configure).startsWith('function(t){var e,n,r,i=this;if(!t)throw new Error("No configuration.");') ||
        methodSource(select) !== 'function(){return r.apply(this,arguments)}' ||
        methodSource(apply) !== 'function(t){return i.apply(this,arguments)}') return;
    function configureWrapper(config, ...args) {
      const load = current;
      configured.delete(this);
      if (load?.generation?.producer === this) invalidateGeneration(load, load.generation);
      const result = Reflect.apply(configure.value, this, [config, ...args]);
      if (load?.directSlot === config && load.device && clean(load) && Object.getPrototypeOf(this) === producerProto &&
          deviceSelector(this._config) === load.device) configured.set(this, {load, config: this._config});
      return result;
    }
    function selectWrapper(...args) {
      const load = current;
      const eligible = this.update_card === applyWrapper && selectedProducer(this, load);
      const result = Reflect.apply(select.value, this, args);
      if (!eligible || !result?.then) return result;
      const selection = {producer: this, config: this._config, states: this.hass.states, output: null, ids: null};
      load.selection = selection;
      result.then(output => { selection.output = output; selection.ids = outputIds(output); }, () => {
        if (load.selection === selection) { load.selection = null; invalidateGeneration(load, load.generation); }
      });
      return result;
    }
    function applyWrapper(output, ...args) {
      const load = current, selection = load?.selection, previous = load?.generation, before = this._entities;
      const selected = selection?.producer === this && selection.output === output && selection.config === this._config &&
        this.update_entities === selectWrapper && selectedProducer(this, load) && selection.states === this.hass.states;
      const ids = selected ? outputIds(output) : null;
      const result = Reflect.apply(apply.value, this, [output, ...args]);
      if (!ids || !sameIds(ids, selection.ids) || !result?.then) {
        if (selection?.producer === this) load.selection = null;
        if (previous?.producer === this) invalidateGeneration(load, previous);
        return result;
      }
      const noChange = previous?.producer === this && previous.applied && previous.output === before &&
        this._entities === before && sameIds(ids, previous.ids);
      if (!noChange) invalidateGeneration(load, previous);
      const sequence = (load.generationNumber ?? 0) + 1;
      const generation = noChange ? previous : clean(load) && this._entities === output && Number.isSafeInteger(sequence)
        ? {producer: this, config: selection.config, output, ids, cards: [], number: sequence} : null;
      if (generation && !noChange) load.generationNumber = sequence;
      load.generation = generation;
      result.then(() => {
        if (load.selection === selection) load.selection = null;
        // Auto Entities can finish applying the output before Home Assistant mounts its wrapper.
        if (!generation || !currentOutput(load, generation)) return;
        generation.applied = true;
        offerGeneration(load, generation);
      }, () => {
        if (load.selection === selection) load.selection = null;
        invalidateGeneration(load, generation);
      });
      return result;
    }
    restoreAutoEntities = () => {
      if (producerProto.setConfig === configureWrapper) restore(producerProto, 'setConfig', configure);
      if (producerProto.update_entities === selectWrapper) restore(producerProto, 'update_entities', select);
      if (producerProto.update_card === applyWrapper) restore(producerProto, 'update_card', apply);
    };
    try {
      Object.defineProperty(producerProto, 'setConfig', {...configure, value: configureWrapper});
      Object.defineProperty(producerProto, 'update_entities', {...select, value: selectWrapper});
      Object.defineProperty(producerProto, 'update_card', {...apply, value: applyWrapper});
    } catch { restoreAutoEntities(); }
  }
  function installEntityRender() {
    if (!active || restoreEntityRender) return;
    const cardProto = host.customElements?.get('hui-entity-card')?.prototype;
    const descriptor = cardProto && Object.getOwnPropertyDescriptor(cardProto, 'render');
    if (typeof descriptor?.value !== 'function') throw Error('mounted_entity_render_unavailable');
    function render(...args) {
      const previous = rendering, load = current, hass = this.hass, id = this._config?.entity;
      const view = validId(id) && hass?.connection === load?.connection && activeView(this, load);
      const candidate = view ? {load, id, states: hass.states, bin: null, generation: load.generation} : null;
      rendering = candidate;
      try {
        const result = Reflect.apply(descriptor.value, this, args);
        // The entity card in the frontend after 2026.12 renders the state its "states" context delivered
        // (_stateObj) and reads no hass.states itself. Then the proof is one read of the card's own entity on
        // its hass.states, still inside this render, that returns exactly the state object the card rendered.
        // A render that drew nothing (Lit's nothing, or no template object, as when its formatters have not
        // arrived yet) proves nothing, so it makes no read.
        if (candidate && !candidate.bin && result !== null && typeof result === 'object' && !result.then &&
            '_stateObj' in this) {
          const rendered = this._stateObj;
          if (rendered && typeof rendered === 'object' && rendered.entity_id === id) {
            // Through the collector's proxy, so read() binds candidate.bin exactly as a card's own read does.
            if (candidate.states[id] !== rendered) candidate.bin = null;
          }
        }
        if (candidate?.bin && bins.get(load.owner) === candidate.bin && !result?.then &&
            this._config?.entity === id && this.hass?.connection === load.connection &&
            this.hass.states === candidate.states && activeView(this, load) === view) {
          candidate.bin.rendered.add(id);
          if (candidate.generation) recordGridRender(this, candidate);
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
  // Whether a read made with this token now lands in its load's own bin: the load is current and has captured its source.
  function owned(token) {
    const load = token && tokens.get(token);
    return Boolean(load?.owner) && clean(load);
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
      const stale = batch.some(bin => bin.owner && (superseded.has(bin.owner) || bin.owner === current?.lost));
      const qualified = batch.length === 1 && batch[0].owner && batch[0].eligible && !stale;
      if (loadBoundary || !qualified) {
        const add = (left, right) => Math.min(Number.MAX_SAFE_INTEGER, left + right);
        // Retain one bounded raw receipt; cumulative counters also account for replaced receipts.
        losses = Object.freeze({callbacks: add(losses.callbacks, 1),
          accessed: add(losses.accessed, entries.reduce((sum, [, count]) => sum + count, 0)),
          missing: add(losses.missing, missing.size),
          last: Object.freeze({reason: qualified ? 'superseded_load_reads' : 'unqualified_read_ownership', ...projection})});
        // A rebound load already has reads no session saw, so a batch it cannot attribute is only a loss.
        if (!stale && current?.owner && !current.rebound && batch.some(bin => bin.owner === current.owner)) retire(current, 'unqualified_read_ownership');
        else if (!loadBoundary && queued < 8) {
          const load = current;
          queued++;
          drain = drain.then(() => rebind(load)).catch(fail).finally(() => { queued--; });
        }
        return;
      }
      const bin = batch[0];
      const load = current;
      if (!clean(load) || load.owner !== bin.owner || queued >= 8) throw Error('Callback owner ended or queue full');
      queued++;
      drain = drain.then(async () => {
        try {
          // A newer load has replaced this report's load: the report is dropped, and its answer counts for no load.
          if (current !== load || load.owner !== bin.owner) return;
          if (!clean(load)) throw Error('Queued callback owner ended');
          const result = await bounded(native.callback({handle: bin.owner.handle, raw}));
          if (current !== load) return;
          if (!clean(load)) throw Error('Callback late');
          if (result?.accepted !== true) { load.lost = bin.owner; await rebind(load); }
        } catch (error) { fail(error); }
        finally { queued--; }
      });
    } catch (error) { fail(error); }
  }
  // Hands over the reads held so far as a loss, so they never share a batch with the reads that follow.
  function drainAsLoss() {
    loadBoundary = true;
    try {
      const flushed = flushCollector?.();
      if (flushed && typeof flushed.then === 'function') throw Error('Collector flush must be synchronous');
    } finally { loadBoundary = false; }
    if (!active) throw Error('Collector stopped at load boundary');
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
              if (ready == null) return null;
              if (ready?.request !== load.request || typeof ready.handle !== 'string' || !ready.handle ||
                  ready.handle.length > 256 || typeof ready.nonce !== 'string' || !ready.nonce || ready.nonce.length > 256 ||
                  !(Number.isSafeInteger(ready.life) && ready.life >= 0 || typeof ready.life === 'string' && ready.life.length > 0 && ready.life.length <= 256) ||
                  (ready.context !== undefined && (typeof ready.context !== 'string' || !ready.context || ready.context.length > 4096))) {
                throw Error('Invalid begin result');
              }
              load.ready = Object.freeze({handle: ready.handle, nonce: ready.nonce, life: ready.life,
                ...(ready.context === undefined ? {} : {context: ready.context}),
                ...(autoEntitiesDeviceGrid === true && ready.read_policy === readPolicy ? {readPolicy} : {})});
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
              if (!clean(load)) throw Error('Source capture without ownership');
              load.raw = raw;
              if (load.ready?.readPolicy === readPolicy && typeof native.cohort === 'function') {
                const rawSlot = raw?.views?.[0]?.cards?.[0];
                const device = deviceSelector(rawSlot);
                if (device) { load.rawSlot = rawSlot; load.device = device; }
              }
              // The injected codec snapshots the actual response before its first await.
              const identity = await codec(raw);
              if (!sourceValid(identity) || !clean(load)) throw Error('Invalid or late captured source');
              const source = Object.freeze({version: identity.version, hash: identity.hash});
              if (load.ready) {
                const result = await native.capture({handle: load.ready.handle, source});
                if (!clean(load)) throw Error('Late captured source');
                if (result?.accepted !== true || result.handle !== load.ready.handle) load.refusals = 1;
                else {
                  // Cards of the view being replaced can draw while the source loads. Those reads belong to no load.
                  drainAsLoss();
                  load.owner = Object.freeze({handle: load.ready.handle, nonce: load.ready.nonce, life: load.ready.life,
                    dashboard: load.dashboard, view: load.view, source, audit_eligible: false, complete: false});
                }
              }
              load.source = source;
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
      drainAsLoss();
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
      // The frontend preloads the config of the dashboard opened from the URL, before this module can wrap
      // the request: only "lovelace" in released frontends, and any dashboard in frontends after 2026.12
      // (frontend #56217, not yet in a tagged release). That preload predates begin, so its load could never
      // be learned. Dropping it before the native loader takes it makes the loader send the one fresh
      // request this load owns: one extra Core read, no extra render. Only while this load is still the
      // armed one: arm can stop the observer synchronously, and then the native loader keeps the preload.
      if (clean(load) && host.llConfProm !== undefined) host.llConfProm = undefined;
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
      else {
        load.published = true;
        if (load.rawSlot && args[0] === raw && raw.views?.[0]?.cards?.[0] === load.rawSlot) {
          const normalizedSlot = this.lovelace.config?.views?.[0]?.cards?.[0];
          if (deviceSelector(load.rawSlot) === load.device && deviceSelector(normalizedSlot) === load.device) load.directSlot = normalizedSlot;
        }
      }
    }
    return result;
  }
  const port = Object.freeze({bind, owner, owned, read, flush, follow, drop: () => stop('collector_loss'), stop,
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
    if (autoEntitiesDeviceGrid === true && typeof native.cohort === 'function') {
      if (host.customElements?.get('auto-entities')) installAutoEntities();
      else host.customElements?.whenDefined('auto-entities').then(installAutoEntities).catch(() => {});
    }
  } catch (error) { fail(error); }
  return port;
}
