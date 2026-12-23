// Pruebas de SHA-3/SHAKE y ML-KEM (pq.js) contra OpenSSL, en las dos direcciones.
// Uso: node app/src/test/js/pq.test.js   (Node 24.7 o más nuevo, con OpenSSL 3.5)
const fs = require("fs"), path = require("path"), cr = require("crypto");
global.window = { crypto: cr.webcrypto, isSecureContext: true };
eval(fs.readFileSync(path.join(__dirname, "../../main/resources/static/js/pq.js"), "utf8"));
const P = window.NOM.pq;
let fallas = 0;
const prueba = (nombre, ok) => { console.log((ok ? "OK    " : "FALLA ") + nombre); if (!ok) fallas++; };
const igual = (a, b) => Buffer.from(a).equals(Buffer.from(b));

let ok = true;
for (const n of [0, 1, 71, 72, 73, 135, 136, 137, 167, 168, 169, 500, 1568]) {
  const d = cr.randomBytes(n);
  ok = ok && igual(P.sha3_256(d), cr.createHash("sha3-256").update(d).digest()) && igual(P.sha3_512(d), cr.createHash("sha3-512").update(d).digest())
    && igual(P.shake128(d, 400), cr.createHash("shake128", { outputLength: 400 }).update(d).digest())
    && igual(P.shake256(d, 400), cr.createHash("shake256", { outputLength: 400 }).update(d).digest());
}
prueba("SHA3-256, SHA3-512, SHAKE128 y SHAKE256 iguales a OpenSSL (13 largos)", ok);

// La llave pública de OpenSSL en DER termina con los bytes crudos.
for (const [nombre, kem] of [["ml-kem-768", P.mlkem768], ["ml-kem-1024", P.mlkem1024]]) {
  let pub = true, ida = true, vuelta = true, mal = true;
  for (let i = 0; i < 25; i++) {
    const par = cr.generateKeyPairSync(nombre);
    const jwk = par.privateKey.export({ format: "jwk" }), semilla = new Uint8Array(Buffer.from(jwk.priv, "base64url"));
    const mio = kem.parDeLlaves(semilla), cruda = Buffer.from(jwk.pub, "base64url");
    pub = pub && igual(mio.publica, cruda) && kem.publicaValida(mio.publica);
    const e = kem.encapsular(new Uint8Array(cruda));
    ida = ida && igual(e.secreto, cr.decapsulate(par.privateKey, e.ct));
    const o = cr.encapsulate(par.publicKey);
    vuelta = vuelta && igual(o.sharedKey, kem.desencapsular(mio.privada, new Uint8Array(o.ciphertext)));
    const roto = new Uint8Array(o.ciphertext);
    roto[i * 7] ^= 1 << (i % 8);
    const r = kem.desencapsular(mio.privada, roto);
    mal = mal && !igual(r, o.sharedKey) && igual(r, cr.decapsulate(par.privateKey, roto));
  }
  prueba(nombre + ": la misma semilla da la misma llave pública que OpenSSL (25)", pub);
  prueba(nombre + ": OpenSSL abre lo que se encapsula aquí (25)", ida);
  prueba(nombre + ": aquí se abre lo que encapsula OpenSSL (25)", vuelta);
  prueba(nombre + ": con un bit cambiado, el mismo rechazo implícito que OpenSSL (25)", mal);
  const grande = kem.parDeLlaves(new Uint8Array(64)).publica.slice();
  grande[0] = 255; grande[1] |= 15;
  let lanzo = false;
  try { kem.encapsular(grande); } catch (x) { lanzo = true; }
  prueba(nombre + ": una llave pública con un coeficiente fuera de rango no se acepta", lanzo && !kem.publicaValida(grande.slice(1)));
}
const t0 = performance.now();
for (let i = 0; i < 20; i++) { const k = P.mlkem1024.parDeLlaves(cr.randomBytes(64)); P.mlkem1024.desencapsular(k.privada, P.mlkem1024.encapsular(k.publica).ct); }
console.log(`      ML-KEM-1024: ${((performance.now() - t0) / 20).toFixed(1)} ms por crear, encapsular y abrir`);
console.log(fallas ? `${fallas} FALLA(S)` : "Todas las pruebas pasaron");
process.exit(fallas ? 1 : 0);
