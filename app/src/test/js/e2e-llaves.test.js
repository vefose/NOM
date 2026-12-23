// Pruebas del cifrado de extremo a extremo (e2e.js) contra un servidor de mentira que también ataca: identidades,
// entrega y cambio de llaves, contenido movido o alterado, lo borrado, los formatos de antes; y el reloj del CRDT.
// Uso: node app/src/test/js/e2e-llaves.test.js
const fs = require("fs"), path = require("path"), nodeCrypto = require("crypto");

const sesion = new Map();
global.window = { crypto: nodeCrypto.webcrypto, isSecureContext: true };
global.sessionStorage = {
  get length() { return sesion.size; },
  key: (i) => Array.from(sesion.keys())[i] ?? null,
  getItem: (k) => (sesion.has(k) ? sesion.get(k) : null),
  setItem: (k, v) => { sesion.set(String(k), String(v)); },
  removeItem: (k) => { sesion.delete(String(k)); },
};
// Un equipo por persona: su bóveda es aparte; el servidor es el mismo.
const bovedas = new Map();
let yo = "ana";
const alm = () => { if (!bovedas.has(yo)) bovedas.set(yo, new Map()); return bovedas.get(yo); };
const avisos = [];
let srv = null;
window.NOM = {
  leer: (k, def) => (alm().has(k) ? JSON.parse(alm().get(k)) : def),
  guardar: (k, v) => { alm().set(k, JSON.stringify(v)); },
  quitar: (k) => { alm().delete(k); },
  throttle: (fn) => fn, sinContrasena: () => false, esc: (s) => String(s || ""),
  aviso: (t) => { avisos.push(t); },
  api: {
    clave: (k) => yo + "." + k, token: () => "t", usuario: () => ({ id: yo, nombre: yo }), dispositivo: "d",
    get: (r) => srv("GET", r), put: (r, c) => srv("PUT", r, c), post: (r, c) => srv("POST", r, c),
    ErrorApi: class extends Error { constructor(estado) { super("API " + estado); this.estado = estado; } },
  },
};
const dirJs = process.env.NOM_JS_DIR || path.join(__dirname, "../../main/resources/static/js");
for (const archivo of ["cripto.js", "pq.js", "claves.js", "secuencia.js", "crdt.js", "e2e.js", "compresion.js", "origen.js", "formatos.js"]) eval(fs.readFileSync(path.join(dirJs, archivo), "utf8"));
const NOM = window.NOM, C = NOM.cripto, E = NOM.e2e, T = E._;
console.warn = () => {}; console.error = () => {};
let fallas = 0;
const prueba = (nombre, ok) => { console.log((ok ? "OK    " : "FALLA ") + nombre); if (!ok) fallas++; };
const iguales = (a, b) => a instanceof Uint8Array && b instanceof Uint8Array && a.length === b.length && a.every((x, i) => x === b[i]);
const unir = (...ps) => C.unir(...ps);
const copia = (x) => JSON.parse(JSON.stringify(x));
const falla = async (fn) => { try { await fn(); return false; } catch (e) { return true; }  };
/** Cambia de persona (otro equipo): la memoria de la página empieza vacía. */
const ser = (quien) => { yo = quien; E.limpiar(); };

// ---- el servidor de mentira: un espacio
let esp, publicas;
function servidor() {
  return async (m, r, c) => {
    if (!/\/llaves/.test(r)) throw new Error("ruta " + r);
    if (m === "PUT" && /rotar$/.test(r)) { esp.epoca = c.epoca; esp.nombre = c.nombre; esp.llaves = copia(c.llaves); esp.cadena.push({ v: c.epoca, ant: c.anterior, firma: c.firma }); esp.rotar = false; return {}; }
    if (m === "PUT") { const u = c.usuario || yo; if (!c.llave) delete esp.llaves[u]; else esp.llaves[u] = c.llave; return {}; }
    const miembros = esp.miembros.map((id) => ({ id, nombre: id, publica: publicas[id] || null }));
    return { e2e: true, epoca: esp.epoca, mia: esp.llaves[yo] || null, nombre: esp.nombre, cadena: copia(esp.cadena), propietario: miembros.find((x) => x.id === esp.dueno), miembros,
      faltan: esp.llaves[yo] ? miembros.filter((x) => !esp.llaves[x.id]) : [], rotar: esp.rotar };
  };
}
async function crearCuentas(...quienes) { for (const q of quienes) { ser(q); const id = await T.identidadNueva(q, null); T.fijarIdentidad(id); publicas[q] = JSON.stringify(id.pub); } }
async function escenario() {
  bovedas.clear(); sesion.clear(); avisos.length = 0; publicas = {};
  srv = servidor();
  await crearCuentas("ana", "beto", "caro");
  ser("ana");
  const envio = await E.alEnviar("POST", "/api/espacios", { nombre: "Tesis", e2e: true });
  esp = { dueno: "ana", epoca: 1, nombre: envio.nombre, llaves: { ana: envio.llave }, cadena: [], miembros: ["ana", "beto", "caro"], rotar: false };
  await E.alRecibir("POST", "/api/espacios", { id: "e1", e2e: true, epoca: 1, nombre: envio.nombre }, envio);
  await E.repartir("e1");
  return envio;
}
const abreNombre = async () => E.nombreEspacio({ id: "e1", e2e: true, epoca: esp.epoca, nombre: esp.nombre });

(async () => {
  // ---------------------------------------------------------------- entrega de llaves
  const envio = await escenario();
  prueba("crear: el nombre y la llave salen cifrados", envio.nombre.startsWith("e2e:") && !JSON.stringify(Object.assign({}, envio, { _llave: 0 })).includes("Tesis"));
  ser("beto");
  prueba("entregar: otro miembro abre el espacio con la llave que le dieron", (await abreNombre()) === "Tesis");
  ser("intruso"); T.fijarIdentidad(await T.identidadNueva("intruso", null)); esp.llaves.intruso = esp.llaves.beto;
  prueba("entregar: la llave envuelta para uno no la abre otro", (await T.abrirEnvuelta(esp.llaves.beto).catch(() => null)) === null);
  ser("beto");
  const w = JSON.parse(esp.llaves.beto);
  const solo = async (c) => { const o = Object.assign({}, w, c); return (await T.abrirEnvuelta(JSON.stringify(o)).catch(() => null)) === null; };
  const otroCt = T.b64(NOM.pq.mlkem1024.encapsular(T.deB64(JSON.parse(publicas.beto).pq)).ct);
  const ef = await crypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-384" }, true, ["deriveBits"]);
  prueba("híbrido: cambiar la parte ML-KEM la echa a perder", await solo({ c: otroCt }));
  prueba("híbrido: cambiar la parte P-384 la echa a perder", await solo({ e: T.b64(new Uint8Array(await crypto.subtle.exportKey("raw", ef.publicKey))) }));

  // El servidor inventa una llave suya y cifra con ella un nombre: no trae la firma de nadie del espacio.
  ser("servidor"); const mala = await T.identidadNueva("servidor", null); T.fijarIdentidad(mala);
  const kMala = C.azar(32), llMala = new T.LlaveEspacio({ 1: kMala }), pubBeto = await T.leerPublica("beto", publicas.beto);
  const buena = esp.llaves.beto, nombreBueno = esp.nombre;
  esp.llaves.beto = await T.envolverPara(pubBeto, "e1", 1, kMala); esp.nombre = await T.cifrarValor(llMala, "esp|nombre", "Tesis");
  bovedas.get("beto").delete("beto.e2e.esp.e1");
  ser("beto");
  prueba("sustituir: una llave inventada por el servidor no se usa", (await E.llaveEspacio("e1")) === null && NOM.leer("beto.e2e.esp.e1", null) === null);
  esp.llaves.beto = buena; esp.nombre = nombreBueno; ser("beto");
  prueba("sustituir: con la buena vuelve a abrir", (await abreNombre()) === "Tesis");

  // Una llave pública cambiada por el servidor: no se le da la del espacio hasta comparar.
  ser("ana"); await E.repartir("e1"); delete esp.llaves.beto; const pubBetoTexto = publicas.beto;
  ser("falso"); publicas.beto = JSON.stringify((await T.identidadNueva("beto", null)).pub);
  ser("ana");
  let rep = await E.repartir("e1");
  prueba("llave pública cambiada: no se le da la del espacio", !esp.llaves.beto && rep.cambio.length === 1 && rep.cambio[0].id === "beto" && (await E.verificacion("beto", publicas.beto)).estado === "cambio");
  publicas.beto = pubBetoTexto; rep = await E.repartir("e1");
  prueba("llave pública de siempre: se le da", !!esp.llaves.beto && rep.dadas === 1);
  prueba("llave pública con otra identidad pegada (firma mala): no sirve", (await T.leerPublica("beto", publicas.caro)) === null);
  const vA = await E.verificacion("beto", publicas.beto); ser("beto"); const vB = await E.verificacion("ana", publicas.ana);
  prueba("comparar: los dos ven el mismo código de 60 dígitos", vA.codigo === vB.codigo && /^(\d{5} ){11}\d{5}$/.test(vA.codigo));

  // ---------------------------------------------------------------- contenido
  ser("ana");
  const opsClaras = [
    { id: "a1", bloque: "cuerpo", campos: {}, t: 5, n: "n1", s: { k: "i", iz: null, x: "Hola\nmundo 😀", a: { negrita: true, enlace: "https://ejemplo.mx/secreto", dueno: "ana" } } },
    { id: "a2", bloque: "b1", campos: { tipo: "texto", x: 10, texto: "privado", otro: "e2e:esto lo escribió una persona" }, t: 20, n: "n1" },
    { id: "a3", bloque: "cuerpo", campos: {}, t: 21, n: "n1", s: { k: "i", iz: "15@n1", e: { tipo: "imagen", src: "x" } } },
    { id: "a4", bloque: "cuerpo", campos: {}, t: 22, n: "n1", s: { k: "f", a: { color: "#123456", negrita: null }, r: [["n1", 5, 8]] } },
  ];
  const nuevo = await E.alEnviar("POST", "/api/espacios/e1/documentos", { nombre: "Capítulo 1", ops: opsClaras });
  await E.alRecibir("POST", "/api/espacios/e1/documentos", { id: "d1", nombre: nuevo.nombre }, nuevo);
  const enviado = JSON.stringify({ n: nuevo.nombre, o: nuevo.ops, l: nuevo.llave });
  prueba("enviar: nada de lo escrito va en claro (ni el vínculo, ni lo que empieza con «e2e:»)", !/Hola|mundo|privado|secreto|123456|Capítulo|persona|imagen/.test(enviado) && nuevo.epoca === 1);
  prueba("enviar: la estructura sí (tipo, posición, dueño, saltos)", nuevo.ops[1].campos.tipo === "texto" && nuevo.ops[1].campos.x === 10 && nuevo.ops[0].s.a.dueno === "ana" && Array.from(nuevo.ops[0].s.x)[4] === "\n");
  const meta = { id: "d1", nombre: nuevo.nombre, llave: nuevo.llave, espacioId: "e1" };
  const estado = () => ({ bloques: { b1: Object.fromEntries(Object.entries(nuevo.ops[1].campos).map(([k, v]) => [k, { v, t: 20, n: "n1" }])), _doc: { formato: { v: { fuente: "Arial", tam: 12 }, t: 1, n: "srv" } } },
    seq: { cuerpo: { ins: [Object.assign({ t: 5, n: "n1" }, copia(nuevo.ops[0].s)), Object.assign({ t: 21, n: "n1" }, copia(nuevo.ops[2].s))], vis: [], fmt: [Object.assign({ t: 22, n: "n1" }, copia(nuevo.ops[3].s))] } }, reloj: 22 });
  const abrir = async (est, quien, ep) => { ser(quien || "beto"); return (await E.alRecibir("GET", "/api/documentos/d1", { documento: copia(meta), espacio: { id: "e1", e2e: true, epoca: ep || esp.epoca, nombre: esp.nombre }, estado: est })).estado; };
  let x = await abrir(estado());
  prueba("abrir: otro miembro lee lo mismo", x.seq.cuerpo.ins[0].x === "Hola\nmundo 😀" && x.seq.cuerpo.ins[0].a.enlace === "https://ejemplo.mx/secreto" && x.seq.cuerpo.ins[1].e.src === "x" && x.bloques.b1.texto.v === "privado"
    && x.bloques.b1.otro.v === "e2e:esto lo escribió una persona" && x.seq.cuerpo.fmt[0].a.color === "#123456" && x.seq.cuerpo.fmt[0].a.negrita === null && x.bloques._doc.formato.v.fuente === "Arial" && !avisos.length);

  let est = estado(); est.bloques.b1.otro.v = est.bloques.b1.texto.v; x = await abrir(est);
  prueba("mover un valor a otro campo: no abre", x.bloques.b1.otro.v === null && x.bloques.b1.texto.v === "privado");
  est = estado(); est.bloques.b1.texto.v = "lo puso el servidor"; est.bloques._doc.formato.v = { fuente: "Arial\"><script>", tam: 1 }; x = await abrir(est);
  prueba("un valor en claro donde debía ir cifrado: no se muestra y se avisa", x.bloques.b1.texto.v === null && x.bloques._doc.formato.v === null && avisos.length === 1);

  const tr = (est) => est.seq.cuerpo.ins[0];
  const letraMala = (t) => { const c = Array.from(t); c[1] = c[1] === "z" ? "y" : "z"; return c.join(""); };
  est = estado(); tr(est).x = letraMala(tr(est).x); x = await abrir(est);
  prueba("cambiar una letra cifrada: solo esa no se muestra", tr(x).x === "H�la\nmundo 😀");
  est = estado(); tr(est).x = tr(est).x.replace("\n", "k"); x = await abrir(est);
  prueba("quitar un salto de párrafo: se nota", tr(x).x === "Hola�mundo 😀");
  est = estado(); tr(est).n = "n2"; x = await abrir(est);
  prueba("poner el texto a nombre de otro: no se muestra", /^�{4}/.test(tr(x).x));
  est = estado(); est.seq.otro = est.seq.cuerpo; delete est.seq.cuerpo; x = await abrir(est);
  prueba("pasar el texto a otro bloque: no se muestra", /^�+$/.test(x.seq.otro.ins[0].x));
  est = estado(); tr(est).iz = "3@n9"; x = await abrir(est);
  prueba("colgar el tramo de otra letra: se nota en la primera", tr(x).x === "�ola\nmundo 😀");
  est = estado(); delete tr(est).cx; delete tr(est).cm; tr(est).x = "texto del servidor"; tr(est).a = { enlace: "https://trampa.mx" }; x = await abrir(est);
  prueba("texto y vínculo en claro: no se muestran", /^�+$/.test(tr(x).x) && !tr(x).a.enlace);
  est = estado(); tr(est).cx = 1; delete tr(est).cm; x = await abrir(est);
  prueba("hacer pasar un texto por uno de antes, que no llevaba etiquetas: no se muestra", /^\uFFFD+$/.test(tr(x).x));
  est = estado(); tr(est).a = { color: "#f00" }; x = await abrir(est);
  prueba("formato en claro en un documento nuevo: no se usa", tr(x).a.color === undefined);
  est = estado(); delete tr(est).cm; x = await abrir(est);
  prueba("quitar las etiquetas: no se muestra", /^�/.test(tr(x).x));
  est = estado(); tr(est).a.negrita = tr(est).a.enlace; x = await abrir(est);
  prueba("pasar un formato a otro atributo: no se usa", tr(x).a.negrita === undefined);

  // Lo que hace el servidor sin la llave: partir, juntar y poner en blanco lo borrado (como Secuencia.java).
  est = estado();
  const o = tr(est), cs = Array.from(o.x);
  est.seq.cuerpo.ins.splice(0, 1, Object.assign({}, o, { x: cs.slice(0, 3).join(""), cm: o.cm.slice(0, 24) }), Object.assign({}, o, { t: 8, iz: "7@n1", x: cs.slice(3).join(""), cm: o.cm.slice(24) }));
  x = await abrir(est);
  prueba("partir un tramo donde sea: se lee igual", x.seq.cuerpo.ins[0].x + x.seq.cuerpo.ins[1].x === "Hola\nmundo 😀");
  avisos.length = 0;
  est = estado(); cs[2] = " "; tr(est).x = cs.join(""); tr(est).cm = o.cm.slice(0, 16) + "AAAAAAAA" + o.cm.slice(24); tr(est); x = await abrir(est);
  prueba("una letra borrada llega en blanco a quien solo ve: las demás se leen y no se avisa nada", tr(x).x === "Ho�a\nmundo 😀" && !avisos.length);
  const t2 = (await T.cifrarOps(nuevo._llaveDoc, [{ id: "a9", bloque: "cuerpo", campos: {}, t: 17, n: "n1", s: { k: "i", iz: "16@n1", x: "!!" } }]))[0];
  est = estado(); tr(est).x += t2.s.x; tr(est).cm += t2.s.cm; x = await abrir(est);
  prueba("juntar lo que se escribió seguido en dos envíos: se lee igual", tr(x).x === "Hola\nmundo 😀!!");
  const det = async (b) => (await T.cifrarOps(nuevo._llaveDoc, [{ id: "z", bloque: b, campos: {}, t: 99, n: "n1", s: { k: "i", iz: null, x: "a", a: { color: "#fff" } } }]))[0].s.a.color;
  prueba("formato: igual en el mismo bloque (se puede juntar), distinto en otro", (await det("c")) === (await det("c")) && (await det("c")) !== (await det("d")));

  // ---------------------------------------------------------------- chat
  ser("beto"); await abreNombre();
  const msg = await E.alEnviar("POST", "/api/espacios/e1/chat", { texto: "nos vemos" });
  ser("ana"); await abreNombre();
  const chat = async (usuarioId, texto) => (await E.alRecibir("GET", "/api/espacios/e1/chat", { e2e: true, mensajes: [{ usuarioId, texto }] })).mensajes[0].texto;
  prueba("chat: se lee, y el servidor no puede ponerlo a nombre de otra persona ni meter uno suyo", (await chat("beto", msg.texto)) === "nos vemos" && (await chat("caro", msg.texto)) === "Este mensaje no se pudo comprobar" && (await chat("beto", "en claro")) === "Este mensaje no se pudo comprobar");

  // ---------------------------------------------------------------- cambio de llave: sale caro
  ser("caro"); await abreNombre(); await E.llaveDoc("d1", { llave: meta.llave, espacioId: "e1" });
  const enlaceViejo = await (async () => { ser("ana"); return E.llaveDocTexto("d1"); })();
  esp.miembros = ["ana", "beto"]; delete esp.llaves.caro;
  ser("beto"); await abreNombre(); await E.llaveDoc("d1");
  ser("ana"); await E.llaveDoc("d1"); await E.rotar("e1");
  prueba("salir: el propietario cambia la llave y solo va a quienes se quedan", esp.epoca === 2 && Object.keys(esp.llaves).sort().join() === "ana,beto" && esp.cadena.length === 1);
  const despues = await E.alEnviar("POST", "/api/documentos/d1/ops", { ops: [{ id: "a5", bloque: "cuerpo", campos: { texto: "nuevo" }, t: 30, n: "n1", s: { k: "i", iz: null, x: "ya sin caro" } }] });
  prueba("salir: lo nuevo va con la llave nueva", despues.epoca === 2 && despues.ops[0].s.cx === 3);
  ser("caro");
  const llCaro = await E.llaveDoc("d1");
  prueba("salir: quien salió no abre lo nuevo con lo que se quedó", await falla(() => T.descifrarOps(llCaro, despues.ops)));
  prueba("salir: ni con un enlace para ver de antes", await falla(() => E.opsConLlave(enlaceViejo, despues.ops)));
  ser("beto"); await E.llaveDoc("d1");
  const rec = await E.descifrarEnVivo("d1", despues.ops);
  prueba("seguir: quien se queda pide la llave nueva solo y lee lo nuevo", rec[0].s.x === "ya sin caro" && rec[0].campos.texto === "nuevo");
  x = await abrir(estado(), "beto");
  prueba("seguir: lo de antes se sigue leyendo", x.seq.cuerpo.ins[0].x === "Hola\nmundo 😀" && (await abreNombre()) === "Tesis");
  publicas.dani = null; await crearCuentas("dani"); esp.miembros.push("dani");
  ser("beto"); await E.repartir("e1");
  x = await abrir(estado(), "dani");
  prueba("entrar después: quien llega lee también lo de antes", x.seq.cuerpo.ins[0].x === "Hola\nmundo 😀");
  const enlace = await (async () => { ser("ana"); await E.llaveDoc("d1", { llave: meta.llave, espacioId: "e1" }); return E.llaveDocTexto("d1"); })();
  prueba("enlace para ver: abre el documento completo, sin la llave del espacio", (await E.opsConLlave(enlace, despues.ops))[0].s.x === "ya sin caro" && (await E.estadoConLlave(enlace, estado())).bloques.b1.texto.v === "privado"
    && (await E.llaveEspacio("e1")).porEpoca.size === 2 && ![...(await E.llaveEspacio("e1")).porEpoca.values()].some((k) => enlace.includes(T.b64(k))));

  // Una época nueva que no hizo el propietario (la mete el servidor con ayuda de quien salió, que conoce la anterior).
  ser("caro");
  const antes = copia(esp), k1 = (await E.llaveEspacio("e1")).llave(1), k2 = [...(await (async () => { ser("beto"); return E.llaveEspacio("e1"); })()).porEpoca.entries()].find(([v]) => v === 2)[1];
  ser("caro");
  const k3 = C.azar(32), falsa = new T.LlaveEspacio({ 3: k3 });
  esp.epoca = 3; esp.nombre = await T.cifrarValor(falsa, "esp|nombre", "Tesis"); esp.miembros.push("caro");
  esp.cadena.push({ v: 3, ant: await T.cifrarValor(falsa, "anterior|3", T.b64(k2)), firma: esp.cadena[0].firma });
  esp.llaves.beto = await T.envolverPara(pubBeto, "e1", 3, k3);
  ser("beto"); const antesLl = await E.actualizarLlavero("e1");
  prueba("época falsa: sin la firma del propietario no se acepta", antesLl.actual === 2 && E.problema("e1") === "firma" && !!k1);
  esp = antes;

  // ---------------------------------------------------------------- invitación con la llave en el enlace
  ser("ana"); const frag = await E.fragmento("e1");
  const dar = (t) => (/[#&]k=([A-Za-z0-9_.-]{40,})/.exec(t) || [])[1];
  prueba("invitación: el enlace trae la llave de ahora y quién invita", dar(frag) === frag.slice(3) && frag.split(".").length === 4);
  publicas.eva = null; await crearCuentas("eva"); esp.miembros.push("eva");
  ser("eva"); E.recordarInvitacion("INV1", dar(frag)); await E.alEntrar("INV1", "e1");
  prueba("invitación: entra y lee todo; la identidad de quien invita queda comprobada", (await abreNombre()) === "Tesis" && (await E.llaveEspacio("e1")).porEpoca.size === 2 && (await E.verificacion("ana", publicas.ana)).estado === "comprobada");
  prueba("invitación: el nombre se ve antes de entrar", (await E.nombreDeInvitacion(dar(frag), esp.nombre)) === "Tesis");
  publicas.fer = null; await crearCuentas("fer"); esp.miembros.push("fer"); const pubAna = publicas.ana; publicas.ana = JSON.stringify((await T.identidadNueva("ana", null)).pub);
  ser("fer"); E.recordarInvitacion("INV2", dar(frag)); await E.alEntrar("INV2", "e1");
  prueba("invitación: si el servidor da otra identidad de quien invita, no se usa", NOM.leer("fer.e2e.esp.e1", null) === null);
  publicas.ana = pubAna;
  ser("fer"); E.recordarInvitacion("INV3", "s2.2." + T.b64(C.azar(32))); await E.alEntrar("INV3", "e1");
  prueba("invitación: una llave que no abre el espacio no se guarda", NOM.leer("fer.e2e.esp.e1", null) === null);

  // ---------------------------------------------------------------- lo escrito con la versión anterior
  ser("vieja");
  const par = await crypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
  const jwkPriv = JSON.stringify(await crypto.subtle.exportKey("jwk", par.privateKey)), kV = C.azar(32), kDV = C.azar(32);
  const deAntes = async (k, datos) => { const s = await C.cifrar(k, datos, "gcm"); return "e2e:" + T.b64(unir(new Uint8Array([1]), s.iv, s.ct)); };
  const eph = await crypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, false, ["deriveBits"]);
  const kw = C.sha256(unir(new Uint8Array(await crypto.subtle.deriveBits({ name: "ECDH", public: par.publicKey }, eph.privateKey, 256)), C.bytes("nom-colab/e2e/envoltura")));
  const vieja = { epk: await crypto.subtle.exportKey("jwk", eph.publicKey), s: await deAntes(kw, kV) }, json = (v) => C.bytes(JSON.stringify(v));
  T.fijarIdentidad(await T.identidadNueva("vieja", jwkPriv)); publicas.vieja = JSON.stringify(NOM.leer("vieja.e2e.identidad").pub);
  esp = { dueno: "vieja", epoca: 1, nombre: await deAntes(kV, json("De antes")), llaves: { vieja: JSON.stringify(vieja) }, cadena: [], miembros: ["vieja"], rotar: false };
  prueba("de antes: abre la llave envuelta con P-256 y el nombre", (await abreNombre()) === "De antes");
  const dv = { documento: { id: "dv", nombre: await deAntes(kDV, json("Viejo")), llave: await deAntes(kV, C.bytes(T.b64(kDV))), espacioId: "e1" }, espacio: { id: "e1", e2e: true, epoca: 1, nombre: esp.nombre },
    estado: { bloques: { b: { texto: { v: await deAntes(kDV, json("valor")), t: 1, n: "n" } } }, seq: { c: { ins: [{ t: 1, n: "n", iz: null, cx: 1, x: T.letras(kDV, "n", 1, "letras", 1), a: { negrita: true } }], vis: [], fmt: [] } }, reloj: 9 } };
  let v = await E.alRecibir("GET", "/api/documentos/dv", copia(dv));
  prueba("de antes: se leen el documento, sus valores y sus letras", v.documento.nombre === "Viejo" && v.estado.bloques.b.texto.v === "valor" && v.estado.seq.c.ins[0].x === "letras" && v.estado.seq.c.ins[0].a.negrita === true);
  await E.mantener("e1"); 
  const env2 = await E.alEnviar("POST", "/api/documentos/dv/ops", { ops: [{ id: "q", bloque: "c", campos: {}, t: 10, n: "n", s: { k: "i", iz: "6@n", x: "nuevo" } }] });
  prueba("de antes: lo que se escribe desde ahora va con la forma nueva", env2.ops[0].s.cx >= 2 && env2.ops[0].s.cm.length === 40);
  await E.rotar("e1"); v = await (async () => { ser("vieja"); const d = copia(dv); d.espacio.epoca = esp.epoca; d.espacio.nombre = esp.nombre; return E.alRecibir("GET", "/api/documentos/dv", d); })();
  prueba("de antes: después de cambiar la llave se sigue leyendo", v.estado.seq.c.ins[0].x === "letras" && v.estado.bloques.b.texto.v === "valor");

  // ---------------------------------------------------------------- la cuenta: contraseña, código y paso a la forma nueva
  ser("gil");
  let cuenta = { publica: null, privadaContrasena: null, privadaRecuperacion: null };
  srv = async (m, r, c) => { if (m === "PUT") { for (const k of ["publica", "privadaContrasena", "privadaRecuperacion"]) if (c[k]) cuenta[k] = c[k]; } return copia(cuenta); };
  const cl = { envoltura: C.azar(32), acceso: "a2.x" }, cod = { envoltura: C.azar(32) };
  await E.prepararCuenta("x", cl, cod);
  const id1 = NOM.leer("gil.e2e.identidad");
  prueba("cuenta: la privada solo va envuelta", !!cuenta.privadaRecuperacion && !JSON.stringify(cuenta).includes(id1.pq) && !JSON.stringify(cuenta).includes(id1.ec));
  bovedas.delete("gil"); ser("gil"); await E.prepararCuenta("x", cl);
  prueba("cuenta: en otro equipo abre la misma identidad", NOM.leer("gil.e2e.identidad").pq === id1.pq);
  const recu = await E.identidadDeRecuperacion({ id: "gil", privadaRecuperacion: cuenta.privadaRecuperacion }, "código", cod);
  prueba("cuenta: el código de recuperación abre la misma identidad", recu && recu.pq === id1.pq);
  prueba("cuenta: la envuelta con la contraseña no pasa por la del código", (await E.identidadDeRecuperacion({ id: "gil", privadaRecuperacion: cuenta.privadaContrasena }, "ABCD", { envoltura: cl.envoltura })) === null);
  fs.writeFileSync(process.env.NOM_MUESTRA || "/dev/null", JSON.stringify({ publica: cuenta.publica, privada: cuenta.privadaContrasena, envuelta: envio.llave, nombre: envio.nombre, op: nuevo.ops[0] }));

  srv = servidor(); ser("ana");
  // Reloj reiniciado / reuso (B_RELOJ_REINICIADO / 1_REUSO): reemplazarEstado no retrocede el reloj.
  const doc = new NOM.DocCRDT("doc-reloj", { bloques: {}, seq: {}, reloj: 0 }, { soloMemoria: true });
  let e1, e2;
  try {
    e1 = doc.seq("cuerpo", { k: "i", iz: null, x: "SECRETO" });
    doc.descartarCola();
    doc.reemplazarEstado({ bloques: {}, seq: {}, reloj: 0 });
    e2 = doc.seq("cuerpo", { k: "i", iz: null, x: "OTROTXT" });
  } finally {
    doc.cerrar();
  }
  const maxUsado = e1.t + NOM.Secuencia.caracteres(e1.x).length - 1;
  const kDoc = C.azar(32);
  const ct1 = T.letras(kDoc, e1.n, e1.t, "AAAAAAA", 1);
  const ct2 = T.letras(kDoc, e2.n, e2.t, "AAAAAAA", 1);
  prueba("reloj: reemplazarEstado con reloj menor: la siguiente letra usa t mayor que todos los ya usados",
    e2.t > maxUsado && ct1 !== ct2);

  // 6. Importar .nom v3 con dos bloques de texto: ningún par (n, t) de letras se repite entre bloques.
  const bytesNom = NOM.paquete.empacar({
    f: "nom-colab",
    v: 3,
    d: { nombre: "Dos textos", modo: "TEXTO" },
    b: {},
    t: {
      cuerpo: [[0, ["SECRETO BLOQUE UNO", 0]], [0, ["Segunda linea", 0]]],
      notas: [[0, ["SECRETO BLOQUE DOS", 0]]],
    },
  }, []);
  const archivoNom = {
    name: "dos-bloques.nom",
    size: bytesNom.length,
    arrayBuffer: async () => bytesNom.buffer.slice(bytesNom.byteOffset, bytesNom.byteOffset + bytesNom.byteLength),
  };
  const imp = await NOM.formatos.importar(archivoNom);
  const usados = new Set(), bloques = new Set();
  let repetidos = 0;
  for (const op of imp.ops) {
    if (!op.s || op.s.k !== "i") continue;
    bloques.add(op.bloque);
    const largo = NOM.Secuencia.caracteres(op.s.x).length;
    for (let i = 0; i < largo; i++) {
      const id = op.n + "@" + (op.t + i);
      if (usados.has(id)) repetidos++;
      usados.add(id);
    }
  }
  prueba("importar: Importar .nom v3 con dos bloques de texto: ningún par (n, t) se repite entre bloques",
    bloques.size === 2 && usados.size > 0 && repetidos === 0);

  // Una cola guardada de un documento que no se ha abierto en esta sesión y del que este equipo no tiene nada apuntado.
  await escenario(); ser("ana");
  const hecho = await E.alEnviar("POST", "/api/espacios/e1/documentos", { nombre: "Notas", ops: [] });
  const opCola = { ops: [{ id: "x1", bloque: "_doc", campos: { nombre: "SECRETO DE LA COLA" }, t: 9, n: "n9" }] };
  const base = srv; let e2eDice = true, sinRed = false;
  srv = async (m, r, c) => { if (!/^\/api\/documentos\/dz$/.test(r)) return base(m, r, c); if (sinRed) throw new NOM.api.ErrorApi(0); return { documento: { id: "dz", nombre: hecho.nombre, llave: hecho.llave }, espacio: { id: "e1", e2e: e2eDice, epoca: 1 }, estado: {} }; };
  let sale = await E.alEnviar("POST", "/api/documentos/dz/ops", opCola);
  prueba("cola de un documento sin abrir: averigua que es cifrado y sale cifrada", !JSON.stringify(sale).includes("SECRETO") && sale.epoca === 1);
  ser("intruso"); bovedas.delete("intruso");
  prueba("…sin la llave no sale nada (se queda en el equipo)", await E.alEnviar("POST", "/api/documentos/dz/ops", opCola).then(() => false, (e) => e.estado === 0));
  ser("ana"); bovedas.get("ana").delete("ana.e2e.doc.dz"); sinRed = true;
  prueba("…y si no se pudo averiguar, tampoco", await E.alEnviar("POST", "/api/documentos/dz/ops", opCola).then(() => false, (e) => e.estado === 0));
  sinRed = false; e2eDice = false; ser("ana"); bovedas.get("ana").delete("ana.e2e.doc.dz");
  sale = await E.alEnviar("POST", "/api/documentos/dz/ops", opCola).catch(() => null);
  prueba("…ni aunque el servidor diga que un espacio que se conoce como cifrado ya no lo es", !JSON.stringify(sale).includes("SECRETO"));

  console.log(fallas ? `${fallas} FALLA(S)` : "Todas las pruebas pasaron");
  process.exit(fallas ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });
