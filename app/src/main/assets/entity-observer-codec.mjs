// Semantic source identity snapshots precede asynchronous hashing.
export function createSourceCodec({crypto = globalThis.crypto, TextEncoder = globalThis.TextEncoder} = {}) {
  var K = [];
  (function () {
    function frac(x) { return (x - Math.floor(x)) * 0x100000000 | 0; }
    for (var n = 2, found = 0; found < 64; n++) {
      var prime = true;
      for (var d = 2; d * d <= n; d++) if (n % d === 0) { prime = false; break; }
      if (prime) { K.push(frac(Math.pow(n, 1 / 3))); found++; }
    }
  })();
  function sha256Hex(bytes) {
    var h = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
    var length = bytes.length, padded = new Uint8Array(((length + 9 + 63) >> 6) << 6);
    padded.set(bytes); padded[length] = 0x80;
    var bits = length * 8, view = new DataView(padded.buffer);
    view.setUint32(padded.length - 8, Math.floor(bits / 0x100000000));
    view.setUint32(padded.length - 4, bits >>> 0);
    var w = new Array(64);
    for (var offset = 0; offset < padded.length; offset += 64) {
      for (var i = 0; i < 16; i++) w[i] = view.getUint32(offset + i * 4);
      for (i = 16; i < 64; i++) {
        var a0 = w[i - 15], a1 = w[i - 2];
        var s0 = (a0 >>> 7 | a0 << 25) ^ (a0 >>> 18 | a0 << 14) ^ (a0 >>> 3);
        var s1 = (a1 >>> 17 | a1 << 15) ^ (a1 >>> 19 | a1 << 13) ^ (a1 >>> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) | 0;
      }
      var a = h[0], b = h[1], c = h[2], d = h[3], e = h[4], f = h[5], g = h[6], k = h[7];
      for (i = 0; i < 64; i++) {
        var t1 = (k + ((e >>> 6 | e << 26) ^ (e >>> 11 | e << 21) ^ (e >>> 25 | e << 7)) + ((e & f) ^ (~e & g)) + K[i] + w[i]) | 0;
        var t2 = (((a >>> 2 | a << 30) ^ (a >>> 13 | a << 19) ^ (a >>> 22 | a << 10)) + ((a & b) ^ (a & c) ^ (b & c))) | 0;
        k = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
      }
      h[0] = (h[0] + a) | 0; h[1] = (h[1] + b) | 0; h[2] = (h[2] + c) | 0; h[3] = (h[3] + d) | 0;
      h[4] = (h[4] + e) | 0; h[5] = (h[5] + f) | 0; h[6] = (h[6] + g) | 0; h[7] = (h[7] + k) | 0;
    }
    return h.map(function (word) { return ("00000000" + (word >>> 0).toString(16)).slice(-8); }).join("");
  }
  const version = 'pa-lovelace-source-v1', maxBytes = 4194304, maxValues = 100000;
  const encoder = new TextEncoder(), prefix = encoder.encode(`${version}\0`);
  function encode(source) {
    let output = new Uint8Array(256), written = 0, values = 0;
    const ancestors = new Set();
    const unsupported = () => { throw Error('unsupported_source'); };
    function write(bytes) {
      if (bytes.length > maxBytes - written) unsupported();
      if (written + bytes.length > output.length) {
        const next = new Uint8Array(Math.min(maxBytes, Math.max(written + bytes.length, output.length * 2)));
        next.set(output.subarray(0, written)); output = next;
      }
      output.set(bytes, written); written += bytes.length;
    }
    const ascii = text => write(encoder.encode(text));
    function utf8Size(text, remaining) {
      if (text.length > remaining) unsupported();
      let size = 0;
      for (let i = 0; i < text.length; i++) {
        const code = text.charCodeAt(i);
        if (code >= 0xd800 && code <= 0xdbff) {
          const low = text.charCodeAt(++i);
          if (!(low >= 0xdc00 && low <= 0xdfff)) unsupported();
          size += 4;
        } else if (code >= 0xdc00 && code <= 0xdfff) unsupported();
        else size += code < 0x80 ? 1 : code < 0x800 ? 2 : 3;
        if (size > remaining) unsupported();
      }
      return size;
    }
    function string(text) {
      const size = utf8Size(text, maxBytes - written);
      ascii(`s${size}:`); write(encoder.encode(text));
    }
    function scalarOrder(a, b) {
      for (let i = 0, j = 0; i < a.length && j < b.length;) {
        const x = a.codePointAt(i), y = b.codePointAt(j);
        if (x !== y) return x - y;
        i += x > 0xffff ? 2 : 1; j += y > 0xffff ? 2 : 1;
      }
      return a.length - b.length;
    }
    function value(item, depth = 0) {
      if (++values > maxValues) unsupported();
      if (item === null) { ascii('n'); return; }
      if (typeof item === 'boolean') { ascii(item ? 't' : 'f'); return; }
      if (typeof item === 'number') {
        if (!Number.isFinite(item) || (Number.isInteger(item) && Math.abs(item) > Number.MAX_SAFE_INTEGER)) unsupported();
        const raw = new Uint8Array(9); raw[0] = 100;
        new DataView(raw.buffer).setFloat64(1, item === 0 ? 0 : item, false);
        write(raw); return;
      }
      if (typeof item === 'string') { string(item); return; }
      if (typeof item !== 'object' || depth >= 64 || ancestors.has(item)) unsupported();
      const array = Array.isArray(item);
      if (!array && Object.getPrototypeOf(item) !== Object.prototype && Object.getPrototypeOf(item) !== null) unsupported();
      ancestors.add(item);
      try {
        const keys = Reflect.ownKeys(item);
        if (array) {
          const length = item.length;
          if (length > maxValues - values || keys.length !== length + 1) unsupported();
          ascii(`a${length}:`);
          for (let index = 0; index < length; index++) {
            const descriptor = Object.getOwnPropertyDescriptor(item, String(index));
            if (!descriptor || !('value' in descriptor)) unsupported();
            value(descriptor.value, depth + 1);
          }
        } else {
          if (2 * keys.length > maxValues - values || keys.some(key => typeof key !== 'string')) unsupported();
          ascii(`o${keys.length}:`);
          let remaining = maxBytes - written;
          for (const key of keys) {
            const size = utf8Size(key, remaining);
            remaining -= size + String(size).length + 2;
            if (remaining < 0) unsupported();
          }
          for (const key of keys.sort(scalarOrder)) {
            const descriptor = Object.getOwnPropertyDescriptor(item, key);
            if (!descriptor?.enumerable || !('value' in descriptor)) unsupported();
            value(key, depth + 1); value(descriptor.value, depth + 1);
          }
        }
      } finally { ancestors.delete(item); }
    }
    try { write(prefix); value(source); return output.slice(0, written); }
    catch { return null; }
  }
  async function identity(source) {
    // Snapshot canonical bytes synchronously, before strategy or later mutation.
    const bytes = encode(source);
    if (bytes === null) return null;
    if (crypto != null && typeof crypto !== 'object' && typeof crypto !== 'function') throw new TypeError('malformed_crypto');
    const subtle = crypto == null ? undefined : crypto.subtle;
    let hash;
    if (subtle == null) hash = sha256Hex(bytes);
    else {
      const digest = new Uint8Array(await subtle.digest('SHA-256', bytes));
      hash = Array.from(digest, byte => byte.toString(16).padStart(2, '0')).join('');
    }
    return Object.freeze({version, hash});
  }
  return Object.freeze({encode, identity});
}
