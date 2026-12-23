/* NOM · Criptografía resistente a computadoras cuánticas: ML-KEM (FIPS 203) y SHA-3/SHAKE (FIPS 202).
   Los navegadores todavía no traen ML-KEM en todas partes, así que va en JavaScript puro, sin dependencias.
   Aquí se usa ML-KEM-1024 (el nivel más alto), y siempre JUNTO con una curva elíptica (e2e.js): para abrir una llave
   envuelta hay que romper los dos. Verificado contra OpenSSL en las dos direcciones en test/pq.test.js. */
(function () {
  "use strict";
  const NOM = (window.NOM = window.NOM || {});

  // ------------------------------------------------------------ Keccak-f[1600] (cada carril de 64 bits en dos de 32)
  const RC = new Uint32Array([0, 1, 0, 0x8082, 0x80000000, 0x808a, 0x80000000, 0x80008000, 0, 0x808b, 0, 0x80000001, 0x80000000, 0x80008081,
    0x80000000, 0x8009, 0, 0x8a, 0, 0x88, 0, 0x80008009, 0, 0x8000000a, 0, 0x8000808b, 0x80000000, 0x8b, 0x80000000, 0x8089, 0x80000000, 0x8003,
    0x80000000, 0x8002, 0x80000000, 0x80, 0, 0x800a, 0x80000000, 0x8000000a, 0x80000000, 0x80008081, 0x80000000, 0x8080, 0, 0x80000001, 0x80000000, 0x80008008]);
  const ROT = [1, 3, 6, 10, 15, 21, 28, 36, 45, 55, 2, 14, 27, 41, 56, 8, 25, 43, 62, 18, 39, 61, 20, 44];
  const PI = [10, 7, 11, 17, 18, 3, 5, 16, 8, 21, 24, 4, 15, 23, 19, 13, 12, 2, 20, 14, 22, 9, 6, 1];
  const B = new Uint32Array(10);
  /** s: 50 palabras de 32 bits, (baja, alta) por carril. */
  function keccak(s) {
    for (let r = 0; r < 24; r++) {
      for (let x = 0; x < 10; x++) B[x] = s[x] ^ s[x + 10] ^ s[x + 20] ^ s[x + 30] ^ s[x + 40];
      for (let x = 0; x < 10; x += 2) {
        const a = (x + 8) % 10, b = (x + 2) % 10;
        const lo = B[a] ^ ((B[b] << 1) | (B[b + 1] >>> 31)), hi = B[a + 1] ^ ((B[b + 1] << 1) | (B[b] >>> 31));
        for (let y = 0; y < 50; y += 10) { s[x + y] ^= lo; s[x + y + 1] ^= hi; }
      }
      let lo = s[2], hi = s[3];
      for (let i = 0; i < 24; i++) {
        const j = PI[i] * 2, n = ROT[i], tl = s[j], th = s[j + 1];
        if (n < 32) { s[j] = (lo << n) | (hi >>> (32 - n)); s[j + 1] = (hi << n) | (lo >>> (32 - n)); }
        else { const m = n - 32; s[j] = m ? (hi << m) | (lo >>> (32 - m)) : hi; s[j + 1] = m ? (lo << m) | (hi >>> (32 - m)) : lo; }
        lo = tl; hi = th;
      }
      for (let y = 0; y < 50; y += 10) {
        for (let x = 0; x < 10; x++) B[x] = s[y + x];
        for (let x = 0; x < 10; x++) s[y + x] ^= ~B[(x + 2) % 10] & B[(x + 4) % 10];
      }
      s[0] ^= RC[2 * r + 1];
      s[1] ^= RC[2 * r];
    }
  }
  /** Esponja: absorbe `datos` y deja sacar bytes por partes. tasa en bytes; sufijo 0x06 (SHA-3) o 0x1f (SHAKE). */
  function esponja(tasa, sufijo, datos) {
    const s = new Uint32Array(50);
    const mezclar = (i, b) => { s[i >> 2] ^= b << (8 * (i & 3)); };
    let p = 0;
    for (let i = 0; i < datos.length; i++) { mezclar(p++, datos[i]); if (p === tasa) { keccak(s); p = 0; } }
    mezclar(p, sufijo);
    mezclar(tasa - 1, 0x80);
    keccak(s);
    let q = 0;
    return (n) => {
      const r = new Uint8Array(n);
      for (let i = 0; i < n; i++) { if (q === tasa) { keccak(s); q = 0; } r[i] = s[q >> 2] >>> (8 * (q & 3)); q++; }
      return r;
    };
  }
  const sha3_256 = (d) => esponja(136, 0x06, d)(32);
  const sha3_512 = (d) => esponja(72, 0x06, d)(64);
  const shake128 = (d, n) => esponja(168, 0x1f, d)(n);
  const shake256 = (d, n) => esponja(136, 0x1f, d)(n);

  // ------------------------------------------------------------ ML-KEM
  const Q = 3329;
  const unir = (...ps) => { const r = new Uint8Array(ps.reduce((n, p) => n + p.length, 0)); let o = 0; for (const p of ps) { r.set(p, o); o += p.length; } return r; };
  const bit7 = (i) => { let r = 0; for (let k = 0; k < 7; k++) r |= ((i >> k) & 1) << (6 - k); return r; };
  const ZETAS = new Uint16Array(128), GAMAS = new Uint16Array(128);
  (() => {
    const pot = (e) => { let r = 1, b = 17; for (; e; e >>= 1) { if (e & 1) r = (r * b) % Q; b = (b * b) % Q; } return r; };
    for (let i = 0; i < 128; i++) { ZETAS[i] = pot(bit7(i)); GAMAS[i] = pot(2 * bit7(i) + 1); }
  })();
  function ntt(f) {
    let i = 1;
    for (let l = 128; l >= 2; l >>= 1) for (let a = 0; a < 256; a += 2 * l) {
      const z = ZETAS[i++];
      for (let j = a; j < a + l; j++) { const t = (z * f[j + l]) % Q; f[j + l] = (f[j] - t + Q) % Q; f[j] = (f[j] + t) % Q; }
    }
    return f;
  }
  function nttInv(f) {
    let i = 127;
    for (let l = 2; l <= 128; l <<= 1) for (let a = 0; a < 256; a += 2 * l) {
      const z = ZETAS[i--];
      for (let j = a; j < a + l; j++) { const t = f[j]; f[j] = (t + f[j + l]) % Q; f[j + l] = (z * (f[j + l] - t + Q)) % Q; }
    }
    for (let j = 0; j < 256; j++) f[j] = (f[j] * 3303) % Q;
    return f;
  }
  /** r += a ∘ b (los dos en el dominio NTT). */
  function sumarProducto(r, a, b) {
    for (let i = 0; i < 128; i++) {
      const a0 = a[2 * i], a1 = a[2 * i + 1], b0 = b[2 * i], b1 = b[2 * i + 1];
      r[2 * i] = (r[2 * i] + a0 * b0 + ((a1 * b1) % Q) * GAMAS[i]) % Q;
      r[2 * i + 1] = (r[2 * i + 1] + a0 * b1 + a1 * b0) % Q;
    }
  }
  const sumar = (a, b) => { for (let i = 0; i < 256; i++) a[i] = (a[i] + b[i]) % Q; return a; };
  function codificar(f, d) {
    const r = new Uint8Array(32 * d);
    let ac = 0, n = 0, o = 0;
    for (let i = 0; i < 256; i++) { ac |= f[i] << n; n += d; while (n >= 8) { r[o++] = ac & 255; ac >>>= 8; n -= 8; } }
    return r;
  }
  function decodificar(b, d) {
    const f = new Uint16Array(256), m = (1 << d) - 1;
    let ac = 0, n = 0, o = 0;
    for (let i = 0; i < 256; i++) { while (n < d) { ac |= b[o++] << n; n += 8; } f[i] = d === 12 ? (ac & m) % Q : ac & m; ac >>>= d; n -= d; }
    return f;
  }
  // Comprimir y descomprimir con enteros, sin divisiones que dependan del valor más allá de la de una constante.
  const comprimir = (f, d) => f.map((x) => Math.floor((x * (1 << d) + 1664) / Q) & ((1 << d) - 1));
  const descomprimir = (f, d) => f.map((x) => (x * Q + (1 << (d - 1))) >> d);
  function muestraNtt(rho, j, i) {
    const sacar = esponja(168, 0x1f, unir(rho, new Uint8Array([j, i]))), f = new Uint16Array(256);
    for (let n = 0; n < 256;) {
      const b = sacar(168);
      for (let k = 0; k < 168 && n < 256; k += 3) {
        const d1 = b[k] + 256 * (b[k + 1] & 15), d2 = (b[k + 1] >> 4) + 16 * b[k + 2];
        if (d1 < Q) f[n++] = d1;
        if (d2 < Q && n < 256) f[n++] = d2;
      }
    }
    return f;
  }
  /** Distribución binomial centrada con eta = 2. */
  function muestraRuido(sem, n) {
    const b = shake256(unir(sem, new Uint8Array([n])), 128), f = new Uint16Array(256);
    for (let i = 0; i < 128; i++) for (let k = 0; k < 2; k++) {
      const v = (b[i] >> (4 * k)) & 15;
      f[2 * i + k] = (Q + (v & 1) + ((v >> 1) & 1) - ((v >> 2) & 1) - ((v >> 3) & 1)) % Q;
    }
    return f;
  }

  /** ML-KEM con K = 3 (768) o K = 4 (1024); los dos usan eta1 = eta2 = 2. */
  function mlkem(K, DU, DV) {
    const LARGO_PUB = 384 * K + 32, LARGO_CT = 32 * (DU * K + DV);
    const matriz = (rho) => Array.from({ length: K }, (_, i) => Array.from({ length: K }, (__, j) => muestraNtt(rho, j, i)));
    const vector = (f) => Array.from({ length: K }, (_, i) => f(i));

    /** semilla: 64 bytes (d | z). Es todo lo que hay que guardar: la llave privada se vuelve a armar con ella. */
    function parDeLlaves(semilla) {
      if (!(semilla instanceof Uint8Array) || semilla.length !== 64) throw new Error("La semilla de la llave mide 64 bytes");
      const g = sha3_512(unir(semilla.subarray(0, 32), new Uint8Array([K]))), rho = g.subarray(0, 32), sigma = g.subarray(32);
      const A = matriz(rho), s = vector((i) => ntt(muestraRuido(sigma, i))), e = vector((i) => ntt(muestraRuido(sigma, K + i)));
      const t = vector((i) => { const r = new Uint16Array(256); for (let j = 0; j < K; j++) sumarProducto(r, A[i][j], s[j]); return sumar(r, e[i]); });
      const publica = unir(...t.map((x) => codificar(x, 12)), rho);
      return { publica, privada: { s, publica, h: sha3_256(publica), z: semilla.slice(32) } };
    }
    function cifrarInterno(publica, m, r) {
      const t = vector((i) => decodificar(publica.subarray(384 * i, 384 * i + 384), 12)), rho = publica.subarray(384 * K);
      const A = matriz(rho), y = vector((i) => ntt(muestraRuido(r, i)));
      const u = vector((i) => {
        const x = new Uint16Array(256);
        for (let j = 0; j < K; j++) sumarProducto(x, A[j][i], y[j]);
        return sumar(nttInv(x), muestraRuido(r, K + i));
      });
      const v = new Uint16Array(256);
      for (let j = 0; j < K; j++) sumarProducto(v, t[j], y[j]);
      sumar(sumar(nttInv(v), muestraRuido(r, 2 * K)), descomprimir(decodificar(m, 1), 1));
      return unir(...u.map((x) => codificar(comprimir(x, DU), DU)), codificar(comprimir(v, DV), DV));
    }
    /** FIPS 203 §7.2: largo exacto y todos los coeficientes menores que q. */
    function publicaValida(p) {
      if (!(p instanceof Uint8Array) || p.length !== LARGO_PUB) return false;
      for (let o = 0; o < 384 * K; o += 3) if (p[o] + 256 * (p[o + 1] & 15) >= Q || (p[o + 1] >> 4) + 16 * p[o + 2] >= Q) return false;
      return true;
    }
    function encapsular(publica, m) {
      if (!publicaValida(publica)) throw new Error("La llave pública no es válida");
      m = m || (window.crypto || window.msCrypto).getRandomValues(new Uint8Array(32));
      const g = sha3_512(unir(m, sha3_256(publica)));
      return { secreto: g.slice(0, 32), ct: cifrarInterno(publica, m, g.subarray(32)) };
    }
    function desencapsular(privada, ct) {
      if (!(ct instanceof Uint8Array) || ct.length !== LARGO_CT) throw new Error("La llave envuelta está incompleta");
      const u = vector((i) => ntt(descomprimir(decodificar(ct.subarray(32 * DU * i, 32 * DU * (i + 1)), DU), DU)));
      const v = descomprimir(decodificar(ct.subarray(32 * DU * K), DV), DV), w = new Uint16Array(256);
      for (let i = 0; i < K; i++) sumarProducto(w, privada.s[i], u[i]);
      nttInv(w);
      const m = codificar(comprimir(v.map((x, i) => (x - w[i] + Q) % Q), 1), 1);
      const g = sha3_512(unir(m, privada.h)), falso = shake256(unir(privada.z, ct), 32), otra = cifrarInterno(privada.publica, m, g.subarray(32));
      // Rechazo implícito: si no coincide sale un secreto al azar, sin decir que falló (y sin ramas que dependan de ello).
      let d = 0;
      for (let i = 0; i < ct.length; i++) d |= ct[i] ^ otra[i];
      const mal = -((d + 255) >> 8) & 255, r = new Uint8Array(32);
      for (let i = 0; i < 32; i++) r[i] = (g[i] & ~mal) | (falso[i] & mal);
      return r;
    }
    return { parDeLlaves, encapsular, desencapsular, publicaValida, LARGO_PUB, LARGO_CT };
  }

  NOM.pq = { sha3_256, sha3_512, shake128, shake256, mlkem768: mlkem(3, 10, 4), mlkem1024: mlkem(4, 11, 5) };
})();
