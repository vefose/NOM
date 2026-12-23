// Pruebas de claves.js: lo que sale de la contraseña y del código de recuperación (contra OpenSSL) y las contraseñas débiles.
// Uso: node app/src/test/js/claves.test.js
const fs = require("fs"), path = require("path"), nc = require("crypto");
global.window = { crypto: nc.webcrypto, isSecureContext: true, NOM: {} };
const alm = new Map();
global.localStorage = { getItem: (k) => alm.get(k) ?? null, setItem: (k, v) => alm.set(k, String(v)) };
const dir = process.env.NOM_JS_DIR || path.join(__dirname, "../../main/resources/static/js");
for (const f of ["cripto.js", "claves.js"]) eval(fs.readFileSync(path.join(dir, f), "utf8"));
const K = window.NOM.claves;
let fallas = 0;
const prueba = (n, ok) => { console.log((ok ? "OK    " : "FALLA ") + n); if (!ok) fallas++; };
const ref = (uso, secreto, nombre, para) => Buffer.from(nc.hkdfSync("sha256", nc.scryptSync(secreto.normalize("NFKC"), `nom/cuenta/2|${uso}|${nombre}`, 32, { N: 65536, r: 8, p: 2, maxmem: 2e8 }), "nom/cuenta/2", `${uso}/${para}`, 32));

(async () => {
  const a = await K.derivar(" Ana ", "Contraseña Larga 9");
  prueba("contraseña: el secreto para entrar es scrypt + HKDF, igual que OpenSSL", a.acceso === "a2." + ref("contrasena", "Contraseña Larga 9", "ana", "acceso").toString("base64url"));
  prueba("contraseña: los otros dos secretos son distintos", Buffer.from(a.envoltura).equals(ref("contrasena", "Contraseña Larga 9", "ana", "envoltura")) && Buffer.from(a.boveda).equals(ref("contrasena", "Contraseña Larga 9", "ana", "boveda")));
  const codigo = K.codigoNuevo(), r = await K.derivarCodigo("ana", codigo.toLowerCase().replace(/-/g, " "));
  prueba("código: 24 letras y da igual cómo se escriba", K.codigoLimpio(codigo).length === 24 && r.acceso === "r2." + ref("recuperacion", K.codigoLimpio(codigo), "ana", "acceso").toString("base64url"));

  const sal = nc.randomBytes(16).toString("base64"), antes = async () => ({ v: 1, sal, vueltas: 130000 });
  const c = await K.credencial("ana", "una ñ", a, antes);
  prueba("cuenta de antes: manda la prueba (PBKDF2) y no la contraseña", c.prueba === nc.pbkdf2Sync("una ñ", Buffer.from(sal, "base64"), 130000, 32, "sha256").toString("base64") && !("contrasena" in c));
  prueba("cuenta nueva: manda el secreto", (await K.credencial("ana", "x", a, async () => ({ v: 2 }))).contrasena === a.acceso);
  K.recordarNueva("Ana");
  let e = null;
  try { await K.credencial("ana", "x", a, antes); } catch (x) { e = x; }
  prueba("una cuenta que ya pasó a la forma nueva no regresa aunque el servidor lo pida", !!e);
  e = null;
  try { await K.credencial("beto", "x", a, async () => ({ v: 1, sal, vueltas: 1000 })); } catch (x) { e = x; }
  prueba("el servidor no puede pedir un cálculo débil", !!e);

  const malas = ["corta", "contraseña123!", "Password2026!!", "1234567890", "aaaaaaaaaaaa", "anaanaana1", "qwertyuiop", "mexico2026!", "P4ssw0rd!!!!"], buenas = ["Clave-Segura-123", "caballo lago verde", "x7#Kp2!vQ9z"];
  prueba("contraseñas que se adivinan: no", malas.every((x) => K.problema(x, "ana")) || (console.log(malas.filter((x) => !K.problema(x, "ana"))), false));
  prueba("contraseñas que sirven: sí", buenas.every((x) => !K.problema(x, "ana")) || (console.log(buenas.map((x) => K.problema(x, "ana"))), false));
  console.log(fallas ? `${fallas} FALLA(S)` : "Todas las pruebas pasaron");
  process.exit(fallas ? 1 : 0);
})().catch((e) => { console.error(e); process.exit(1); });
