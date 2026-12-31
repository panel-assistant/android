import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium } from 'playwright-core';

// Random orders of what a household and its network do to the panel's cards, on a pretend clock. One page plays them
// all: household() below is Home Assistant, Panel Assistant, the app and the person, and it holds the cards to what an
// owner was promised, not to how notifications.js keeps count.
//
// The default run is always the same orders. NOTIFICATIONS_ORDERS=20000 plays that many, NOTIFICATIONS_SEED starts
// them elsewhere. A failure prints the shortest order found that still breaks the rule.
const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const ORDERS = Number(process.env.NOTIFICATIONS_ORDERS || 200), SEED = Number(process.env.NOTIFICATIONS_SEED || 1);

/** Runs in the page. */
function household(source) {
  const LOCAL = 'gesture', LEVEL = { passive: 1, active: 1, 'time-sensitive': 2, critical: 3 }; // a quiet message is still a card
  const PIXEL = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';
  const PNG = Uint8Array.from(atob(PIXEL.split(',')[1]), (c) => c.charCodeAt(0));
  const Card = new Function('window', 'document', 'performance', 'Date', 'URL', 'RTCPeerConnection', source);
  const flush = async () => { for (let i = 0; i < 80; i++) await null; };
  // Kept as well as thrown, because an event handler or a promise of the page can swallow it.
  class Broken extends Error { constructor(rule, detail = '') { super(`${rule}${detail && `: ${detail}`}`); this.rule = rule; world.broken ??= this; } }
  let world = null;

  HTMLImageElement.prototype.decode = () => Promise.resolve();
  customElements.define('ha-camera-stream', class extends HTMLElement {
    connectedCallback() {
      world.players.add(this);
      const v = document.createElement('video'), { clock, camera } = world, since = clock.now;
      const played = () => Math.max(0, Math.min(clock.now, camera.lost) - since - 500) / 1000;
      Object.defineProperties(v, { videoWidth: { get: () => (camera.stream !== 'never' && played() > 0 ? 960 : 0) }, videoHeight: { get: () => 960 } });
      v.getVideoPlaybackQuality = () => ({ totalVideoFrames: 1 + Math.floor(played() * (camera.stream === 'choppy' ? 1 : 24)), droppedVideoFrames: 0 });
      this.attachShadow({ mode: 'open' }).appendChild(v);
    }
    disconnectedCallback() { world.players.delete(this); }
  });

  class Clock {
    now = 100_000; count = 0; timers = new Map();
    set(run, ms, { every = false, page = null, soon = false } = {}) {
      const id = ++this.count;
      this.timers.set(id, { id, at: this.now + Math.max(0, ms || 0), run, every: every && Math.max(1, ms), page, soon });
      return id;
    }
    /** Something is on its way: too early to say what the owner should be seeing. */
    get busy() { for (const t of this.timers.values()) if (t.soon) return true; return false; }
    async to(until) {
      for (;;) {
        let next = null;
        for (const t of this.timers.values()) if (t.at <= until && (!next || t.at < next.at || (t.at === next.at && t.id < next.id))) next = t;
        if (!next) break;
        this.now = next.at;
        if (next.every) next.at += next.every; else this.timers.delete(next.id);
        if (next.page?.dead) { this.timers.delete(next.id); continue; }
        try { next.run(); } catch (e) { if (e instanceof Broken) throw e; throw new Broken('the page throws nothing', e.stack); }
        await flush();
        world.observe();
      }
      this.now = until;
    }
  }

  /** One document: a reload leaves nothing of it but what it stored. */
  class Page {
    dead = false; ready = false; hidden = false; urls = new Set(); peers = new Set(); fetches = new Set(); subs = new Set(); requests = new Set();
    heard = new Set(); changed = new Set(); cut = new Set();
    constructor() {
      const page = this, { clock } = world;
      this.body = document.body.appendChild(document.createElement('div'));
      this.host = this.body.appendChild(document.createElement('home-assistant'));
      this.host.attachShadow({ mode: 'open' });
      this.build();
      this.host.hass = {
        themes: { darkMode: false }, auth: { data: { hassUrl: 'http://ha.test' } }, get connected() { return world.up; },
        callApi: (_, path) => this.request(() => ({ entity_id: path.slice(7), state: clock.now >= world.camera.lost ? 'unavailable' : 'idle', attributes: { supported_features: 2, friendly_name: 'Front door' } })),
        callService: (_, __, { notification_id }) => this.request(() => world.remove(notification_id)),
        fetchWithAuth: (path, { signal }) => this.fetch(path, signal),
        connection: {
          addEventListener: (_, f) => this.cut.add(f), removeEventListener: (_, f) => this.cut.delete(f),
          subscribeMessage: (heard, message, options) => new Promise((resolve, reject) => {
            const sub = { heard, message, reject, again: options?.resubscribe !== false, page };
            sub.resolve = () => resolve(() => { this.subs.delete(sub); if (world.up) world.wire(() => world.unsubscribed(sub)); return Promise.resolve(); });
            if (!world.up && !sub.again) { reject(new Error('Connection lost')); return; }
            this.subs.add(sub);
            if (world.up) world.serve(sub);
          }),
        },
      };
      const timers = { setTimeout: (f, ms) => clock.set(f, ms, { page }), setInterval: (f, ms) => clock.set(f, ms, { page, every: true }), clearTimeout: (id) => clock.timers.delete(id), clearInterval: (id) => clock.timers.delete(id) };
      const Peer = this.Peer = class { constructor() { page.peers.add(this); } addTransceiver() {} createOffer() { return Promise.resolve({ sdp: 'v=0' }); } close() { page.peers.delete(this); } };
      const own = { ...timers, localStorage: world.storage, RTCPeerConnection: Peer, addEventListener() {}, removeEventListener() {},
        haPaneldV2: { postMessage: (m) => { if (!page.dead) world.told(page, JSON.parse(m)); }, addEventListener: (_, f) => page.heard.add(f), removeEventListener: (_, f) => page.heard.delete(f) } };
      this.window = new Proxy(own, { get: (_, k) => { if (k === 'top') return page.window; if (k in own) return own[k]; const v = window[k]; return typeof v === 'function' && !v.prototype ? v.bind(window) : v; } });
      this.document = { body: this.body, documentElement: this.body, get hidden() { return page.hidden; }, createElement: (n) => document.createElement(n),
        querySelector: (q) => (page.dead ? null : this.body.querySelector(q)), addEventListener: (_, f) => this.changed.add(f), removeEventListener: (_, f) => this.changed.delete(f) };
      this.URL = class extends URL { static createObjectURL() { const u = `${PIXEL}#${++world.count}`; page.urls.add(u); return u; } static revokeObjectURL(u) { page.urls.delete(u); } };
    }
    build() { this.host.shadowRoot.innerHTML = '<home-assistant-main style="position:fixed;inset:0;display:block"></home-assistant-main>'; }
    load() {
      const { clock } = world;
      Card(this.window, this.document, { now: () => clock.now }, class extends Date { static now() { return 1.8e12 + clock.now; } }, this.URL, this.Peer);
    }
    get cards() { return this.window.__panelNotifications; }
    /** A question to Home Assistant, which a lost connection refuses. */
    request(answer) {
      if (!world.up) return Promise.reject(new Error('Connection lost'));
      return new Promise((resolve, reject) => {
        const asked = { reject }; this.requests.add(asked);
        world.wire(() => { const value = answer(); world.wire(() => { this.requests.delete(asked); resolve(value); }); });
      });
    }
    fetch(path, signal) {
      return new Promise((resolve, reject) => {
        const { clock, camera } = world, asked = {}; this.fetches.add(asked);
        const over = (f, v) => { if (this.fetches.delete(asked)) f(v); };
        if (signal.aborted) { over(reject, new Error('aborted')); return; }
        signal.addEventListener('abort', () => over(reject, new Error('aborted')));
        const still = path.startsWith('/api/camera_proxy/') ? (clock.now >= camera.lost ? 'none' : camera.still) : 'ok';
        if (still === 'never') return;
        clock.set(() => {
          if (still === 'none' || !world.up) { over(reject, new Error('no picture')); return; }
          let read = false;
          over(resolve, { ok: true, url: 'http://ha.test' + path, body: { getReader: () => ({ cancel() {}, read: () => Promise.resolve(read ? { done: true } : (read = true, { value: PNG, done: false })) }) } });
        }, still === 'slow' ? 4000 : 60, { page: this });
      });
    }
    /** What the person sees, and can press. */
    look() {
      const shadow = this.host.shadowRoot.querySelector('panel-assistant-notification-surface')?.shadowRoot, get = (id) => shadow.getElementById(id);
      if (!shadow || get('notification-arrival').hidden) return null;
      const title = get('notification-title').textContent, close = get('notification-close'), buttons = {};
      const id = close.hidden ? /#(\d+)/.exec(title)?.[1] : LOCAL;
      for (const [name, b] of [['talk', get('notification-talk')], ['dismiss', get('notification-dismiss')], ['close', close], ...Array.from(get('notification-buttons').children, (b, i) => [`action${i}`, b])]) {
        if (!b.hidden) buttons[name] = { b, on: !b.disabled, label: b.firstChild.textContent };
      }
      const box = get('notification-live'), framed = !box.hidden && get('notification-arrival').hasAttribute('data-layout');
      return { id, title, empty: framed && !world.players.size && !get('notification-still').hasAttribute('src'), message: get('notification-message').textContent, buttons, live: framed && get('notification-arrival').getAttribute('data-live') === 'true' && get('notification-badge').textContent === 'Live' };
    }
  }

  class World {
    clock = new Clock(); count = 0; players = new Set(); saw = {}; trace = []; lines = {};
    // The app: one conversation at most, opened by a touch.
    lit = true; talk = null; mic = 'ok'; link = 'ok'; live = false; liveSince = 0; rings = []; unseen = new Set(); off = 0;
    // Home Assistant and Panel Assistant.
    up = true; upSince = 0; epoch = 0; records = new Map(); callbacks = new Map(); call = null;
    camera = { still: 'ok', stream: 'ok', sound: true, lost: Infinity }; cameraSince = 0;
    // What the owner was promised: every card the panel accepted, by the number in its title.
    cards = new Map(); changes = new Set(); order = 0; shown = null; shownSince = 0; litSince = 0; pressing = null; tapped = -Infinity; talkButton = { id: null, since: 0 };
    constructor() {
      const kept = new Map();
      this.storage = { getItem: (k) => kept.get(k) ?? null, setItem: (k, v) => { kept.set(k, String(v)); for (const { id, shown } of JSON.parse(v)) { const c = this.cards.get(Number(id.slice(1))); if (shown && c) c.claimed ??= this.clock.now; } }, removeItem: (k) => kept.delete(k), kept };
      this.lag = 20;
    }
    note(what, n = 1) { this.saw[what] = (this.saw[what] || 0) + n; }

    /** Messages of one line arrive in the order they were sent; two lines overtake each other. */
    send(line, run, lag = this.lag, soon = true) {
      const at = this.lines[line] = Math.max(this.lines[line] || 0, this.clock.now + lag);
      this.clock.set(run, at - this.clock.now, { soon });
    }
    wire(run) { const { epoch } = this; this.send(`wire ${epoch}`, () => { if (epoch === this.epoch) run(); }); }
    /** The app to its page. */
    say(message) { const { page } = this; this.send('page', () => { if (!page.dead) { if (message.type === 'talkEnded') this.resume(); page.heard.forEach((f) => f({ data: JSON.stringify(message) })); } }, this.lag % 13); }
    run(what) { const { page } = this; this.send('script', () => { if (!page.dead && page.cards) what(page.cards, page); }, this.lag % 17); }

    // --- the app -----------------------------------------------------------------------------------------------
    told(page, { type, payload }) {
      const pressed = this.pressing;
      if (type === 'notificationRendererReady') { page.ready = payload.ready; if (payload.ready) this.run((cards) => cards.screen(this.lit)); }
      else if (type === 'talkQuery') this.say({ type: 'talkState', offered: true });
      else if (type === 'talkStart' || type === 'callAnswer') {
        const kind = type === 'callAnswer' ? 'call' : 'door', card = this.cards.get(this.shown);
        if (!pressed || pressed.name !== 'talk' || !/^(Talk|Answer)$/.test(pressed.label)) throw new Broken('the microphone opens only for a press on Talk or Answer', type);
        if (pressed.asked++) throw new Broken('one press opens the microphone once');
        if (this.talk) throw new Broken('one conversation at a time');
        if (!card || (kind === 'call') !== !!card.call || (kind === 'door' && payload.camera !== card.camera)) throw new Broken('the conversation is with the card that was pressed', `${type} on #${this.shown}`);
        this.open(kind, card);
      } else if (type === 'talkStop') {
        if (this.answering) this.answering.givenUp = true;
        if (this.talk && !pressed) this.stopped = this.talk;
        this.close('hung_up');
      }
      else if (type === 'callRing') { this.rings.push(this.clock.now); this.ringing = true; this.light(); }
      else if (type === 'notificationLive') { this.live = payload.live; this.liveSince = this.clock.now; }
      else if (type === 'notificationUnseen') this.unseen.add(payload.id);
      else if (type === 'notificationCallback') {
        if (!pressed || pressed.asked++) throw new Broken('a card reports each press on its buttons once', JSON.stringify(payload));
        if (payload.id !== `n${this.shown}` || payload.action !== (pressed.name === 'dismiss' ? undefined : `A${pressed.name.slice(6)}`)) throw new Broken('a press is reported for its own card', JSON.stringify(payload));
        const card = this.cards.get(this.shown);
        if (card.tap?.name === pressed.name && this.clock.now - card.tap.at < 1400) throw new Broken('a double tap counts once');
        card.tap = { name: pressed.name, at: this.clock.now }; this.send('app', () => this.callback(payload));
      }
    }
    open(kind, card) {
      this.note(`${kind}: pressed`); if (kind === 'call') this.answering = { card };
      card.left = card.deadline === null ? null : Math.max(0, card.deadline - this.clock.now); card.deadline = null; this.paused = card;
      if (this.mic !== 'ok') { this.say({ type: 'talkEnded', reason: this.mic }); this.note(`${kind}: ${this.mic}`); return; }
      const talk = this.talk = { kind, card, since: this.clock.now, connected: false, call: kind === 'call' ? this.call : null };
      const connected = () => { if (this.talk === talk) { talk.connected = true; this.say({ type: 'talkConnected' }); if (kind === 'door') this.note('door: connected'); } };
      if (kind === 'call') { if (this.pressing.cuts) this.clock.set(connected, this.pressing.cuts, { soon: true }); else connected(); return; }
      const { link } = this;
      this.clock.set(() => { if (this.talk !== talk) return; if (link === 'ok') connected(); else { this.note('door: failed'); this.close(link); } }, link === 'timeout' ? 12_000 : 40 + this.lag * 3);
      this.clock.set(() => { if (this.talk === talk) { this.note('door: limit'); this.close('limit'); } }, 600_000);
    }
    close(reason) { if (!this.talk) return; this.talk = null; this.say({ type: 'talkEnded', reason }); }
    /** The page has heard that the conversation is over: its card has the time it had left. */
    resume(c = this.paused) { this.paused = null; this.talkOver = this.clock.now; if (c && c.left !== null) c.deadline = this.clock.now + c.left; }
    light() { if (this.lit) return; this.lit = true; this.litSince = this.clock.now; this.run((cards) => cards.screen(true)); }

    // --- Home Assistant and Panel Assistant ----------------------------------------------------------------------
    tell(event) { for (const sub of this.page?.subs || []) if (sub.served && sub.message.type === 'persistent_notification/subscribe') this.wire(() => { if (sub.page.subs.has(sub)) sub.heard(event); }); }
    create(n, record) { this.records.set(`n${n}`, record); this.tell({ type: 'added', notifications: { [`n${n}`]: record } }); }
    remove(id) {
      if (!this.records.delete(id)) return;
      const n = Number(id.slice(1)), card = this.cards.get(n); if (card && !card.over) { this.retire(card, 'taken back'); card.untold = true; }
      this.callbacks.delete(id); this.tell({ type: 'removed', notifications: { [id]: null } }); this.wire(() => { if (this.up && this.cards.has(n)) this.cards.get(n).untold = false; });
      if (this.call?.id === id && !this.call.answered) this.endCall(); // declined
    }
    serve(sub) {
      const { type, call } = sub.message, { talk } = this, event = (e) => this.wire(() => { if (sub.page.subs.has(sub)) sub.heard(e); });
      const lag = type === 'panel_assistant/call/answer' && this.call.slow ? 15_000 : 0, { epoch } = this;
      if (type === 'panel_assistant/call/answer' && (call !== this.answering?.card.call || this.answering.givenUp)) throw new Broken('Answer answers the call its card belongs to, unless it was given up', call);
      const take = () => {
        if (epoch !== this.epoch) return;
        if (type === 'panel_assistant/call/answer') {
          if (!sub.page.subs.has(sub) && !lag) return;
          if (call !== this.call.token || this.call.over || this.call.answered) { this.note('call: too late'); this.wire(() => { sub.page.subs.delete(sub); sub.reject(new Error('not_found')); if (talk) talk.refused = true; this.ended = this.clock.now; }); return; }
          this.call.answered = sub; this.call.overAt = this.clock.now; this.note('call: answered'); this.remove(this.call.id);
          this.wire(() => { if (talk) talk.confirmed = true; sub.resolve(); }); event({ kind: 'talking', caller: `Kitchen #${this.call.n}` });
          return;
        }
        sub.served = true; this.wire(() => sub.resolve());
        if (type === 'camera/webrtc/offer') { event({ type: 'session', session_id: 's' }); event(this.camera.sound && this.clock.now < this.camera.lost ? { type: 'answer', answer: 'v=0' } : { type: 'error', code: 'webrtc_offer_failed' }); }
        else this.wire(() => { if (sub.page.dead || !sub.page.subs.has(sub)) return; this.resume(this.cutOff); this.cutOff = null; this.between = false;
          // What ran out before the new dashboard had its list and is not on it, no dashboard can know of.
          this.cards.forEach((c) => { c.untold = false; if (c.between && !this.records.has(`n${c.n}`)) c.over = 'taken back'; c.between = false; }); sub.heard({ type: 'current', notifications: Object.fromEntries(this.records) }); });
      };
      if (lag) this.clock.set(take, lag, { page: sub.page }); else this.wire(take);
    }
    unsubscribed(sub) { if (this.call?.answered === sub) this.endCall(sub); }
    endCall(left) {
      const { call } = this; if (!call || call.over) return;
      call.over = true; call.overAt = Math.min(call.overAt, this.clock.now); this.remove(call.id);
      const sub = call.answered;
      if (sub && sub !== left) this.wire(() => { if (sub.page.subs.has(sub)) sub.heard({ kind: 'end' }); });
    }
    /** A tap Panel Assistant was told of: it fires the event once and, unless the message is sticky, takes it back. */
    callback({ id, action }) {
      const known = this.callbacks.get(id); if (!known || this.clock.now >= known.until) { this.note('tap after its time'); return; }
      this.note(action ? 'action reached Home Assistant' : 'dismissal reached Home Assistant');
      if (!action || !known.sticky) this.remove(id);
    }

    // --- what happens --------------------------------------------------------------------------------------------
    arrive({ n, kind, prominence = 'active', timeout, sticky, actions, picture, slow }) {
      if (kind === 'call' && this.call && !this.call.over) return; // busy
      const id = `n${n}`, value = { id, prominence };
      if (timeout) value.timeout = timeout;
      if (kind === 'doorbell') value.camera = 'camera.door';
      if (kind === 'picture') value.image = '/local/fox.png';
      if (actions) { value.actions = Array.from({ length: actions }, (_, i) => ({ action: `A${i}`, title: `Button ${i}` })); this.callbacks.set(id, { sticky, until: timeout ? this.clock.now + timeout * 1000 : Infinity }); }
      const record = { notification_id: id, title: `${kind} #${n}`, message: `Text ${n}` };
      if (kind === 'call') {
        value.call = `call-${n}`; value.timeout = 30;
        if (picture) value.camera = 'camera.kitchen';
        const call = this.call = { n, id, token: value.call, over: false, answered: null, overAt: Infinity, slow };
        this.clock.set(() => { if (call.over || call.answered) return; this.note('call: rang out'); this.endCall(); }, 30_000);
      }
      this.create(n, record);
      this.show(n, value);
    }
    show(n, value) {
      const { page } = this;
      this.send('app', () => {
        if (page.dead || !page.ready || !page.cards) { this.note('arrived at no page'); return; }
        const at = this.clock.now; let talking, kept;
        if (LEVEL[value.prominence] > 1) this.light();
        // Asked just before the card takes its place, which can be when its text arrives, and can end the conversation.
        page.cards.show(value, () => { talking = this.talk?.card; kept = [...this.storage.kept.values()].join().includes(`"n${this.paused?.n}"`) ? this.paused : null; return true; }).then((ok) => {
          if (page.dead || !ok) { this.note('arrival refused'); return; }
          const deadline = value.timeout ? at + value.timeout * 1000 : null;
          this.cards.set(n, { ...value, id: n, n, level: LEVEL[value.prominence], order: ++this.order, deadline, left: null, since: at, page, untold: !this.records.has(value.id) });
          // Eight at most: the least important goes, the oldest among equals, but not one somebody is talking on. One that
          // was taken back, or whose conversation is over, counts until the panel
          // has heard so and let it go.
          const card = this.cards.get(n), alerts = [...this.cards.values()].filter((c) => c.id !== LOCAL && (this.owed(c) || c === kept || (c.untold && (c.deadline === null || this.clock.now < c.deadline))));
          if (alerts.length > 8) { const last = alerts.filter((c) => c !== talking).sort((a, b) => this.rank(a, b))[0]; this.retire(last, 'pushed out'); last.untold = false; this.note(last === card ? 'arrival pushed out' : 'pushed out'); }
          if (!this.records.has(value.id)) this.retire(card, 'taken back');
          this.note(`card: ${value.call ? 'call' : value.camera ? 'doorbell' : value.prominence}`);
        });
      });
    }
    retire(card, why) { if (card.over) return; card.over = why; card.overAt = this.clock.now; }
    /** The next card is the more urgent one, the newest among equals. */
    rank(a, b) { return a.level - b.level || a.order - b.order; }
    /** The owner still needs this card. */
    owed(card) { return !card.over && (card.id === LOCAL || this.records.has(`n${card.n}`)) && (card.deadline === null || this.clock.now < card.deadline); }

    /** After every instant: what is on the screen now, and for how long. */
    observe() {
      if (this.broken) throw this.broken;
      const seen = this.page.dead ? null : this.page.look(), id = seen ? seen.id ?? 'nobody' : null, key = id === null ? null : id === LOCAL ? LOCAL : Number(id);
      if (key !== this.shown) { this.shown = key; this.shownSince = this.clock.now; this.changes.add(this.clock.now); this.trace.push(`      ${(this.clock.now - 101_000) / 1000} s  on the screen: ${seen ? `${seen.title}, ${Object.values(seen.buttons).map((b) => b.label).join(' / ')}` : 'nothing'}`); if (this.cards.has(key)) { const c = this.cards.get(key); if (c.seen) this.note('a card comes back'); c.seen = true; } }
      const talk = seen?.buttons.talk, label = talk?.on && talk.label ? key : null;
      if (this.talkButton.id !== label) this.talkButton = { id: label, since: this.clock.now };
      if (this.stopped) {
        const { kind, since, call } = this.stopped, now = this.clock.now; this.stopped = null;
        if (this.cards.get(key)?.level === 3) this.note('critical alert over a conversation');
        const why = this.ended === now || this.cards.get(key)?.level === 3 || (call && (call.over || now - since >= 10_000));
        if (!why) throw new Broken('a conversation goes on until somebody ends it', `${kind}, ${now - since} ms in`);
      }
      if (this.talk?.kind === 'call' && !this.talk.confirmed && this.clock.now - this.talk.since > 11_500) throw new Broken('a microphone nobody confirmed is closed after 10 s');
      if (this.players.size > 1) throw new Broken('one live picture at a time');
      if (this.ringing) {
        this.ringing = false;
        const card = this.cards.get(key);
        if (this.shown !== null && card === undefined && this.call && key === this.call.n) return; // accepted this instant
        if (!card?.call || this.talk || this.clock.now > this.call.overAt + 700) throw new Broken('it rings only for an unanswered call on the screen', `#${key}`);
      }
      for (const card of this.cards.values()) if (!card.over && card.deadline !== null && this.clock.now >= card.deadline) { this.retire(card, 'time'); card.between = this.between; this.note(card.seen ? 'timed out' : 'timed out unseen'); }
    }

    press({ name, twice, cuts }) {
      const once = () => {
        const { page } = this, seen = page.dead || page.hidden || !this.lit ? null : page.look(), button = seen?.buttons[name];
        if (!button?.on) { this.note('pressed nothing'); return; }
        const card = this.cards.get(this.shown), steady = this.clock.now - Math.max(this.talkButton.since, this.litSince, this.liveSince), talk = this.talk;
        const pressed = this.pressing = { name, label: button.label, asked: 0, cuts };
        try { button.b.click(); } finally { this.pressing = null; }
        this.trace.push(`      pressed "${button.label}" on ${seen.title}`);
        // A press that did something makes another one within 600 ms the second tap of a double tap, on any card.
        const now = this.clock.now, second = now - this.tapped < 600, closed = talk && this.talk !== talk && /^(Hang up|Connecting…)$/.test(button.label);
        if (second && name === 'talk' && (pressed.asked || closed)) throw new Broken('the second tap of a double tap does nothing', `${button.label}, ${now - this.tapped} ms after the first`);
        if (name === 'talk' && (pressed.asked || closed)) this.tapped = now;
        if (second && name === 'talk') this.note(`second tap on ${button.label}`);
        if (/^(Talk|Answer)$/.test(button.label) && steady >= 700 && !second && !pressed.asked) throw new Broken('a press on Talk or Answer does something', `#${this.shown}, there for ${steady} ms`);
        if (/^(Hang up|Connecting…)$/.test(button.label)) { this.note('hung up'); if (talk && !closed && steady >= 700 && !second) throw new Broken('Hang up closes the microphone at once'); }
        if (name.startsWith('action') && pressed.asked !== 1) throw new Broken('a card reports each press on its buttons once', 'nothing was reported');
        if (name === 'close' && card) this.retire(card, 'closed');
        if (name === 'dismiss' && card) { card.dismissed = this.clock.now; this.note(card.call ? 'call: declined' : 'dismissed'); if (this.talk) throw new Broken('Dismiss closes the microphone'); }
        this.observe();
      };
      once();
      if (twice !== undefined) this.clock.set(once, twice, { soon: true });
    }

    lose() {
      if (!this.up) return;
      this.up = false; this.epoch++;
      const { page } = this;
      if (this.call?.answered && this.call.answered.page === page) this.endCall(this.call.answered);
      page.requests.forEach((r) => r.reject(new Error('Connection lost'))); page.requests.clear();
      page.subs.forEach((sub) => { sub.served = false; if (!sub.again) page.subs.delete(sub); });
      const local = this.cards.get(LOCAL); if (local) this.retire(local, 'connection lost');
      if (this.talk?.kind === 'door' || this.paused) this.note('connection lost while talking');
      if (!page.dead) page.cut.forEach((f) => f());
    }
    back() { if (this.up) return; this.up = true; this.upSince = this.clock.now; this.epoch++; this.page.subs.forEach((sub) => this.serve(sub)); }
    leave() { this.close('left'); }

    async act(step) {
      this.lag = step.lag ?? 20; if (/^(lose|dark|hide|rebuild)$/.test(step.do)) this.ended = this.clock.now;
      const { page } = this;
      switch (step.do) {
        case 'arrive': this.arrive(step); break;
        case 'flood': for (let i = 0; i < step.count; i++) this.arrive({ kind: 'reminder', prominence: step.prominence, n: step.n + i }); break;
        case 'replace': this.remove(`n${step.old}`); this.arrive(step); this.note('replaced'); break;
        case 'clear': if (this.records.has(`n${step.n}`)) { this.note(this.talk?.card.n === step.n ? 'cleared while talking' : 'cleared'); this.remove(`n${step.n}`); } break;
        case 'press': this.press(step); break;
        case 'gesture': this.run((cards, p) => {
          const old = this.cards.get(LOCAL);
          this.ended = this.clock.now;
          if (!cards.camera('camera.back')) return;
          if (old) this.retire(old, 'opened again'); if (this.shown === LOCAL) { this.shown = null; this.talkButton = { id: null }; } // a new card in the old one's place
          this.cards.set(LOCAL, { id: LOCAL, camera: 'camera.back', level: 1, order: ++this.order, deadline: this.clock.now + 120_000, left: null, since: this.clock.now, page: p }); this.note('card: gesture camera');
        }); break;
        case 'camera': this.camera = { ...this.camera, lost: Infinity, ...step.is, ...(step.is.lost ? { lost: this.clock.now } : {}) }; this.cameraSince = this.clock.now; break;
        case 'mic': this.mic = step.is; if (step.is === 'muted' && this.talk) { this.note('muted while talking'); this.close('muted'); } break;
        case 'link': this.link = step.is; if (step.now && this.talk?.kind === 'door') { this.note('talk lost'); this.close('lost'); } break;
        case 'caller': if (this.call && !this.call.over) { this.note(this.call.answered ? 'call: caller hung up' : 'call: called off'); this.endCall(); } break;
        case 'elsewhere': if (this.call && !this.call.over && !this.call.answered) { this.note('call: answered elsewhere'); this.endCall(); } break;
        case 'dark': this.lit = false; if (this.talk) this.note('dark while talking'); this.leave(); this.run((cards) => { this.ended = this.clock.now; cards.screen(false); }); break;
        case 'lit': this.light(); break;
        case 'hide': if (page.hidden) break; page.hidden = true; this.leave(); page.changed.forEach((f) => f()); break;
        case 'unhide': if (!page.hidden) break; page.hidden = false; this.litSince = this.clock.now; page.changed.forEach((f) => f()); break;
        case 'lose': this.lose(); break;
        case 'back': this.back(); break;
        case 'rebuild': if (this.talk) this.note('rebuilt while talking'); this.renewed(); this.upSince = this.clock.now; this.between = true; page.build(); break;
        case 'reload': await this.reload(step.away); break;
        case 'off': this.run((cards) => { this.ended = this.clock.now; cards.clear(); this.cards.forEach((c) => this.retire(c, 'switched off')); this.note('switched off'); }); break;
      }
      await flush(); this.observe();
    }
    /** A new document, or a new dashboard in the old one: the gesture's camera was only ever on the old one. */
    renewed() { const local = this.cards.get(LOCAL); if (local) this.retire(local, 'reloaded'); if (this.shown !== null) this.note('reloaded under a card'); this.cards.forEach((c) => { c.tap = null; });
      // Cut off in the middle of a talk, a card has the time it had left from when it is back.
      if (this.paused) { this.cutOff = this.paused; this.paused = null; }
    }
    async reload(away = 0) {
      this.renewed(); if (this.talk) this.note('reloaded while talking');
      this.page.dead = true; this.page.body.remove(); this.live = false; this.players.clear();
      this.leave(); this.lose(); this.shown = null;
      this.clock.set(() => { this.up = true; this.upSince = this.clock.now; this.epoch++; this.page = new Page(); this.page.load(); }, away, { soon: true });
    }

    // --- the rules -----------------------------------------------------------------------------------------------
    check() {
      if (this.broken) throw this.broken;
      const { clock, page, talk } = this, now = clock.now, seen = page.dead ? null : page.look();
      if (clock.busy) return;
      const shown = this.cards.get(this.shown);
      if (this.shown !== null && !shown) throw new Broken('only a card that was sent is shown', String(this.shown));
      // The microphone and the call.
      if (talk) {
        if (!this.up || page.hidden || !this.lit) throw new Broken('the microphone closes with the page, the lit screen and the connection');
        if (shown !== talk.card || !/^(Hang up|Connecting…)$/.test(seen.buttons.talk?.label) || !seen.buttons.talk.on) throw new Broken('whoever is heard has Hang up in front of them', `${talk.kind} #${talk.card.id}, on the screen: #${this.shown} ${seen?.buttons.talk?.label}`);
        if (talk.connected && (talk.kind === 'door' || talk.confirmed) && seen.buttons.talk.label !== 'Hang up') throw new Broken('a connected conversation says Hang up');
        if ((talk.confirmed && talk.call.over) || talk.refused) throw new Broken('the microphone closes when the call is over');
      } else {
        if (this.call?.answered && !this.call.over) throw new Broken('the call ends when the microphone closes');
        if (/^(Hang up|Connecting…)$/.test(seen?.buttons.talk?.label)) throw new Broken('no conversation is shown that is over');
      }
      if (this.up && page.ready) {
        // The card.
        const owed = [...this.cards.values()].filter((c) => this.owed(c)).sort((a, b) => this.rank(b, a)), top = owed[0] || null;
        if (talk) {
          const urgent = owed.find((c) => c !== talk.card && c.level === 3 && this.rank(c, talk.card) > 0);
          if (urgent) throw new Broken('a critical alert is shown over a conversation', `#${urgent.id}`);
        } else if (shown && !this.owed(shown)) throw new Broken('no card outlives its cause', `#${shown.id} ${shown.over || 'was taken back'}`);
        else if (top && shown !== top) throw new Broken('the most urgent card that is still needed is shown', `#${top.id}, on the screen: #${this.shown}`);
        // The way out.
        if (shown && !talk && !Object.entries(seen.buttons).some(([name, b]) => (name === 'dismiss' || name === 'close') && b.on) && !(now - shown.dismissed < 4000)) throw new Broken('a card can always be put away', `#${shown.id}`);
        for (const c of this.cards.values()) if (c.dismissed > this.upSince && now - c.dismissed > 4000 && this.records.has(`n${c.n}`)) throw new Broken('a dismissed card leaves the list in Home Assistant', `#${c.n}`);
      }
      if (this.up && !page.dead && !page.ready && now - this.upSince > 2000) throw new Broken('a connected dashboard takes notifications');
      // One that was up for no time at all, because another took its place in the same instant, counts as seen.
      if (this.up && page.ready) for (const c of this.cards.values()) if (c.id !== LOCAL && c.over && /time|pushed/.test(c.over) && !c.seen && c.page === page && !this.changes.has(c.claimed) && !this.unseen.has(`n${c.n}`)) throw new Broken('a card nobody saw is reported', `#${c.n}`);
      for (const id of this.unseen) if (this.cards.get(Number(id.slice(1)))?.seen) throw new Broken('only a card nobody saw is reported', id);
      // The picture.
      const watching = shown?.camera && this.lit && !page.hidden && this.up;
      if ((this.live || this.players.size) && !watching) throw new Broken('the camera closes with its card, the page and the lit screen', `#${this.shown}`);
      if (this.live && !talk && now - this.liveSince > 121_000) throw new Broken('the camera plays for two minutes at most');
      if (seen?.empty) throw new Broken('no empty box stands where a picture would be');
      if (seen?.live && !this.players.size) throw new Broken('only a playing picture is called live');
      const since = Math.max(this.shownSince, this.litSince, this.cameraSince, this.upSince);
      if (watching && now - this.shownSince < 110_000 && now - since > 3000 && this.cameraSince <= this.shownSince && this.camera.stream === 'ok' && this.camera.lost > now && !seen.live) throw new Broken('a card with a working camera plays it', `#${this.shown}`);
      // The ring.
      const rings = shown?.call && !talk && !shown.dismissed && this.up && now - this.shownSince > 3200;
      if (rings && now - Math.max(this.rings.at(-1) ?? 0, this.talkOver ?? 0) > 3200) throw new Broken('a call rings until it is answered');
    }
    /** Everything has ended: the page is as before, and the next message works. */
    async end() {
      await this.act({ do: 'unhide' }); await this.act({ do: 'lit' }); await this.act({ do: 'back' });
      await this.clock.to(this.clock.now + 4000); this.check();
      this.endCall(); this.close('hung_up');
      [...this.records.keys()].forEach((id) => this.remove(id));
      if (this.shown === LOCAL) this.press({ name: this.page.look().buttons.close ? 'close' : 'talk' });
      const local = this.cards.get(LOCAL); if (local && !local.over && this.shown !== LOCAL) await this.clock.to(this.clock.now + 1000);
      if (this.shown === LOCAL) this.press({ name: 'close' });
      await this.clock.to(this.clock.now + 16_000); this.check();
      this.empty('when everything has ended');
      Object.assign(this, { mic: 'ok', link: 'ok', camera: { still: 'ok', stream: 'ok', sound: true, lost: Infinity }, cameraSince: this.clock.now });
      await this.act({ do: 'arrive', kind: 'doorbell', prominence: 'time-sensitive', n: 9001 });
      await this.clock.to(this.clock.now + 4000); this.check();
      const before = this.saw['door: connected'] || 0;
      this.press({ name: 'talk' }); await this.clock.to(this.clock.now + 1000); this.check();
      if ((this.saw['door: connected'] || 0) !== before + 1) throw new Broken('the next doorbell can be talked to');
      this.press({ name: 'talk' }); await this.clock.to(this.clock.now + 1000); this.check();
      this.press({ name: 'dismiss' }); await this.clock.to(this.clock.now + 12_000); this.check();
      this.empty('after the next doorbell');
    }
    empty(when) {
      const { page } = this, left = [];
      if (this.shown !== null) left.push(`card #${this.shown}`);
      if (this.live) left.push('the screen is held on');
      if (page.urls.size) left.push(`${page.urls.size} pictures`);
      if (page.peers.size) left.push('a peer connection');
      if (page.fetches.size) left.push('a request for a picture');
      if (this.players.size) left.push('a player');
      const subs = [...page.subs].filter((s) => s.message.type !== 'persistent_notification/subscribe'); if (subs.length) left.push(`subscription ${subs[0].message.type}`);
      if (page.subs.size - subs.length !== 1) left.push('not one subscription to notifications');
      if (this.storage.kept.size) left.push(`stored ${[...this.storage.kept.values()]}`);
      const timers = [...this.clock.timers.values()].filter((t) => t.page === page); if (timers.length) left.push(`${timers.length} timers, ${String(timers[0].run).slice(0, 90)}`);
      if (left.length) throw new Broken(`nothing is left ${when}`, left.join('; '));
    }
  }

  // --- drawing an order ------------------------------------------------------------------------------------------
  const random = (seed) => () => { seed = (seed + 0x6D2B79F5) | 0; let t = Math.imul(seed ^ (seed >>> 15), 1 | seed); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
  function draw(r) {
    const any = (...of) => of[Math.floor(r() * of.length)], chance = (p) => r() < p, w = world, seen = w.page.dead ? null : w.page.look(), options = [];
    const may = (weight, step) => { if (weight > 0) options.push([weight, step]); };
    const n = w.next = (w.next || 0) + 1, talking = !!w.talk, listed = [...w.cards.values()].filter((c) => c.id !== LOCAL && w.records.has(`n${c.n}`));
    const kind = () => any('doorbell', 'doorbell', 'reminder', 'picture'), full = w.records.size >= 11, few = w.records.size < 5;
    const message = () => { const k = kind(); return { kind: k, prominence: any('passive', 'active', 'time-sensitive'), timeout: any(undefined, undefined, 3, 20, 60), actions: any(0, 0, 1, 3), sticky: chance(0.2), n }; };
    if (!full) {
      may(seen ? 8 : 22, () => ({ do: 'arrive', ...message() }));
      may(talking ? 8 : 5, () => ({ do: 'arrive', kind: 'alarm', prominence: 'critical', actions: any(0, 2), timeout: any(undefined, 5, 30), n }));
      if (!w.call || w.call.over) may(talking ? 4 : 9, () => ({ do: 'arrive', kind: 'call', prominence: 'time-sensitive', picture: chance(0.5), slow: chance(0.25), n }));
    }
    if (listed.length) { may(6, () => ({ do: 'clear', n: any(...listed).n })); may(4, () => ({ do: 'replace', old: any(...listed).n, ...message() })); if (talking) may(4, () => ({ do: 'clear', n: w.talk.card.n })); }
    may(3, () => ({ do: 'gesture' }));
    if (few && !talking) may(2, () => ({ do: 'flood', prominence: any('passive', 'time-sensitive', 'critical'), count: any(4, 8), n: n * 100 }));
    if (seen) for (const [name, b] of Object.entries(seen.buttons)) may(name === 'talk' ? (/^(Talk|Answer)$/.test(b.label) ? 40 : 8) : name === 'dismiss' ? 8 : 4, () => ({ do: 'press', name, ...(chance(0.15) ? { twice: any(0, 120, 400, 900) } : {}), ...(b.label === 'Answer' && chance(0.3) ? { cuts: any(100, 800) } : {}) }));
    may(3, () => ({ do: 'camera', is: any({ still: 'ok', stream: 'ok' }, { still: 'ok', stream: 'ok' }, { still: 'slow', stream: 'never' }, { still: 'none', stream: 'ok' }, { still: 'none', stream: 'never' }, { still: 'never', stream: 'choppy' }, { lost: true }, { sound: chance(0.7) }) }));
    may(2, () => ({ do: 'mic', is: any('ok', 'ok', 'muted', 'busy') })); if (w.mic !== 'ok') may(8, () => ({ do: 'mic', is: 'ok' }));
    may(talking ? 4 : 2, () => ({ do: 'link', is: any('ok', 'ok', 'refused', 'timeout'), now: talking && chance(0.7) })); if (w.link !== 'ok') may(6, () => ({ do: 'link', is: 'ok' }));
    if (w.call && !w.call.over) { may(talking ? 8 : 5, () => ({ do: 'caller' })); if (!w.call.answered) may(4, () => ({ do: 'elsewhere' })); }
    if (w.lit) may(talking ? 3 : 2, () => ({ do: 'dark' })); else may(12, () => ({ do: 'lit' }));
    if (w.page.hidden) may(15, () => ({ do: 'unhide' })); else may(1.5, () => ({ do: 'hide' }));
    if (w.up) may(3, () => ({ do: 'lose' })); else may(25, () => ({ do: 'back' }));
    if (!w.page.dead) { may(2, () => ({ do: 'reload', away: any(300, 3000) })); if (w.up) may(1.5, () => ({ do: 'rebuild' })); }
    may(0.7, () => ({ do: 'off' }));
    let at = r() * options.reduce((sum, [weight]) => sum + weight, 0);
    const step = options.find(([weight]) => (at -= weight) < 0)[1]();
    // Most things are a moment apart; some meet on the wire; a few are minutes apart.
    const gap = r(), t = r();
    step.gap = gap < 0.2 ? Math.floor(t * 60) : gap < 0.4 ? 100 + Math.floor(t * 600) : gap < 0.85 ? 700 + Math.floor(t * 3300) : gap < 0.98 ? 5000 + Math.floor(t * 30_000) : 125_000;
    step.lag = any(2, 20, 60, 300);
    if (/^(dark|hide|lose)$/.test(step.do)) step.gap += 300; // nobody and nothing does and undoes these in one instant
    if (step.do === 'flood') Object.assign(step, { gap: step.gap + 400, lag: 20 }); // really over days
    return step;
  }

  /** Plays the order given, or draws one. Returns the rule it broke, if any. */
  async function play({ steps, seed }) {
    if (world?.page) world.page.body.remove();
    world = new World(); const r = steps ? null : random(seed), done = [], length = steps ? steps.length : 15 + Math.floor(r() * 11);
    try {
      world.page = new Page(); world.page.load();
      await flush(); await world.clock.to(world.clock.now + 1000); world.observe(); world.check();
      for (let i = 0; i < length; i++) {
        const step = steps ? steps[i] : draw(r);
        done.push(step); world.trace.push(`  ${(world.clock.now - 101_000) / 1000} s  ${JSON.stringify(step)}`);
        await world.act(step); await world.clock.to(world.clock.now + step.gap); world.check();
      }
      const saw = { ...world.saw }; // what the order itself came to
      await world.end();
      return { steps: done, saw };
    } catch (e) {
      return { steps: done, saw: world.saw, rule: e.rule || 'the model works', message: e.rule ? e.message : e.stack, trace: world.trace };
    } finally { if (world.page) world.page.dead = true; }
  }

  window.search = async ({ from, count }) => {
    const saw = {}; let steps = 0;
    for (let seed = from; seed < from + count; seed++) {
      let found = await play({ seed });
      steps += found.steps.length;
      for (const [what, times] of Object.entries(found.saw)) saw[what] = (saw[what] || 0) + times;
      if (!found.rule) { if (seed % 10 === 0) await new Promise((go) => setTimeout(go)); continue; }
      // Leave out one step at a time for as long as the same rule still breaks.
      for (let shorter = true; shorter;) {
        shorter = false;
        for (let i = found.steps.length - 1; i >= 0; i--) {
          const less = await play({ steps: found.steps.filter((_, at) => at !== i) });
          if (less.rule === found.rule) { found = less; shorter = true; i = Math.min(i, found.steps.length); }
        }
      }
      return { saw, steps, failure: { seed, message: found.message, trace: found.trace, steps: found.steps } };
    }
    return { saw, steps };
  };
  window.replay = play;
}

async function home(t) {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] });
  t.after(() => browser.close());
  const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
  await page.setContent('<!doctype html><body style="margin:0">');
  await page.evaluate(`(${household})(${JSON.stringify(asset)})`);
  return page;
}
/** Orders with a rule of their own to keep, whatever the search draws. */
const talks = [{ do: 'arrive', kind: 'doorbell', n: 1, gap: 3000 }, { do: 'press', name: 'talk', gap: 3000 }];
const NAMED = {
  'a connection lost while talking to the doorbell leaves its card': [...talks, { do: 'lose', gap: 1000 }, { do: 'back', gap: 1000 }],
  'a doorbell taken back while the connection was lost is gone after it': [...talks, { do: 'lose', gap: 1000 }, { do: 'clear', n: 1, gap: 100 }, { do: 'back', gap: 1000 }],
  'a dashboard loaded anew gives a doorbell card the time that talking left it': [
    { do: 'arrive', kind: 'doorbell', timeout: 20, n: 1, gap: 3000 }, { do: 'press', name: 'talk', gap: 25_000 }, { do: 'press', name: 'talk', gap: 10_000 }, { do: 'reload', away: 300, gap: 2000 }, { do: 'lit', gap: 8000 }],
  'so does one loaded in the middle of the talk, once': [
    { do: 'arrive', kind: 'doorbell', timeout: 20, n: 1, gap: 3000 }, { do: 'press', name: 'talk', gap: 25_000 }, { do: 'reload', away: 300, gap: 10_000 }, { do: 'reload', away: 300, gap: 5000 }, { do: 'lit', gap: 5000 }],
  'a conversation goes on without the picture of a camera that gives none': [
    { do: 'camera', is: { still: 'none', stream: 'choppy' }, gap: 100 }, { do: 'arrive', kind: 'doorbell', n: 1, gap: 3000 }, { do: 'press', name: 'talk', gap: 20_000 }, { do: 'press', name: 'talk', gap: 20_000 }],
  'a picture that comes back as a conversation ends leaves no timer behind': [
    { do: 'gesture', gap: 2036, lag: 2 }, { do: 'arrive', kind: 'call', prominence: 'time-sensitive', n: 1, gap: 0, lag: 60 }, { do: 'press', name: 'talk', gap: 59 }, { do: 'dark', gap: 4108 }],
  'eight reminders do not push out a critical alert nobody has dealt with': [
    { do: 'arrive', kind: 'alarm', prominence: 'critical', n: 1, gap: 1000 }, { do: 'flood', prominence: 'active', count: 8, n: 2, gap: 1000 }],
  'a reminder that arrives behind eight critical alerts is reported as not seen': [
    { do: 'flood', prominence: 'critical', count: 8, n: 2, gap: 1000 }, { do: 'arrive', kind: 'reminder', n: 1, gap: 1000 }, { do: 'press', name: 'dismiss', gap: 1000 }, { do: 'reload', away: 300, gap: 1000 }],
  'a reminder whose time runs out unseen while the dashboard is rebuilt is reported': [
    { do: 'arrive', kind: 'alarm', prominence: 'critical', n: 1, gap: 1000 }, { do: 'arrive', kind: 'reminder', timeout: 3, n: 2, gap: 3010 }, { do: 'rebuild', gap: 2000 }],
  'eight more important cards do not push out the one somebody is talking on': [
    ...talks, { do: 'flood', prominence: 'time-sensitive', count: 8, n: 10, gap: 1000 }, { do: 'press', name: 'talk', gap: 1000 }, { do: 'reload', away: 300, gap: 1000 },
    ...[11, 12, 13, 14, 15, 16, 17].map((n) => ({ do: 'clear', n, gap: 200 })), { do: 'lit', gap: 1000 }],
  'a double tap on Answer answers': [{ do: 'arrive', kind: 'call', prominence: 'time-sensitive', n: 1, gap: 3000 }, { do: 'press', name: 'talk', twice: 150, gap: 3000 }],
  'a double tap on Talk talks': [talks[0], { ...talks[1], twice: 150 }],
  'a double tap on Hang up hangs up': [...talks, { do: 'press', name: 'talk', twice: 200, gap: 2000 }],
  'tapping on and on hangs up': [talks[0], { ...talks[1], gap: 400 }, { do: 'press', name: 'talk', gap: 300 }, { do: 'press', name: 'talk', gap: 1000 }],
  'a later press on Connecting… still cancels': [{ do: 'link', is: 'timeout', gap: 0 }, talks[0], { do: 'press', name: 'talk', twice: 700, gap: 3000 }],
};
/** At least this often in every 200 orders. */
const ENOUGH = {
  'card: doorbell': 200, 'card: call': 150, 'card: critical': 120, 'card: gesture camera': 80, 'a card comes back': 200, 'timed out': 100, 'timed out unseen': 20, 'action reached Home Assistant': 25, dismissed: 100, cleared: 100, replaced: 80, 'pushed out': 20, 'arrival pushed out': 5,
  'door: connected': 50, 'cleared while talking': 5, 'critical alert over a conversation': 3, 'connection lost while talking': 4, 'dark while talking': 4, 'reloaded while talking': 4, 'talk lost': 2,
  'call: pressed': 50, 'call: answered': 30, 'call: caller hung up': 5, 'call: called off': 25, 'call: declined': 12, 'call: rang out': 25, 'call: answered elsewhere': 15, 'call: too late': 8,
};
const told = ({ message, trace }) => `${message}\n${trace.join('\n')}`;

test('no order of messages, presses, calls and faults leaves a card, a camera or a microphone behind', async (t) => {
  const page = await home(t), saw = {}; let steps = 0;
  for (let from = SEED; from < SEED + ORDERS; from += 250) {
    const found = await page.evaluate((o) => window.search(o), { from, count: Math.min(250, SEED + ORDERS - from) });
    steps += found.steps;
    for (const [what, times] of Object.entries(found.saw)) saw[what] = (saw[what] || 0) + times;
    if (found.failure) assert.fail(`seed ${found.failure.seed}: ${told(found.failure)}\nsteps: ${JSON.stringify(found.failure.steps)}`);
  }
  // A clean search says nothing about what no order came to.
  if (ORDERS >= 200) for (const [what, least] of Object.entries(ENOUGH)) assert.ok((saw[what] || 0) * 200 >= least * ORDERS, `${what}: only ${saw[what] || 0} in ${ORDERS} orders`);
  t.diagnostic(`${ORDERS} orders, ${steps} steps: ${Object.entries(saw).sort().map(([what, times]) => `${what} ${times}`).join(', ')}`);
});

for (const [name, steps] of Object.entries(NAMED)) test(name, async (t) => {
  const page = await home(t), found = await page.evaluate((steps) => window.replay({ steps }), steps);
  if (found.rule) assert.fail(told(found));
});
