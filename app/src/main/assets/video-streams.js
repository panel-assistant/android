// What each live camera stream on the dashboard asks of the panel: its size, frame rate, codec and bitrate, and
// the card it plays in. Installed at document start on Home Assistant's own origins, in the top frame only.
//
// It reads WebRTC's own statistics every ten seconds while a connection is open and does nothing otherwise. A
// stream is reported only when it decoded a picture since the last reading, so an open but still camera is not.
(function () {
  if (window.top !== window || window.__panelVideoStreams) return;
  var Native = window.RTCPeerConnection;
  var media = window.HTMLMediaElement && window.HTMLMediaElement.prototype;
  var source = media && Object.getOwnPropertyDescriptor(media, 'srcObject');
  if (typeof Native !== 'function' || typeof window.WeakRef !== 'function' || !source || !source.set) return;
  window.__panelVideoStreams = true;

  var SAMPLE_MS = 10000, MAX_STREAMS = 8, MAX_LABEL = 80;
  var connections = [], players = [], timer = 0, reported = false;

  window.RTCPeerConnection = class RTCPeerConnection extends Native {
    constructor() {
      super(...arguments);
      connections.push({ ref: new WeakRef(this), last: {} });
      if (!timer) timer = setTimeout(sample, SAMPLE_MS);
    }
  };

  // A stream's card is found through the element that plays it. Tracks are often added to the stream later, so
  // the element is remembered here and its tracks are read at each reading.
  Object.defineProperty(media, 'srcObject', {
    configurable: true,
    enumerable: source.enumerable,
    get: source.get,
    set: function (stream) {
      source.set.call(this, stream);
      players = players.filter(function (ref) { return ref.deref(); });
      if (stream && !players.some(function (ref) { return ref.deref() === this; }, this)) players.push(new WeakRef(this));
    },
  });

  function cardOf(track) {
    var ref = players.find(function (ref) {
      var el = ref.deref(), stream = el && el.isConnected && el.srcObject;
      return stream && typeof stream.getTracks === 'function' && stream.getTracks().includes(track);
    });
    for (var node = ref && ref.deref(); node; node = node.assignedSlot || node.parentElement || node.getRootNode().host) {
      var config = node._config || node.config;
      if (!config || typeof config.type !== 'string') continue;
      var name = [config.title, config.name, config.entity, config.camera_image, config.type]
        .find(function (value) { return typeof value === 'string' && value; });
      return name.slice(0, MAX_LABEL);
    }
    return '';
  }

  async function read(connection, streams) {
    var pc = connection.ref.deref(), stats = await pc.getStats();
    stats.forEach(function (s) {
      if (s.type !== 'inbound-rtp' || s.kind !== 'video') return;
      var last = connection.last[s.id];
      connection.last[s.id] = { at: s.timestamp, bytes: s.bytesReceived || 0, frames: s.framesDecoded || 0 };
      var seconds = last ? (s.timestamp - last.at) / 1000 : 0;
      var frames = last ? (s.framesDecoded || 0) - last.frames : 0;
      if (!(seconds > 0) || frames <= 0 || streams.length >= MAX_STREAMS) return;
      var codec = stats.get(s.codecId);
      // The other end names the track, and may give every camera's the same name, so the name is good only here.
      var receiver = pc.getReceivers().find(function (r) { return r.track.id === s.trackIdentifier; });
      streams.push({
        card: receiver ? cardOf(receiver.track) : '', width: s.frameWidth || 0, height: s.frameHeight || 0,
        fps: Math.round(frames / seconds), kbps: Math.max(0, Math.round(((s.bytesReceived || 0) - last.bytes) * 8 / 1000 / seconds)),
        codec: String(codec && codec.mimeType || '').replace('video/', '').slice(0, 16),
      });
    });
  }

  async function sample() {
    connections = connections.filter(function (c) { var pc = c.ref.deref(); return pc && pc.signalingState !== 'closed'; });
    var streams = [];
    for (var connection of connections) {
      try { await read(connection, streams); } catch (e) { /* closed while it was read */ }
    }
    if (streams.length || reported) {
      try { window.haPaneldV2.postMessage(JSON.stringify({ type: 'videoStreams', payload: { streams: streams } })); } catch (e) {}
    }
    reported = streams.length > 0;
    timer = connections.length ? setTimeout(sample, SAMPLE_MS) : 0;
  }
})();
