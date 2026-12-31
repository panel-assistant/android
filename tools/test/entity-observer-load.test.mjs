import assert from 'node:assert/strict';
import test from 'node:test';
import {createSourceCodec} from '../../app/src/main/assets/entity-observer-codec.mjs';
import {installEntityObserverLoad} from '../../app/src/main/assets/entity-observer-load.mjs';

const source = hash => ({version: 'pa-lovelace-source-v1', hash: hash.repeat(64)});
const deferred = () => { let resolve, reject; const promise = new Promise((yes, no) => { resolve = yes; reject = no; }); return {promise, resolve, reject}; };
const tick = () => new Promise(resolve => setImmediate(resolve));
const nothing = Symbol.for('lit-nothing');
const raw = (accessed, missing = []) => JSON.stringify({type: 'entityLearningAccesses', payload: {accessed, missing}});
function fixture(overrides = {}) {
  const events = [], callbacks = [], projections = [], retired = [], owners = [];
  let config = {title: 'C'}, request = 0, stopped = 0;
  const connection = {sendMessagePromise(message) { events.push('core'); request++; return Promise.resolve(config); }};
  const root = {hass: {connection, states: {}}};
  const host = {location: {pathname: '/test/view'}, document: {querySelector: () => root}, TextEncoder,
    customElements: overrides.customElements};
  class Panel {
    constructor() { this.hass = root.hass; this.urlPath = 'test'; this.isConnected = true; this.lovelace = {editMode: false}; }
    async _fetchConfig(force = false) {
      // As the frontend does: take the window preload once, use it only for its own dashboard, refetch on failure.
      let preload;
      if (host.llConfProm) { if (host.llConfUrlPath === this.urlPath) preload = host.llConfProm; host.llConfProm = undefined; }
      const fresh = () => this.hass.connection.sendMessagePromise({type: 'lovelace/config', url_path: this.urlPath, force});
      const result = await (this.llConfProm ?? preload?.catch(fresh) ?? fresh());
      this._setLovelaceConfig(result, result);
      return result;
    }
    _setLovelaceConfig(_fresh, value) { events.push('strategy'); this.lovelace.rawConfig = value; overrides.publish?.(this, value); }
  }
  const originalFetch = Panel.prototype._fetchConfig, originalPublish = Panel.prototype._setLovelaceConfig;
  const native = {
    async begin(input) { events.push('begin'); return {...input, handle: input.request, nonce: `nonce-${input.request}`, life: 1, context: 'lease'}; },
    async capture(input) { events.push('capture'); return {accepted: true, handle: input.handle}; },
    async callback(input) { callbacks.push(input); return {accepted: true}; },
    async sourceError(input) { retired.push(input); return {accepted: true}; },
    ...overrides.native,
  };
  const port = installEntityObserverLoad({host, panelPrototype: Panel.prototype, native,
    async codec(value) { events.push('codec'); assert.equal(value, config); return source(value.title === 'C' ? 'c' : 'd'); },
    viewForLoad: () => 'view', onProjection: value => projections.push(value), ...overrides.options});
  port.bind((top, hass) => { events.push('arm'); assert.equal(top, root); owners.push(port.owner(top, hass)); overrides.arm?.(port); }, () => { stopped++; },
    () => overrides.flush?.(port));
  const panel = new Panel();
  return {port, panel, host, root, connection, native, owners, events, callbacks, projections, retired,
    originalFetch, originalPublish, get requestCount() { return request; }, get stoppedCount() { return stopped; },
    get config() { return config; }, set config(value) { config = value; }};
}

test('fresh original Core request is gated, captured before strategy and reported unchanged', async () => {
  const codec = createSourceCodec();
  const f = fixture({options: {async codec(value) {
    assert.equal(value, f.config);
    f.events.push('codec');
    return codec.identity(value);
  }}});
  f.config = {views: [{path: 'main', title: 'Original', cards: [{type: 'entity', entity: 'light.named'}]}]};
  assert.equal(await f.panel._fetchConfig(), f.config);
  assert.equal(f.requestCount, 1);
  assert.deepEqual(f.events, ['arm', 'begin', 'core', 'codec', 'capture', 'strategy']);
  f.port.read(f.owners[0], 'light.one', true); f.port.read(f.owners[0], 'light.one', true);
  f.port.read(f.owners[0], 'sensor.absent', false); f.port.read(f.owners[0], 'sensor.absent', false);
  const message = raw({'light.one': 2}, ['sensor.absent']);
  f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}]);
  const projection = f.projections[0];
  assert.equal(projection.raw, message); assert.equal(projection.utf8Bytes, Buffer.byteLength(message));
  assert.equal(projection.owners[0].owner.source.hash, '66d3632bba9e9b96db7c7e8ebbe5db980a2e07732df62b39aaf4f391ce859bfe');
  assert.equal(projection.owners[0].owner.dashboard, 'test'); assert.equal(projection.owners[0].owner.view, 'view');
  assert.equal(projection.owners[0].owner.complete, false); assert.equal(projection.owners[0].owner.audit_eligible, false);
  assert.equal(Object.hasOwn(projection.owners[0], 'rendered'), false);
  assert.equal(Object.isFrozen(projection.owners[0].accessed), true);
  f.port.stop();
  assert.equal(Object.getPrototypeOf(f.panel)._fetchConfig, f.originalFetch);
  assert.equal(Object.getPrototypeOf(f.panel)._setLovelaceConfig, f.originalPublish);
  assert.equal(f.stoppedCount, 1);
});

function mountedFixture(overrides = {}) {
  class EntityCard {
    render(map = this.hass.states, id = this._config.entity, has = false) {
      // The frontend after 2026.12 renders the state its "states" context delivered and reads no hass.states,
      // and draws Lit's nothing until its formatters arrive.
      if (Object.hasOwn(this, '_stateObj')) return this.blank ? nothing : {_$litType$: 1, values: [this._stateObj?.state]};
      const value = has ? id in map : map[id]?.state;
      if (this.failure) throw this.failure;
      return value;
    }
  }
  const originalRender = EntityCard.prototype.render;
  const f = fixture({...overrides, customElements: {get: name => name === 'hui-entity-card' ? EntityCard : overrides.tags?.[name]},
    options: {mountedEntityCardWitness: true, ...overrides.options}});
  const activeRoot = {localName: 'hui-root', parentElement: f.panel, lovelace: f.panel.lovelace, _curView: 0};
  const container = {localName: 'hui-view-container', getRootNode: () => ({host: activeRoot})};
  const view = {localName: 'hui-view', parentElement: container, lovelace: f.panel.lovelace, index: 0};
  const stack = {parentElement: view};
  container.lastElementChild = view;
  activeRoot._viewRoot = container;
  function stateMap(values) {
    const proxy = new Proxy(values, {
      get(target, id) {
        const value = target[id];
        overrides.read?.(id, id in target);
        f.port.read(f.owners.at(-1), id, id in target, 'get', proxy, value);
        return value;
      },
      has(target, id) {
        const present = id in target;
        f.port.read(f.owners.at(-1), id, present, 'has', proxy);
        return present;
      },
    });
    return proxy;
  }
  const dynamic = 'sensor.dynamic';
  const state = {entity_id: dynamic, state: 'original display'};
  const registry = {'sensor.registry': {entity_id: 'sensor.registry', state: 'registry only'}, [dynamic]: state};
  const states = stateMap(registry);
  const card = Object.assign(new EntityCard(), {localName: 'hui-entity-card', isConnected: true,
    getRootNode: () => ({host: stack}), _config: {entity: dynamic}, hass: {...f.panel.hass, states}});
  return {...f, EntityCard, originalRender, activeRoot, view, card, registry, stateMap, states, dynamic,
    set config(value) { f.config = value; }};
}

// These method wrappers preserve the registered 1.16.1 transpiled wrapper shape. The
// disposable-Core caller separately exercises the actual browser methods and components.
function gridFixture({policy = 'mounted_auto_entities_v1', enabled = true, acknowledgeRaw, acknowledgeCohort,
  unsupported = false, device = 'Mixed target device'} = {}) {
  const cohorts = [], reads = {};
  let output;
  const pending = deferred();
  class Grid {}
  class AutoEntities {}
  const configurePinned = function(t){var e,n,r,i=this;if(!t)throw new Error("No configuration.");i._config=structuredClone(t);};
  const r = function() { return Promise.resolve(output); };
  const i = function(t) {
    if (JSON.stringify(this._entities) === JSON.stringify(t)) return Promise.resolve();
    this._entities = t;
    return pending.promise;
  };
  const originalSelect = function(){return r.apply(this,arguments)};
  const originalApply = function(t){return i.apply(this,arguments)};
  Object.assign(AutoEntities.prototype, {setConfig: configurePinned, update_card: originalApply,
    update_entities: unsupported ? r : originalSelect});
  const f = mountedFixture({tags: {'auto-entities': AutoEntities, 'hui-grid-card': Grid}, options: {autoEntitiesDeviceGrid: enabled},
    publish: (panel, value) => { panel.lovelace.config = structuredClone(value); },
    native: {async begin(input) { return {...input, handle: input.request, nonce: `nonce-${input.request}`, life: 1, read_policy: policy}; },
      async cohort(input) { cohorts.push(input); return acknowledgeCohort ? acknowledgeCohort(input) : {accepted: true}; },
      ...(acknowledgeRaw ? {callback: acknowledgeRaw} : {})},
    read(id, present) { if (present) reads[id] = (reads[id] ?? 0) + 1; },
    flush(port) { if (Object.keys(reads).length) { port.flush(raw(reads)); for (const id of Object.keys(reads)) delete reads[id]; } }});
  const config = {title: 'C', views: [{cards: [{type: 'custom:auto-entities', card_param: 'cards', card: {type: 'grid'},
    filter: {include: [{device, options: {type: 'entity'}}]}}]}]};
  const ids = ['sensor.mounted_one', 'sensor.mounted_two'];
  const states = f.stateMap(Object.fromEntries([...ids, 'sensor.registry'].map(id => [id, {entity_id: id, state: id}])));
  const producer = Object.assign(new AutoEntities(), {localName: 'auto-entities', isConnected: false,
    hass: {...f.panel.hass, states}});
  const stockRoot = {children: []};
  const grid = Object.assign(new Grid(), {localName: 'hui-grid-card', isConnected: false, parentElement: producer,
    shadowRoot: {getElementById: id => id === 'root' ? stockRoot : null}});
  const attach = async ({selector = ids, direct = true, configure = {}, mutate = () => {}, beforeMount, overlay = false} = {}) => {
    Object.assign(config.views[0].cards[0], configure);
    f.config = config;
    await f.panel._fetchConfig();
    const saved = f.panel.lovelace.config.views[0].cards[0];
    const recipe = direct ? saved : structuredClone(saved);
    producer.setConfig(recipe);
    output = selector.map(entity => ({type: 'entity', entity}));
    const selected = await producer.update_entities();
    mutate(selected);
    const result = producer.update_card(selected);
    assert.equal(result, pending.promise);
    const masonry = {localName: 'hui-masonry-view', parentElement: f.view, lovelace: f.view.lovelace};
    const columns = {localName: 'div', getRootNode: () => ({host: masonry})};
    const column = {localName: 'div', parentElement: columns};
    const wrapper = {localName: 'hui-card', isConnected: false, parentElement: column, _element: producer,
      _elementConfig: recipe, config: recipe};
    f.view._config = f.panel.lovelace.config.views[0];
    f.view._cards = masonry.cards = [wrapper];
    // From Home Assistant 2027.1 every card sits in a loading overlay inside its hui-card.
    const holder = wrapper => overlay ? {localName: 'ha-skeleton-overlay', parentElement: wrapper} : wrapper;
    producer.parentElement = holder(wrapper);
    producer.card = grid;
    grid._config = {type: 'grid', cards: selected};
    grid._cards = stockRoot.children = selected.map(descriptor => {
      const wrapper = {localName: 'hui-card', isConnected: false, parentElement: stockRoot, config: descriptor, _elementConfig: descriptor};
      wrapper._element = Object.assign(new f.EntityCard(), {localName: 'hui-entity-card', isConnected: false, parentElement: holder(wrapper),
        _config: {entity: descriptor.entity}, hass: producer.hass});
      return wrapper;
    });
    stockRoot.getRootNode = () => ({host: grid});
    if (beforeMount) await beforeMount(result, grid._cards.map(wrapper => wrapper._element));
    for (const child of grid._cards) child._element.isConnected = child.isConnected = true;
    grid.isConnected = producer.isConnected = wrapper.isConnected = true;
    return {result, cards: grid._cards.map(wrapper => wrapper._element)};
  };
  async function refresh(selected) {
    output = selected.map(entity => ({type: 'entity', entity}));
    return producer.update_card(await producer.update_entities());
  }
  return {...f, config, ids, producer, grid, cohorts, attach, refresh, originalSelect, originalApply,
    resolve: () => pending.resolve(), reject: error => pending.reject(error)};
}

test('a grid whose cards sit in Home Assistant 2027.1 loading overlays declares its generation too', async () => {
  const f = gridFixture({device: 'Workshop multisensor'});
  const {result, cards} = await f.attach({overlay: true});
  for (const card of cards) card.render();
  f.resolve();
  await result;
  await tick(); await tick();
  assert.deepEqual(f.cohorts.map(({ids}) => ids), [f.ids]);
});

test('the settled direct saved grid declares its complete mounted generation after original raw admission', async () => {
  const rawAcknowledgement = deferred(), callbacks = [];
  const f = gridFixture({device: 'Workshop multisensor',
    acknowledgeRaw: input => { callbacks.push(input); return rawAcknowledgement.promise; }});
  const {result, cards} = await f.attach();
  assert.equal(f.producer.hass.states['sensor.registry'].state, 'sensor.registry');
  assert.equal(cards[0].render(), f.ids[0]);
  await tick();
  assert.deepEqual(f.cohorts, []);
  assert.equal(cards[1].render(), f.ids[1]);
  await tick();
  assert.deepEqual(callbacks, []);
  f.resolve();
  await result;
  await tick();
  assert.deepEqual(callbacks, [{handle: 'entity-load-1', raw: raw({'sensor.registry': 1, [f.ids[0]]: 1, [f.ids[1]]: 1})}]);
  assert.deepEqual(f.cohorts, []);
  rawAcknowledgement.resolve({accepted: true});
  await tick();
  assert.deepEqual(f.cohorts, [{handle: 'entity-load-1', slot: '/views/0/cards/0', generation: 1,
    library: 'b7327b2fcd39f1fb859b60b53c869760d1d762ab4d4e4617b748971f528bd407', ids: f.ids}]);
  assert.equal(f.projections[0].audit_eligible, false);
  cards.forEach(card => card.render());
  await tick();
  assert.equal(f.cohorts.length, 1);
  f.port.stop();
  assert.equal(f.producer.update_entities, f.originalSelect);
  assert.equal(f.producer.update_card, f.originalApply);
});

test('a partial render, failed update, replaced child or departed active view cannot declare the group', async () => {
  for (const control of ['partial', 'rejected', 'replacement', 'departed']) {
    const rawAcknowledgement = deferred();
    const f = gridFixture({acknowledgeRaw: () => rawAcknowledgement.promise});
    const {result, cards} = await f.attach();
    assert.equal(cards[0].render(), f.ids[0]);
    if (control !== 'partial') assert.equal(cards[1].render(), f.ids[1]);
    if (control === 'rejected') {
      const originalError = Error('native generator error');
      f.reject(originalError);
      await assert.rejects(result, error => error === originalError);
    } else f.resolve();
    await tick();
    if (control === 'replacement') f.grid._cards[1]._element = new f.EntityCard();
    if (control === 'departed') f.activeRoot._curView = 1;
    rawAcknowledgement.resolve({accepted: true});
    await tick();
    assert.deepEqual(f.cohorts, [], control);
    f.port.stop();
  }
});

test('a generation applied before attachment qualifies only after every native child renders in the active saved view', async () => {
  const f = gridFixture();
  const {cards} = await f.attach({async beforeMount(result, detachedChildren) {
    f.resolve();
    await result;
    for (const card of detachedChildren) card.render();
    await tick();
    assert.deepEqual(f.cohorts, []);
  }});
  assert.equal(cards[0].render(), f.ids[0]);
  await tick();
  assert.deepEqual(f.cohorts, []);
  assert.equal(cards[1].render(), f.ids[1]);
  await tick();
  assert.deepEqual(f.cohorts.map(({ids}) => ids), [f.ids]);
  f.port.stop();
});

test('unsupported enrollment, source slot, plugin API and generated descriptors cannot declare the group', async () => {
  for (const [options, input] of [[{policy: null}], [{enabled: false}], [{unsupported: true}], [{}, {direct: false}],
    [{}, {configure: {sort: {method: 'entity_id'}}}], [{}, {selector: []}], [{}, {selector: Array(251).fill('sensor.registry')}],
    [{}, {mutate: output => { output[1].name = 'unexpected'; }}], [{}, {mutate: output => output.pop()}]]) {
    const f = gridFixture(options);
    const {cards} = await f.attach(input);
    cards.slice(0, 2).forEach(card => card.render());
    f.resolve();
    await tick();
    assert.deepEqual(f.cohorts, []);
    f.port.stop();
  }
});

test('an equivalent refresh preserves an offered cohort and replacing its members retires the exact handle', async () => {
  const cohortAcknowledgement = deferred();
  const f = gridFixture({acknowledgeCohort: () => cohortAcknowledgement.promise});
  const {result, cards} = await f.attach();
  cards.forEach(card => card.render());
  f.resolve();
  await result;
  await tick();
  assert.equal(f.cohorts.length, 1);
  await f.refresh(f.ids);
  await tick();
  assert.deepEqual(f.retired, []);
  assert.equal(f.cohorts.length, 1);
  await f.refresh(f.ids.slice(0, 1));
  await tick();
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'mounted_generation_changed'}]);
  cohortAcknowledgement.resolve({accepted: true});
  await tick();
  assert.equal(f.retired.length, 1);
  assert.equal(f.cohorts.length, 1);
  f.port.stop();
});

test('a connected native card render witnesses its actual state GET in a mixed owned callback', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  for (const id of Object.keys(f.registry)) assert.equal(f.states[id], f.registry[id]);
  assert.equal(f.card.render(), 'original display');
  const message = raw({'sensor.registry': 1, [f.dynamic]: 2});
  f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}]);
  const projection = f.projections[0];
  assert.equal(projection.audit_eligible, false);
  assert.equal(projection.complete, false);
  assert.deepEqual(projection.owners[0].rendered, [f.dynamic]);
  assert.equal(Object.isFrozen(projection.owners[0].rendered), true);
  f.port.stop();
  assert.equal(f.EntityCard.prototype.render, f.originalRender);
});

test('a context-fed card render is witnessed by one read of its own entity returning the state it rendered', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  f.card._stateObj = f.registry[f.dynamic];
  assert.deepEqual(f.card.render().values, ['original display']);
  const message = raw({[f.dynamic]: 1});
  f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}]);
  assert.deepEqual(f.projections[0].owners[0].rendered, [f.dynamic]);
});

test('a context-fed card that renders nothing is not witnessed and reads nothing', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  f.card._stateObj = f.registry[f.dynamic]; f.card.blank = true;
  assert.equal(f.card.render(), nothing);
  f.port.flush(raw({[f.dynamic]: 1})); await f.port.settled();
  assert.deepEqual(f.callbacks, [], 'a blank render made no read to report');
  assert.equal(f.projections.some(p => p.owners.some(o => o.rendered.includes(f.dynamic))), false);
});

test('a context-fed card holding another state object, or another entity, is not witnessed', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  f.card._stateObj = {...f.registry[f.dynamic]};
  assert.deepEqual(f.card.render().values, ['original display']);
  f.card._stateObj = f.registry['sensor.registry'];
  assert.deepEqual(f.card.render().values, ['registry only']);
  f.card._stateObj = undefined;
  assert.deepEqual(f.card.render().values, [undefined]);
  const message = raw({[f.dynamic]: 1});
  f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}], 'only the matching-id card read its entity');
  assert.deepEqual(f.projections[0].owners[0].rendered, []);
});

test('a configured ID, HAS, other state map, missing state and excluded render lifetime stay diagnostic', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  assert.equal(f.card.render(f.states, f.dynamic, true), true);
  assert.equal(f.card.render(f.stateMap(f.registry)), 'original display');
  assert.equal(f.card.render(f.states, 'sensor.registry'), 'registry only');
  f.card.isConnected = false;
  assert.equal(f.card.render(), 'original display');
  f.card.isConnected = true; f.activeRoot._curView = 1;
  assert.equal(f.card.render(), 'original display');
  f.activeRoot._curView = 0;
  f.card.failure = Error('user-facing render failure');
  assert.throws(() => f.card.render(), error => error === f.card.failure);
  delete f.card.failure;
  f.card.hass.states = f.stateMap({});
  assert.equal(f.card.render(), undefined);
  const message = raw({[f.dynamic]: 5, 'sensor.registry': 1}, [f.dynamic]);
  f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}]);
  assert.deepEqual(f.projections[0].owners[0].rendered, []);
  f.port.stop();
});

test('entering the editor before a render retires its captured read owner', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  f.panel.lovelace.editMode = true;
  assert.equal(f.card.render(), 'original display');
  const message = raw({[f.dynamic]: 1});
  f.port.flush(message); await f.port.settled();
  assert.equal(f.callbacks.length, 0);
  assert.equal(f.port.losses.last.raw, message);
  assert.equal(f.port.losses.last.owners[0].lifetime_clean, false);
  assert.deepEqual(f.port.losses.last.owners[0].rendered, []);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'load_lifetime_changed'}]);
  f.port.stop();
});

test('more than the owned read budget stops the opt-in observer and leaves page reads usable', async () => {
  const f = mountedFixture();
  await f.panel._fetchConfig();
  for (let count = 0; count <= 65536; count++) assert.equal(f.states[f.dynamic], f.registry[f.dynamic]);
  assert.equal(f.port.active, false);
  assert.equal(f.card.render(), 'original display');
  f.port.flush(raw({[f.dynamic]: 65537})); await f.port.settled(); await tick();
  assert.deepEqual(f.callbacks, []);
  assert.deepEqual(f.projections, []);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'Invalid or excessive reads'}]);
});

test('a diagnostic native load forwards raw reads without a server context lease', async () => {
  const captures = [];
  const f = fixture({native: {
    async begin(input) { return {...input, handle: input.request, nonce: 'local-attempt', life: 1}; },
    async capture(input) { captures.push(input); return {accepted: true, handle: input.handle}; },
  }});
  assert.equal(await f.panel._fetchConfig(), f.config);
  assert.equal(f.port.active, true);
  assert.deepEqual(captures, [{handle: 'entity-load-1', source: source('c')}]);
  f.port.read(f.owners[0], 'light.one', true);
  const message = raw({'light.one': 1});
  f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}]);
  const owner = f.projections[0].owners[0].owner;
  assert.equal(owner.audit_eligible, false); assert.equal(owner.complete, false);
  assert.equal(Object.hasOwn(owner, 'context'), false);
  assert.equal(Object.hasOwn(owner, 'loaded_source'), false);
  f.port.stop();
});

test('a malformed supplied context cannot qualify a diagnostic load', async () => {
  for (const context of [null, '', 42, 'x'.repeat(4097)]) {
    const f = fixture({native: {async begin(input) {
      return {...input, handle: input.request, nonce: 'local-attempt', life: 1, context};
    }}});
    assert.equal(await f.panel._fetchConfig(), f.config);
    assert.equal(f.port.active, false);
    f.port.read(f.owners[0], 'light.one', true);
    f.port.flush(raw({'light.one': 1})); await f.port.settled();
    assert.equal(f.callbacks.length, 0);
  }
});

test('reads before captured source binding never receive a later source owner', async () => {
  let f;
  f = fixture({native: {async begin(input) {
    f.port.read(f.owners[0], 'light.early', true);
    return {...input, handle: input.request, nonce: 'nonce', life: 1, context: 'lease'};
  }}});
  await f.panel._fetchConfig();
  f.port.read(f.owners[0], 'light.late', true);
  const message = raw({'light.early': 1, 'light.late': 1});
  f.port.flush(message); await f.port.settled();
  assert.equal(f.callbacks.length, 0); assert.equal(f.port.active, true); assert.equal(f.stoppedCount, 0);
  assert.deepEqual(f.projections[0].owners.map(row => row.owner?.source.hash ?? null), [null, 'c'.repeat(64)]);
  assert.equal(f.port.losses.callbacks, 1); assert.equal(f.port.losses.accessed, 2); assert.equal(f.port.losses.missing, 0);
  assert.equal(f.port.losses.last.reason, 'unqualified_read_ownership'); assert.equal(f.port.losses.last.raw, message);
  assert.equal(f.port.losses.last.utf8Bytes, Buffer.byteLength(message));
  assert.equal(f.port.losses.last.owners, f.projections[0].owners);
  assert.equal(Object.isFrozen(f.port.losses), true); assert.equal(Object.isFrozen(f.port.losses.last), true);
  assert.equal(Object.isFrozen(f.port.losses.last.owners[0].accessed), true);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'unqualified_read_ownership'}]);
});

test('read-time A ownership is preserved across a B arm and mixed callback is refused', async () => {
  const f = fixture();
  await f.panel._fetchConfig();
  const old = f.owners[0];
  f.port.read(old, 'light.a', true);
  f.config = {title: 'D'}; await f.panel._fetchConfig(true);
  f.port.read(f.owners[1], 'light.b', true);
  const message = raw({'light.a': 1, 'light.b': 1});
  f.port.flush(message); await f.port.settled();
  const owners = f.projections[0].owners.map(row => row.owner);
  assert.deepEqual(owners.map(owner => owner.handle), ['entity-load-1', 'entity-load-2']);
  assert.deepEqual(owners.map(owner => owner.source.hash), ['c'.repeat(64), 'd'.repeat(64)]);
  assert.equal(f.callbacks.length, 0); assert.equal(f.port.active, true); assert.equal(f.stoppedCount, 0);
  assert.equal(f.port.losses.callbacks, 1); assert.equal(f.port.losses.accessed, 2); assert.equal(f.port.losses.missing, 0);
  assert.equal(f.port.losses.last.raw, message); assert.equal(f.port.losses.last.owners, f.projections[0].owners);
  assert.equal(f.port.losses.last.audit_eligible, false); assert.equal(f.port.losses.last.complete, false);
  assert.equal(Object.isFrozen(f.port.losses.last.owners), true);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'new_config_load'},
    {handle: 'entity-load-2', error: 'unqualified_read_ownership'}]);
});

test('cards of the old view that draw while a saved dashboard is fetched do not silence the new load', async () => {
  let f, pending = {accessed: {}, missing: new Set()};
  const read = (owner, id, present) => {
    f.port.read(owner, id, present);
    if (present) pending.accessed[id] = (pending.accessed[id] ?? 0) + 1; else pending.missing.add(id);
  };
  // As the collector does: hand over what it holds, if anything.
  const flush = () => {
    const {accessed, missing} = pending; pending = {accessed: {}, missing: new Set()};
    if (Object.keys(accessed).length || missing.size) f.port.flush(raw(accessed, [...missing]));
  };
  f = fixture({flush, native: {
    async begin(input) {
      if (input.request === 'entity-load-2') read(f.owners[1], 'light.old_view', true);
      return {...input, handle: input.request, nonce: `nonce-${input.request}`, life: 1};
    },
    async capture(input) {
      if (input.handle === 'entity-load-2') read(f.owners[1], 'light.old_view', true);
      return {accepted: true, handle: input.handle};
    },
  }});
  await f.panel._fetchConfig();
  f.config = {title: 'D'}; await f.panel._fetchConfig();
  for (let batch = 0; batch < 2; batch++) {
    read(f.owners[1], 'media_player.added', false);
    flush(); await f.port.settled();
  }
  const report = {handle: 'entity-load-2', raw: raw({}, ['media_player.added'])};
  assert.deepEqual(f.callbacks, [report, report]);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'new_config_load'}]);
  assert.equal(f.port.losses.callbacks, 1); assert.equal(f.port.losses.accessed, 2); assert.equal(f.port.losses.missing, 0);
  assert.deepEqual(f.port.losses.last.owners.map(row => row.owner), [null]);
});

test('a retained old proxy cannot be relabelled as the new load', async () => {
  const f = fixture();
  await f.panel._fetchConfig(); const old = f.owners[0];
  f.config = {title: 'D'}; await f.panel._fetchConfig();
  f.port.read(old, 'light.old', true);
  const message = raw({'light.old': 1});
  f.port.flush(message); await f.port.settled();
  assert.equal(f.projections[0].owners[0].owner.handle, 'entity-load-1');
  assert.equal(f.projections[0].owners[0].lifetime_clean, false);
  assert.equal(f.callbacks.length, 0); assert.equal(f.port.active, true); assert.equal(f.stoppedCount, 0);
  assert.equal(f.port.losses.callbacks, 1); assert.equal(f.port.losses.accessed, 1); assert.equal(f.port.losses.missing, 0);
  assert.equal(f.port.losses.last.raw, message); assert.equal(f.port.losses.last.owners, f.projections[0].owners);
  assert.equal(Object.isFrozen(f.port.losses.last.owners[0]), true);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'new_config_load'}]);
  f.port.read(f.owners[1], 'light.current', true); const currentMessage = raw({'light.current': 1});
  f.port.flush(currentMessage); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-2', raw: currentMessage}]);
  assert.equal(f.port.losses.callbacks, 1);
});

test('a preexisting preload cannot acquire a begin token or qualify a read', async () => {
  const f = fixture(); f.panel.llConfProm = Promise.resolve(f.config);
  assert.equal(await f.panel._fetchConfig(), f.config);
  assert.equal(f.requestCount, 0); assert.equal(f.events.includes('begin'), false);
  f.port.read(f.owners[0], 'light.preload', true); f.port.flush(raw({'light.preload': 1}));
  assert.equal(f.projections[0].owners[0].owner, null); assert.equal(f.callbacks.length, 0);
});

test('a cold load at a preloaded dashboard sends its own gated request and is learned', async () => {
  const f = fixture(), preloaded = {title: 'preloaded'};
  f.host.llConfUrlPath = 'test'; f.host.llConfProm = Promise.resolve(preloaded);
  assert.equal(await f.panel._fetchConfig(), f.config);
  assert.equal(f.host.llConfProm, undefined);
  assert.equal(f.requestCount, 1);
  assert.deepEqual(f.events, ['arm', 'begin', 'core', 'codec', 'capture', 'strategy']);
  const message = raw({'light.cold': 1});
  f.port.read(f.owners[0], 'light.cold', true); f.port.flush(message); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: message}]);
  assert.deepEqual(f.retired, []);
});

test('a load the observer cannot own leaves the preload to the native loader', async () => {
  const f = fixture(), preloaded = {title: 'preloaded'};
  f.panel.hass = {connection: {sendMessagePromise: f.connection.sendMessagePromise}, states: {}};
  f.host.llConfUrlPath = 'test'; f.host.llConfProm = Promise.resolve(preloaded);
  assert.equal(await f.panel._fetchConfig(), preloaded);
  assert.equal(f.requestCount, 0); assert.equal(f.port.active, false);
  assert.equal(f.events.includes('begin'), false);
});

test('observer timeout releases exactly one original Core request and retires late ownership', async () => {
  const gate = deferred();
  const f = fixture({native: {begin: () => gate.promise}, options: {observerTimeoutMs: 15}});
  assert.equal(await f.panel._fetchConfig(), f.config);
  assert.equal(f.requestCount, 1); assert.equal(f.port.active, false); assert.equal(f.stoppedCount, 1);
  gate.resolve({request: 'entity-load-1', handle: 'late-handle', nonce: 'nonce', life: 1, context: 'lease'});
  await tick();
  assert.deepEqual(f.retired, [{handle: 'late-handle', error: 'late_begin'}]);
});

test('capture exceptions leave the exact original result usable and stop only observation', async () => {
  const f = fixture({options: {codec() { throw Error('broken codec'); }}});
  assert.equal(await f.panel._fetchConfig(), f.config);
  assert.equal(f.panel.lovelace.rawConfig, f.config); assert.equal(f.requestCount, 1);
  assert.equal(f.port.active, false); assert.equal(f.stoppedCount, 1);
  await tick(); assert.equal(f.retired[0].handle, 'entity-load-1');
});

test('projection mismatch and collector loss cannot forward evidence', async () => {
  for (const loss of [false, true]) {
    const f = fixture(); await f.panel._fetchConfig();
    f.port.read(f.owners[0], 'light.one', true);
    if (loss) f.port.drop(1, 'collector_cap'); else f.port.flush(raw({'light.one': 2}));
    await f.port.settled(); assert.equal(f.callbacks.length, 0); assert.equal(f.port.active, false);
  }
});

test('overlapping loads remain usable without fabricating a second eligible owner', async () => {
  const gate = deferred();
  const f = fixture({native: {begin: () => gate.promise}});
  const first = f.panel._fetchConfig();
  const second = f.panel._fetchConfig(true);
  gate.resolve({request: 'entity-load-1', handle: 'A', nonce: 'nonce', life: 1, context: 'lease'});
  assert.equal(await first, f.config); assert.equal(await second, f.config);
  assert.equal(f.requestCount, 2); assert.equal(f.port.active, false);
  assert.equal(f.callbacks.length, 0);
});

test('synchronous strategy reads carry the already captured actual source owner', async () => {
  let f;
  f = fixture({publish() { f.port.read(f.owners[0], 'light.strategy', true); }});
  assert.equal(await f.panel._fetchConfig(), f.config);
  f.port.flush(raw({'light.strategy': 1})); await f.port.settled();
  assert.equal(f.callbacks[0].handle, 'entity-load-1');
  assert.equal(f.projections[0].owners[0].owner.source.hash, 'c'.repeat(64));
});

test('original Core and strategy exceptions retain their exact identity and stop observation', async () => {
  for (const phase of ['core', 'strategy']) {
    const failure = Error(`${phase} failure`);
    const f = fixture({publish: phase === 'strategy' ? () => { throw failure; } : undefined});
    if (phase === 'core') f.connection.sendMessagePromise = () => Promise.reject(failure);
    await assert.rejects(f.panel._fetchConfig(), error => error === failure);
    assert.equal(f.port.active, false); assert.equal(f.stoppedCount, 1);
    assert.equal(Object.getPrototypeOf(f.panel)._fetchConfig, f.originalFetch);
  }
});

test('connection changes during captured-source acknowledgement cannot bind that render', async () => {
  const gate = deferred();
  const f = fixture({native: {capture: () => gate.promise}});
  const loading = f.panel._fetchConfig(); await tick();
  f.root.hass.connection = {sendMessagePromise: () => Promise.resolve(f.config)};
  gate.resolve({accepted: true, handle: 'entity-load-1'});
  assert.equal(await loading, f.config);
  assert.equal(f.port.active, false); assert.equal(f.callbacks.length, 0);
});

test('late callback acknowledgement cannot transfer activity to a successor source', async () => {
  const result = deferred();
  const f = fixture({native: {callback(input) { f.callbacks.push(input); return result.promise; }}});
  await f.panel._fetchConfig();
  const answered = raw({'light.a': 1}), successor = raw({'light.c': 1});
  f.port.read(f.owners[0], 'light.a', true); f.port.flush(answered); await tick();
  f.port.read(f.owners[0], 'light.b', true); f.port.flush(raw({'light.b': 1}));
  f.config = {title: 'D'}; await f.panel._fetchConfig();
  result.resolve({accepted: true}); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: answered}]);
  assert.equal(f.port.active, true);
  f.port.read(f.owners[1], 'light.c', true); f.port.flush(successor); await f.port.settled();
  assert.deepEqual(f.callbacks, [{handle: 'entity-load-1', raw: answered}, {handle: 'entity-load-2', raw: successor}]);
  assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'new_config_load'}]);
  f.port.stop();
});

test('a failed callback of a replaced load, or a late answer to a load that ended without a successor, stops observation', async () => {
  for (const end of ['failed', 'left']) {
    const result = deferred();
    const f = fixture({native: {callback: () => result.promise}});
    await f.panel._fetchConfig();
    f.port.read(f.owners[0], 'light.a', true); f.port.flush(raw({'light.a': 1})); await tick();
    if (end === 'failed') { f.config = {title: 'D'}; await f.panel._fetchConfig(); result.reject(Error('failed')); }
    else { f.host.location.pathname = '/other'; result.resolve({accepted: true}); }
    await f.port.settled();
    assert.equal(f.port.active, false, end);
  }
});

test('codec snapshot contract preserves read-time source while hashing asynchronously', async () => {
  const gate = deferred();
  const f = fixture({options: {codec(value) {
    const identity = source(value.title === 'C' ? 'c' : 'd');
    return gate.promise.then(() => identity);
  }}});
  const loading = f.panel._fetchConfig(); await tick();
  f.config.title = 'D'; gate.resolve();
  assert.equal(await loading, f.config);
  f.port.read(f.owners[0], 'light.one', true); f.port.flush(raw({'light.one': 1})); await f.port.settled();
  assert.equal(f.projections[0].owners[0].owner.source.hash, 'c'.repeat(64));
});

test('an observer that stops during arm leaves the preload to the native loader', async () => {
  // As the collector does when wrapping hass.states fails inside arm (collector_wrap).
  const f = fixture({arm: port => port.stop('collector_wrap')}), preloaded = {title: 'preloaded'};
  f.host.llConfUrlPath = 'test'; f.host.llConfProm = Promise.resolve(preloaded);
  assert.equal(await f.panel._fetchConfig(), preloaded);
  assert.equal(f.requestCount, 0); assert.equal(f.port.active, false);
  assert.deepEqual(f.events, ['arm', 'strategy']);
});

test('an inactive installer stops a subsequently bound collector immediately', () => {
  const proto = {};
  Object.defineProperty(proto, '_fetchConfig', {value() {}, configurable: false, writable: false});
  Object.defineProperty(proto, '_setLovelaceConfig', {value() {}, configurable: true, writable: true});
  const native = Object.fromEntries(['begin', 'capture', 'callback', 'sourceError'].map(name => [name, () => {}]));
  const port = installEntityObserverLoad({host: {TextEncoder}, panelPrototype: proto, native, codec() {}, viewForLoad: () => ''});
  assert.equal(port.active, false);
  let stopped = 0; port.bind(() => {}, () => { stopped++; });
  assert.equal(stopped, 1);
});

test('an exception retiring a failed source is contained outside the Home Assistant caller', async () => {
  const f = fixture({native: {sourceError() { throw Error('retirement failure'); }}, options: {codec() { throw Error('codec failure'); }}});
  assert.equal(await f.panel._fetchConfig(), f.config); await tick();
  assert.equal(f.port.active, false); assert.equal(f.stoppedCount, 1);
});

test('replacing the root hass object or root element refuses the old immutable read owner', async () => {
  for (const replacement of ['hass', 'root']) {
    const f = fixture(); await f.panel._fetchConfig();
    const capturedHass = f.panel.hass, owner = f.owners[0];
    const successor = {hass: {connection: {sendMessagePromise: () => Promise.resolve(f.config)}, states: {}}};
    if (replacement === 'hass') f.root.hass = successor.hass;
    else f.host.document.querySelector = () => successor;
    // The panel can temporarily retain an older hass reference during root reconciliation.
    assert.equal(f.panel.hass, capturedHass); assert.equal(f.panel.hass.connection, f.connection);
    f.port.read(owner, 'light.old_root', true);
    const message = raw({'light.old_root': 1});
    f.port.flush(message); await f.port.settled();
    assert.equal(f.callbacks.length, 0); assert.equal(f.port.active, true); assert.equal(f.stoppedCount, 0);
    const projection = f.projections[0].owners[0];
    assert.equal(projection.owner.handle, 'entity-load-1');
    assert.equal(projection.owner.source.hash, 'c'.repeat(64));
    assert.equal(projection.lifetime_clean, false);
    assert.equal(f.port.losses.callbacks, 1); assert.equal(f.port.losses.accessed, 1); assert.equal(f.port.losses.missing, 0);
    assert.equal(f.port.losses.last.raw, message); assert.equal(f.port.losses.last.owners[0], projection);
    assert.equal(f.port.losses.last.audit_eligible, false); assert.equal(f.port.losses.last.complete, false);
    assert.equal(Object.isFrozen(f.port.losses.last), true); assert.equal(Object.isFrozen(projection.accessed), true);
    assert.deepEqual(f.retired, [{handle: 'entity-load-1', error: 'load_lifetime_changed'}]);
  }
});

// The native session behind a load ends when Panel Assistant's socket resets; the page and its load stay.
function resettable(captureAccepted = () => true) {
  const state = {session: 1, begins: 0, captures: []};
  const f = fixture({native: {
    async begin(input) {
      state.begins++;
      return state.session ? {...input, handle: `s${state.session}-${input.request}`, nonce: `n${state.session}`, life: 1} : null;
    },
    async capture(input) { state.captures.push(input); return {accepted: captureAccepted(state), handle: input.handle}; },
    async callback(input) { f.callbacks.push(input); return {accepted: input.handle.startsWith(`s${state.session}-`)}; },
  }});
  const report = async id => {
    f.port.read(f.owners.at(-1), id, false);
    const message = raw({}, [id]);
    f.port.flush(message); await f.port.settled();
    return message;
  };
  return {f, state, report};
}

test('a refused callback rebinds the same load to the successor native session without a Core request', async () => {
  const {f, state, report} = resettable();
  await f.panel._fetchConfig();
  state.session = 2;
  await report('sensor.lost');
  assert.equal(f.port.active, true);
  assert.equal(f.requestCount, 1);
  assert.deepEqual(state.captures, [{handle: 's1-entity-load-1', source: source('c')}, {handle: 's2-entity-load-1', source: source('c')}]);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-1', raw: message});
  assert.equal(f.callbacks.length, 2);
  assert.equal(f.port.active, true);
  f.port.stop();
});

test('a callback refused while no native session exists asks again at the next refusal', async () => {
  const {f, state, report} = resettable();
  await f.panel._fetchConfig();
  state.session = 0;
  await report('sensor.lost');
  assert.equal(f.port.active, true);
  assert.equal(state.captures.length, 1);
  state.session = 2;
  await report('sensor.lost');
  assert.equal(state.captures.length, 2);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-1', raw: message});
  assert.equal(f.requestCount, 1);
  f.port.stop();
});

test('a source refused twice running retires the load and the next Core load is observed', async () => {
  const {f, state, report} = resettable(state => ![2, 3].includes(state.captures.length));
  await f.panel._fetchConfig();
  state.session = 2;
  await report('sensor.lost');
  assert.deepEqual(f.retired, []);
  await report('sensor.lost');
  assert.equal(f.port.active, true);
  assert.deepEqual(f.retired, [{handle: 's2-entity-load-1', error: 'rebind_source_refused'}]);
  const calls = f.callbacks.length, begins = state.begins;
  await report('sensor.unowned');
  assert.equal(f.callbacks.length, calls);
  assert.equal(state.begins, begins);
  f.config = {title: 'C'};
  await f.panel._fetchConfig(true);
  assert.equal(f.requestCount, 2);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-2', raw: message});
  f.port.stop();
});

test('batches read under the ended session are losses once the load is rebound', async () => {
  const {f, state, report} = resettable();
  await f.panel._fetchConfig();
  state.session = 2;
  const owner = f.owners.at(-1);
  f.port.read(owner, 'sensor.first', false); f.port.flush(raw({}, ['sensor.first']));
  f.port.read(owner, 'sensor.queued', false); f.port.flush(raw({}, ['sensor.queued']));
  f.port.read(owner, 'sensor.binned', false);
  await f.port.settled();
  assert.deepEqual(f.callbacks.map(call => call.handle), ['s1-entity-load-1']);
  assert.equal(state.begins, 2);
  // One collector batch can hold reads from before and after the rebind: a loss that leaves the new owner in place.
  f.port.read(owner, 'sensor.after', false);
  f.port.flush(raw({}, ['sensor.binned', 'sensor.after'])); await f.port.settled();
  assert.equal(f.callbacks.length, 1);
  assert.equal(f.port.losses.last.reason, 'unqualified_read_ownership');
  assert.deepEqual(f.retired, []);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-1', raw: message});
  assert.equal(f.port.active, true);
  f.port.stop();
});

test('a Core load begun while no native session exists is bound once one returns', async () => {
  const {f, state, report} = resettable();
  state.session = 0;
  await f.panel._fetchConfig();
  assert.equal(f.port.active, true);
  assert.deepEqual(state.captures, []);
  await report('sensor.lost');
  assert.equal(f.callbacks.length, 0);
  state.session = 2;
  await report('sensor.lost');
  assert.deepEqual(state.captures, [{handle: 's2-entity-load-1', source: source('c')}]);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks, [{handle: 's2-entity-load-1', raw: message}]);
  f.config = {title: 'C'};
  await f.panel._fetchConfig(true);
  const next = await report('sensor.next');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-2', raw: next});
  assert.equal(f.port.active, true);
  f.port.stop();
});

test('a load that cannot be bound is asked for at the 1st, 2nd, 4th and 8th flush only', async () => {
  const {f, state, report} = resettable();
  await f.panel._fetchConfig();
  state.session = 0;
  for (let flush = 1; flush <= 8; flush++) await report('sensor.lost');
  assert.equal(state.begins, 1 + 4);
  assert.equal(f.callbacks.length, 1);
  assert.equal(f.port.active, true);
  f.port.stop();
});

test('a batch mixing an unowned gap read with a read under the new session leaves the rebound load in place', async () => {
  const {f, state, report} = resettable();
  state.session = 0;
  await f.panel._fetchConfig();
  state.session = 2;
  const owner = f.owners.at(-1);
  f.port.read(owner, 'sensor.first', false); f.port.flush(raw({}, ['sensor.first']));
  f.port.read(owner, 'sensor.gap', false);
  await f.port.settled();
  f.port.read(owner, 'sensor.after', false);
  f.port.flush(raw({}, ['sensor.gap', 'sensor.after'])); await f.port.settled();
  assert.deepEqual(f.retired, []);
  assert.equal(f.callbacks.length, 0);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks, [{handle: 's2-entity-load-1', raw: message}]);
  f.port.stop();
});

test('a receipt that expires between begin and capture leaves the load to be bound at a flush', async () => {
  for (const expired of [1, 2]) {
    const {f, state, report} = resettable(state => state.captures.length !== expired);
    if (expired === 2) { await f.panel._fetchConfig(); f.config = {title: 'C'}; }
    await f.panel._fetchConfig(expired === 2);
    assert.equal(f.port.active, true, `capture ${expired}`);
    await report('sensor.lost');
    assert.deepEqual(f.retired.filter(entry => entry.error !== 'new_config_load'), []);
    const message = await report('sensor.needed');
    assert.deepEqual(f.callbacks.at(-1), {handle: `s1-entity-load-${expired}`, raw: message});
    f.port.stop();
  }
});

test('callbacks queued behind a rebind that retires the load are dropped and the next Core load is observed', async () => {
  const {f, state, report} = resettable(state => ![2, 3].includes(state.captures.length));
  await f.panel._fetchConfig();
  state.session = 2;
  const owner = f.owners.at(-1);
  for (const id of ['sensor.a', 'sensor.b', 'sensor.c']) { f.port.read(owner, id, false); f.port.flush(raw({}, [id])); }
  await f.port.settled();
  assert.deepEqual(f.retired, [{handle: 's2-entity-load-1', error: 'rebind_source_refused'}]);
  assert.equal(f.port.active, true);
  f.config = {title: 'C'};
  await f.panel._fetchConfig(true);
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-2', raw: message});
  f.port.stop();
});

test('a successor session that fails to answer a rebind leaves the observer armed', async () => {
  let failing = false;
  const {f, state, report} = resettable();
  const begin = f.native.begin;
  f.native.begin = async input => { if (failing) throw Error('timeout'); return begin(input); };
  await f.panel._fetchConfig();
  state.session = 2; failing = true;
  await report('sensor.lost');
  assert.equal(f.port.active, true);
  failing = false;
  await report('sensor.lost');
  const message = await report('sensor.needed');
  assert.deepEqual(f.callbacks.at(-1), {handle: 's2-entity-load-1', raw: message});
  f.port.stop();
});
