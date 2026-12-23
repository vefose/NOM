/* NOM · Service worker (6.1): la página sigue abriendo aunque se caiga la red.
   Red primero (el servidor siempre tiene la versión más nueva) y, si no responde en 3 s o no hay
   red, la copia guardada. La API (/api/...) nunca se guarda: los documentos sin red viven en la
   bóveda cifrada de cada cuenta. Al cambiar VERSION se descarta la caché anterior. */
const VERSION = "nom-0.25.0";
const BASE = [
  "./", "index.html", "manifest.webmanifest",
  "css/nom.css", "css/editor.css", "css/fuentes.css", "css/fuentes-office.css",
  "fonts/nunito-latin-wght-normal.woff2", "fonts/nunito-latin-ext-wght-normal.woff2",
  // equivalentes de las fuentes de Office (para que un documento mida lo mismo sin red y en el teléfono)
  "fonts/carlito-regular.woff2", "fonts/carlito-negrita.woff2", "fonts/carlito-cursiva.woff2", "fonts/carlito-negrita-cursiva.woff2",
  "fonts/caladea-regular.woff2", "fonts/caladea-negrita.woff2", "fonts/caladea-cursiva.woff2", "fonts/caladea-negrita-cursiva.woff2",
  "fonts/liberation-sans-regular.woff2", "fonts/liberation-sans-negrita.woff2", "fonts/liberation-sans-cursiva.woff2", "fonts/liberation-sans-negrita-cursiva.woff2",
  "fonts/liberation-serif-regular.woff2", "fonts/liberation-serif-negrita.woff2", "fonts/liberation-serif-cursiva.woff2", "fonts/liberation-serif-negrita-cursiva.woff2",
  "fonts/liberation-mono-regular.woff2", "fonts/liberation-mono-negrita.woff2", "fonts/liberation-mono-cursiva.woff2", "fonts/liberation-mono-negrita-cursiva.woff2",
  "fonts/comic-neue-regular.woff2", "fonts/comic-neue-negrita.woff2", "fonts/comic-neue-cursiva.woff2", "fonts/comic-neue-negrita-cursiva.woff2",
  // las que más usa Office (Aptos, Aptos Display, Aptos Narrow, Cambria, Calibri, Arial y Times); las demás se guardan al usarse
  ...["a", "ad", "an", "ca", "cal", "ar", "ti"].flatMap((f) => ["regular", "negrita", "cursiva", "negrita-cursiva"].map((e) => `fonts/office/nom-${f}-${e}.woff2`)),
  "img/icono.svg", "img/icono-192.png", "img/icono-512.png", "img/icono-maskable-512.png",
  "js/nucleo.js", "js/idioma.js", "js/ortografia.js", "js/textos/es.json", "js/textos/en.json", "js/errores.js", "js/mudanza.js", "js/preferencias-extra.js", "js/rueda.js", "js/cripto.js", "js/pq.js", "js/claves.js", "js/boveda.js", "js/e2e.js", "js/api.js", "js/secuencia.js", "js/crdt.js", "js/local.js",
  "js/formulas.js", "js/graficas.js", "js/ecuaciones.js", "js/plantillas.js", "js/compresion.js", "js/origen.js", "js/emf.js", "js/campos.js", "js/guiones.js", "js/guiones-en-us.js", "js/guiones-es.js", "js/binarios.js", "js/formatos.js", "js/ooxml.js", "js/cifrado-office.js", "js/vista-cuentas.js", "js/vista-espacios.js",
  "js/vista-dispositivo.js", "js/accesibilidad.js", "js/editor.js", "js/modo-texto.js", "js/anchos-excel.js", "js/estilos-celda-datos.js", "js/relleno-rapido.js", "js/modo-hoja.js", "js/estilos-tabla-datos.js", "js/dinamicas.js", "js/graficas-office.js", "js/geometrias-datos.js", "js/geometrias.js", "js/smartart.js", "js/animaciones-office-datos.js", "js/animaciones-office.js", "js/animaciones-panel.js", "js/medios-convertir.js", "js/vendor/mediabunny.min.js", "js/transiciones-office.js", "js/medios-diapositiva.js", "js/diapositivas.js", "js/iconos.js", "js/lienzo.js", "js/diagramas.js", "js/vista-ver.js", "js/citas.js", "js/datos.js", "js/experiencia.js",
  "js/anfitrion.js", "js/app.js", "js/vendor/qrcode.js", "js/qr.js", "js/acceso.js", "js/union.js", "js/cola.js", "js/ramas.js", "js/chat.js", "js/recibo.js",
  "js/comentarios.js",
  /* ayuda:inicio (lo escribe ayuda/generar.py) */ "ayuda/ayuda.css", "ayuda/ayuda.js", "ayuda/indice.json", "ayuda", "ayuda/buscar", "ayuda/preguntas-frecuentes", "ayuda/sin-internet", "ayuda/sin-internet/al-volver", "ayuda/sin-internet/alias", "ayuda/sin-internet/como-funciona", "ayuda/sin-internet/con-mi-cuenta", "ayuda/sin-internet/crear-sin-internet", "ayuda/sin-internet/que-se-puede", "ayuda/sin-internet/telefono-servidor", "legal", "legal/accesibilidad", "legal/almacenamiento", "legal/denuncias", "legal/licencias", "legal/permisos-android", "legal/privacidad", "legal/privacidad-corto", "legal/seguridad", "legal/terminos", "legal/uso-aceptable", /* ayuda:fin */ "js/proyector.js", "js/vendor/jsQR.js",
];

self.addEventListener("install", (e) => {
  // (cache: "reload": la versión nueva se guarda del servidor, nunca de la caché del navegador, que Cloudflare alarga)
  e.waitUntil(caches.open(VERSION).then((c) => c.addAll(BASE.map((u) => new Request(u, { cache: "reload" })))).then(() => self.skipWaiting()));
});

self.addEventListener("activate", (e) => {
  e.waitUntil(caches.keys().then((ks) => Promise.all(ks.filter((k) => k !== VERSION).map((k) => caches.delete(k)))).then(() => self.clients.claim()));
});

function guardada(pedido) {
  return caches.match(pedido, { ignoreSearch: true }).then((r) => r || (pedido.mode === "navigate" ? caches.match("index.html") : Response.error()));
}

self.addEventListener("fetch", (e) => {
  const p = e.request, u = new URL(p.url);
  if (p.method !== "GET" || u.origin !== self.location.origin || u.pathname.startsWith("/api/")) return;
  e.respondWith(new Promise((resolver) => {
    let listo = false;
    const usar = (r) => { if (!listo) { listo = true; resolver(r); } };
    const espera = setTimeout(() => guardada(p).then((r) => { if (r && r.ok) usar(r); }), 3000);
    // (siempre se pregunta al servidor si cambió: si no, contesta 304 sin mandar el archivo otra vez)
    // (una navegación no se puede copiar con otras opciones: esa va tal cual; el HTML ya llega con no-cache)
    fetch(p.mode === "navigate" ? p : new Request(p, { cache: "no-cache" })).then((r) => {
      clearTimeout(espera);
      const conConsultaSensible = u.search && /^\/(unirse|proyectar|ayuda\/buscar)\/?$/.test(u.pathname);
      if (r && r.ok) {
        if (r.status === 200 && !r.redirected && r.type === "basic" && !conConsultaSensible) {
          const c = r.clone();
          caches.open(VERSION).then((k) => k.put(p, c)).catch(() => {});
        }
        usar(r);
      } else guardada(p).then((g) => usar(g && g.ok ? g : r));
    }).catch(() => { clearTimeout(espera); guardada(p).then(usar); });
  }));
});
