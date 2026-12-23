/* NOM · Espacios cifrados de extremo a extremo.
   El contenido se cifra en este equipo antes de enviarse y se descifra al recibirlo; el servidor guarda la estructura en
   claro (ids, relojes, autor, posición, dueño de cada parte) para juntar cambios, revisar permisos y contar aportes, pero
   no puede leer lo que dicen ni cambiarlo sin que se note.

   Llaves
   - Cada cuenta tiene una IDENTIDAD: ML-KEM-1024 y ECDH P-384 para recibir llaves (hay que romper las dos: la primera
     resiste a una computadora cuántica) y ECDSA P-384 para firmar. La parte privada va envuelta con un secreto que sale de
     la contraseña y con otro del código de recuperación (claves.js); ninguno de los dos llega al servidor.
   - Cada espacio tiene un LLAVERO: una llave al azar por época. Al salir alguien, el propietario pone una época nueva,
     firmada, y la envuelve para quienes se quedan; con la llave nueva se abre la anterior, no al revés.
   - Cada documento tiene una llave base al azar, envuelta con la del espacio. Lo que se escribe en la época j usa
     HKDF(base + llave del espacio de esa época): quien salió tiene la base, pero no puede leer lo nuevo.
   - Un código o QR de invitación lleva la llave del espacio después del # (no se manda al servidor).

   Contenido
   - Valores: AES-256-GCM (AES-CTR + HMAC sin WebCrypto) con el bloque y el campo como contexto autenticado: un valor no
     se puede pasar a otro lugar.
   - Texto letra por letra: cada letra se cifra conservando que es UNA letra (los saltos de párrafo quedan en claro) y lleva
     su etiqueta HMAC de 48 bits con su id, su lugar y su bloque. Como cada letra trae la suya, el servidor sigue juntando,
     partiendo y ocultando texto sin la llave, y una letra cambiada no se muestra.
   - Formato: los atributos (también la dirección de los vínculos) se cifran de forma determinista, para que el servidor
     siga juntando tramos con el mismo formato.
   Qué sí puede hacer el servidor: no entregar cambios, volver a mostrar una versión anterior, ocultar u ordenar partes, y
   ver quién edita, cuándo y cuánto. Y como la página la sirve él, hay que confiar en que sirve esta (la app la trae dentro).

   Se cifra y descifra en el borde de la API (api.js): el editor trabaja en claro dentro del equipo, y lo que se guarda en
   el equipo va en la bóveda. Lo cifrado con el formato de antes (alg 1 y 2, marca cx = 1) se sigue leyendo. */
(function () {
  "use strict";
  const NOM = window.NOM;
  const C = () => NOM.cripto;
  const api = () => NOM.api;
  const PREFIJO = "e2e:", PREFIJO_ATR = "e2a:";
  /** Campos que van en claro: la estructura que el servidor necesita (igual en ServicioDocumentos.CLARO). */
  const CLARO = new Set(["tipo", "eliminado", "dueno", "maestro", "pagina", "paginas", "orden", "padre", "resuelto", "grupo", "modo",
    "oculto", "bloqueado", "x", "y", "w", "h", "rot", "z"]);
  const claro = (c) => CLARO.has(c) || c.startsWith("dueno:");

  // ------------------------------------------------------------ utilidades
  const b64 = (b) => { let s = ""; for (let i = 0; i < b.length; i += 0x8000) s += String.fromCharCode.apply(null, b.subarray(i, i + 0x8000)); return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, ""); };
  const deB64 = (t) => { const s = atob(String(t).replace(/-/g, "+").replace(/_/g, "/") + "===".slice((String(t).length + 3) % 4)); const b = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) b[i] = s.charCodeAt(i); return b; };
  const unir = (...ps) => C().unir(...ps);
  const cifrado = (v) => typeof v === "string" && v.startsWith(PREFIJO);
  const hayWebCrypto = () => !!(window.crypto && crypto.subtle && window.isSecureContext !== false);
  const esLlave = (k) => k instanceof Uint8Array && k.length === 32;
  const RESERVADO = new Set(["__proto__", "constructor", "prototype"]);
  const propio = (o, k) => Object.prototype.hasOwnProperty.call(o, k);

  // ------------------------------------------------------------ llaveros: una llave por época
  /** Lo común al llavero de un espacio y al de un documento. `base`: la llave con la que se cifraba antes (alg 1 y 2). */
  class Llavero {
    constructor(uso, base) { this.uso = uso; this.base = base || null; this.porEpoca = new Map(); this._sub = new Map(); }
    get actual() { return Math.max(0, ...this.porEpoca.keys()); }
    llave(ep) { return this.porEpoca.get(ep) || null; }
    /** Las llaves de cada uso en una época: valores, letras, etiquetas y formato nunca comparten llave. */
    sub(ep) {
      let s = this._sub.get(ep);
      if (s) return s;
      const k = this.llave(ep);
      if (!k) throw Object.assign(new Error("Falta la llave con la que se escribió esto"), { faltaEpoca: ep });
      const de = (u) => C().hkdf(k, "nom/e2e/2/" + this.uso, u);
      s = { valores: de("valores"), letras: de("letras"), etiquetas: de("etiquetas"), formato: de("formato"), formatoMac: de("formato/mac"), mac: new Map() };
      this._sub.set(ep, s);
      return s;
    }
  }
  class LlaveEspacio extends Llavero {
    constructor(llaves) { super("espacio", llaves[1] || null); for (const ep in llaves) this.porEpoca.set(+ep, llaves[ep]); }
    json() { const k = {}; this.porEpoca.forEach((v, ep) => (k[ep] = b64(v))); return { v: 2, k }; }
    static deJson(g) {
      if (typeof g === "string") return new LlaveEspacio({ 1: deB64(g) });   // guardada por una versión anterior
      const k = {};
      for (const ep in (g && g.k) || {}) k[ep] = deB64(g.k[ep]);
      return new LlaveEspacio(k);
    }
  }
  /** La llave de un documento: con el llavero del espacio, o (enlace para ver, proyector) solo con las suyas ya hechas. */
  class LlaveDoc extends Llavero {
    /** deAntes: el documento se creó con la versión anterior. Solo en esos se lee la forma de antes (sin etiquetas). */
    constructor(base, espacio, hechas, deAntes) { super("documento", deAntes ? base : null); this.raiz = base; this.espacio = espacio || null; this.hechas = hechas || null; }
    get actual() { return this.espacio ? this.espacio.actual : Math.max(0, ...this.hechas.keys()); }
    llave(ep) {
      if (this.hechas) return this.hechas.get(ep) || null;
      const ya = this.porEpoca.get(ep);
      if (ya) return ya;
      const ke = this.espacio && this.espacio.llave(ep);
      if (!ke) return null;
      const k = C().hkdf(unir(this.raiz, ke), "nom/e2e/2/llave-doc", String(ep));
      this.porEpoca.set(ep, k);
      return k;
    }
    /** Para la dirección de un enlace o un QR: solo las llaves de este documento, nunca las del espacio. */
    texto() {
      const eps = [...(this.espacio ? this.espacio.porEpoca.keys() : this.hechas.keys())].sort((a, b) => a - b);
      return [this.base ? "d1" : "d2", eps[0], b64(this.raiz), ...eps.map((e) => b64(this.llave(e)))].join(".");
    }
    static deTexto(t) {
      const p = String(t || "").split(".");
      if (!/^d[12]$/.test(p[0])) { const k = deB64(t); return esLlave(k) ? new LlaveDoc(k, null, new Map(), true) : null; }   // enlace de antes
      const ll = p.slice(2).map(deB64), e0 = +p[1];
      if (!(e0 >= 1 && e0 < 65536) || ll.length < 2 || ll.length > 200 || !ll.every(esLlave)) return null;
      return new LlaveDoc(ll[0], null, new Map(ll.slice(1).map((k, i) => [e0 + i, k])), p[0] === "d1");
    }
  }

  // ------------------------------------------------------------ valores
  /** alg(1) + época(2) + iv + datos. alg: 3 = AES-GCM, 4 = AES-CTR + HMAC (sin WebCrypto), los dos con contexto. */
  async function cifrarCrudo(ll, contexto, datos) {
    const ep = ll.actual, s = await C().cifrar(ll.sub(ep).valores, datos, C().algPreferido(), "nom/e2e/2|" + ep + "|" + contexto);
    return unir(new Uint8Array([s.alg === "gcm" ? 3 : 4, ep >> 8, ep & 255]), s.iv, s.ct);
  }
  async function descifrarCrudo(ll, contexto, b) {
    const a = b && b.length ? b[0] : 0, gcm = a === 1 || a === 3, n = gcm ? 12 : 16, o = a > 2 ? 3 : 1;
    if (a < 1 || a > 4 || b.length < o + n) throw new Error("Lo protegido está dañado: no se puede abrir");
    const sobre = { alg: gcm ? "gcm" : "ctr", iv: b.subarray(o, o + n), ct: b.subarray(o + n) };
    if (a < 3) { if (!ll.base) throw new Error("Falta la llave con la que se escribió esto"); return C().descifrar(ll.base, sobre); }
    const ep = (b[1] << 8) | b[2];
    return C().descifrar(ll.sub(ep).valores, sobre, "nom/e2e/2|" + ep + "|" + contexto);
  }
  const cifrarValor = async (ll, contexto, v) => PREFIJO + b64(await cifrarCrudo(ll, contexto, C().bytes(JSON.stringify(v))));
  /** El valor, o null si no abre (dañado, cambiado, o traído de otro lugar). Si solo falta la llave de una época, lo lanza. */
  async function descifrarValor(ll, contexto, t) {
    try { return JSON.parse(C().texto(await descifrarCrudo(ll, contexto, deB64(t.slice(PREFIJO.length))))); }
    catch (e) { if (e && e.faltaEpoca) throw e; return null; }
  }

  // ------------------------------------------------------------ letras: cifrar conservando el largo
  const N = 0x110000 - 2048 - 1;   // todos los caracteres menos los sustitutos y el salto de párrafo
  const f = (c) => (c < 10 ? c : c < 0xd800 ? c - 1 : c - 2049);
  const fi = (v) => (v < 10 ? v : v <= 0xd7fe ? v + 1 : v + 2049);
  const MALA = "�";
  const hashNodo = new Map();
  function flujo(llave, n, t, largo) {
    let h = hashNodo.get(n);
    if (!h) { h = C().sha256(C().bytes(String(n))).subarray(0, 8); hashNodo.set(n, h); }
    const iv = new Uint8Array(16);
    iv.set(h);
    let x = t;
    for (let i = 15; i >= 8; i--) { iv[i] = x % 256; x = Math.floor(x / 256); }
    const ks = C().aesCtr(llave, iv, new Uint8Array(16 * largo));
    const r = new Array(largo);
    for (let i = 0; i < largo; i++) r[i] = ((ks[16 * i] << 24) >>> 0) + (ks[16 * i + 1] << 16) + (ks[16 * i + 2] << 8) + ks[16 * i + 3];
    return r;
  }
  /** signo: 1 cifra, -1 descifra. */
  function letras(llave, n, t, x, signo) {
    const cs = Array.from(String(x || ""));
    if (!cs.length) return x;
    const k = flujo(llave, n, t, cs.length);
    return cs.map((ch, i) => {
      let c = ch.codePointAt(0);
      if (c === 10) return ch;
      if (c >= 0xd800 && c <= 0xdfff) { if (signo < 0) return MALA; c = 0xfffd; }   // medio carácter: no viaja entero por la red
      return String.fromCodePoint(fi(((f(c) + signo * (k[i] % N)) % N + N) % N));
    }).join("");
  }
  const LARGO_ETIQUETA = 8;   // 48 bits en base64 de URL
  /** Una etiqueta por letra: HMAC del id de la letra, lo que quedó escrito y a qué letra sigue, con una llave por bloque y nodo. */
  function etiquetas(sub, bloque, n, t, iz, cs) {
    const cl = bloque + "\u0000" + n;
    let mac = sub.mac.get(cl);
    if (!mac) { mac = C().hmacRapido(C().hmac(sub.etiquetas, C().bytes(cl))); if (sub.mac.size > 5000) sub.mac.clear(); sub.mac.set(cl, mac); }
    let r = "";
    for (let i = 0; i < cs.length; i++) {
      // (a qué letra sigue: la anterior del mismo tramo no se escribe, así da igual si el servidor juntó o partió el tramo)
      const sigue = i > 0 || iz === t - 1 + "@" + n ? "" : "|" + (iz == null ? "-" : iz);
      r += b64(mac(C().bytes(t + i + "|" + cs[i].codePointAt(0) + sigue)).subarray(0, 6));
    }
    return r;
  }
  let alteradas = 0;
  function abrirLetras(ll, bloque, e, n, t) {
    const x = String(e.x);
    if (e.cx === 1 || e.cx === true) return ll.base ? letras(ll.base, n, t, x, -1) : MALA.repeat(Array.from(x).length);
    const cs = Array.from(x), sub = ll.sub(e.cx - 1), bien = etiquetas(sub, bloque, n, t, e.iz, cs), dada = typeof e.cm === "string" ? e.cm : "";
    const claras = Array.from(letras(sub.letras, n, t, x, -1));
    for (let i = 0; i < cs.length; i++) {
      let d = dada.length === bien.length ? 0 : 1;
      for (let j = i * LARGO_ETIQUETA; j < (i + 1) * LARGO_ETIQUETA; j++) d |= bien.charCodeAt(j) ^ dada.charCodeAt(j);
      if (!d) continue;
      claras[i] = MALA;
      // (a quien solo ve, el servidor le manda en blanco las letras borradas: esas no son una alteración)
      if (cs[i] !== " ") alteradas++;
    }
    return claras.join("");
  }

  // ------------------------------------------------------------ formato (atributos de las letras)
  const ordenado = (v) => (Array.isArray(v) ? v.map(ordenado) : v && typeof v === "object" ? Object.keys(v).sort().reduce((r, k) => { r[k] = ordenado(v[k]); return r; }, {}) : v);
  const quitado = (v) => v === null || v === undefined || v === false || v === "";
  const bytes16 = (a) => a.subarray(0, 16);
  /** Determinista (SIV): el mismo formato en el mismo bloque queda escrito igual. Quitar un formato va en claro. */
  function cifrarAtributos(ll, bloque, a) {
    if (!a || typeof a !== "object") return a;
    const r = {}, ep = ll.actual, sub = ll.sub(ep);
    for (const k in a) {
      if (!propio(a, k) || RESERVADO.has(k)) continue;
      if (k === "dueno" || quitado(a[k])) { r[k] = a[k]; continue; }
      const p = C().bytes(JSON.stringify(ordenado(a[k])));
      const iv = bytes16(C().hmac(sub.formatoMac, unir(C().bytes(bloque + "\u0000" + k + "\u0000"), p)));
      r[k] = PREFIJO_ATR + b64(unir(new Uint8Array([ep >> 8, ep & 255]), iv, C().aesCtr(sub.formato, iv, p)));
    }
    return r;
  }
  function abrirAtributos(ll, bloque, a, deAntes) {
    if (!a || typeof a !== "object") return a;
    const r = {};
    for (const k in a) {
      if (!propio(a, k) || RESERVADO.has(k)) continue;
      const v = a[k];
      if (k === "dueno" || quitado(v)) { r[k] = v; continue; }
      if (typeof v !== "string" || !v.startsWith(PREFIJO_ATR)) {
        // En claro solo lo dejaba la versión anterior. Una dirección en claro la pudo poner el servidor: no se usa.
        if (deAntes && k !== "enlace") r[k] = v;
        continue;
      }
      let b;
      try { b = deB64(v.slice(PREFIJO_ATR.length)); } catch (e) { continue; }
      if (b.length < 19) continue;
      const sub = ll.sub((b[0] << 8) | b[1]), iv = b.slice(2, 18), p = C().aesCtr(sub.formato, iv, b.subarray(18));
      if (!C().iguales(bytes16(C().hmac(sub.formatoMac, unir(C().bytes(bloque + "\u0000" + k + "\u0000"), p))), iv)) { alteradas++; continue; }
      try { r[k] = JSON.parse(C().texto(p)); } catch (e) { /* no era de aquí */ }
    }
    return r;
  }

  // ------------------------------------------------------------ operaciones y estados
  const ctxCampo = (b, c) => "c|" + b + "|" + c;
  const ctxObjeto = (b, n, t) => "o|" + b + "|" + t + "@" + n;
  const CTX_NOMBRE = ctxCampo("_doc", "nombre");
  /** Lo único que el servidor pone por su cuenta en un documento: la letra con la que nacen los textos del espacio. */
  const formatoDelEspacio = (b, c, v) => b === "_doc" && c === "formato" && v && typeof v === "object" && !Array.isArray(v)
    && Object.keys(v).every((k) => (k === "fuente" && typeof v[k] === "string" && /^[\p{L}\p{N} ._-]{1,60}$/u.test(v[k])) || (["tam", "interlineado"].includes(k) && Number.isFinite(v[k])));
  async function cifrarCampos(ll, b, campos) {
    const r = {};
    for (const c in campos || {}) {
      if (!propio(campos, c) || RESERVADO.has(c)) continue;
      r[c] = claro(c) || campos[c] === null || campos[c] === undefined ? campos[c] : await cifrarValor(ll, ctxCampo(b, c), campos[c]);
    }
    return r;
  }
  /** Un valor de un documento cifrado. En claro solo se acepta la estructura: lo demás no lo escribió nadie del espacio. */
  async function abrirCampo(ll, b, c, v) {
    if (claro(c) || v === null || v === undefined) return v;
    if (cifrado(v)) return descifrarValor(ll, ctxCampo(b, c), v);
    if (formatoDelEspacio(b, c, v)) return v;
    alteradas++;
    return null;
  }
  async function descifrarCampos(ll, b, campos) {
    const r = {};
    for (const c in campos || {}) if (propio(campos, c) && !RESERVADO.has(c)) r[c] = await abrirCampo(ll, b, c, campos[c]);
    return r;
  }
  async function cifrarSeq(ll, b, s, t, n) {
    if (!s || s.k === "v") return s;
    const r = Object.assign({}, s);
    if (s.a) r.a = cifrarAtributos(ll, b, s.a);
    if (s.k !== "i") return r;
    if (s.e) r.e = await cifrarValor(ll, ctxObjeto(b, n, t), s.e);
    if (typeof s.x === "string" && !s.e) {
      const ep = ll.actual, sub = ll.sub(ep);
      r.x = letras(sub.letras, n, t, s.x, 1);
      r.cx = ep + 1;   // (1 es la marca de antes, sin etiquetas)
      r.cm = etiquetas(sub, b, n, t, s.iz, Array.from(r.x));
    }
    return r;
  }
  /** Un tramo insertado (o un cambio de formato), de una operación o del registro guardado. */
  async function descifrarSeq(ll, b, s, t, n, formato) {
    if (!s || s.k === "v") return s;
    const r = Object.assign({}, s), deAntes = !!ll.base;
    if (s.a) r.a = abrirAtributos(ll, b, s.a, deAntes);
    if (formato) return r;
    if (s.e) r.e = cifrado(s.e) ? (await descifrarValor(ll, ctxObjeto(b, n, t), s.e)) || {} : {};
    if (typeof s.x === "string" && !s.e) {
      if (s.cx === true || (Number.isInteger(s.cx) && s.cx >= 1)) r.x = abrirLetras(ll, b, s, n, t);
      else { r.x = Array.from(s.x, (c) => (c === "\n" ? c : MALA)).join(""); alteradas++; }   // en claro: no lo escribió nadie del espacio
    }
    delete r.cx; delete r.cm;
    return r;
  }
  /** Cada tanto se cede el turno: abrir un documento largo no congela la página. */
  function turnos() { let t = Date.now(); return async () => { if (Date.now() - t > 25) { await new Promise((ok) => setTimeout(ok, 0)); t = Date.now(); } }; }
  async function conOps(ops, campos, seq) {
    const r = [], pausa = turnos();
    for (const op of ops || []) {
      const o = Object.assign({}, op);
      if (o.campos) o.campos = await campos(o.bloque, o.campos);
      if (o.s) o.s = await seq(o.bloque, o.s, o.t, o.n);
      r.push(o);
      await pausa();
    }
    return r;
  }
  const cifrarOps = (ll, ops) => conOps(ops, (b, c) => cifrarCampos(ll, b, c), (b, s, t, n) => cifrarSeq(ll, b, s, t, n));
  const descifrarOps = (ll, ops) => conOps(ops, (b, c) => descifrarCampos(ll, b, c), (b, s, t, n) => descifrarSeq(ll, b, s, t, n, s.k === "f"));
  async function descifrarRegistro(ll, b, s, pausa) {
    const ins = [], fmt = [];
    for (const e of s.ins || []) { ins.push(await descifrarSeq(ll, b, e, e.t, e.n)); await pausa(); }
    for (const e of s.fmt || []) { fmt.push(await descifrarSeq(ll, b, e, e.t, e.n, true)); await pausa(); }
    return Object.assign({}, s, { ins, fmt });
  }
  /** Un estado completo (como lo da GET /api/documentos/{id}). */
  async function descifrarEstado(ll, est) {
    if (!est) return est;
    const r = Object.assign({}, est, { bloques: {}, seq: {} }), pausa = turnos();
    alteradas = 0;
    for (const b in est.bloques || {}) {
      if (!propio(est.bloques, b) || RESERVADO.has(b)) continue;
      const tb = {};
      for (const c in est.bloques[b]) {
        if (!propio(est.bloques[b], c) || RESERVADO.has(c)) continue;
        const g = est.bloques[b][c];
        tb[c] = g ? Object.assign({}, g, { v: await abrirCampo(ll, b, c, g.v) }) : g;
      }
      r.bloques[b] = tb;
      await pausa();
    }
    for (const b in est.seq || {}) if (propio(est.seq, b) && !RESERVADO.has(b)) r.seq[b] = await descifrarRegistro(ll, b, est.seq[b] || {}, pausa);
    avisarAlteradas();
    return r;
  }
  /** La foto de una versión: bloque → campo → valor, y "_seq:bloque" → registro. */
  async function descifrarFoto(ll, foto) {
    const r = {}, pausa = turnos();
    for (const b in foto || {}) {
      if (!propio(foto, b) || RESERVADO.has(b)) continue;
      r[b] = b.startsWith("_seq:") ? await descifrarRegistro(ll, b.slice(5), foto[b] || {}, pausa) : await descifrarCampos(ll, b, foto[b]);
      await pausa();
    }
    return r;
  }
  let avisado = 0;
  function avisarAlteradas() {
    if (!alteradas) return;
    console.error("NOM: partes de este documento no pasaron la comprobación", alteradas);
    if (Date.now() - avisado > 60000 && NOM.aviso) {
      avisado = Date.now();
      NOM.aviso("Partes de este documento cambiaron fuera de los equipos del espacio, así que no se muestran. Revisa el historial de versiones y avisa a quien administra este NOM.", { tipo: "error", ms: 12000 });
    }
    alteradas = 0;
  }

  // ------------------------------------------------------------ la identidad de la cuenta
  const claveVault = (k) => api().clave("e2e." + k);
  const recordar = (k, v) => NOM.guardar(claveVault(k), v);
  const recordado = (k) => NOM.leer(claveVault(k), null);
  const P384 = { name: "ECDH", namedCurve: "P-384" }, FIRMA = { name: "ECDSA", namedCurve: "P-384" }, SHA384 = { name: "ECDSA", hash: "SHA-384" };
  const textoPublica = (uid, p) => ["nom/identidad/2", uid, p.ec, p.pq, p.fi].join("|");

  /** deAntes: la llave privada P-256 de la cuenta (JWK en texto), para seguir abriendo lo que se envolvió con ella. */
  async function identidadNueva(uid, deAntes) {
    const ec = await crypto.subtle.generateKey(P384, true, ["deriveBits"]), fi = await crypto.subtle.generateKey(FIRMA, true, ["sign", "verify"]);
    const semilla = C().azar(64), crudo = async (k) => b64(new Uint8Array(await crypto.subtle.exportKey("raw", k)));
    const pub = { v: 2, ec: await crudo(ec.publicKey), pq: b64(NOM.pq.mlkem1024.parDeLlaves(semilla).publica), fi: await crudo(fi.publicKey) };
    pub.s = b64(new Uint8Array(await crypto.subtle.sign(SHA384, fi.privateKey, C().bytes(textoPublica(uid, pub)))));
    const priv = async (k) => b64(new Uint8Array(await crypto.subtle.exportKey("pkcs8", k)));
    return { v: 2, uid, ec: await priv(ec.privateKey), fi: await priv(fi.privateKey), pq: b64(semilla), antes: deAntes || null, pub };
  }
  const identidad = () => { const i = recordado("identidad"); return i && i.v === 2 && i.pub ? i : null; };
  const CTX_ID = (uso) => "nom/identidad/2|" + uso;
  async function envolverIdentidad(id, envoltura, uso) {
    const s = await C().cifrar(envoltura, C().bytes(JSON.stringify(id)), C().algPreferido(), CTX_ID(uso));
    return JSON.stringify({ v: 2, alg: s.alg, iv: b64(s.iv), ct: b64(s.ct) });
  }
  async function abrirIdentidad(texto, envoltura, uso) {
    const o = JSON.parse(texto);
    if (o.v !== 2) return null;
    const id = JSON.parse(C().texto(await C().descifrar(envoltura, { alg: o.alg, iv: deB64(o.iv), ct: deB64(o.ct) }, CTX_ID(uso))));
    return id && id.v === 2 && id.pub ? id : null;
  }
  /** Las llaves de antes iban envueltas con un PBKDF2 de la contraseña (o del código): se abren una última vez. */
  async function abrirDeAntes(secreto, texto) {
    const o = JSON.parse(texto);
    if (o.v === 2) return null;
    const k = await C().llaveDeContrasena(secreto, deB64(o.sal), o.alg);
    return C().texto(await C().descifrar(k, { alg: o.alg, iv: deB64(o.iv), ct: deB64(o.ct) }));
  }
  function fijarIdentidad(id) { recordar("identidad", id); NOM.quitar(claveVault("privada")); NOM.quitar(claveVault("publica")); }

  /**
   * Al entrar: la identidad de la cuenta queda en la bóveda de este equipo. Se crea la primera vez; la de antes (P-256) se
   * cambia por una nueva que la lleva dentro. claves: lo que salió de la contraseña (claves.js); deCodigo: lo del código
   * de recuperación, si se acaba de generar.
   */
  async function prepararCuenta(contrasena, claves, deCodigo) {
    const u = api().usuario();
    if (!api().token() || !u || NOM.sinContrasena(u)) return false;
    let ll;
    try { ll = await api().get("/api/cuentas/llaves", undefined, { ms: 10000, sin401: true }); } catch (e) { return false; }
    let id = null, antes = null;
    if (ll.privadaContrasena) {
      try { id = await abrirIdentidad(ll.privadaContrasena, claves.envoltura, "contrasena"); } catch (e) { console.warn("La identidad guardada no abre con esta contraseña", e); }
      if (!id) { try { antes = await abrirDeAntes(contrasena, ll.privadaContrasena); } catch (e) { /* no era de esta contraseña */ } }
    }
    const enEquipo = identidad();
    if (!id && enEquipo && enEquipo.uid === u.id) id = enEquipo;
    if (!antes) antes = recordado("privada");
    let nueva = false;
    if (!id) { if (!hayWebCrypto()) return false; id = await identidadNueva(u.id, antes); nueva = true; }
    const publica = JSON.stringify(id.pub);
    // El servidor tiene que repartir MI llave pública, no otra; y la privada, envuelta con la contraseña de hoy.
    if (nueva || ll.publica !== publica || (id === enEquipo && ll.privadaContrasena) || (deCodigo && hayWebCrypto())) {
      await api().put("/api/cuentas/llaves", { actual: claves.acceso, publica, privadaContrasena: await envolverIdentidad(id, claves.envoltura, "contrasena"),
        privadaRecuperacion: deCodigo ? await envolverIdentidad(id, deCodigo.envoltura, "recuperacion") : null });
    }
    fijarIdentidad(id);
    return true;
  }
  /** Un alias no tiene contraseña: su identidad vive solo en la bóveda de este equipo y el servidor guarda la parte pública. */
  async function prepararAlias() {
    const u = api().usuario();
    if (!api().token() || !u || !NOM.sinContrasena(u) || !hayWebCrypto()) return false;
    let id = identidad();
    if (!id || id.uid !== u.id) { id = await identidadNueva(u.id, null); fijarIdentidad(id); }
    try { await api().put("/api/cuentas/llaves", { publica: JSON.stringify(id.pub) }); } catch (e) { return false; }
    return true;
  }
  /** Al cambiar la contraseña: la identidad envuelta con la nueva, para mandarla en la misma petición. null si no hay. */
  async function llavesPara(claves, deCodigo, id) {
    id = id || identidad();
    if (!id) return null;
    return { publica: JSON.stringify(id.pub), privadaContrasena: claves ? await envolverIdentidad(id, claves.envoltura, "contrasena") : null,
      privadaRecuperacion: deCodigo ? await envolverIdentidad(id, deCodigo.envoltura, "recuperacion") : null };
  }
  /** Con el código de recuperación (r: lo que dio /recuperar/abrir): la identidad, o null si ese código no la abre. */
  async function identidadDeRecuperacion(r, codigo, deCodigo) {
    if (!r || !r.privadaRecuperacion) return null;
    try { const id = deCodigo && (await abrirIdentidad(r.privadaRecuperacion, deCodigo.envoltura, "recuperacion")); if (id) return id; } catch (e) { console.warn(e); }
    try { const antes = await abrirDeAntes(NOM.claves.codigoLimpio(codigo), r.privadaRecuperacion); return antes && hayWebCrypto() ? identidadNueva(r.id, antes) : null; } catch (e) { return null; }
  }

  // ------------------------------------------------------------ de quién es cada llave pública
  /** Revisa una llave pública: formato, largo y que la firmó su propia identidad para esa cuenta. null si no sirve. */
  const revisadas = new Map();
  async function leerPublica(uid, texto) {
    if (typeof texto !== "string" || texto.length > 6000) return null;
    const cl = uid + "|" + texto;
    if (revisadas.has(cl)) return revisadas.get(cl);
    let r = null;
    try {
      const p = JSON.parse(texto);
      if (p.v === 2 && deB64(p.ec).length === 97 && deB64(p.fi).length === 97 && NOM.pq.mlkem1024.publicaValida(deB64(p.pq))) {
        const fi = await crypto.subtle.importKey("raw", deB64(p.fi), FIRMA, false, ["verify"]);
        if (await crypto.subtle.verify(SHA384, fi, deB64(p.s), C().bytes(textoPublica(uid, p)))) r = { uid, p, fi, huella: C().sha256(C().bytes("nom/huella/2|" + textoPublica(uid, p))) };
      }
    } catch (e) { r = null; }
    if (revisadas.size > 500) revisadas.clear();
    revisadas.set(cl, r);
    return r;
  }
  /**
   * Se recuerda la llave de cada persona la primera vez que se ve. Si después llega otra, puede ser que la persona creó una
   * nueva o que el servidor la cambió para leer el espacio: no se usa hasta que alguien lo confirme con su código.
   */
  async function confiable(uid, texto) {
    const l = await leerPublica(uid, texto);
    if (!l) return null;
    const g = recordado("pin." + uid), h = b64(l.huella);
    if (g && g.h !== h) { if (g.otra !== h) recordar("pin." + uid, Object.assign({}, g, { otra: h })); return null; }
    if (!g) recordar("pin." + uid, { h, t: Date.now() });
    return l;
  }
  /** El estado de la llave de alguien, para mostrarlo: { estado: "comprobada" | "vista" | "cambio" | "sin", codigo }. */
  async function verificacion(uid, publicaTexto) {
    const yo = identidad(), l = await leerPublica(uid, publicaTexto);
    if (!yo || !l) return { estado: "sin", codigo: "" };
    const mia = await leerPublica(yo.uid, JSON.stringify(yo.pub));
    if (!mia) return { estado: "sin", codigo: "" };
    const g = recordado("pin." + uid), h = b64(l.huella);
    // El mismo código en los dos equipos: las dos huellas en orden. 60 dígitos, como se leen por teléfono.
    const [a, z] = mia.uid < uid ? [mia.huella, l.huella] : [l.huella, mia.huella];
    const d = C().hkdf(unir(a, z), "nom/codigo/2", "", 60);
    let codigo = "";
    for (let i = 0; i < 12; i++) { let v = 0; for (let j = 0; j < 5; j++) v = (v * 256 + d[5 * i + j]) % 100000; codigo += (i ? " " : "") + String(v).padStart(5, "0"); }
    return { estado: g && g.h !== h ? "cambio" : g && g.ok ? "comprobada" : "vista", codigo, huella: h };
  }
  /** La persona comparó los códigos y son iguales: esta es la llave buena. */
  function marcarComprobada(uid, huella) { recordar("pin." + uid, { h: huella, ok: true, t: Date.now() }); }

  // ------------------------------------------------------------ envolver una llave para alguien (híbrido)
  const infoEnvoltura = (uid, p, e, c) => C().sha256(C().bytes(["nom/envoltura/2", uid, p.ec, p.pq, e, c].join("|")));
  const llaveEnvoltura = (kem, dh, info) => C().hkdf(unir(kem, dh), info, "nom/envoltura/2");
  const textoEntrega = (esp, v, para, k) => C().bytes(["nom/entrega/2", esp, v, para, huellaLlave(k)].join("|"));
  const firmarCon = async (yo, datos) => b64(new Uint8Array(await crypto.subtle.sign(SHA384, await crypto.subtle.importKey("pkcs8", deB64(yo.fi), FIRMA, false, ["sign"]), datos)));
  const firmaBuena = async (l, firma, datos) => { try { return !!l && (await crypto.subtle.verify(SHA384, l.fi, deB64(firma), datos)); } catch (e) { return false; } };
  /**
   * La llave k de la época v del espacio esp ("" = uno que se está creando), para la cuenta l. Solo se abre con las DOS
   * llaves privadas de esa cuenta: la de ML-KEM-1024 y la de P-384. Dentro va la firma de quien la da.
   */
  async function envolverPara(l, esp, v, k) {
    const yo = identidad();
    if (!hayWebCrypto() || !yo) throw new Error("Para dar llaves hace falta una conexión segura (https) o la app, y entrar con tu contraseña");
    const datos = { v, k: b64(k), esp, de: yo.uid, f: await firmarCon(yo, textoEntrega(esp, v, l.uid, k)) };
    const eph = await crypto.subtle.generateKey(P384, false, ["deriveBits"]), suya = await crypto.subtle.importKey("raw", deB64(l.p.ec), P384, false, []);
    const dh = new Uint8Array(await crypto.subtle.deriveBits({ name: "ECDH", public: suya }, eph.privateKey, 384));
    const kem = NOM.pq.mlkem1024.encapsular(deB64(l.p.pq));
    const e = b64(new Uint8Array(await crypto.subtle.exportKey("raw", eph.publicKey))), c = b64(kem.ct);
    const s = await C().cifrar(llaveEnvoltura(kem.secreto, dh, infoEnvoltura(l.uid, l.p, e, c)), C().bytes(JSON.stringify(datos)), C().algPreferido(), "nom/envoltura/2");
    return JSON.stringify({ v: 2, e, c, alg: s.alg, iv: b64(s.iv), ct: b64(s.ct) });
  }
  /** { v: época, k: llave } o null. Las de antes (P-256) traen la llave sola, de la época 1. */
  async function abrirEnvuelta(texto) {
    const id = identidad();
    if (!hayWebCrypto()) return null;
    const o = JSON.parse(texto);
    if (o.v !== 2) {
      const antes = (id && id.antes) || recordado("privada");
      if (!antes) return null;
      const curva = { name: "ECDH", namedCurve: "P-256" };
      const priv = await crypto.subtle.importKey("jwk", JSON.parse(antes), curva, false, ["deriveBits"]), pub = await crypto.subtle.importKey("jwk", o.epk, curva, false, []);
      const bits = new Uint8Array(await crypto.subtle.deriveBits({ name: "ECDH", public: pub }, priv, 256));
      // "nom-colab" (el nombre de antes) se queda así a propósito: con otro texto no se abrirían esos espacios.
      const b = deB64(o.s.slice(PREFIJO.length)), n = b[0] === 1 ? 12 : 16;
      return { v: 1, k: await C().descifrar(C().sha256(unir(bits, C().bytes("nom-colab/e2e/envoltura"))), { alg: b[0] === 1 ? "gcm" : "ctr", iv: b.subarray(1, 1 + n), ct: b.subarray(1 + n) }) };
    }
    if (!id) return null;
    const priv = await crypto.subtle.importKey("pkcs8", deB64(id.ec), P384, false, ["deriveBits"]), pub = await crypto.subtle.importKey("raw", deB64(o.e), P384, false, []);
    const dh = new Uint8Array(await crypto.subtle.deriveBits({ name: "ECDH", public: pub }, priv, 384));
    const kem = NOM.pq.mlkem1024.desencapsular(NOM.pq.mlkem1024.parDeLlaves(deB64(id.pq)).privada, deB64(o.c));
    const d = JSON.parse(C().texto(await C().descifrar(llaveEnvoltura(kem, dh, infoEnvoltura(id.uid, id.pub, o.e, o.c)), { alg: o.alg, iv: deB64(o.iv), ct: deB64(o.ct) }, "nom/envoltura/2")));
    return { v: d.v, k: deB64(d.k), esp: d.esp, de: d.de, f: d.f };
  }
  /** ¿Quién dio esta llave es quien dice (un miembro de ahora, con la llave que ya se le conocía)? Las de antes no traen firma. */
  async function entregaBuena(espacioId, w, l) {
    if (w.de === undefined) return w.v === 1;
    const yo = identidad();
    if (w.esp !== espacioId && !(w.esp === "" && w.de === yo.uid)) return false;
    const m = w.de === yo.uid ? { id: yo.uid, publica: JSON.stringify(yo.pub) } : (l.miembros || []).find((x) => x.id === w.de);
    const de = m && (m.id === yo.uid ? await leerPublica(yo.uid, m.publica) : await confiable(m.id, m.publica));
    return firmaBuena(de, w.f, textoEntrega(w.esp, w.v, yo.uid, w.k));
  }

  // ------------------------------------------------------------ llaves de espacios y documentos
  const memEsp = new Map(), memDoc = new Map(), espCifrado = new Map(), docDe = new Map();
  function limpiar() {
    problemas.clear(); memEsp.clear(); memDoc.clear(); espCifrado.clear(); docDe.clear(); hashNodo.clear(); revisadas.clear();
    try {
      for (let i = sessionStorage.length - 1; i >= 0; i--) {
        const k = sessionStorage.key(i);
        if (k && k.startsWith("nom.e2e.inv.")) sessionStorage.removeItem(k);
      }
    } catch (e) { /* sin almacenamiento */ }
  }
  const rutaLlaves = (id) => `/api/espacios/${encodeURIComponent(id)}/llaves`;
  const pedirLlaves = (id) => api().get(rutaLlaves(id), undefined, { ms: 10000, sin401: true, crudo: true });
  /** El llavero es siempre el MISMO objeto: los documentos abiertos ven las épocas nuevas sin volver a abrirse. */
  function guardarLlavero(espacioId, ll) {
    const ya = memEsp.get(espacioId);
    if (ya && ya !== ll) { ll.porEpoca.forEach((k, ep) => ya.porEpoca.set(ep, k)); ya.base = ll.base || ya.base; ll = ya; }
    memEsp.set(espacioId, ll);
    recordar("esp." + espacioId, ll.json());
    espCifrado.set(espacioId, true);
    return ll;
  }
  const ctxAnterior = (v) => "anterior|" + v;
  const huellaLlave = (k) => b64(C().sha256(unir(C().bytes("nom/llave/2|"), k)));
  const textoRotacion = (esp, v, nueva, anterior) => C().bytes(["nom/rotacion/2", esp, v, huellaLlave(nueva), huellaLlave(anterior)].join("|"));
  /** Con la llave de una época se abren las anteriores: cada una viene envuelta con la siguiente. */
  async function bajarCadena(v, k, cadena, hasta) {
    const m = { [v]: k };
    for (let j = v; j > Math.max(1, hasta || 1); j--) {
      const it = (cadena || []).find((x) => x && x.v === j);
      if (!it) break;
      const t = await descifrarValor(new LlaveEspacio({ [j]: m[j] }), ctxAnterior(j), it.ant), ant = typeof t === "string" ? deB64(t) : null;
      if (!esLlave(ant)) break;
      m[j - 1] = ant;
    }
    return m;
  }
  /** ¿Esta llave es la del espacio? Se comprueba abriendo con ella su nombre cifrado. */
  const abreNombre = async (ll, nombre) => { try { return cifrado(nombre) && typeof (await descifrarValor(ll, "esp|nombre", nombre)) === "string"; } catch (e) { return false; } };

  /**
   * Las llaves que da el servidor (l: GET …/llaves), revisadas antes de usarlas. Quien ya tiene el llavero solo acepta una
   * época nueva si con ella se abre la que ya tenía y si la firmó la identidad conocida del propietario: ni el servidor
   * solo, ni con ayuda de alguien que salió, puede meter una llave suya.
   */
  async function aceptarLlaves(espacioId, l, tengo) {
    if (!l || !l.mia) return tengo || null;
    let w = null;
    try { w = await abrirEnvuelta(l.mia); } catch (e) { console.warn(e); }
    if (!w || !esLlave(w.k) || !(w.v >= 1 && w.v < 65536)) return tengo || null;
    const act = tengo ? tengo.actual : 0;
    if (tengo && w.v <= act) return tengo;
    if (!(await entregaBuena(espacioId, w, l))) { console.warn("No se pudo comprobar quién dio la llave del espacio"); problemas.set(espacioId, "entrega"); return tengo || null; }
    const m = await bajarCadena(w.v, w.k, l.cadena, act), nuevo = new LlaveEspacio(m);
    if (tengo) {
      // (la firma de la última alcanza: con ella se abren las de en medio hasta llegar a la que este equipo tiene)
      if (!m[act] || !m[w.v - 1] || !C().iguales(m[act], tengo.llave(act))) { console.warn("La llave nueva no continúa la que este equipo ya tenía"); problemas.set(espacioId, "cadena"); return tengo; }
      const yo = identidad(), du = l.propietario && (l.propietario.id === yo.uid ? await leerPublica(yo.uid, JSON.stringify(yo.pub)) : await confiable(l.propietario.id, l.propietario.publica));
      if (!(await firmaBuena(du, (l.cadena.find((x) => x.v === w.v) || {}).firma, textoRotacion(espacioId, w.v, m[w.v], m[w.v - 1])))) { console.warn("La llave nueva del espacio no está firmada por su propietario"); problemas.set(espacioId, "firma"); return tengo; }
    } else if (!(await abreNombre(nuevo, l.nombre))) return null;
    problemas.delete(espacioId);
    return guardarLlavero(espacioId, nuevo);
  }
  const problemas = new Map();
  /** Vuelve a pedir las llaves (llegó algo de una época que este equipo no tiene, o el servidor avisó que cambió). */
  const pidiendo = new Map();
  function actualizarLlavero(espacioId) {
    if (pidiendo.has(espacioId)) return pidiendo.get(espacioId);
    const p = (async () => { const tengo = await llaveEspacio(espacioId); return aceptarLlaves(espacioId, await pedirLlaves(espacioId), tengo); })().finally(() => pidiendo.delete(espacioId));
    pidiendo.set(espacioId, p);
    return p;
  }

  /** El llavero de un espacio cifrado (o null si este equipo no lo tiene). esp: { id, e2e, epoca } si ya se sabe. */
  async function llaveEspacio(espacioId, esp) {
    let ll = memEsp.get(espacioId);
    if (!ll) {
      const g = recordado("esp." + espacioId);
      if (g) { try { ll = LlaveEspacio.deJson(g); if (ll.actual) { memEsp.set(espacioId, ll); espCifrado.set(espacioId, true); } else ll = null; } catch (e) { ll = null; } }
    }
    if (ll && !(esp && esp.epoca > ll.actual)) return ll;
    if (!ll && esp && !esp.e2e) return null;
    let l;
    try { l = await pedirLlaves(espacioId); } catch (e) { return ll || null; }
    espCifrado.set(espacioId, !!l.e2e);
    const r = await aceptarLlaves(espacioId, l, ll);
    if (!r && l.mia && identidad() && hayWebCrypto() && !problemas.has(espacioId)) {
      // Una llave guardada que no abre, o que no es la de este espacio, se quita para que otro miembro vuelva a dar la buena.
      console.warn("La llave guardada no es la de este espacio");
      api().put(rutaLlaves(espacioId), { llave: "" }).catch(() => {});
    }
    return r;
  }
  function fijarLlaveDoc(docId, ll, espacioId) {
    memDoc.set(docId, ll);
    if (espacioId) docDe.set(docId, espacioId);
    recordar("doc." + docId, { b: b64(ll.raiz), e: espacioId || null, a: ll.base ? 1 : 0 });
    return ll;
  }
  async function abrirLlaveDoc(ke, texto) {
    const b = deB64(String(texto).slice(PREFIJO.length)), base = deB64(C().texto(await descifrarCrudo(ke, "doc|llave", b)));
    if (!esLlave(base)) throw new Error("La llave del documento no es válida");
    return new LlaveDoc(base, ke, null, b[0] < 3);
  }
  async function llaveDoc(docId, meta) {
    if (memDoc.has(docId)) {
      const ll = memDoc.get(docId);
      if (meta && meta.espacioId && meta.espacio && meta.espacio.epoca > ll.actual) await llaveEspacio(meta.espacioId, meta.espacio);
      return ll;
    }
    const g = recordado("doc." + docId);
    let espId = (g && g.e) || (meta && meta.espacioId);
    if (g && !espId) {
      // (guardada por una versión anterior, sin decir de qué espacio es)
      try { const r = await api().get(`/api/documentos/${encodeURIComponent(docId)}`, undefined, { crudo: true, sin401: true, ms: 15000 }); espId = r.espacio && r.espacio.id; } catch (e) { return null; }
    }
    if (!espId || (!g && !(meta && meta.llave))) return null;
    const ke = await llaveEspacio(espId, meta && meta.espacio);
    if (!ke) return null;
    try { return fijarLlaveDoc(docId, g ? new LlaveDoc(deB64(g.b || g), ke, null, typeof g === "string" || !!g.a) : await abrirLlaveDoc(ke, meta.llave), espId); } catch (e) { return null; }
  }
  /** La llave de un documento que todavía no existe (sus imágenes se cifran antes de crearlo). */
  async function nuevaLlaveDoc(espacioId) { const ke = await llaveEspacio(espacioId); if (!ke) throw sinLlave(); return new LlaveDoc(C().azar(32), ke); }
  const sinLlave = () => Object.assign(new Error("Este espacio está cifrado de extremo a extremo y este equipo todavía no tiene su llave. Ábrelo con el código o el QR de invitación, o pide a alguien del espacio que lo abra."), { estado: 0, sinLlave: true });
  /** Si falta la llave de una época, se pide y se intenta otra vez (alguien salió del espacio y la llave cambió). */
  async function conEpoca(espacioId, fn) {
    try { return await fn(); }
    catch (e) {
      if (!e || !e.faltaEpoca || !espacioId) throw e;
      try { await actualizarLlavero(espacioId); } catch (x) { /* sin red */ }
      try { return await fn(); } catch (x) { if (x && x.faltaEpoca) throw sinLlave(); throw x; }
    }
  }

  /** Para mostrar un nombre: descifrado, o «Documento cifrado» si este equipo no tiene la llave. */
  async function nombreDoc(d, ke) {
    if (!d || !cifrado(d.nombre)) return d && d.nombre;
    try {
      let k = memDoc.get(d.id) || (recordado("doc." + d.id) ? await llaveDoc(d.id) : null);
      if (!k && d.llave && ke) k = fijarLlaveDoc(d.id, await abrirLlaveDoc(ke, d.llave), d.espacioId || (memEspId(ke)));
      if (k) { const v = await conEpoca(docDe.get(d.id), () => descifrarValor(k, CTX_NOMBRE, d.nombre)); if (typeof v === "string") return v; }
    } catch (e) { /* sin llave */ }
    return "Documento cifrado";
  }
  const memEspId = (ke) => { for (const [id, x] of memEsp) if (x === ke) return id; return null; };
  async function nombreEspacio(e) {
    if (!e || !cifrado(e.nombre)) return e && e.nombre;
    try {
      const k = await llaveEspacio(e.id, e);
      if (k) { const v = await conEpoca(e.id, () => descifrarValor(k, "esp|nombre", e.nombre)); if (typeof v === "string") return v; }
    } catch (x) { /* sin llave */ }
    return "Espacio cifrado";
  }

  /** Quien tiene la llave se la da (envuelta) a los miembros que todavía no la tienen. Devuelve a quiénes no se pudo. */
  async function repartir(espacioId) {
    const ll = await llaveEspacio(espacioId);
    const r = { dadas: 0, cambio: [], sin: [] };
    if (!ll || !hayWebCrypto()) return r;
    let l;
    try { l = await pedirLlaves(espacioId); } catch (e) { return r; }
    if (l.epoca > ll.actual) { await aceptarLlaves(espacioId, l, ll); if (l.epoca > ll.actual) return r; }
    const yo = identidad(), uid = (api().usuario() || {}).id, v = ll.actual, k = ll.llave(v);
    if (!yo || yo.uid !== uid) return r;
    for (const x of l.faltan || []) {
      if (x.id === uid) continue;
      const p = await confiable(x.id, x.publica);
      if (!p) { ((await leerPublica(x.id, x.publica)) ? r.cambio : r.sin).push(x); continue; }
      try { await api().put(rutaLlaves(espacioId), { usuario: x.id, llave: await envolverPara(p, espacioId, v, k), epoca: v }); r.dadas++; } catch (e) { console.warn(e); }
    }
    // La mía: si falta, o la que está guardada no es la buena (se la puso otro), se pone la que tengo.
    let mia = null;
    if (l.mia) try { mia = await abrirEnvuelta(l.mia); } catch (e) { mia = null; }
    if (!mia || mia.v !== v || !C().iguales(mia.k, k) || !(await entregaBuena(espacioId, mia, l))) {
      const p = await leerPublica(yo.uid, JSON.stringify(yo.pub));
      if (p) try { await api().put(rutaLlaves(espacioId), { llave: await envolverPara(p, espacioId, v, k), epoca: v }); } catch (e) { /* luego */ }
    }
    return r;
  }

  /**
   * El propietario cambia la llave del espacio (salió alguien, o las llaves son de la versión anterior). Lo que se escriba
   * desde ahora no lo lee quien salió; lo de antes sí pudo haberlo guardado. Los enlaces anteriores dejan de servir.
   */
  async function rotar(espacioId) {
    const yo = identidad(), ll = await llaveEspacio(espacioId);
    if (!yo || !ll || !hayWebCrypto()) throw new Error("Para cambiar la llave del espacio hace falta entrar con tu contraseña desde una conexión segura (https) o la app");
    const l = await pedirLlaves(espacioId);
    if (!l.e2e || !l.propietario || l.propietario.id !== yo.uid) throw new Error("Solo el propietario cambia la llave del espacio");
    if (l.epoca > ll.actual) await aceptarLlaves(espacioId, l, ll);
    if (l.epoca !== ll.actual) throw new Error("Este equipo no tiene la llave actual del espacio");
    const v = l.epoca + 1, k = C().azar(32), anterior = ll.llave(l.epoca);
    const nombre = await descifrarValor(ll, "esp|nombre", l.nombre);
    if (typeof nombre !== "string") throw new Error("No se pudo abrir el nombre del espacio con su llave");
    const sola = new LlaveEspacio({ [v]: k });
    const llaves = {};
    for (const x of l.miembros || []) {
      const p = x.id === yo.uid ? await leerPublica(yo.uid, JSON.stringify(yo.pub)) : await confiable(x.id, x.publica);
      if (p) llaves[x.id] = await envolverPara(p, espacioId, v, k);
    }
    await api().put(rutaLlaves(espacioId) + "/rotar", { epoca: v, nombre: await cifrarValor(sola, "esp|nombre", nombre), llaves,
      anterior: await cifrarValor(sola, ctxAnterior(v), b64(anterior)),
      firma: await firmarCon(yo, textoRotacion(espacioId, v, k, anterior)) }, { crudo: true });
    guardarLlavero(espacioId, sola);
    return { epoca: v, sin: (l.miembros || []).filter((x) => !llaves[x.id]) };
  }

  /**
   * Al abrir un espacio cifrado: dar la llave a quien le falte y, si es el propietario, cambiarla cuando toca (salió
   * alguien; o es de la versión anterior y ya todos tienen su identidad nueva). Devuelve lo que hay que decirle.
   */
  const manteniendo = new Set();
  async function mantener(espacioId) {
    if (manteniendo.has(espacioId) || !hayWebCrypto()) return null;
    manteniendo.add(espacioId);
    try {
      if (NOM.sinContrasena(api().usuario())) await prepararAlias().catch(() => {});
      const l = await pedirLlaves(espacioId), r = {};
      if (l.rotar || (l.deAntes && (l.miembros || []).length && (await Promise.all(l.miembros.map((x) => leerPublica(x.id, x.publica)))).every(Boolean))) {
        try { await rotar(espacioId); r.rotada = true; } catch (e) { console.warn(e); }
      }
      return Object.assign(r, await repartir(espacioId));
    } catch (e) { return null; } finally { manteniendo.delete(espacioId); }
  }

  // ------------------------------------------------------------ invitaciones: la llave en el #
  /** La parte de la dirección de invitación que lleva la llave y la huella de la identidad del propietario, o "". */
  async function fragmento(espacioId) {
    const ll = await llaveEspacio(espacioId);
    if (!ll) return "";
    let h = "";
    try { const l = await pedirLlaves(espacioId), p = l.propietario && (await confiable(l.propietario.id, l.propietario.publica)); if (p) h = "." + b64(p.huella.subarray(0, 16)); } catch (e) { /* sin red: va sin huella */ }
    return "#k=s2." + ll.actual + "." + b64(ll.llave(ll.actual)) + h;
  }
  function leerFragmento(t) {
    const p = String(t || "").split(".");
    try {
      const k = deB64(p[0] === "s2" ? p[2] : t), v = p[0] === "s2" ? +p[1] : 1;
      return esLlave(k) && v >= 1 && v < 65536 ? { v, k, huella: p[0] === "s2" && p[3] ? p[3] : null } : null;
    } catch (e) { return null; }
  }
  /** Al abrir un código con su llave (#k=…), se guarda hasta entrar al espacio. */
  function recordarInvitacion(codigo, k) { try { sessionStorage.setItem("nom.e2e.inv." + codigo, k); } catch (e) { /* sin almacenamiento */ } }
  function invitacion(codigo) { try { return sessionStorage.getItem("nom.e2e.inv." + codigo); } catch (e) { return null; } }
  /** Ya dentro del espacio: la llave que trajo el código se guarda en la bóveda (y en el servidor, envuelta). */
  async function alEntrar(codigo, espacioId) {
    if (NOM.sinContrasena(api().usuario())) await prepararAlias().catch(() => {});
    const t = invitacion(codigo);
    if (!t) return;
    let l = null;
    try { l = await pedirLlaves(espacioId); } catch (e) { return; /* sin red: se queda para el siguiente intento */ }
    try { sessionStorage.removeItem("nom.e2e.inv." + codigo); } catch (e) { /* nada */ }
    const i = leerFragmento(t);
    if (!i || memEsp.has(espacioId) || recordado("esp." + espacioId)) return;
    if (i.huella && l.propietario) {
      // El enlace dice de quién es el espacio: si el servidor da otra identidad, no es la de quien invitó.
      const p = await leerPublica(l.propietario.id, l.propietario.publica);
      if (p && b64(p.huella.subarray(0, 16)) !== i.huella) { NOM.aviso("La llave de quien creó el espacio no es la que dice el enlace, así que no se usó. Pide un enlace nuevo y, si se repite, avisa a quien administra este NOM.", { tipo: "error", ms: 12000 }); return; }
      if (p) marcarComprobada(p.uid, b64(p.huella));
    }
    const ll = new LlaveEspacio(await bajarCadena(i.v, i.k, l.cadena));
    // La llave del enlace la escribió quien invitó: se usa solo si abre el nombre de este espacio.
    if (!(await abreNombre(ll, l.nombre))) { console.warn("La llave del enlace no abre este espacio"); return; }
    guardarLlavero(espacioId, ll);
    repartir(espacioId).catch(() => {});
  }

  // ------------------------------------------------------------ el borde de la API
  const docDeRuta = (r) => (r.match(/^\/api\/documentos\/([^/?]+)/) || [])[1];
  const espDeRuta = (r) => (r.match(/^\/api\/espacios\/([^/?]+)/) || [])[1];
  const espacioCifrado = (id) => espCifrado.get(id) === true || memEsp.has(id) || !!recordado("esp." + id) || !!((NOM.app && NOM.app.espacios) || []).find((e) => e.id === id && e.e2e);
  const autor = () => (api().usuario() || {}).id || "";

  async function alEnviar(metodo, ruta, cuerpo) {
    if (!cuerpo || typeof cuerpo !== "object") return cuerpo;
    let m;
    if (metodo === "POST" && ruta === "/api/espacios" && cuerpo.e2e) {
      const yo = identidad();
      if (!hayWebCrypto() || !yo) throw new Error("Para crear un espacio cifrado de extremo a extremo hace falta la app o una conexión segura (https), y entrar con tu contraseña.");
      const k = C().azar(32), ll = new LlaveEspacio({ 1: k });
      return Object.assign({}, cuerpo, { nombre: await cifrarValor(ll, "esp|nombre", cuerpo.nombre),
        llave: await envolverPara(await leerPublica(yo.uid, JSON.stringify(yo.pub)), "", 1, k), _llave: ll });
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/]+)$/)) && metodo === "PUT" && cuerpo.nombre && espacioCifrado(m[1])) {
      const ll = await llaveEspacio(m[1]);
      if (!ll) throw sinLlave();
      return Object.assign({}, cuerpo, { nombre: await cifrarValor(ll, "esp|nombre", cuerpo.nombre) });
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/]+)\/documentos$/)) && metodo === "POST" && espacioCifrado(m[1])) {
      const ke = await llaveEspacio(m[1]);
      if (!ke) throw sinLlave();
      // (la llave del documento puede venir ya hecha: los binarios del almacén se cifran con ella antes de crearlo)
      const kd = cuerpo._llaveDoc instanceof LlaveDoc ? cuerpo._llaveDoc : new LlaveDoc(C().azar(32), ke);
      return Object.assign({}, cuerpo, { nombre: await cifrarValor(kd, CTX_NOMBRE, cuerpo.nombre || "Documento sin título"), ops: await cifrarOps(kd, cuerpo.ops),
        llave: PREFIJO + b64(await cifrarCrudo(ke, "doc|llave", C().bytes(b64(kd.raiz)))), epoca: ke.actual, _llaveDoc: kd });
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/]+)\/chat$/)) && metodo === "POST" && espacioCifrado(m[1])) {
      const ll = await llaveEspacio(m[1]);
      if (!ll) throw sinLlave();
      // (con quién escribe en el contexto: el servidor no puede poner un mensaje a nombre de otra persona)
      const r = Object.assign({}, cuerpo, { epoca: ll.actual }), x = "chat|" + autor() + "|";
      if (r.texto) r.texto = await cifrarValor(ll, x + "texto", r.texto);
      if (r.adjunto) r.adjunto = Object.assign({}, r.adjunto, { datos: await cifrarValor(ll, x + "datos", r.adjunto.datos), nombre: await cifrarValor(ll, x + "nombre", r.adjunto.nombre || "") });
      return r;
    }
    const id = docDeRuta(ruta);
    if (!id) return cuerpo;
    let kd = await llaveDoc(id);
    if (!kd && !docDe.has(id) && /\/(ops|ramas)$/.test(ruta)) {
      // Cambios guardados de un documento que no se ha abierto en esta sesión: antes de mandarlos se averigua si es cifrado.
      let d = null;
      try { d = await api().get(`/api/documentos/${encodeURIComponent(id)}`, undefined, { crudo: true, sin401: true, ms: 15000 }); }
      catch (e) { if (!e.estado) throw Object.assign(new Error(e.message), { estado: 0 }); }   // (si ya no existe, que lo diga el servidor)
      if (d && d.espacio) {
        docDe.set(id, d.espacio.id); espCifrado.set(d.espacio.id, !!d.espacio.e2e);
        if (d.espacio.e2e) kd = await llaveDoc(id, Object.assign({}, d.documento, { espacioId: d.espacio.id, espacio: d.espacio }));
      }
    }
    if (!kd) {
      // Un documento que se sabe cifrado nunca sale en claro: sin su llave, se queda en este equipo.
      if (recordado("doc." + id) || (docDe.has(id) && espacioCifrado(docDe.get(id)))) throw sinLlave();
      return cuerpo;
    }
    const epoca = kd.actual;
    if (/\/ops$/.test(ruta)) return Object.assign({}, cuerpo, { ops: await cifrarOps(kd, cuerpo.ops), epoca });
    if (/\/ramas$/.test(ruta)) return Object.assign({}, cuerpo, { nombre: await cifrarValor(kd, CTX_NOMBRE, cuerpo.nombre || "Rama"), ops: await cifrarOps(kd, cuerpo.ops), propios: await cifrarOps(kd, cuerpo.propios), epoca });
    if (/\/nombre$/.test(ruta)) return Object.assign({}, cuerpo, { nombre: await cifrarValor(kd, CTX_NOMBRE, cuerpo.nombre) });
    if (/\/copia$/.test(ruta)) {
      const base = cuerpo.nombre || ("Copia de " + ((NOM.editorActual && NOM.editorActual.id === id && NOM.editorActual.doc && NOM.editorActual.doc.valor("_doc", "nombre")) || "documento"));
      return Object.assign({}, cuerpo, { nombre: await cifrarValor(kd, CTX_NOMBRE, base) });
    }
    return cuerpo;
  }

  /** El servidor dijo que la llave del espacio cambió: se pide la nueva. true = vale la pena repetir la petición. */
  async function alCambiarEpoca(ruta) {
    const id = espDeRuta(ruta) || docDe.get(docDeRuta(ruta)) || (recordado("doc." + docDeRuta(ruta)) || {}).e;
    if (!id) return false;
    const antes = ((await llaveEspacio(id)) || {}).actual || 0;
    try { return ((await actualizarLlavero(id)) || {}).actual > antes; } catch (e) { return false; }
  }

  async function alRecibir(metodo, ruta, datos, cuerpoEnviado) {
    let m;
    if (metodo === "POST" && ruta === "/api/espacios" && cuerpoEnviado && cuerpoEnviado._llave && datos && datos.id) {
      guardarLlavero(datos.id, cuerpoEnviado._llave);
      datos.nombre = await nombreEspacio(datos);
      return datos;
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/]+)\/documentos$/)) && metodo === "POST" && cuerpoEnviado && cuerpoEnviado._llaveDoc && datos && datos.id) {
      fijarLlaveDoc(datos.id, cuerpoEnviado._llaveDoc, m[1]);
      datos.nombre = await nombreDoc(datos);
      return datos;
    }
    if (metodo !== "GET") {
      if (datos && datos.id && cifrado(datos.nombre)) datos.nombre = /^\/api\/espacios\//.test(ruta) && !docDeRuta(ruta) ? await nombreEspacio(datos) : await nombreDoc(datos, datos.espacioId && (await llaveEspacio(datos.espacioId)));
      return datos;
    }
    if (ruta === "/api/espacios" && Array.isArray(datos)) {
      for (const e of datos) if (e.e2e) { espCifrado.set(e.id, true); e.nombre = await nombreEspacio(e); }
      return datos;
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/?]+)$/)) && datos && datos.id) {
      if (datos.e2e) {
        espCifrado.set(datos.id, true);
        const ke = await llaveEspacio(datos.id, datos);
        datos.nombre = await nombreEspacio(datos);
        for (const d of datos.lista || []) d.nombre = await nombreDoc(d, ke);
        datos.sinLlave = !ke || ke.actual < (datos.epoca || 1);
      }
      return datos;
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/?]+)\/(documentos|papelera)/)) && Array.isArray(datos) && espacioCifrado(m[1])) {
      const ke = await llaveEspacio(m[1]);
      for (const d of datos) d.nombre = await nombreDoc(d, ke);
      return datos;
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/?]+)\/buscar/)) && espacioCifrado(m[1])) return [];
    if ((m = ruta.match(/^\/api\/espacios\/([^/?]+)\/chat(\?|$)/)) && datos && datos.e2e) {
      const k = await llaveEspacio(m[1]);
      const abrir = (x, c, v) => conEpoca(m[1], () => descifrarValor(k, "chat|" + x.usuarioId + "|" + c, v)).catch(() => null);
      for (const x of datos.mensajes || []) {
        if (!k) { x.texto = x.texto ? "Mensaje cifrado" : ""; continue; }
        // (en un espacio cifrado nadie manda mensajes en claro: uno así lo puso el servidor)
        if (x.texto) { const t = cifrado(x.texto) ? await abrir(x, "texto", x.texto) : null; x.texto = typeof t === "string" ? t : "Este mensaje no se pudo comprobar"; }
        if (x.adjunto) { const t = cifrado(x.adjunto.nombre) ? await abrir(x, "nombre", x.adjunto.nombre) : null; x.adjunto.nombre = typeof t === "string" ? t : "archivo"; }
      }
      return datos;
    }
    if ((m = ruta.match(/^\/api\/espacios\/([^/?]+)\/chat\/[^/]+\/adjunto/)) && datos && espacioCifrado(m[1])) {
      const k = await llaveEspacio(m[1]), v = k && cifrado(datos.datos) ? await conEpoca(m[1], () => descifrarValor(k, "chat|" + datos.usuarioId + "|datos", datos.datos)) : null;
      if (typeof v !== "string") throw new Error("Este archivo no se pudo comprobar, así que no se abre");
      datos.datos = v;
      return datos;
    }
    const id = docDeRuta(ruta);
    if (id && /^\/api\/documentos\/[^/?]+$/.test(ruta) && datos && datos.documento) {
      const esp = datos.espacio || {};
      if (esp.id) docDe.set(id, esp.id);
      if (esp.e2e || (esp.id && espacioCifrado(esp.id))) {
        // (un espacio que este equipo conoce como cifrado se trata así aunque el servidor diga otra cosa)
        espCifrado.set(esp.id, true);
        const kd = await llaveDoc(id, { llave: datos.documento.llave, espacioId: esp.id, espacio: Object.assign({}, esp, { e2e: true }) });
        if (!kd) throw sinLlave();
        datos.estado = await conEpoca(esp.id, () => descifrarEstado(kd, datos.estado));
        datos.documento.nombre = await nombreDoc(datos.documento);
        esp.nombre = await nombreEspacio(esp);
        datos.e2e = true;
      }
      return datos;
    }
    if (id && /\/versiones\/\d+$/.test(ruta)) {
      const kd = await llaveDoc(id);
      return kd ? conEpoca(docDe.get(id), () => descifrarFoto(kd, datos)) : datos;
    }
    if (id && /\/ramas$/.test(ruta) && Array.isArray(datos)) {
      for (const x of datos) if (cifrado(x.nombre)) {
        // (una rama usa la llave del documento del que salió)
        if (!memDoc.has(x.id) && memDoc.has(id)) memDoc.set(x.id, memDoc.get(id));
        x.nombre = await nombreDoc({ id: x.id, nombre: x.nombre });
      }
      return datos;
    }
    if (id && /\/recibo/.test(ruta) && datos && datos.documento && cifrado(datos.documento.nombre)) {
      datos.documento = Object.assign({}, datos.documento, { nombreVisible: await nombreDoc({ id, nombre: datos.documento.nombre }) });
      return datos;
    }
    return datos;
  }

  /** Lo que llega en vivo (ops de otros): se descifra en orden. */
  async function descifrarEnVivo(docId, ops) {
    const k = await llaveDoc(docId);
    if (!k) throw sinLlave();
    const r = await conEpoca(docDe.get(docId), () => descifrarOps(k, ops));
    avisarAlteradas();
    return r;
  }
  const esCifrado = (docId) => memDoc.has(docId) || !!recordado("doc." + docId);
  /** La llave de un documento en texto (para el enlace para ver y la pantalla del proyector). */
  async function llaveDocTexto(docId) { const k = await llaveDoc(docId); return k ? k.texto() : ""; }
  /** Con la llave que trae una dirección (#…): para quien abre un enlace para ver o el proyector. */
  const llaveDeTexto = (t) => { try { return t ? LlaveDoc.deTexto(t) : null; } catch (e) { return null; } };
  const delEnlace = (t) => { const k = llaveDeTexto(t); if (!k) throw new Error("La llave de este enlace está incompleta: pide otra vez el enlace"); return k; };
  const estadoConLlave = async (t, est) => descifrarEstado(delEnlace(t), est).catch((e) => { throw e.faltaEpoca ? new Error("Este enlace es de antes de que cambiara la llave del espacio: pide uno nuevo") : e; });
  const opsConLlave = async (t, ops) => descifrarOps(delEnlace(t), ops);
  async function nombreConLlave(t, v) { if (!cifrado(v)) return v; try { return await descifrarValor(delEnlace(t), CTX_NOMBRE, v); } catch (e) { return null; } }
  /** El nombre de un espacio con lo que trae su invitación (#k=…). */
  async function nombreDeInvitacion(t, v) {
    if (!cifrado(v)) return v;
    const i = leerFragmento(t);
    try { return i ? await descifrarValor(new LlaveEspacio({ [i.v]: i.k }), "esp|nombre", v) : null; } catch (e) { return null; }
  }
  // Los bytes del almacén de binarios (imágenes, el Office original).
  const cifrarBinario = (ll, datos) => cifrarCrudo(ll, "binario", datos);
  const descifrarBinario = (ll, datos) => descifrarCrudo(ll, "binario", datos);

  NOM.e2e = {
    hayWebCrypto, cifrado, prepararCuenta, prepararAlias, llavesPara, identidadDeRecuperacion, llaveEspacio, llaveDoc, nuevaLlaveDoc, repartir, rotar, mantener, fragmento,
    recordarInvitacion, alEntrar, alEnviar, alRecibir, alCambiarEpoca, descifrarEnVivo, esCifrado, llaveDocTexto, llaveDeTexto, estadoConLlave, opsConLlave,
    nombreConLlave, nombreDeInvitacion, nombreDoc, nombreEspacio, espacioCifrado, limpiar, pedirLlaves, verificacion, marcarComprobada, actualizarLlavero,
    cifrarBinario, descifrarBinario, problema: (id) => problemas.get(id) || null,
    // para las pruebas
    _: { LlaveEspacio, LlaveDoc, letras, cifrarOps, descifrarOps, descifrarEstado, cifrarValor, descifrarValor, identidadNueva, fijarIdentidad, leerPublica, envolverPara, abrirEnvuelta, aceptarLlaves, b64, deB64 },
  };
})();
