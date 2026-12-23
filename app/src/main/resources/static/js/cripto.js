/* NOM · Criptografía para la bóveda local.
   Con WebCrypto (HTTPS, localhost, app Android) se usa PBKDF2-SHA256 + AES-256-GCM nativos.
   En la red local por http:// el navegador no ofrece WebCrypto, así que se usa esta
   implementación en JavaScript puro: SHA-256, HMAC, PBKDF2 y AES-256 en modo CTR con
   autenticación HMAC-SHA256 (cifrar-y-después-autenticar). Verificada con los vectores de
   FIPS-197, RFC 4231 y RFC 7914 en test/cripto.test.js.
   De una contraseña sale una llave con scrypt (claves.js), igual con WebCrypto que sin él. */
(function () {
  "use strict";
  const NOM = (window.NOM = window.NOM || {});
  const enc = new TextEncoder(), dec = new TextDecoder();

  // ------------------------------------------------------------ SHA-256
  const K = new Uint32Array([
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2]);
  const W = new Uint32Array(64);
  function bloqueSha(h, m, o) {
    for (let i = 0; i < 16; i++) W[i] = (m[o + 4 * i] << 24) | (m[o + 4 * i + 1] << 16) | (m[o + 4 * i + 2] << 8) | m[o + 4 * i + 3];
    for (let i = 16; i < 64; i++) {
      const a = W[i - 15], b = W[i - 2];
      const s0 = ((a >>> 7) | (a << 25)) ^ ((a >>> 18) | (a << 14)) ^ (a >>> 3);
      const s1 = ((b >>> 17) | (b << 15)) ^ ((b >>> 19) | (b << 13)) ^ (b >>> 10);
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) | 0;
    }
    let [a, b, c, d, e, f, g, hh] = h;
    for (let i = 0; i < 64; i++) {
      const S1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      const t1 = (hh + S1 + ((e & f) ^ (~e & g)) + K[i] + W[i]) | 0;
      const S0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      const t2 = (S0 + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      hh = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
    }
    h[0] = (h[0] + a) | 0; h[1] = (h[1] + b) | 0; h[2] = (h[2] + c) | 0; h[3] = (h[3] + d) | 0;
    h[4] = (h[4] + e) | 0; h[5] = (h[5] + f) | 0; h[6] = (h[6] + g) | 0; h[7] = (h[7] + hh) | 0;
  }
  const H0 = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
  function sha256(datos) {
    const largo = datos.length, total = Math.ceil((largo + 9) / 64) * 64;
    const m = new Uint8Array(total);
    m.set(datos); m[largo] = 0x80;
    const bits = largo * 8;
    const hi = Math.floor(bits / 2 ** 32);
    m[total - 8] = hi >>> 24; m[total - 7] = hi >>> 16; m[total - 6] = hi >>> 8; m[total - 5] = hi;
    m[total - 4] = bits >>> 24; m[total - 3] = bits >>> 16; m[total - 2] = bits >>> 8; m[total - 1] = bits;
    const h = Int32Array.from(H0);
    for (let o = 0; o < total; o += 64) bloqueSha(h, m, o);
    const r = new Uint8Array(32);
    for (let i = 0; i < 8; i++) { r[4 * i] = h[i] >>> 24; r[4 * i + 1] = h[i] >>> 16; r[4 * i + 2] = h[i] >>> 8; r[4 * i + 3] = h[i]; }
    return r;
  }
  const unir = (...ps) => { const r = new Uint8Array(ps.reduce((n, p) => n + p.length, 0)); let i = 0; for (const p of ps) { r.set(p, i); i += p.length; } return r; };

  // ------------------------------------------------------------ HMAC y PBKDF2
  function hmac(llave, datos) {
    if (llave.length > 64) llave = sha256(llave);
    const k = new Uint8Array(64); k.set(llave);
    const ipad = k.map((x) => x ^ 0x36), opad = k.map((x) => x ^ 0x5c);
    return sha256(unir(opad, sha256(unir(ipad, datos))));
  }
  /** PBKDF2-HMAC-SHA256 (32 bytes por bloque). Precalcula los estados internos de ipad/opad. */
  function pbkdf2(clave, sal, iteraciones, largo) {
    let llave = clave.length > 64 ? sha256(clave) : clave;
    const k = new Uint8Array(64); k.set(llave);
    const estado = (pad) => { const h = Int32Array.from(H0); bloqueSha(h, k.map((x) => x ^ pad), 0); return h; };
    const hi = estado(0x36), ho = estado(0x5c);
    // HMAC de 32 bytes con estados precalculados: un bloque interno y uno externo.
    const bloqueFinal = new Uint8Array(64);
    bloqueFinal[32] = 0x80; bloqueFinal[62] = 0x03; bloqueFinal[63] = 0x00;   // longitud = (64 + 32) * 8 = 768 bits
    const rapido = (u) => {
      bloqueFinal.set(u);
      const a = Int32Array.from(hi); bloqueSha(a, bloqueFinal, 0);
      const ab = new Uint8Array(32);
      for (let i = 0; i < 8; i++) { ab[4 * i] = a[i] >>> 24; ab[4 * i + 1] = a[i] >>> 16; ab[4 * i + 2] = a[i] >>> 8; ab[4 * i + 3] = a[i]; }
      bloqueFinal.set(ab);
      const b = Int32Array.from(ho); bloqueSha(b, bloqueFinal, 0);
      const r = new Uint8Array(32);
      for (let i = 0; i < 8; i++) { r[4 * i] = b[i] >>> 24; r[4 * i + 1] = b[i] >>> 16; r[4 * i + 2] = b[i] >>> 8; r[4 * i + 3] = b[i]; }
      return r;
    };
    const salida = new Uint8Array(largo);
    for (let bloque = 1, pos = 0; pos < largo; bloque++) {
      let u = hmac(llave, unir(sal, new Uint8Array([bloque >>> 24, bloque >>> 16, bloque >>> 8, bloque])));
      const t = u.slice();
      for (let i = 1; i < iteraciones; i++) { u = rapido(u); for (let j = 0; j < 32; j++) t[j] ^= u[j]; }
      salida.set(t.subarray(0, Math.min(32, largo - pos)), pos); pos += 32;
    }
    return salida;
  }

  // ------------------------------------------------------------ AES-256 (cifrado de bloque) y CTR
  const SBOX = new Uint8Array(256);
  (() => {
    let p = 1, q = 1;
    do {
      p = p ^ ((p << 1) & 0xff) ^ (p & 0x80 ? 0x1b : 0);
      q ^= q << 1; q ^= q << 2; q ^= q << 4; q &= 0xff; if (q & 0x80) q ^= 0x09;
      const x = q ^ ((q << 1) | (q >>> 7)) ^ ((q << 2) | (q >>> 6)) ^ ((q << 3) | (q >>> 5)) ^ ((q << 4) | (q >>> 4));
      SBOX[p] = (x ^ 0x63) & 0xff;
    } while (p !== 1);
    SBOX[0] = 0x63;
  })();
  const xt = (a) => ((a << 1) ^ (a & 0x80 ? 0x1b : 0)) & 0xff;
  function expandir(llave) {
    const w = new Uint8Array(240); w.set(llave);
    let rcon = 1;
    for (let i = 32; i < 240; i += 4) {
      let t = w.slice(i - 4, i);
      if (i % 32 === 0) { t = new Uint8Array([SBOX[t[1]] ^ rcon, SBOX[t[2]], SBOX[t[3]], SBOX[t[0]]]); rcon = xt(rcon); }
      else if (i % 32 === 16) t = t.map((x) => SBOX[x]);
      for (let j = 0; j < 4; j++) w[i + j] = w[i - 32 + j] ^ t[j];
    }
    return w;
  }
  function cifrarBloque(w, entrada, salida) {
    const s = entrada.slice();
    for (let i = 0; i < 16; i++) s[i] ^= w[i];
    for (let r = 1; r <= 14; r++) {
      for (let i = 0; i < 16; i++) s[i] = SBOX[s[i]];
      let t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t;
      t = s[2]; s[2] = s[10]; s[10] = t; t = s[6]; s[6] = s[14]; s[14] = t;
      t = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t;
      if (r < 14) for (let c = 0; c < 16; c += 4) {
        const a0 = s[c], a1 = s[c + 1], a2 = s[c + 2], a3 = s[c + 3], x = a0 ^ a1 ^ a2 ^ a3;
        s[c] ^= x ^ xt(a0 ^ a1); s[c + 1] ^= x ^ xt(a1 ^ a2); s[c + 2] ^= x ^ xt(a2 ^ a3); s[c + 3] ^= x ^ xt(a3 ^ a0);
      }
      for (let i = 0; i < 16; i++) s[i] ^= w[r * 16 + i];
    }
    salida.set(s);
  }
  function aesCtr(llave, iv, datos) {
    const w = expandir(llave), ctr = new Uint8Array(16), ks = new Uint8Array(16), r = new Uint8Array(datos.length);
    ctr.set(iv);
    for (let o = 0; o < datos.length; o += 16) {
      cifrarBloque(w, ctr, ks);
      for (let i = 0; i < 16 && o + i < datos.length; i++) r[o + i] = datos[o + i] ^ ks[i];
      for (let i = 15; i >= 0; i--) { ctr[i] = (ctr[i] + 1) & 0xff; if (ctr[i]) break; }
    }
    return r;
  }

  // ------------------------------------------------------------ interfaz de la bóveda
  const nativo = !!(window.crypto && window.crypto.subtle && window.isSecureContext !== false);
  const azar = (n) => { const b = new Uint8Array(n); (window.crypto || window.msCrypto).getRandomValues(b); return b; };
  const ITER_NATIVO = 210000, ITER_JS = 100000;   // en JS puro se baja para que entrar no tarde más de ~1 s en un celular

  /** Llave para envolver la llave de datos, derivada de la contraseña (nunca se guarda). */
  async function llaveDeContrasena(contrasena, sal, alg) {
    if (alg === "gcm") {
      if (nativo) {
        const base = await crypto.subtle.importKey("raw", enc.encode(contrasena), "PBKDF2", false, ["deriveBits"]);
        return new Uint8Array(await crypto.subtle.deriveBits({ name: "PBKDF2", salt: sal, iterations: ITER_NATIVO, hash: "SHA-256" }, base, 256));
      }
      return pbkdf2(enc.encode(contrasena), sal, ITER_NATIVO, 32);
    }
    return pbkdf2(enc.encode(contrasena), sal, ITER_JS, 32);
  }

  // ------------------------------------------------------------ HKDF (RFC 5869) y HMAC de muchos mensajes cortos
  const deTexto = (x) => (typeof x === "string" ? enc.encode(x) : x);
  /** Una llave por uso a partir de un secreto al azar: ikm (bytes), sal e info (texto o bytes). */
  function hkdf(ikm, sal, info, largo) {
    const prk = hmac(deTexto(sal), ikm), inf = deTexto(info), r = new Uint8Array(largo || 32);
    for (let t = new Uint8Array(0), o = 0, n = 1; o < r.length; n++) { t = hmac(prk, unir(t, inf, new Uint8Array([n]))); r.set(t.subarray(0, r.length - o), o); o += 32; }
    return r;
  }
  /** HMAC con la llave ya preparada, para muchos mensajes cortos (una etiqueta por letra): la mitad del trabajo. */
  function hmacRapido(llave) {
    if (llave.length > 64) llave = sha256(llave);
    const k = new Uint8Array(64); k.set(llave);
    const estado = (pad) => { const h = Int32Array.from(H0); bloqueSha(h, k.map((x) => x ^ pad), 0); return h; };
    const hi = estado(0x36), ho = estado(0x5c), b = new Uint8Array(64), s = new Uint8Array(32);
    const bytesDe = (h) => { for (let i = 0; i < 8; i++) { s[4 * i] = h[i] >>> 24; s[4 * i + 1] = h[i] >>> 16; s[4 * i + 2] = h[i] >>> 8; s[4 * i + 3] = h[i]; } return s; };
    return (m) => {
      if (m.length > 55) return hmac(llave, m);
      const a = Int32Array.from(hi), z = Int32Array.from(ho), bits = (64 + m.length) * 8;
      b.fill(0); b.set(m); b[m.length] = 0x80; b[62] = bits >>> 8; b[63] = bits;
      bloqueSha(a, b, 0);
      const x = bytesDe(a);
      b.fill(0); b.set(x); b[32] = 0x80; b[62] = 0x03;
      bloqueSha(z, b, 0);
      return bytesDe(z).slice();
    };
  }
  function iguales(a, b) {
    if (!a || !b || a.length !== b.length) return false;
    let d = 0;
    for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i];
    return d === 0;
  }

  // ------------------------------------------------------------ scrypt (RFC 7914)
  /** Llave a partir de algo que escribe una persona. Usa 128·N·r bytes de memoria, que es lo que hace caro probar
      contraseñas con tarjetas gráficas. Cede el turno cada tanto para que la página no se congele. */
  async function scrypt(secreto, sal, N, r, p, largo) {
    const pal = 32 * r, B = pbkdf2(deTexto(secreto), deTexto(sal), 1, 128 * r * p), V = new Uint32Array(N * pal);
    const X = new Uint32Array(pal), Y = new Uint32Array(pal), T = new Uint32Array(16);
    const salsa = () => {
      let x0 = T[0], x1 = T[1], x2 = T[2], x3 = T[3], x4 = T[4], x5 = T[5], x6 = T[6], x7 = T[7], x8 = T[8], x9 = T[9], x10 = T[10], x11 = T[11], x12 = T[12], x13 = T[13], x14 = T[14], x15 = T[15], u;
      for (let i = 0; i < 4; i++) {
        u = x0 + x12; x4 ^= (u << 7) | (u >>> 25); u = x4 + x0; x8 ^= (u << 9) | (u >>> 23); u = x8 + x4; x12 ^= (u << 13) | (u >>> 19); u = x12 + x8; x0 ^= (u << 18) | (u >>> 14);
        u = x5 + x1; x9 ^= (u << 7) | (u >>> 25); u = x9 + x5; x13 ^= (u << 9) | (u >>> 23); u = x13 + x9; x1 ^= (u << 13) | (u >>> 19); u = x1 + x13; x5 ^= (u << 18) | (u >>> 14);
        u = x10 + x6; x14 ^= (u << 7) | (u >>> 25); u = x14 + x10; x2 ^= (u << 9) | (u >>> 23); u = x2 + x14; x6 ^= (u << 13) | (u >>> 19); u = x6 + x2; x10 ^= (u << 18) | (u >>> 14);
        u = x15 + x11; x3 ^= (u << 7) | (u >>> 25); u = x3 + x15; x7 ^= (u << 9) | (u >>> 23); u = x7 + x3; x11 ^= (u << 13) | (u >>> 19); u = x11 + x7; x15 ^= (u << 18) | (u >>> 14);
        u = x0 + x3; x1 ^= (u << 7) | (u >>> 25); u = x1 + x0; x2 ^= (u << 9) | (u >>> 23); u = x2 + x1; x3 ^= (u << 13) | (u >>> 19); u = x3 + x2; x0 ^= (u << 18) | (u >>> 14);
        u = x5 + x4; x6 ^= (u << 7) | (u >>> 25); u = x6 + x5; x7 ^= (u << 9) | (u >>> 23); u = x7 + x6; x4 ^= (u << 13) | (u >>> 19); u = x4 + x7; x5 ^= (u << 18) | (u >>> 14);
        u = x10 + x9; x11 ^= (u << 7) | (u >>> 25); u = x11 + x10; x8 ^= (u << 9) | (u >>> 23); u = x8 + x11; x9 ^= (u << 13) | (u >>> 19); u = x9 + x8; x10 ^= (u << 18) | (u >>> 14);
        u = x15 + x14; x12 ^= (u << 7) | (u >>> 25); u = x12 + x15; x13 ^= (u << 9) | (u >>> 23); u = x13 + x12; x14 ^= (u << 13) | (u >>> 19); u = x14 + x13; x15 ^= (u << 18) | (u >>> 14);
      }
      T[0] += x0; T[1] += x1; T[2] += x2; T[3] += x3; T[4] += x4; T[5] += x5; T[6] += x6; T[7] += x7; T[8] += x8; T[9] += x9; T[10] += x10; T[11] += x11; T[12] += x12; T[13] += x13; T[14] += x14; T[15] += x15;
    };
    const mezclar = () => {
      for (let i = 0; i < 16; i++) T[i] = X[pal - 16 + i];
      for (let b = 0; b < 2 * r; b++) {
        for (let i = 0; i < 16; i++) T[i] ^= X[16 * b + i];
        salsa();
        const o = 16 * ((b >> 1) + (b & 1 ? r : 0));
        for (let i = 0; i < 16; i++) Y[o + i] = T[i];
      }
      X.set(Y);
    };
    let t = Date.now();
    const respirar = async (i) => { if ((i & 255) === 0 && Date.now() - t > 30) { await new Promise((ok) => setTimeout(ok, 0)); t = Date.now(); } };
    for (let q = 0; q < p; q++) {
      const o = 128 * r * q;
      for (let i = 0; i < pal; i++) X[i] = B[o + 4 * i] | (B[o + 4 * i + 1] << 8) | (B[o + 4 * i + 2] << 16) | (B[o + 4 * i + 3] << 24);
      for (let i = 0; i < N; i++) { V.set(X, i * pal); mezclar(); await respirar(i); }
      for (let i = 0; i < N; i++) {
        const j = (X[pal - 16] & (N - 1)) * pal;
        for (let k = 0; k < pal; k++) X[k] ^= V[j + k];
        mezclar(); await respirar(i);
      }
      for (let i = 0; i < pal; i++) { B[o + 4 * i] = X[i]; B[o + 4 * i + 1] = X[i] >>> 8; B[o + 4 * i + 2] = X[i] >>> 16; B[o + 4 * i + 3] = X[i] >>> 24; }
    }
    return pbkdf2(deTexto(secreto), B, 1, largo);
  }

  /** Cifra bytes con una llave de 32 bytes. Formato: alg | iv | datos | etiqueta.
      contexto (texto o bytes, opcional): de qué es lo cifrado; no se guarda, pero sin el mismo contexto no abre. */
  async function cifrar(llave, datos, alg, contexto) {
    const ad = contexto === undefined ? null : deTexto(contexto);
    if (alg === "gcm") {
      const k = await crypto.subtle.importKey("raw", llave, "AES-GCM", false, ["encrypt"]);
      const iv = azar(12), op = { name: "AES-GCM", iv };
      if (ad) op.additionalData = ad;
      return { alg, iv, ct: new Uint8Array(await crypto.subtle.encrypt(op, k, datos)) };
    }
    const iv = azar(16), ct = aesCtr(llave, iv, datos);
    return { alg: "ctr", iv, ct: unir(ct, hmac(llaveMac(llave, ad), unir(conLargo(ad), iv, ct))) };
  }
  // (con contexto, otra llave para la etiqueta y el largo del contexto por delante: no se confunde con lo de antes)
  const llaveMac = (llave, ad) => sha256(unir(llave, enc.encode(ad ? "mac/contexto" : "mac")));
  const conLargo = (ad) => (ad ? unir(new Uint8Array([ad.length >>> 24, ad.length >>> 16, ad.length >>> 8, ad.length]), ad) : new Uint8Array(0));
  async function descifrar(llave, sobre, contexto) {
    if (!sobre || !sobre.iv || !sobre.ct) throw new Error("Datos cifrados incompletos");
    const ad = contexto === undefined ? null : deTexto(contexto);
    if (sobre.alg === "gcm") {
      const k = await crypto.subtle.importKey("raw", llave, "AES-GCM", false, ["decrypt"]), op = { name: "AES-GCM", iv: sobre.iv };
      if (ad) op.additionalData = ad;
      return new Uint8Array(await crypto.subtle.decrypt(op, k, sobre.ct));
    }
    if (sobre.alg !== "ctr") throw new Error("Algoritmo no válido");
    if (sobre.iv.length !== 16 || sobre.ct.length < 32) throw new Error("Datos cifrados incompletos");
    const ct = sobre.ct.subarray(0, sobre.ct.length - 32), tag = sobre.ct.subarray(sobre.ct.length - 32);
    if (!iguales(hmac(llaveMac(llave, ad), unir(conLargo(ad), sobre.iv, ct)), tag)) throw new Error("La llave no abre esto o los datos cambiaron");
    return aesCtr(llave, sobre.iv, ct);
  }

  NOM.cripto = { nativo, azar, sha256, hmac, hmacRapido, hkdf, scrypt, iguales, unir, pbkdf2, aesCtr, cifrarBloque, expandir, llaveDeContrasena, cifrar, descifrar,
    algPreferido: () => (nativo ? "gcm" : "ctr"), texto: (b) => dec.decode(b), bytes: (s) => enc.encode(s) };
})();
