import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium } from 'playwright-core';

// The hidden page that carries a conversation, in the browser engine every panel runs it in. The test is the app at one
// end, handing it a microphone's samples, and the camera at the other: a second connection that speaks G.711 alone.
const asset = readFileSync(fileURLToPath(new URL('../../app/src/main/assets/sound-link.js', import.meta.url)), 'utf8');

function camera() {
  const seen = window.seen = { messages: [], heard: 0, peak: 0, far: 0 };
  const tone = (n, hz, rate) => Math.sin(2 * Math.PI * hz * n / rate);
  let far, session = [], given = false;
  const link = window.panelSoundLink = { async postMessage(m) {
    if (typeof m !== 'string') { const s = new Int16Array(m); seen.heard++; seen.size = s.length; if (seen.heard > 25) for (const v of s) seen.peak = Math.max(seen.peak, Math.abs(v)); return; }
    m = JSON.parse(m); seen.messages.push(m.type === 'state' ? m.state : m.type);
    if (m.type === 'candidate') { given ? far.addIceCandidate(m.candidate) : session.push(m.candidate); }
    if (m.type !== 'offer') return;
    seen.offer = m.sdp;
    far = new RTCPeerConnection();
    far.onicecandidate = (e) => e.candidate && tell({ type: 'candidate', candidate: e.candidate.toJSON() });
    const context = new AudioContext(), voice = context.createMediaStreamDestination(), speaker = context.createOscillator();
    speaker.frequency.value = 700; speaker.connect(voice); speaker.start();
    far.ontrack = (e) => {
      const sound = new Audio(); sound.muted = true; sound.srcObject = e.streams[0] || new MediaStream([e.track]); sound.play();
      const meter = context.createAnalyser(), samples = new Float32Array(meter.fftSize);
      context.createMediaStreamSource(sound.srcObject).connect(meter);
      setInterval(() => { meter.getFloatTimeDomainData(samples); for (const v of samples) seen.far = Math.max(seen.far, Math.abs(v)); }, 50);
    };
    await far.setRemoteDescription({ type: 'offer', sdp: m.sdp });
    if (window.hear) far.getTransceivers()[0].direction = 'sendrecv', far.getTransceivers()[0].sender.replaceTrack(voice.stream.getAudioTracks()[0]);
    await far.setLocalDescription();
    given = true; session.forEach((c) => far.addIceCandidate(c));
    seen.answer = far.localDescription.sdp;
    tell({ type: 'answer', sdp: seen.answer });
  } };
  const tell = (message) => link.onmessage({ data: JSON.stringify(message) });
  let n = 0;
  window.speak = () => setInterval(() => { link.onmessage({ data: Int16Array.from({ length: 160 }, () => 12000 * tone(n++, 1000, 16000)).buffer }); }, 10);
  window.open_ = () => tell({ type: 'open', hear: window.hear });
}

for (const hear of [true, false]) test(hear ? 'the microphone reaches the camera, and the camera is heard' : 'asked only to send, it offers only that and hands nothing back', async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns'] });
  t.after(() => browser.close());
  const page = await browser.newPage();
  // Where a page may process sound: an origin the browser holds secure.
  await page.route('https://sound-link.test/', (route) => route.fulfill({ contentType: 'text/html', body: '<!doctype html>' }));
  await page.goto('https://sound-link.test/');
  await page.evaluate((on) => { window.hear = on; }, hear);
  await page.evaluate(camera);
  await page.addScriptTag({ content: asset });
  assert.deepEqual(await page.evaluate(() => window.seen.messages), ['ready'], 'the page speaks first, and does nothing yet');
  await page.evaluate(() => { window.open_(); window.speak(); });
  await page.waitForFunction(() => window.seen.messages.includes('connected'), null, { timeout: 15000 });
  await page.waitForFunction((on) => window.seen.far > 0.2 && (!on || window.seen.peak > 3000), hear, { timeout: 15000 });
  const seen = await page.evaluate(() => window.seen);
  assert.ok(seen.messages.indexOf('offer') < seen.messages.indexOf('candidate'), 'the offer opens the session its candidates belong to');
  const first = seen.offer.match(/m=audio \d+ \S+ (\d+) (\d+)/).slice(1);
  assert.deepEqual(first, ['0', '8'], 'mu-law first, then A-law');
  assert.match(seen.offer, hear ? /a=sendrecv/ : /a=sendonly/);
  assert.equal(hear ? seen.size : seen.heard, hear ? 320 : 0);
});
