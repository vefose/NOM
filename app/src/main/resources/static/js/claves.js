/* NOM · La contraseña y el código de recuperación nunca salen de este equipo.

   De la contraseña salen, con scrypt, tres secretos independientes:
   - «acceso»: lo único que se manda para entrar. El servidor guarda su hash, como si fuera la contraseña.
   - «envoltura»: abre la llave privada de la cuenta (los espacios cifrados de extremo a extremo).
   - «boveda»: abre lo guardado en este equipo.
   Con el primero no se pueden calcular los otros dos. Así, quien opera el servidor (o quien lo ataque) recibe algo que
   solo sirve para entrar, no para abrir las llaves. El código de recuperación se genera aquí y funciona igual.

   Las cuentas de antes tienen guardado en el servidor un PBKDF2 de la contraseña. Entran una vez demostrando que lo
   saben calcular (otra vez sin mandar la contraseña) y en ese momento pasan a la forma nueva. */
(function () {
  "use strict";
  const NOM = window.NOM;
  const C = () => NOM.cripto;
  const b64 = (b) => btoa(String.fromCharCode.apply(null, b)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
  const b64std = (b) => btoa(String.fromCharCode.apply(null, b));
  const deB64std = (t) => Uint8Array.from(atob(t), (c) => c.charCodeAt(0));

  // 64 MB de memoria y unos 0.8 s en una laptop. Cambiar esto cambia el secreto de todas las cuentas.
  const N = 65536, R = 8, P = 2;
  const normal = (t) => String(t || "").normalize("NFKC");
  const nombreClave = (n) => normal(n).trim().toLowerCase();

  async function secretos(uso, prefijo, nombre, secreto) {
    const m = await C().scrypt(normal(secreto), "nom/cuenta/2|" + uso + "|" + nombreClave(nombre), N, R, P, 32);
    return {
      nombre: nombreClave(nombre),
      acceso: prefijo + b64(C().hkdf(m, "nom/cuenta/2", uso + "/acceso")),
      envoltura: C().hkdf(m, "nom/cuenta/2", uso + "/envoltura"),
      boveda: C().hkdf(m, "nom/cuenta/2", uso + "/boveda"),
    };
  }
  const derivar = (nombre, contrasena) => secretos("contrasena", "a2.", nombre, contrasena);

  // ------------------------------------------------------------ código de recuperación (119 bits al azar)
  const LETRAS = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
  const LARGO = 24;
  function codigoNuevo() {
    let r = "";
    while (r.length < LARGO) for (const b of C().azar(32)) if (b < 248 && r.length < LARGO) r += LETRAS[b % 31];
    return r.match(/.{4}/g).join("-");
  }
  const codigoLimpio = (c) => normal(c).toUpperCase().replace(/[^A-Z0-9]/g, "");
  /** Los de antes (16 letras) los generó el servidor: se mandan tal cual, una última vez. */
  const codigoDeAntes = (c) => codigoLimpio(c).length === 16;
  const codigoCompleto = (c) => [16, LARGO].includes(codigoLimpio(c).length);
  const derivarCodigo = (nombre, codigo) => secretos("recuperacion", "r2.", nombre, codigoLimpio(codigo));

  // ------------------------------------------------------------ entrar
  const marca = (nombre) => "nom.acceso2." + nombreClave(nombre);
  const recordarNueva = (nombre) => { try { localStorage.setItem(marca(nombre), "1"); } catch (e) { /* sin almacenamiento */ } };
  const eraNueva = (nombre) => { try { return localStorage.getItem(marca(nombre)) === "1"; } catch (e) { return false; } };

  /**
   * Con qué se demuestra la contraseña ante el servidor: { contrasena: "a2.…" } o, en una cuenta de antes, { prueba }.
   * pedir(metodo, ruta, cuerpo): con quién se habla (este servidor, o la nube desde un teléfono que comparte).
   */
  async function credencial(nombre, contrasena, claves, pedir) {
    const r = await pedir("POST", "/api/cuentas/acceso", { nombre: String(nombre).trim() });
    if (!r || r.v !== 1) return { contrasena: claves.acceso };
    // Una cuenta que ya pasó a la forma nueva nunca regresa a la de antes, aunque el servidor lo pida.
    if (eraNueva(nombre)) throw new Error("Este servidor pide entrar de una forma anterior y menos segura, y tu cuenta ya no la usa. No se mandó nada: avisa a quien lo administra.");
    const vueltas = +r.vueltas, sal = deB64std(String(r.sal || ""));
    if (!(vueltas >= 120000 && vueltas <= 2000000) || sal.length !== 16) throw new Error("El servidor respondió algo que no se entiende");
    return { prueba: b64std(await pbkdf2(String(contrasena), sal, vueltas)) };
  }
  async function pbkdf2(texto, sal, vueltas) {
    if (!C().nativo) return C().pbkdf2(C().bytes(texto), sal, vueltas, 32);
    const base = await crypto.subtle.importKey("raw", C().bytes(texto), "PBKDF2", false, ["deriveBits"]);
    return new Uint8Array(await crypto.subtle.deriveBits({ name: "PBKDF2", salt: sal, iterations: vueltas, hash: "SHA-256" }, base, 256));
  }

  // ------------------------------------------------------------ contraseñas nuevas
  /* Como el servidor ya no ve la contraseña, se revisa aquí: largo, que no sea de las que se prueban primero, que no
     sea el nombre y que no sea una sola tecla o una secuencia. Sin obligar a poner símbolos. */
  const MIN = 10;
  const COMUNES = ("password contraseña contrasena qwertyuiop qwerty asdfghjkl zxcvbnm iloveyou teamo tequiero teamomucho princesa princess "
    + "bienvenido welcome mexico mexico2024 mexico2025 mexico2026 america chivas cruzazul pumas barcelona realmadrid futbol football soccer "
    + "hola holamundo secreto secret admin administrador administrator usuario dragon monkey letmein sunshine superman batman pokemon "
    + "minecraft naruto estrella corazon mariposa chocolate familia jesus jesucristo diosesamor dios guadalupe alejandro alejandra daniel "
    + "daniela fernando fernanda gabriel gabriela carlos jorge miguel angel andrea valentina sebastian santiago computadora internet google "
    + "facebook instagram escuela politecnico ipn cecyt vocacional estudiante profesor maestro trabajo empresa changeme default master "
    + "abc abcd abcdef abcdefgh abcdefghij qwe qweasd qweasdzxc qazwsx qazwsxedc asd asdf zaq nom nomcolab documento documentos").split(" ");
  const comunes = new Set(COMUNES.map((c) => c.normalize("NFD").replace(/[̀-ͯ]/g, "")));
  function secuencia(t) {
    let sube = 0, baja = 0, igual = 0;
    for (let i = 1; i < t.length; i++) { const d = t.charCodeAt(i) - t.charCodeAt(i - 1); if (d === 1 || d === -9) sube++; if (d === -1 || d === 9) baja++; if (!d) igual++; }
    return Math.max(sube, baja, igual) >= t.length - 2;
  }
  /** null si sirve, o qué le falta (para mostrarlo). */
  function problema(contrasena, nombre) {
    const t = normal(contrasena);
    if (Array.from(t).length < MIN) return `La contraseña necesita al menos ${MIN} letras, números o signos`;
    if (t.length > 1024) return "La contraseña es demasiado larga";
    const s = t.toLowerCase().normalize("NFD").replace(/[̀-ͯ]/g, "");
    const enLetras = (x) => x.replace(/0/g, "o").replace(/[1!|]/g, "i").replace(/3/g, "e").replace(/[4@]/g, "a").replace(/[5$]/g, "s");
    // sin lo que se agrega al final (o al principio) para cumplir: «contraseña123!» sigue siendo «contraseña»
    const sinCola = (x) => x.replace(/^[^a-z]+|[^a-z]+$/g, "");
    if (secuencia(s) || new Set(s).size < 5) return "Esa contraseña se adivina muy rápido: usa varias palabras que no vayan juntas";
    const n = nombreClave(nombre).normalize("NFD").replace(/[̀-ͯ]/g, "");
    if (n.length >= 3 && (sinCola(s) === n || s.replace(n, "").replace(/[^a-z]/g, "").length < 4 && s.includes(n))) return "La contraseña no puede ser tu nombre de usuario";
    if ([s, sinCola(s), sinCola(enLetras(s)), enLetras(sinCola(s)), s.replace(/[^a-z]/g, "")].some((x) => comunes.has(x)) || (/^(.{1,5})\1+$/.test(s))) return "Esa contraseña es de las primeras que se prueban: usa varias palabras que no vayan juntas";
    return null;
  }

  NOM.claves = { MIN, derivar, derivarCodigo, codigoNuevo, codigoLimpio, codigoDeAntes, codigoCompleto, credencial, recordarNueva, eraNueva, problema };
})();
