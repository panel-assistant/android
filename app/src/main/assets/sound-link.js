// One conversation's sound, to and from one camera entity in Home Assistant, over WebRTC. The app owns both
// ends of it: it hands this page the panel's cleaned microphone and plays what this page hands back. The page
// asks for no microphone, makes no sound and knows no address or token; the app carries every message.
//
// The page speaks first, because the app can only answer: {type:'ready'}. From the app: {type:'open', hear},
// {type:'answer', sdp}, {type:'candidate', candidate}, and microphone sound as an ArrayBuffer of 16-bit samples,
// 16 kHz mono. To the app: {type:'offer', sdp}, {type:'candidate', candidate}, {type:'state', state},
// {type:'failed', reason}, and, where the app asked to hear, the other end's sound in the same form, 20 ms at a time.
// Without `hear` the offer only sends, and go2rtc refuses it for a camera that takes no sound.
(function () {
  var RATE = 16000;
  var WORKLETS = '(' + function () {
    // The microphone comes in bursts: start 40 ms behind, and drop what would leave us more than 160 ms behind.
    var CUSHION = 640, LIMIT = 2560;
    registerProcessor('microphone', class extends AudioWorkletProcessor {
      constructor() {
        super();
        this.ring = new Float32Array(LIMIT * 2); this.read = 0; this.waiting = 0; this.running = false;
        this.port.onmessage = (event) => {
          var samples = new Int16Array(event.data);
          for (var i = 0; i < samples.length; i++) {
            if (this.waiting === LIMIT) { this.read++; this.waiting--; }
            this.ring[(this.read + this.waiting++) % this.ring.length] = samples[i] / 32768;
          }
        };
      }
      process(inputs, outputs) {
        var out = outputs[0][0];
        if (!this.running) this.running = this.waiting >= CUSHION;
        for (var i = 0; this.running && i < out.length; i++) {
          if (!this.waiting) { this.running = false; break; }
          out[i] = this.ring[this.read++ % this.ring.length]; this.waiting--;
        }
        return true;
      }
    });
    registerProcessor('speaker', class extends AudioWorkletProcessor {
      constructor() { super(); this.samples = new Int16Array(320); this.count = 0; }
      process(inputs) {
        var heard = inputs[0][0];
        for (var i = 0; heard && i < heard.length; i++) {
          this.samples[this.count++] = Math.max(-1, Math.min(1, heard[i])) * 32767;
          if (this.count === 320) {
            this.port.postMessage(this.samples.buffer, [this.samples.buffer]);
            this.samples = new Int16Array(320); this.count = 0;
          }
        }
        return true;
      }
    });
  } + ')()';

  var app = window.panelSoundLink;
  var connection, microphone, answered, context;
  var silent = !!window.AudioContext && 'setSinkId' in AudioContext.prototype;
  function tell(message) { app.postMessage(JSON.stringify(message)); }
  function failed(error) { tell({ type: 'failed', reason: String((error && error.message) || error) }); }

  async function open(hear) {
    var options = { sampleRate: RATE, latencyHint: 'interactive' };
    if (silent) options.sinkId = { type: 'none' }; // this page plays nothing, so it needs no speaker
    context = new AudioContext(options);
    await context.audioWorklet.addModule(URL.createObjectURL(new Blob([WORKLETS], { type: 'text/javascript' })));
    var voice = context.createMediaStreamDestination();
    microphone = new AudioWorkletNode(context, 'microphone', { numberOfInputs: 0, outputChannelCount: [1] });
    microphone.connect(voice);
    connection = new RTCPeerConnection();
    connection.onicecandidate = function (event) { if (event.candidate) tell({ type: 'candidate', candidate: event.candidate.toJSON() }); };
    connection.onconnectionstatechange = function () { tell({ type: 'state', state: connection.connectionState }); };
    connection.ontrack = function (event) {
      if ('jitterBufferTarget' in event.receiver) event.receiver.jitterBufferTarget = 0;
      var stream = new MediaStream([event.track]);
      // Chromium only decodes a remote track that something plays, so a muted element does.
      var player = new Audio(); player.muted = true; player.srcObject = stream; player.play().catch(failed);
      var speaker = new AudioWorkletNode(context, 'speaker', { numberOfOutputs: 0, channelCount: 1, channelCountMode: 'explicit' });
      speaker.port.onmessage = function (sound) { app.postMessage(sound.data); };
      context.createMediaStreamSource(stream).connect(speaker);
      connection.heard = [player, speaker]; // kept: nothing else refers to them
    };
    var transceiver = connection.addTransceiver(voice.stream.getAudioTracks()[0], { direction: hear ? 'sendrecv' : 'sendonly' });
    // Mu-law before A-law: go2rtc repacks A-law into packets of 128 ms on its way to a camera.
    var rank = { 'audio/PCMU': 0, 'audio/PCMA': 1 };
    var codecs = RTCRtpSender.getCapabilities('audio').codecs;
    transceiver.setCodecPreferences(codecs.filter(function (c) { return c.mimeType in rank; })
      .sort(function (a, b) { return rank[a.mimeType] - rank[b.mimeType]; })
      .concat(codecs.filter(function (c) { return !(c.mimeType in rank); })));
    await context.resume();
    if (context.state !== 'running') throw new Error('the page may not process sound (' + context.state + ')');
    var offer = await connection.createOffer();
    tell({ type: 'offer', sdp: offer.sdp }); // before the first candidate, which needs the session it opens
    await connection.setLocalDescription(offer);
  }

  var answer;
  answered = new Promise(function (resolve) {
    answer = function (sdp) { connection.setRemoteDescription({ type: 'answer', sdp: sdp }).then(resolve, failed); };
  });

  app.onmessage = function (event) {
    if (typeof event.data !== 'string') { if (microphone) microphone.port.postMessage(event.data, [event.data]); return; }
    var message = JSON.parse(event.data);
    if (message.type === 'open') open(message.hear).catch(failed);
    else if (message.type === 'answer') answer(message.sdp);
    // One that arrives before the answer waits for it.
    else if (message.type === 'candidate') answered.then(function () { return connection.addIceCandidate(message.candidate); }).catch(function () {});
  };
  tell({ type: 'ready' });
})();
