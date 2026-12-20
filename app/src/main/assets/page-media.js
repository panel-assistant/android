// Dashboard pages' media requests, answered as the panel can answer them. Installed at document start on
// Home Assistant's own origins only, in every frame of those origins.
//
// Two things, both about calls a dashboard card makes:
//
// 1. A call that asks for the microphone and the camera together still gets the microphone. The WebView
//    can only grant a request whole: when the panel may not hand a page its camera, or has none, the
//    combined request fails (NotAllowedError, or NotFoundError on a panel without a camera, which
//    Chromium answers before asking the app). A browser on a laptop without a camera fails the same way,
//    so intercom cards that ask for both never connect on a wall panel. Here such a failure is followed by
//    one request for the audio alone; when that fails too, the page gets the original error.
//
// 2. The panel's microphone mute reaches the page. Every audio track a page receives is held silent while
//    the panel is muted, so a call stays connected and nobody hears the room. The page's own mute button
//    keeps working: `enabled` reports what the page last set, and the track carries sound only when the
//    page wants it and the panel is not muted.
(function () {
  if (window.__panelMicrophone) return;
  var devices = window.MediaDevices && window.MediaDevices.prototype;
  // Not a secure context: the page has no microphone to ask for and nothing here applies.
  if (!devices || typeof devices.getUserMedia !== 'function' || !window.MediaStreamTrack) return;

  var request = devices.getUserMedia;
  var enabled = Object.getOwnPropertyDescriptor(window.MediaStreamTrack.prototype, 'enabled');
  var cloneTrack = window.MediaStreamTrack.prototype.clone;
  var cloneStream = window.MediaStream && window.MediaStream.prototype.clone;
  var AUDIO_ONLY_AFTER = { NotAllowedError: true, NotFoundError: true, NotReadableError: true };
  // Weakly where the engine can, so a stream the page drops without stopping it is not kept alive here.
  var ref = typeof window.WeakRef === 'function'
    ? function (track) { return new window.WeakRef(track); }
    : function (track) { return { deref: function () { return track; } }; };
  var held = [];
  // Same-origin frames below this one. window.frames leaves out frames inside a shadow root, which is
  // where Home Assistant keeps a card's iframe, so each frame registers itself with the top frame.
  var followers = [];
  var muted = false;
  try {
    var top = window.top && window.top !== window ? window.top.__panelMicrophone : null;
    if (top) {
      muted = top.muted();
      top.follow(window);
    } else if (window.__panelMicrophoneState) muted = window.__panelMicrophoneState.muted() === true;
  } catch (e) {}

  function entryOf(track) {
    for (var i = 0; i < held.length; i++) if (held[i].ref.deref() === track) return held[i];
    return null;
  }

  function apply(track, wanted) {
    enabled.set.call(track, wanted && !muted);
  }

  function hold(track, wanted) {
    if (!track || track.kind !== 'audio' || entryOf(track)) return track;
    var entry = { ref: ref(track), wanted: wanted === undefined ? enabled.get.call(track) : !!wanted };
    held.push(entry);
    Object.defineProperty(track, 'enabled', {
      configurable: true,
      enumerable: true,
      get: function () { return entry.wanted; },
      set: function (value) {
        entry.wanted = !!value;
        apply(track, entry.wanted);
      },
    });
    apply(track, entry.wanted);
    return track;
  }

  function holdStream(stream) {
    if (stream && typeof stream.getAudioTracks === 'function') stream.getAudioTracks().forEach(function (t) { hold(t); });
    return stream;
  }

  function wantedOf(track) {
    var entry = entryOf(track);
    return entry ? entry.wanted : undefined;
  }

  devices.getUserMedia = function (constraints) {
    var self = this;
    return request.call(self, constraints).then(holdStream, function (error) {
      var both = constraints && constraints.audio && constraints.video;
      if (!both || !error || !AUDIO_ONLY_AFTER[error.name]) throw error;
      return request.call(self, { audio: constraints.audio }).then(function (stream) {
        try { console.info('Panel Assistant: the camera is not available to this page (' + error.name + '); the call has audio only'); } catch (e) {}
        return holdStream(stream);
      }, function () { throw error; });
    });
  };

  window.MediaStreamTrack.prototype.clone = function () {
    var copy = cloneTrack.call(this);
    var wanted = wantedOf(this);
    return wanted === undefined ? copy : hold(copy, wanted);
  };

  if (cloneStream) {
    window.MediaStream.prototype.clone = function () {
      var copy = cloneStream.call(this);
      var from = this.getAudioTracks();
      var to = copy.getAudioTracks();
      for (var i = 0; i < to.length && i < from.length; i++) {
        var wanted = wantedOf(from[i]);
        if (wanted !== undefined) hold(to[i], wanted);
      }
      return copy;
    };
  }

  Object.defineProperty(window, '__panelMicrophone', {
    configurable: false,
    enumerable: false,
    value: Object.freeze({
      muted: function () { return muted; },
      setMuted: function (value) {
        muted = value === true;
        held = held.filter(function (entry) {
          var track = entry.ref.deref();
          return !!track && track.readyState !== 'ended';
        });
        held.forEach(function (entry) { apply(entry.ref.deref(), entry.wanted); });
        followers = followers.filter(function (frame) { return !frame.closed; });
        followers.forEach(function (frame) {
          try { if (frame.__panelMicrophone) frame.__panelMicrophone.setMuted(muted); } catch (e) {}
        });
      },
      // A same-origin frame below this one asks to follow its mute.
      follow: function (frame) {
        if (followers.indexOf(frame) < 0) followers.push(frame);
      },
    }),
  });
})();
