package mx.wack.nom.core.servicio;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;


import mx.wack.nom.core.almacen.RepositorioDocumentos;
import mx.wack.nom.core.crdt.EstadoDocumento;
import mx.wack.nom.core.crdt.MotorCRDT;
import mx.wack.nom.core.crdt.Operacion;
import mx.wack.nom.core.crdt.Registro;
import mx.wack.nom.core.crdt.Replica;
import mx.wack.nom.core.crdt.Secuencia;
import mx.wack.nom.core.modelo.Documento;
import mx.wack.nom.core.modelo.Espacio;
import mx.wack.nom.core.modelo.ModoEditor;
import mx.wack.nom.core.modelo.Permiso;
import mx.wack.nom.core.modelo.Usuario;
import mx.wack.nom.core.modelo.Version;

/** Editor y versiones: CU-18 a CU-23. Diagramas A6 y A7. */
public class ServicioDocumentos {

    private static final Bitacora log = Bitacora.de(ServicioDocumentos.class);
    private static final int MAX_BYTES_ESTADO = 25 * 1024 * 1024;

    private final RepositorioDocumentos repo;
    private final ServicioEspacios espacios;
    private final ServicioCuentas cuentas;
    private final Difusor difusor;
    private final Cifrado cifrado;
    private final Nodo nodo;
    private final Map<String, MotorCRDT> motores = new ConcurrentHashMap<>();
    private final Map<String, Object> candados = new ConcurrentHashMap<>();
    /** Documentos con cambios aun no escritos a disco (se escriben cada ~0.8 s, no en cada tecla). */
    private final java.util.Set<String> sucios = ConcurrentHashMap.newKeySet();
    /** Lo que cada documento crecio desde la ultima vez que se escribio a disco (para el tope de 25 MB). */
    private final Map<String, Long> crecidoSinGuardar = new ConcurrentHashMap<>();
    /** Bitacora: los cambios seguidos de una misma persona se juntan en una sola linea. */
    private final Map<String, Map<String, Object>> rachas = new ConcurrentHashMap<>();
    private static final long RACHA_MS = 60_000;
    /** Pegados ya contados (un pegado puede llegar repartido en varios lotes). */
    private final Map<String, Set<String>> pegadosVistos = new ConcurrentHashMap<>();
    /** Cuota por cuenta en bytes (0 = sin limite, como en la red local). */
    private volatile long cuotaBytes;
    private final Map<String, long[]> usoCache = new ConcurrentHashMap<>();

    public ServicioDocumentos(RepositorioDocumentos repo, ServicioEspacios espacios, ServicioCuentas cuentas,
                              Difusor difusor, Cifrado cifrado, Nodo nodo) {
        this.repo = repo;
        this.espacios = espacios;
        this.cuentas = cuentas;
        this.difusor = difusor;
        this.cifrado = cifrado;
        this.nodo = nodo;
        difusor.alSalirDeDocumento(this::finDeVisita);
        difusor.quienSoloMira((espacioId, usuarioId) -> soloMira(espacios.requerir(espacioId), usuarioId));
    }

    /**
     * ¿Esta persona tiene «Solo puede ver» en el espacio? Recibe la misma copia limpia que el enlace para ver (sin lo
     * borrado, comentarios, notas ni el original de Office) y no ve las versiones. Cuenta su papel en el espacio, no la
     * fecha de entrega: quien editaba sigue recibiendo su trabajo completo aunque ya no pueda cambiarlo.
     */
    private static boolean soloMira(Espacio e, String usuarioId) { return e.permisoDe(usuarioId) == Permiso.LECTURA; }

    /** 3.4 La visita dura mientras la persona tiene el documento abierto: al salir se anota la hora,
        asi lo que otros escribieron mientras lo veia en vivo no sale como "cambios desde tu visita". */
    void finDeVisita(String docId, String usuarioId) { finDeVisita(docId, usuarioId, null); }

    /** La persona cierra el documento (lo avisa su cliente; el canal puede tardar en caerse). */
    public void salir(Usuario u, String docId, String cliente) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.LECTURA);
        finDeVisita(docId, u.id, cliente == null || cliente.isBlank() ? null : cliente);
    }

    private void finDeVisita(String docId, String usuarioId, String exceptoCliente) {
        if (repo.porId(docId).isEmpty()) return;
        if (difusor.usuariosEnDocumento(docId, exceptoCliente).contains(usuarioId)) return;   // lo sigue viendo en otra pestaña
        long reloj;
        synchronized (candado(docId)) { reloj = repo.estado(docId).reloj; }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("t", System.currentTimeMillis());
        v.put("reloj", reloj);
        repo.guardarVisita(docId, usuarioId, v);
    }

    private Object candado(String docId) {
        ultimoUso.put(docId, System.currentTimeMillis());
        return candados.computeIfAbsent(docId, k -> new Object());
    }

    /**
     * Memoria: cada documento que se abre queda en memoria (con el archivo de Office original dentro, que puede medir
     * 14 MB). Sin soltarlos, la Raspberry (512 MB para Java) se llenaba con unos cuantos. Los que nadie tiene abiertos,
     * ya guardados en disco y sin una versión pendiente, salen de la memoria tras un rato sin uso y se vuelven a leer
     * del disco al abrirlos. Corre en el mismo hilo que persistir() (después de escribir), así que nunca suelta un
     * estado con cambios que todavía no están en disco.
     */
    private final Map<String, Long> ultimoUso = new ConcurrentHashMap<>();
    private static final long INACTIVO_MS = Long.getLong("nom.inactivoMs", 20 * 60_000L);
    private volatile long ultimaLiberacion;

    private void liberarMemoria() {
        long ahora = System.currentTimeMillis();
        if (ahora - ultimaLiberacion < Math.min(60_000L, INACTIVO_MS)) return;
        ultimaLiberacion = ahora;
        int n = 0;
        for (var e : new ArrayList<>(ultimoUso.entrySet())) {
            String id = e.getKey();
            if (ahora - e.getValue() < INACTIVO_MS || sucios.contains(id) || difusor.hayCanales(id)) continue;
            Documento d = repo.porId(id).orElse(null);
            if (d != null && d.pendienteVersion) continue;   // el autoguardado lo busca entre los que están en memoria
            synchronized (candados.computeIfAbsent(id, k -> new Object())) {
                Long u = ultimoUso.get(id);
                if (sucios.contains(id) || (u != null && ahora - u < INACTIVO_MS) || difusor.hayCanales(id)) continue;
                repo.olvidarEstado(id);
                motores.remove(id);
                ultimoUso.remove(id);
                n++;
            }
        }
        if (n > 0) log.info("Memoria: {} documento(s) sin uso salieron de la memoria (se leen del disco al abrirlos)", n);
    }

    private MotorCRDT motor(String docId) { return motores.computeIfAbsent(docId, k -> new MotorCRDT()); }

    private String nodoServidor() { return "srv-" + nodo.id(); }

    private static long num(Object o) { return o instanceof Number n ? n.longValue() : 0; }

    public Documento requerir(String id) {
        Documento d = repo.porId(id).orElseThrow(() -> ErrorNom.noEncontrado("El documento"));
        // 8.5 Lo que esta en la papelera no se abre ni se edita (se restaura desde el espacio).
        if (d.eliminado > 0) throw new ErrorNom(ErrorNom.NO_EXISTE, "Este documento está en la papelera del espacio", null, Map.of("papelera", true));
        return d;
    }

    // ------------------------------------------------------------ permisos (con la fecha de entrega)

    /** Al pasar la fecha limite de una entrega, quien no es el propietario del espacio solo puede leer. */
    private static Permiso efectivo(Permiso p, Documento d) {
        if (p != Permiso.PROPIETARIO && entregaVencida(d)) return Permiso.LECTURA;
        return p;
    }

    private static boolean entregaVencida(Documento d) {
        return d.entregaLimite > 0 && System.currentTimeMillis() >= d.entregaLimite;
    }

    public Permiso permiso(Usuario u, Documento d, Permiso minimo) {
        Espacio e = espacios.requerir(d.espacioId);
        Permiso p = espacios.exigir(e, u, Permiso.LECTURA);
        Permiso ef = efectivo(p, d);
        if (!ef.alMenos(minimo)) {
            if (ef != p) throw new ErrorNom(ErrorNom.PROHIBIDO, "La fecha límite de entrega ya pasó: el documento quedó en solo lectura",
                    null, Map.of("permiso", ef, "entregaLimite", d.entregaLimite));
            espacios.exigir(e, u, minimo);
        }
        return ef;
    }

    public List<Documento> listar(Usuario u, String espacioId) {
        Permiso p = espacios.exigir(espacios.requerir(espacioId), u, Permiso.LECTURA);
        List<Documento> r = new ArrayList<>();
        List<Documento> todos = repo.delEspacio(espacioId);
        Map<String, Integer> ramas = new HashMap<>();
        for (Documento d : todos) if (d.ramaDe != null && d.eliminado <= 0 && "abierta".equals(d.ramaEstado)) ramas.merge(d.ramaDe, 1, Integer::sum);
        for (Documento d : todos) if (d.eliminado <= 0) { Documento c = vistaPara(d, u, p); c.ramasAbiertas = ramas.getOrDefault(d.id, 0); r.add(c); }
        return r;
    }

    /** Sin revisar permisos (para la sincronizacion entre servidores). Sin lo de la papelera. */
    List<Documento> listarInterno(String espacioId) {
        return repo.delEspacio(espacioId).stream().filter(d -> d.eliminado <= 0).toList();
    }

    /**
     * 8.5 Lo que cada persona ve de un documento: solo su propia marca de destacado y, si no es el
     * propietario del espacio, sin el enlace publico ni los recibos de la entrega.
     */
    private static Documento vistaPara(Documento d, Usuario u, Permiso p) {
        Documento c = d.copia();
        c.destacadoPor = d.destacadoPor != null && d.destacadoPor.contains(u.id) ? List.of(u.id) : null;
        if (p != Permiso.PROPIETARIO) { c.enlaceVer = null; c.entregaRecibos = null; }
        return c;
    }

    // ------------------------------------------------------------ cuota por cuenta (en la nube)

    public void fijarCuota(long bytes) { this.cuotaBytes = Math.max(0, bytes); }

    public long cuota() { return cuotaBytes; }

    /** DEF-42: lo que ocupa el chat de un espacio (mensajes y adjuntos) tambien cuenta en la cuota del propietario. */
    private volatile java.util.function.ToLongFunction<String> bytesChat = id -> 0;

    public void contarChat(java.util.function.ToLongFunction<String> f) { this.bytesChat = f == null ? id -> 0 : f; }

    /** Almacén de binarios (imágenes, el Office original…): lo que ocupa cada espacio cuenta en la cuota de su propietario. */
    private volatile java.util.function.ToLongFunction<String> bytesBinarios = id -> 0;

    public void contarBinarios(java.util.function.ToLongFunction<String> f) { this.bytesBinarios = f == null ? id -> 0 : f; }

    /** Biblioteca de fuentes del espacio: también cuenta en la cuota del propietario. */
    private volatile java.util.function.ToLongFunction<String> bytesBiblioteca = id -> 0;

    public void contarBiblioteca(java.util.function.ToLongFunction<String> f) { this.bytesBiblioteca = f == null ? id -> 0 : f; }

    /** Copia binarios de un espacio a otro (de, a, huellas): lo pone ServicioBinarios. */
    public interface CopiaBinarios { int copiar(String deEspacio, String aEspacio, Set<String> huellas); }
    private volatile CopiaBinarios copiaBinarios = (de, a, h) -> 0;

    public void copiarBinariosCon(CopiaBinarios c) { this.copiaBinarios = c == null ? (de, a, h) -> 0 : c; }

    /** Para el chat: no deja subir mas si el propietario del espacio ya lleno su cuota. */
    public void revisarCuotaDe(Espacio e) { revisarCuota(e); }

    /** El uso de la cuenta cambio fuera de los documentos (p. ej. un adjunto del chat): se recalcula. */
    public void olvidarUso(String propietarioId) { if (propietarioId != null) usoCache.remove(propietarioId); }

    /** Bytes que ocupan los espacios de una cuenta (documentos, versiones y chat). Se recalcula cada minuto. */
    public long usoDe(String propietarioId) {
        long ahora = System.currentTimeMillis();
        long[] c = usoCache.get(propietarioId);
        if (c != null && ahora - c[1] < 60_000) return c[0];
        long total = 0;
        for (Espacio e : espacios.todos()) {
            if (!propietarioId.equals(e.propietarioId)) continue;
            for (Documento d : repo.delEspacio(e.id)) {
                total += repo.bytesEstado(d.id) + repo.bytesActividad(d.id) + repo.bytesAnexos(d.id);
                for (Version v : repo.historial(d.id)) total += v.bytes;
            }
            total += bytesChat.applyAsLong(e.id);
            total += bytesBinarios.applyAsLong(e.id);
            total += bytesBiblioteca.applyAsLong(e.id);
        }
        usoCache.put(propietarioId, new long[] { total, ahora });
        return total;
    }

    /**
     * Lo que la cuenta tiene guardado en este servidor: cuanto ocupan sus espacios (documentos y
     * versiones, ya comprimidos), cuanto tiene permitido (0 = sin limite) y el detalle por espacio.
     * Solo cuentan los espacios de los que es propietaria: lo que escribe en espacios ajenos ocupa
     * el lugar del propietario de ese espacio.
     */
    public Map<String, Object> almacenamientoDe(Usuario u) {
        List<Map<String, Object>> lista = new ArrayList<>();
        long total = 0;
        int nDocs = 0;
        for (Espacio e : espacios.todos()) {
            if (!u.id.equals(e.propietarioId)) continue;
            long b = 0;
            int n = 0;
            for (Documento d : repo.delEspacio(e.id)) {
                b += repo.bytesEstado(d.id) + repo.bytesActividad(d.id) + repo.bytesAnexos(d.id);
                for (Version v : repo.historial(d.id)) b += v.bytes;
                n++;
            }
            long chat = bytesChat.applyAsLong(e.id);
            b += chat;
            long bin = bytesBinarios.applyAsLong(e.id);
            b += bin;
            b += bytesBiblioteca.applyAsLong(e.id);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id);
            m.put("nombre", e.nombre);
            m.put("bytes", b);
            m.put("chat", chat);
            m.put("binarios", bin);
            m.put("documentos", n);
            lista.add(m);
            total += b;
            nDocs += n;
        }
        usoCache.put(u.id, new long[] { total, System.currentTimeMillis() });
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("uso", total);
        r.put("cuota", cuotaBytes);
        r.put("documentos", nDocs);
        r.put("espacios", lista);
        return r;
    }

    private void revisarCuota(Espacio e) { revisarCuota(e, 1.0); }

    /** factor: cuánto de la cuota se deja usar (los documentos chicos se siguen editando hasta 1.5 veces la cuota). */
    private void revisarCuota(Espacio e, double factor) {
        if (cuotaBytes <= 0) return;
        if (usoDe(e.propietarioId) >= (long) (cuotaBytes * factor))
            throw new ErrorNom(ErrorNom.LLENO, "El propietario del espacio ya usó todo su espacio en la nube ("
                    + (cuotaBytes / (1024 * 1024)) + " MB). Liberen versiones viejas o borren documentos.", null,
                    Map.of("cuota", cuotaBytes));
    }

    // ------------------------------------------------------------ crear y abrir

    /** CU-18 Crear documento (opcionalmente desde una plantilla, que llega como operaciones iniciales). */
    public Documento crear(Usuario u, String espacioId, String nombre, String modo, List<Operacion> iniciales) {
        return crear(u, espacioId, nombre, modo, iniciales, null);
    }

    /** llave: fase 15, en un espacio cifrado la llave del documento envuelta con la del espacio. */
    public Documento crear(Usuario u, String espacioId, String nombre, String modo, List<Operacion> iniciales, String llave) {
        return crear(u, espacioId, nombre, modo, iniciales, llave, null);
    }

    /** Creaciones recientes por clave del cliente (cuenta|espacio|clave → id del documento), para los reintentos. */
    private final Map<String, Creacion> creaciones = new java.util.concurrent.ConcurrentHashMap<>();
    private record Creacion(java.util.concurrent.CompletableFuture<String> id, long t) { }
    static final long VIGENCIA_CLAVE_CREAR_MS = 24L * 60 * 60 * 1000;

    /**
     * clave: la que pone el equipo a cada creación (al azar). Si la respuesta se perdió (la red se fue justo después de
     * crearlo, o tardó más que el tiempo de espera) y el equipo vuelve a pedirlo con la misma clave, se le da el mismo
     * documento en vez de crear otro. Vale un día (lo creado sin Internet se sube cuando vuelve la red).
     */
    public Documento crear(Usuario u, String espacioId, String nombre, String modo, List<Operacion> iniciales, String llave, String clave) {
        Espacio e = espacios.requerir(espacioId);
        Permiso p = espacios.exigir(e, u, Permiso.EDICION);
        if (clave == null || clave.isBlank()) return vistaPara(crearNuevo(u, espacioId, nombre, modo, iniciales, llave), u, p);
        if (clave.length() > 64 || !clave.matches("[A-Za-z0-9_-]+")) throw ErrorNom.invalido("Clave de creación no válida", "clave");
        long ahora = System.currentTimeMillis();
        if (creaciones.size() > 64) creaciones.entrySet().removeIf(x -> ahora - x.getValue().t() > VIGENCIA_CLAVE_CREAR_MS);
        if (creaciones.size() > 10_000) creaciones.clear();
        String k = u.id + "|" + espacioId + "|" + clave;
        Creacion mia = new Creacion(new java.util.concurrent.CompletableFuture<>(), ahora);
        Creacion previa = creaciones.putIfAbsent(k, mia);
        if (previa != null && ahora - previa.t() <= VIGENCIA_CLAVE_CREAR_MS) {
            String id;
            try { id = previa.id().get(120, java.util.concurrent.TimeUnit.SECONDS); }
            catch (Exception ex) { id = null; }
            Documento d = id == null ? null : repo.porId(id).orElse(null);
            if (d != null && d.eliminado <= 0 && espacioId.equals(d.espacioId)) return vistaPara(d, u, p);
            // (la primera falló o el documento ya se borró: se crea otra vez)
            creaciones.remove(k, previa);
            previa = creaciones.putIfAbsent(k, mia);
            if (previa != null) return crear(u, espacioId, nombre, modo, iniciales, llave, clave);
        } else if (previa != null) {
            creaciones.put(k, mia);
        }
        try {
            Documento d = crearNuevo(u, espacioId, nombre, modo, iniciales, llave);
            mia.id().complete(d.id);
            return vistaPara(d, u, p);
        } catch (RuntimeException ex) {
            creaciones.remove(k, mia);
            mia.id().complete(null);
            throw ex;
        }
    }

    private Documento crearNuevo(Usuario u, String espacioId, String nombre, String modo, List<Operacion> iniciales, String llave) {
        return crearNuevo(u, espacioId, nombre, modo, iniciales, llave, 0);
    }

    /** relojBase: el reloj del documento del que es copia (una rama), para el tope del reloj de lo que trae. */
    private Documento crearNuevo(Usuario u, String espacioId, String nombre, String modo, List<Operacion> iniciales, String llave, long relojBase) {
        Espacio e = espacios.requerir(espacioId);
        espacios.exigir(e, u, Permiso.EDICION);
        revisarCuota(e);
        if (e.e2e && (llave == null || llave.isBlank() || !ServicioEspacios.cifrado(nombre)))
            throw ErrorNom.invalido("Este espacio está cifrado de extremo a extremo: crea el documento desde una app actualizada", null);
        // (la llave va en los metadatos, que se guardan junto con los de todos los documentos: corta, como la del espacio)
        if (e.e2e && !ServicioEspacios.valorCifrado(llave, 4000)) throw ErrorNom.invalido("La llave del documento no es válida", "llave");
        exigirCifradas(e, iniciales);
        if (!e.e2e) nombre = Textos.limpio(nombre);
        nombre = nombre == null || nombre.isBlank() ? "Documento sin título" : nombre.trim();
        if (nombre.length() > (e.e2e ? 600 : 120)) throw ErrorNom.invalido("Máximo 120 caracteres", "nombre");
        ModoEditor m;
        try {
            m = ModoEditor.valueOf((modo == null ? "TEXTO" : modo).toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw ErrorNom.invalido("Modo no válido", "modo");
        }
        long ahora = System.currentTimeMillis();
        Documento d = new Documento();
        d.id = cifrado.id();
        d.espacioId = espacioId;
        d.nombre = nombre;
        d.modo = m;
        d.autorId = u.id;
        d.creado = ahora;
        d.modificado = ahora;
        d.ultimoEditorId = u.id;
        if (e.e2e) d.llave = llave;

        EstadoDocumento est = new EstadoDocumento();
        MotorCRDT mot = motor(d.id);
        String n = nodoServidor();
        Map<String, Object> inicial = new LinkedHashMap<>();
        inicial.put("nombre", nombre);
        inicial.put("modo", m.name());
        inicial.put("paginas", List.of("p1"));
        // 1.4: los documentos de texto nacen con el formato que fijo el propietario del espacio.
        if (m == ModoEditor.TEXTO && e.formatoBase != null && !e.formatoBase.isEmpty()) inicial.put("formato", new LinkedHashMap<>(e.formatoBase));
        mot.fusionar(est, new Operacion(n + ":c1", Operacion.DOC, inicial, 1, n));
        if (iniciales != null) {
            exigirTamanoEnvio(iniciales, Integer.MAX_VALUE);
            long peso = 0;
            for (Operacion op : iniciales) if (op != null) peso += pesoAprox(op.campos()) + pesoAprox(op.s()) + 64;
            if (peso > MAX_BYTES_ESTADO)
                throw new ErrorNom(ErrorNom.LLENO, "El documento superaría el tamaño máximo (25 MB). Lo último se queda en este equipo: divide el contenido en varios documentos.", null, Map.of("tope", MAX_BYTES_ESTADO));
            long limite = limiteReloj(Math.max(est.reloj, relojBase), iniciales, HOLGURA_REPLICA);
            for (Operacion op : iniciales) if (op != null && op.valida() && relojValido(op, limite)) mot.fusionar(est, op);
        }
        sincronizarMeta(d, est);
        repo.guardarEstado(d.id, est);
        crecidoSinGuardar.remove(d.id);
        repo.guardar(d);
        nuevaVersion(d, est, u, "Creación");
        difusor.avisarEspacio(espacioId, "documentos", Map.of("accion", "creado", "id", d.id));
        return d;
    }

    /** Abre el documento: metadatos, estado completo y permiso con el que se abre (CU-19 paso 1). */
    public Map<String, Object> abrir(Usuario u, String docId) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.LECTURA);
        Espacio e = espacios.requerir(d.espacioId);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("documento", conRamas(vistaPara(d, u, p)));
        r.put("permiso", p);
        // Fase 13, parte B: si es una rama, de que documento; el original dice cuantas tiene abiertas.
        if (d.ramaDe != null) {
            Documento o = repo.porId(d.ramaDe).orElse(null);
            Map<String, Object> ri = new LinkedHashMap<>();
            ri.put("de", d.ramaDe);
            ri.put("original", o == null ? null : o.nombre);
            ri.put("existe", o != null && o.eliminado <= 0);
            r.put("rama", ri);
        }
        Map<String, Object> esp = new LinkedHashMap<>();
        esp.put("id", e.id);
        esp.put("nombre", e.nombre);
        esp.put("color", e.color);
        esp.put("formatoBase", e.formatoBase);
        esp.put("propietarioId", e.propietarioId);
        esp.put("miPermiso", e.permisoDe(u.id));
        if (e.e2e) { esp.put("e2e", true); esp.put("epoca", e.epocaActual()); }
        r.put("espacio", esp);
        long reloj;
        synchronized (candado(docId)) {
            EstadoDocumento est = repo.estado(docId);
            r.put("estado", soloMira(e, u.id) ? paraMirar(est.copia(), false) : est.copia());
            reloj = est.reloj;
        }
        if (d.entregaLimite > 0) r.put("entrega", entregaInfo(d, p));
        // 3.4: lo que cambiaron otros desde la ultima vez que esta persona lo abrio.
        try {
            Map<String, Map<String, Object>> vs = repo.visitas(docId);
            Map<String, Object> antes = vs.get(u.id);
            if (antes != null) {
                r.put("visita", antes);
                Map<String, Object> c = cambiosDesde(docId, u.id, num(antes.get("t")));
                if (c != null) r.put("cambios", c);
            }
            Map<String, Object> ahora = new LinkedHashMap<>();
            ahora.put("t", System.currentTimeMillis());
            ahora.put("reloj", reloj);
            repo.guardarVisita(docId, u.id, ahora);
        } catch (RuntimeException ex) {
            log.aviso("No se pudo anotar la visita de {}: {}", docId, ex.getMessage());
        }
        return r;
    }

    /** Quien, que bloques y que celdas cambiaron otras personas despues de 'desde'. null si nadie. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> cambiosDesde(String docId, String usuarioId, long desde) {
        cerrarRachas(docId, true);
        Map<String, Map<String, Object>> porPersona = new LinkedHashMap<>();
        Set<String> bloques = new LinkedHashSet<>(), campos = new LinkedHashSet<>(), clientes = new LinkedHashSet<>();
        for (Map<String, Object> a : repo.actividad(docId, 3000)) {
            // (no se corta en la primera racha vieja: las que se cierran juntas no quedan en orden de hora, y
            // con el corte a veces se perdia lo que otra persona acababa de cambiar)
            if (num(a.get("t")) <= desde) continue;
            String uid = String.valueOf(a.get("usuarioId"));
            if (uid.equals(usuarioId)) continue;
            Map<String, Object> pm = porPersona.computeIfAbsent(uid, k -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("usuarioId", uid);
                x.put("nombre", a.get("usuario"));
                x.put("color", a.get("color"));
                x.put("escritas", 0L);
                x.put("borradas", 0L);
                x.put("ultima", num(a.get("t")));
                return x;
            });
            pm.put("ultima", Math.max(num(pm.get("ultima")), num(a.get("t"))));
            pm.put("escritas", num(pm.get("escritas")) + num(a.get("escritas")));
            pm.put("borradas", num(pm.get("borradas")) + num(a.get("borradas")));
            if (a.get("bloques") instanceof List<?> l) for (Object b : l) bloques.add(String.valueOf(b));
            if (a.get("campos") instanceof List<?> l) for (Object c : l) if (String.valueOf(c).startsWith("c:")) campos.add(String.valueOf(c));
            if (a.get("cliente") != null) clientes.add(String.valueOf(a.get("cliente")));
        }
        if (porPersona.isEmpty()) return null;
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("desde", desde);
        r.put("personas", new ArrayList<>(porPersona.values()));
        r.put("bloques", new ArrayList<>(bloques));
        r.put("celdas", new ArrayList<>(campos));
        r.put("clientes", new ArrayList<>(clientes));
        return r;
    }

    // ------------------------------------------------------------ editar

    /** CU-19 / CU-21: integra un lote de operaciones y las difunde a los demas. */
    public Map<String, Object> aplicar(Usuario u, String docId, List<Operacion> ops, String cliente) {
        return aplicar(u, docId, ops, cliente, null);
    }

    public Map<String, Object> aplicar(Usuario u, String docId, List<Operacion> ops, String cliente, String dispositivo) {
        Documento d = requerir(docId);
        Espacio e = espacios.requerir(d.espacioId);
        Permiso base = espacios.exigir(e, u, Permiso.LECTURA);
        Permiso p = efectivo(base, d);
        if (!p.alMenos(Permiso.EDICION)) {
            // CU-26 7a: el permiso cambio a lectura mientras estaba sin conexion (o paso la fecha de entrega).
            boolean entrega = base != p;
            throw new ErrorNom(ErrorNom.PROHIBIDO, entrega ? "La fecha límite de entrega ya pasó; tus cambios no se aplicaron"
                    : "Tu permiso cambió a solo lectura; tus cambios no se aplicaron", null,
                    entrega ? Map.of("permiso", p, "entregaLimite", d.entregaLimite) : Map.of("permiso", p));
        }
        if (ops == null || ops.isEmpty()) return Map.of("aplicadas", 0);
        exigirTamanoEnvio(ops, MAX_OPS_ENVIO);
        exigirCifradas(e, ops);
        // Lo que cuesta aplicar cambios (con partes asignadas, cada uno recorre el texto): un tope de tiempo de procesador
        // por cuenta. Escribir normalmente gasta milisegundos; la página reintenta sola si llega aquí.
        topes.exigirTiempo("ops|" + u.id, 15_000, "El servidor está ocupado con tus cambios: se enviarán en un momento");
        long inicioCpu = System.nanoTime();
        try { return aplicarConTiempo(u, docId, d, e, p, ops, cliente, dispositivo); }
        finally { topes.gastar("ops|" + u.id, (System.nanoTime() - inicioCpu) / 1_000_000); }
    }

    private Map<String, Object> aplicarConTiempo(Usuario u, String docId, Documento d, Espacio e, Permiso p, List<Operacion> ops, String cliente, String dispositivo) {
        // (los dos van a la bitácora y a todos los canales del documento: cortos y limpios)
        cliente = Difusor.clienteValido(cliente);
        dispositivo = dispositivo == null ? null : Textos.cortar(Textos.limpio(dispositivo), 40);
        boolean propietario = p == Permiso.PROPIETARIO;
        List<Operacion> aplicadas = new ArrayList<>();
        List<String[]> conMencion = new ArrayList<>();
        List<String> rechazadas = new ArrayList<>();
        String motivo = null;
        EstadoDocumento est;
        Map<String, Object> paraProy = null;
        synchronized (candado(docId)) {
            est = repo.estado(docId);
            // (un documento chico se sigue editando aunque la cuenta llegue a su cuota, pero no sin fin)
            revisarCuota(e, repo.bytesEstado(docId) > 64 * 1024 ? 1.0 : 1.5);
            // Tope por documento ANTES de aplicar nada: lo guardado + lo que crecio sin guardar + lo que llega.
            // (Antes se media solo lo ya escrito a disco, despues de aplicar: un envio grande de una vez pasaba.)
            long entrante = 0;
            for (Operacion op : ops) if (op != null) entrante += pesoAprox(op.campos()) + pesoAprox(op.s()) + 64;
            long previsto = repo.bytesEstadoReal(docId) + crecidoSinGuardar.getOrDefault(docId, 0L) + entrante;
            if (previsto > MAX_BYTES_ESTADO)
                throw new ErrorNom(ErrorNom.LLENO, "El documento superaría el tamaño máximo (25 MB). Lo último se queda en este equipo: divide el contenido en varios documentos.", null, Map.of("tope", MAX_BYTES_ESTADO));
            MotorCRDT mot = motor(docId);
            Set<String> descartados = new HashSet<>();
            long limite = limiteReloj(est.reloj, ops, HOLGURA_RELOJ);
            for (Operacion op : ops) {
                op = sinCambioDeTipo(op);
                if (op == null || !op.valida() || !relojValido(op, limite)) continue;
                // 3.5 y 5.4: partes con dueno y plantilla del maestro. El propietario del espacio siempre puede.
                String no = propietario ? null : candadoDe(u, est, op, descartados);
                if (no != null) {
                    rechazadas.add(op.id());
                    if (motivo == null) motivo = no;
                    if (op.esSecuencia() && "i".equals(op.s().get("k"))) descartados.addAll(Secuencia.idsDe(op.s(), op.t(), op.n()));
                    continue;
                }
                if (!mot.fusionar(est, op).isEmpty()) aplicadas.add(op);
            }
            if (!aplicadas.isEmpty()) {
                crecidoSinGuardar.merge(docId, entrante, Long::sum);
                d.modificado = System.currentTimeMillis();
                d.pendienteVersion = true;
                d.ultimoEditorId = u.id;
                boolean cambioMeta = sincronizarMeta(d, est);
                sucios.add(docId);
                if (cambioMeta) repo.guardar(d);
                anotar(docId, u, cliente, dispositivo, aplicadas);
                conMencion.addAll(comentariosConMencion(est, aplicadas));
                if (difusor.hayMirones(docId)) paraProy = paraProyectores(est, aplicadas, cliente);
                if (cambioMeta) {
                    difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
                }
            }
        }
        if (!aplicadas.isEmpty()) difusor.ops(docId, Map.of("ops", aplicadas, "cliente", cliente == null ? "" : cliente), paraProy);
        if (!conMencion.isEmpty()) {
            try { avisarMenciones(u, d, e, conMencion); } catch (RuntimeException ex) { log.aviso("No se pudo avisar una mención en {}: {}", docId, ex.getMessage()); }
        }
        if (rechazadas.isEmpty()) return Map.of("aplicadas", aplicadas.size(), "reloj", est.reloj);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("aplicadas", aplicadas.size());
        r.put("reloj", est.reloj);
        r.put("rechazadas", rechazadas);
        r.put("motivo", motivo);
        return r;
    }

    private String nombreDe(String usuarioId) {
        return cuentas.porId(usuarioId).map(x -> x.nombre).orElse("otra persona");
    }

    /**
     * Por que una persona (que no es el propietario del espacio) no puede aplicar esta operacion,
     * o null si puede. Partes con dueno: bloques y figuras (campo "dueno"), diapositivas
     * ("dueno:" + pagina en _doc) y parrafos del texto (atributo "dueno" de su marca de parrafo).
     * Plantilla del maestro: bloques con "maestro" = true.
     */
    private String candadoDe(Usuario u, EstadoDocumento est, Operacion op, Set<String> descartados) {
        if (op.esSecuencia()) {
            Map<String, Object> s = op.s();
            if ("f".equals(s.get("k")) && s.get("a") instanceof Map<?, ?> a && a.containsKey("dueno"))
                return "Solo el propietario del espacio asigna partes del documento";
            if ("i".equals(s.get("k")) && s.get("iz") != null && descartados.contains(String.valueOf(s.get("iz"))))
                return "Esa parte del documento tiene dueño";
            Secuencia sec = est.seq.get(op.bloque());
            if (sec == null || !sec.tieneDuenos()) return null;
            for (String du : sec.duenos(s)) {
                if (Secuencia.DESCONOCIDO.equals(du)) return "El texto quedó junto a una parte que no existe en el servidor";
                if (!du.equals(u.id)) return "Ese párrafo es de " + nombreDe(du) + ": solo esa persona (o el propietario del espacio) lo cambia";
            }
            return null;
        }
        Map<String, Object> c = op.campos();
        if (Operacion.DOC.equals(op.bloque())) {
            for (String k : c.keySet()) if (k.startsWith("dueno:")) return "Solo el propietario del espacio asigna diapositivas";
            if (c.get("paginas") instanceof List<?> nuevas && est.valor(Operacion.DOC, "paginas") instanceof List<?> viejas) {
                for (Object pg : viejas) {
                    if (nuevas.contains(pg)) continue;
                    Object du = est.valor(Operacion.DOC, "dueno:" + pg);
                    if (du instanceof String ds && !ds.isEmpty() && !ds.equals(u.id)) return "Esa diapositiva es de " + nombreDe(ds) + ": no se puede quitar";
                }
            }
            return null;
        }
        if (c.containsKey("dueno") || c.containsKey("maestro")) return "Solo el propietario del espacio asigna partes o fija la plantilla";
        Object tipo = c.containsKey("tipo") ? c.get("tipo") : est.valor(op.bloque(), "tipo");
        boolean comentario = "comentario".equals(tipo);
        Object du = est.valor(op.bloque(), "dueno");
        if (du instanceof String ds && !ds.isEmpty() && !ds.equals(u.id)) return "Esa parte es de " + nombreDe(ds) + ": solo esa persona (o el propietario del espacio) la cambia";
        if (Boolean.TRUE.equals(est.valor(op.bloque(), "maestro"))) return "Es parte de la plantilla del maestro: solo el propietario del espacio la cambia";
        if (comentario) return null;
        for (Object pg : new Object[] { est.valor(op.bloque(), "pagina"), c.get("pagina") }) {
            if (!(pg instanceof String)) continue;
            Object dp = est.valor(Operacion.DOC, "dueno:" + pg);
            if (dp instanceof String ds && !ds.isEmpty() && !ds.equals(u.id)) return "Esa diapositiva es de " + nombreDe(ds) + ": solo esa persona (o el propietario del espacio) la cambia";
        }
        return null;
    }

    /**
     * El tipo de un documento (texto, hoja, presentacion, diagrama) se fija al crearlo:
     * cambiarlo romperia su formato. Se descarta cualquier intento de cambiar _doc.modo.
     */
    private static Operacion sinCambioDeTipo(Operacion op) {
        if (op == null || !Operacion.DOC.equals(op.bloque()) || op.campos() == null || !op.campos().containsKey("modo")) return op;
        Map<String, Object> campos = new LinkedHashMap<>(op.campos());
        campos.remove("modo");
        return campos.isEmpty() ? null : new Operacion(op.id(), op.bloque(), campos, op.t(), op.n());
    }

    /**
     * Una linea de la bitacora: quien, desde que dispositivo, cuando y que bloques/campos toco.
     * Como el texto viaja letra por letra, los lotes seguidos de la misma persona (menos de
     * 60 s entre uno y otro) se suman en la misma linea: "escribio 240 letras, borro 12".
     * 3.1: tambien separa lo tecleado de lo pegado, y anota cada pegado grande (hora y tamano,
     * nunca el texto).
     */
    @SuppressWarnings("unchecked")
    private void anotar(String docId, Usuario u, String cliente, String dispositivo, List<Operacion> ops) {
        String clave = docId + "|" + u.id + "|" + (cliente == null ? "" : cliente);
        long ahora = System.currentTimeMillis();
        Map<String, Object> m = rachas.get(clave);
        if (m != null && ahora - ((Number) m.get("t")).longValue() > RACHA_MS) {
            rachas.remove(clave);
            repo.anotarActividad(docId, m);
            m = null;
        }
        if (m == null) {
            m = new LinkedHashMap<>();
            m.put("t", ahora);
            m.put("inicio", ahora);
            m.put("usuarioId", u.id);
            m.put("usuario", u.nombre);
            m.put("color", u.color);
            m.put("cliente", cliente == null ? "" : cliente);
            m.put("dispositivo", dispositivo == null || dispositivo.isBlank() ? "Navegador" : dispositivo.length() > 40 ? dispositivo.substring(0, 40) : dispositivo);
            m.put("operaciones", 0);
            m.put("bloques", new java.util.LinkedHashSet<String>());
            m.put("campos", new java.util.LinkedHashSet<String>());
            m.put("escritas", 0);
            m.put("borradas", 0);
            m.put("tecleadas", 0);
            m.put("pegadas", 0);
            m.put("citadas", 0);
            m.put("pegados", new ArrayList<Map<String, Object>>());
            rachas.put(clave, m);
        }
        java.util.Set<String> bloques = (java.util.Set<String>) m.get("bloques"), campos = (java.util.Set<String>) m.get("campos");
        List<Map<String, Object>> pegados = (List<Map<String, Object>>) m.get("pegados");
        Set<String> vistos = pegadosVistos.computeIfAbsent(docId + "|" + u.id, k -> Collections.newSetFromMap(new java.util.LinkedHashMap<String, Boolean>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> x) { return size() > 300; }
        }));
        int escritas = ((Number) m.get("escritas")).intValue(), borradas = ((Number) m.get("borradas")).intValue();
        int tecleadas = ((Number) m.get("tecleadas")).intValue(), pegadas = ((Number) m.get("pegadas")).intValue();
        int citadas = m.get("citadas") instanceof Number cn ? cn.intValue() : 0;
        for (Operacion op : ops) {
            if (bloques.size() < 12) bloques.add(op.bloque());
            boolean pego = op.pegada(), cito = op.citada(), reacomodo = op.reacomodo();
            if (pego && op.m().get("g") != null) {
                String g = String.valueOf(op.m().get("g"));
                synchronized (vistos) {
                    if (vistos.add(g) && num(op.m().get("gn")) > 40 && pegados.size() < 500) {
                        Map<String, Object> pg = new LinkedHashMap<>();
                        pg.put("t", ahora);
                        pg.put("letras", num(op.m().get("gn")));
                        pegados.add(pg);
                    }
                }
            }
            if (op.esSecuencia()) {
                campos.add("texto");
                Object k = op.s().get("k");
                if ("i".equals(k) && op.s().get("x") instanceof String x) {
                    int n = x.codePointCount(0, x.length());
                    // Fase 9: lo que arma la app (portada, preguntas guía, referencias) no lo escribió nadie.
                    if (!reacomodo) {
                        escritas += n;
                        if (cito) citadas += n; else if (pego) pegadas += n; else tecleadas += n;
                    }
                } else if ("v".equals(k) && Boolean.FALSE.equals(op.s().get("v")) && op.s().get("r") instanceof List<?> r) {
                    for (Object o : r) if (o instanceof List<?> rango && rango.size() == 3 && rango.get(1) instanceof Number a && rango.get(2) instanceof Number b) borradas += (int) (b.longValue() - a.longValue() + 1);
                } else if ("f".equals(k)) campos.add("formato");
                continue;
            }
            for (var c : op.campos().entrySet()) {
                if (campos.size() < 12) campos.add(c.getKey());
                // Celdas: lo escrito tambien se separa en tecleado y pegado (no cuenta como "letras").
                // Lo que solo se reacomoda (insertar filas, ordenar) no se escribió de nuevo: no cuenta.
                if (!reacomodo && c.getKey().startsWith("c:") && c.getValue() instanceof String v && !v.isEmpty()) {
                    int n = v.codePointCount(0, v.length());
                    if (cito) citadas += n; else if (pego) pegadas += n; else tecleadas += n;
                }
            }
        }
        m.put("t", ahora);
        m.put("operaciones", ((Number) m.get("operaciones")).intValue() + ops.size());
        m.put("escritas", escritas);
        m.put("borradas", borradas);
        m.put("tecleadas", tecleadas);
        m.put("pegadas", pegadas);
        m.put("citadas", citadas);
    }

    /** Escribe a disco las rachas de la bitacora que ya terminaron (o todas). */
    private void cerrarRachas(String soloDoc, boolean todas) {
        long ahora = System.currentTimeMillis();
        // de la mas vieja a la mas nueva, para que la bitacora de actividad quede en orden de hora
        var pendientes = new ArrayList<>(rachas.entrySet());
        pendientes.sort(java.util.Comparator.comparingLong(x -> ((Number) x.getValue().get("t")).longValue()));
        for (var e : pendientes) {
            if (soloDoc != null && !e.getKey().startsWith(soloDoc + "|")) continue;
            if (!todas && ahora - ((Number) e.getValue().get("t")).longValue() < 20_000) continue;
            if (rachas.remove(e.getKey(), e.getValue())) repo.anotarActividad(e.getKey().substring(0, e.getKey().indexOf('|')), e.getValue());
        }
    }

    /** Persistencia diferida: el estado vive en memoria y se escribe a disco como mucho cada 0.8 s. */
    /** Cada ~0.8 s. */
    public void persistir() {
        for (String id : new ArrayList<>(sucios)) {
            sucios.remove(id);
            if (repo.porId(id).isEmpty()) continue;
            synchronized (candado(id)) {
                repo.guardarEstado(id, repo.estado(id));
                crecidoSinGuardar.remove(id);
                repo.porId(id).ifPresent(repo::guardar);
            }
        }
        try { liberarMemoria(); } catch (RuntimeException ex) { log.aviso("No se pudo liberar memoria: {}", ex.getMessage()); }
    }

    /** Cuanto ocupa, mas o menos, un valor al guardarse en JSON (sin armar el texto). */
    /** Lo más que puede abarcar, sumando, lo que llega en un mismo envío (operaciones de mostrar/ocultar y de formato). */
    static final long MAX_ALCANCE_ENVIO = 20_000_000L;
    /** Operaciones por envío al documento abierto (la página manda de 300 en 300). */
    static final int MAX_OPS_ENVIO = 1_000;

    /**
     * El reloj de Lamport de un documento avanza en cada envío a lo más lo que traen sus operaciones (una unidad por
     * operación y una por letra insertada) más esta holgura (lo que una pestaña sin conexión pudo adelantarse con cambios
     * que ya no están).
     */
    static final long HOLGURA_RELOJ = 10_000_000L;
    /** La holgura para lo que llega como copia completa (crear con operaciones, una rama, otro servidor). */
    static final long HOLGURA_REPLICA = 1_000_000_000L;
    /** Ningún reloj pasa de aquí (la página usa números de JavaScript, exactos hasta 2^53). */
    static final long MAX_RELOJ = 1L << 50;

    /** El último reloj que usa una operación (un texto insertado usa uno por letra). */
    static long finDe(Operacion op) {
        long fin = op.t();
        if (op.esSecuencia() && "i".equals(op.s().get("k")) && op.s().get("e") == null && op.s().get("x") instanceof String x)
            fin += Math.max(0, x.codePointCount(0, x.length()) - 1);
        return fin;
    }

    /** Hasta dónde puede llegar el reloj del documento con este envío. */
    static long limiteReloj(long relojActual, List<Operacion> ops, long holgura) {
        long l = Math.max(0, relojActual) + holgura;
        for (Operacion op : ops) if (op != null && op.t() > 0 && op.t() <= MAX_RELOJ) l += 1 + Math.max(0, finDe(op) - op.t());
        return l < 0 || l > MAX_RELOJ ? MAX_RELOJ : l;
    }

    /** ¿La operación cabe en el reloj permitido? */
    static boolean relojValido(Operacion op, long limite) {
        return op.t() > 0 && op.t() <= limite && finDe(op) <= limite;
    }

    static void exigirTamanoEnvio(List<Operacion> ops, int maxOps) {
        if (ops == null) return;
        if (ops.size() > maxOps) throw ErrorNom.invalido("Demasiados cambios en un solo envío", "ops");
        long total = 0;
        for (Operacion op : ops) {
            if (op == null) continue;
            total += mx.wack.nom.core.crdt.Secuencia.alcance(op.s());
            if (total > MAX_ALCANCE_ENVIO) throw ErrorNom.invalido("Demasiados cambios de formato en un solo envío", "ops");
        }
    }

    static long pesoAprox(Object v) {
        if (v == null) return 4;
        if (v instanceof CharSequence cs) return cs.length() + 2L;
        if (v instanceof Map<?, ?> m) { long n = 2; for (Map.Entry<?, ?> x : m.entrySet()) n += String.valueOf(x.getKey()).length() + 4L + pesoAprox(x.getValue()); return n; }
        if (v instanceof Iterable<?> it) { long n = 2; for (Object x : it) n += pesoAprox(x) + 1; return n; }
        if (v instanceof Object[] a) { long n = 2; for (Object x : a) n += pesoAprox(x) + 1; return n; }
        return 8;
    }

    /** Cada 10 s. */
    public void escribirBitacora() { cerrarRachas(null, false); }

    /** Al apagar el servidor: escribe lo pendiente. */
    public void alApagar() {
        persistir();
        cerrarRachas(null, true);
    }

    public List<Map<String, Object>> actividad(Usuario u, String docId) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.LECTURA);
        cerrarRachas(docId, true);
        List<Map<String, Object>> l = repo.actividad(docId, 300);
        if (p != Permiso.LECTURA) return l;
        // Quien solo puede ver no necesita saber con qué equipo trabaja cada quien.
        List<Map<String, Object>> r = new ArrayList<>();
        for (Map<String, Object> a : l) { Map<String, Object> c = new LinkedHashMap<>(a); c.remove("dispositivo"); r.add(c); }
        return r;
    }

    /** Copia el nombre del bloque _doc a los metadatos (el tipo es fijo desde que se crea). */
    private boolean sincronizarMeta(Documento d, EstadoDocumento est) {
        boolean cambio = false;
        Object nombre = est.valor(Operacion.DOC, "nombre");
        if (nombre instanceof String s && !s.isBlank() && !s.equals(d.nombre)) {
            d.nombre = ServicioEspacios.cifrado(s) ? Textos.cortar(s, 600) : Textos.cortar(Textos.limpio(s), 120);
            cambio = true;
        }
        Object modo = d.modo == null ? est.valor(Operacion.DOC, "modo") : null;
        if (modo instanceof String s) {
            try {
                ModoEditor m = ModoEditor.valueOf(s);
                if (m != d.modo) {
                    d.modo = m;
                    cambio = true;
                }
            } catch (IllegalArgumentException ignorado) { }
        }
        return cambio;
    }

    public void eliminar(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.EDICION);
        if (d.protegido)
            throw new ErrorNom(ErrorNom.CONFLICTO, "Este documento está protegido contra el borrado. Quita la protección para borrarlo.", null, Map.of("protegido", true));
        // 8.5 Va a la papelera del espacio: se puede restaurar durante 30 dias.
        d.eliminado = System.currentTimeMillis();
        d.eliminadoPor = u.nombre;
        repo.guardar(d);
        cerrarProyeccionesDe(docId);
        difusor.avisarDocumento(docId, "eliminado", Map.of("por", u.nombre, "papelera", true));
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "eliminado", "id", d.id));
    }

    // ------------------------------------------------------------ espacios cifrados de extremo a extremo

    /** Los campos que van en claro en un documento cifrado: la estructura (la misma lista que CLARO en e2e.js). */
    private static final Set<String> CLARO = Set.of("tipo", "eliminado", "dueno", "maestro", "pagina", "paginas", "orden", "padre", "resuelto", "grupo", "modo",
            "oculto", "bloqueado", "x", "y", "w", "h", "rot", "z");

    /**
     * En un espacio cifrado nada de lo que se escribe llega en claro: si una app vieja o un programa lo manda así, no se
     * guarda. (La página tampoco muestra lo que llegue en claro: esto evita que se quede escrito aquí.)
     */
    static void exigirCifradas(Espacio e, List<Operacion> ops) {
        if (e == null || !e.e2e || ops == null) return;
        for (Operacion op : ops) {
            if (op == null) continue;
            boolean bien = true;
            if (op.campos() != null) for (var en : op.campos().entrySet()) {
                String k = en.getKey();
                bien &= k == null || en.getValue() == null || CLARO.contains(k) || k.startsWith("dueno:")
                        || (en.getValue() instanceof String v && ServicioEspacios.cifrado(v));
            }
            if (op.s() != null) {
                Object a = op.s().get("a"), x = op.s().get("x"), ob = op.s().get("e");
                if ("i".equals(op.s().get("k"))) bien &= ob != null ? ob instanceof String v && ServicioEspacios.cifrado(v) : x == null || Secuencia.marcaCifrado(op.s().get("cx")) > 0;
                if (a instanceof Map<?, ?> m) for (var en : m.entrySet()) {
                    Object v = en.getValue();
                    bien &= "dueno".equals(en.getKey()) || v == null || Boolean.FALSE.equals(v) || "".equals(v) || (v instanceof String t && t.startsWith("e2a:"));
                }
            }
            if (!bien) throw ErrorNom.invalido("En un espacio cifrado todo se cifra en tu equipo (actualiza la app)", null);
        }
    }

    /** Antes de escribir en un documento: que sea con la llave de ahora de su espacio (ver ServicioEspacios.exigirEpoca). */
    public void exigirEpoca(String docId, Object epoca) {
        Documento d = repo.porId(docId).orElse(null);
        if (d != null) espacios.exigirEpoca(d.espacioId, epoca);
    }

    /** El propietario cambia la llave del espacio. Los enlaces para ver y las proyecciones llevaban la anterior: se cierran. */
    public Map<String, Object> cambiarLlave(Usuario u, String espacioId, Map<String, Object> c) {
        topes.exigir("llave|" + u.id, 10, "Se acaba de cambiar la llave de este espacio: espera un momento");
        Espacio e = espacios.cambiarLlave(u, espacioId, c);
        for (Documento d : repo.delEspacio(e.id)) {
            if (d.enlaceVer != null) {
                indiceVer().remove(d.enlaceVer);
                d.enlaceVer = null;
                repo.guardar(d);
            }
            cerrarProyeccionesDe(d.id);
        }
        return espacios.llaves(u, espacioId);
    }

    private void cerrarProyeccionesDe(String docId) {
        for (Proyeccion p : new ArrayList<>(proyecciones.values())) {
            if (!docId.equals(p.docId)) continue;
            if (proyecciones.remove(p.codigo, p)) difusor.avisarProyectores(p.codigo, "fin", Map.of("ok", true));
        }
    }

    // ------------------------------------------------------------ 1.2 proteger contra el borrado

    /** Solo el propietario del espacio pone o quita la marca; para quitarla hay que escribir BORRAR. */
    public Documento proteger(Usuario u, String docId, boolean protegido, String confirmacion) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.PROPIETARIO);
        if (!protegido && d.protegido && !"BORRAR".equals(confirmacion == null ? "" : confirmacion.trim().toUpperCase(Locale.ROOT)))
            throw ErrorNom.invalido("Escribe BORRAR para quitar la protección", "confirmacion");
        d.protegido = protegido;
        repo.guardar(d);
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
        difusor.avisarDocumento(docId, "documento", Map.of("protegido", protegido));
        return d;
    }

    // ------------------------------------------------------------ 3.6 entrega con fecha limite

    @SuppressWarnings("unchecked")
    private Map<String, Object> entregaInfo(Documento d, Permiso p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("limite", d.entregaLimite);
        m.put("vencida", entregaVencida(d));
        m.put("cerrada", d.entregaCerrada);
        if (p == Permiso.PROPIETARIO) {
            Object anexo = d.entregaCerrada ? repo.anexo(d.id, "entrega-recibos") : null;
            List<?> lista = anexo instanceof List<?> l ? l : d.entregaRecibos;
            m.put("recibos", lista == null ? List.of() : lista);
        }
        return m;
    }

    /** El propietario del espacio fija (o quita, con limite 0) la fecha limite de entrega. */
    public Map<String, Object> fijarEntrega(Usuario u, String docId, long limite) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.PROPIETARIO);
        long ahora = System.currentTimeMillis();
        if (limite != 0 && limite < ahora + 60_000) throw ErrorNom.invalido("La fecha límite tiene que ser en el futuro", "limite");
        if (limite != 0 && limite > ahora + 366L * 86_400_000L) throw ErrorNom.invalido("La fecha límite es de máximo un año", "limite");
        d.entregaLimite = limite;
        d.entregaCerrada = false;
        repo.guardar(d);
        difusor.avisarDocumento(docId, "entrega", Map.of("limite", limite));
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
        return entregaInfo(d, p);
    }

    /** Al pasar la fecha: version final y un recibo de cada persona que trabajo en el documento. */
    private void cerrarEntrega(Documento d) {
        synchronized (candado(d.id)) {
            if (d.entregaCerrada || !entregaVencida(d)) return;
            Usuario duenio = cuentas.porId(espacios.requerir(d.espacioId).propietarioId).orElse(null);
            nuevaVersion(d, repo.estado(d.id), duenio, "Entrega (fecha límite)");
        }
        cerrarRachas(d.id, true);
        // Una sola lectura de la bitácora, agrupada por persona (los recibos van en su anexo del documento).
        List<Map<String, Object>> todas = repo.actividad(d.id, 100_000);
        Map<String, List<Map<String, Object>>> porPersona = new LinkedHashMap<>();
        for (int i = todas.size() - 1; i >= 0; i--) {
            Map<String, Object> a = todas.get(i);
            if (a.get("usuarioId") == null) continue;
            String uid = String.valueOf(a.get("usuarioId"));
            if (!porPersona.containsKey(uid) && porPersona.size() >= 200) continue;
            porPersona.computeIfAbsent(uid, k -> new ArrayList<>()).add(a);
        }
        String duenio = espacios.requerir(d.espacioId).propietarioId;
        List<Map<String, Object>> recibos = new ArrayList<>();
        for (var en : porPersona.entrySet()) {
            String uid = en.getKey();
            if (uid.equals(duenio)) continue;
            Map<String, Object> r = construirRecibo(d, uid, en.getValue());
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("usuarioId", uid);
            x.put("usuario", ((Map<?, ?>) r.get("persona")).get("nombre"));
            x.put("hash", r.get("hash"));
            x.put("generado", r.get("generado"));
            x.put("recibo", r);
            recibos.add(x);
        }
        repo.guardarAnexo(d.id, "entrega-recibos", recibos);
        d.entregaRecibos = null;
        d.entregaCerrada = true;
        repo.guardar(d);
        difusor.avisarDocumento(d.id, "entrega", Map.of("limite", d.entregaLimite, "cerrada", true));
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
        log.info("Entrega cerrada: documento {} ({} recibos)", d.id, recibos.size());
    }

    /** Cada minuto (con el autoguardado): cierra las entregas cuya fecha ya paso. */
    public void revisarEntregas() {
        for (Espacio e : espacios.todos()) {
            for (Documento d : repo.delEspacio(e.id)) {
                if (d.eliminado <= 0 && d.entregaLimite > 0 && !d.entregaCerrada && entregaVencida(d)) {
                    try { cerrarEntrega(d); } catch (RuntimeException ex) { log.error("No se pudo cerrar la entrega " + d.id, ex); }
                }
            }
        }
    }

    // ------------------------------------------------------------ versiones (CU-23)

    public List<Version> historial(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.LECTURA);
        sinVersionesParaQuienMira(u, d);
        List<Version> h = new ArrayList<>(repo.historial(docId));
        java.util.Collections.reverse(h);
        return h;
    }

    public Map<String, Map<String, Object>> foto(Usuario u, String docId, int numero) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.LECTURA);
        sinVersionesParaQuienMira(u, d);
        Map<String, Map<String, Object>> f = repo.fotoVersion(docId, numero);
        if (f == null) throw ErrorNom.noEncontrado("La versión " + numero);
        return f;
    }

    /** Cada versión es una foto completa (con lo que después se borró): quien solo puede ver no las consulta. */
    private void sinVersionesParaQuienMira(Usuario u, Documento d) {
        if (soloMira(espacios.requerir(d.espacioId), u.id))
            throw ErrorNom.prohibido("Quien solo puede ver no consulta las versiones del documento");
    }

    public Version guardarVersion(Usuario u, String docId, String etiqueta) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.EDICION);
        revisarCuota(espacios.requerir(d.espacioId));
        String et = etiqueta == null || etiqueta.isBlank() ? "Guardado manual" : Textos.cortar(Textos.limpio(etiqueta).trim(), 120);
        synchronized (candado(docId)) {
            // Sin cambios desde la última versión y con la misma etiqueta (o sin etiqueta): se da esa (cada versión es una
            // foto completa del documento).
            if (!d.pendienteVersion && d.version > 0) {
                List<Version> h = repo.historial(docId);
                Version ult = h.isEmpty() ? null : h.get(h.size() - 1);
                if (ult != null && ult.numero == d.version && (etiqueta == null || etiqueta.isBlank() || et.equals(ult.etiqueta))) return ult;
            }
            return nuevaVersion(d, repo.estado(docId), u, et);
        }
    }

    /** ¿Alguna parte tiene dueno o es plantilla del maestro? */
    private static boolean tieneCandados(EstadoDocumento est) {
        for (var b : est.bloques.entrySet()) {
            for (var c : b.getValue().entrySet()) {
                Object v = c.getValue().v;
                if (("dueno".equals(c.getKey()) || c.getKey().startsWith("dueno:")) && v instanceof String s && !s.isEmpty()) return true;
                if ("maestro".equals(c.getKey()) && Boolean.TRUE.equals(v)) return true;
            }
        }
        for (Secuencia s : est.seq.values()) if (s.tieneDuenos()) return true;
        return false;
    }

    /** Restaura como version NUEVA; las intermedias se conservan. */
    public Version restaurar(Usuario u, String docId, int numero) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.LECTURA);
        if (!p.alMenos(Permiso.EDICION))
            throw ErrorNom.prohibido("Solo puedes consultar versiones");
        revisarCuota(espacios.requerir(d.espacioId));
        Map<String, Map<String, Object>> f = repo.fotoVersion(docId, numero);
        if (f == null) throw ErrorNom.noEncontrado("La versión " + numero);
        List<Operacion> ops;
        Version v;
        synchronized (candado(docId)) {
            EstadoDocumento est = repo.estado(docId);
            // Restaurar cambiaria tambien las partes de los demas: con partes asignadas, solo el propietario.
            if (p != Permiso.PROPIETARIO && tieneCandados(est))
                throw ErrorNom.prohibido("Este documento tiene partes asignadas: solo el propietario del espacio restaura versiones");
            MotorCRDT mot = motor(docId);
            ops = mot.restaurar(est, f, nodoServidor());
            for (Operacion op : ops) mot.fusionar(est, op);
            d.modificado = System.currentTimeMillis();
            d.ultimoEditorId = u.id;
            sincronizarMeta(d, est);
            repo.guardarEstado(docId, est);
            crecidoSinGuardar.remove(docId);
            repo.guardar(d);
            v = nuevaVersion(d, est, u, "Restaurada desde la versión " + numero);
        }
        Map<String, Object> paraProy;
        synchronized (candado(docId)) { paraProy = paraProyectores(repo.estado(docId), ops, "servidor"); }
        difusor.ops(docId, Map.of("ops", ops, "cliente", "servidor"), paraProy);
        difusor.avisarDocumento(docId, "version", Map.of("numero", v.numero, "desde", numero, "autor", u.nombre));
        return v;
    }

    private Version nuevaVersion(Documento d, EstadoDocumento est, Usuario autor, String etiqueta) {
        Version v = new Version();
        v.numero = d.version + 1;
        v.fecha = System.currentTimeMillis();
        v.autorId = autor == null ? null : autor.id;
        v.autorNombre = autor == null ? "Autoguardado" : autor.nombre;
        v.etiqueta = etiqueta;
        Map<String, Map<String, Object>> foto = est.foto();
        v.bloques = (int) Math.max(0, foto.keySet().stream().filter(k -> !k.startsWith(EstadoDocumento.SEQ)).count() - 1);
        v.letras = est.seq.values().stream().mapToInt(Secuencia::visibles).sum();
        repo.guardarVersion(d.id, v, foto);
        d.version = v.numero;
        d.pendienteVersion = false;
        d.ultimaVersion = v.fecha;
        repo.guardar(d);
        String duenio = espacios.requerir(d.espacioId).propietarioId;
        int conservar = cuentas.porId(duenio).map(x -> x.preferencias.versionesConservar).orElse(30);
        repo.depurar(d.id, conservar);
        return v;
    }

    /** Autoguardado: crea version de los documentos con cambios cada N minutos (preferencia del autor del ultimo cambio). */
    /** Cada minuto. */
    public void autoguardar() {
        long ahora = System.currentTimeMillis();
        for (String id : new ArrayList<>(motores.keySet())) {
            repo.porId(id).ifPresent(d -> {
                if (!d.pendienteVersion || d.eliminado > 0) return;
                int min = cuentas.porId(d.ultimoEditorId == null ? d.autorId : d.ultimoEditorId)
                        .map(x -> x.preferencias.autoguardadoMin).orElse(5);
                if (ahora - d.ultimaVersion < min * 60_000L) return;
                synchronized (candado(id)) {
                    Usuario autor = cuentas.porId(d.ultimoEditorId).orElse(null);
                    nuevaVersion(d, repo.estado(id), autor, "Autoguardado");
                }
                difusor.avisarDocumento(id, "guardado", Map.of("numero", d.version, "auto", true));
                log.detalle("Autoguardado del documento {} v{}", d.id, d.version);
            });
        }
        revisarEntregas();
        try { depurarPapelera(); } catch (RuntimeException ex) { log.error("No se pudo vaciar la papelera vencida", ex); }
        proyecciones.values().removeIf(p -> ahora - p.visto > 8 * 3_600_000L);
    }

    // ------------------------------------------------------------ 3.2 recibo de proceso de escritura

    /** Lineas de la bitacora de una persona, de la mas vieja a la mas nueva. */
    private List<Map<String, Object>> actividadDe(String docId, String usuarioId) {
        cerrarRachas(docId, true);
        List<Map<String, Object>> l = new ArrayList<>();
        for (Map<String, Object> a : repo.actividad(docId, 200_000)) if (usuarioId.equals(String.valueOf(a.get("usuarioId")))) l.add(a);
        Collections.reverse(l);
        return l;
    }

    /** Último recibo emitido por documento y persona: sin cambios en su contenido, se devuelve el mismo sin duplicar archivos. */
    private final Map<String, Object[]> ultimosRecibos = new ConcurrentHashMap<>();

    private Map<String, Object> construirRecibo(Documento d, String usuarioId) {
        return construirRecibo(d, usuarioId, actividadDe(d.id, usuarioId));
    }

    /**
     * El recibo: sesiones (inicio, fin, minutos activos, dispositivo), letras tecleadas contra
     * pegadas, pegados grandes (hora y tamano, nunca el texto), versiones y la huella SHA-256 de
     * todo eso. Se guarda la huella para poder comprobar despues que el recibo es autentico.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> construirRecibo(Documento d, String usuarioId, List<Map<String, Object>> act) {
        Usuario persona = cuentas.porId(usuarioId).orElse(null);
        List<Map<String, Object>> sesiones = new ArrayList<>();
        List<Map<String, Object>> grandes = new ArrayList<>();
        Map<String, Object> s = null;
        long tTotalMs = 0, tec = 0, peg = 0, cit = 0, bor = 0, opsN = 0, primera = 0, ultima = 0;
        String nombre = persona != null ? persona.nombre : null;
        for (Map<String, Object> a : act) {
            long fin = num(a.get("t")), ini = a.get("inicio") != null ? num(a.get("inicio")) : fin;
            if (nombre == null && a.get("usuario") != null) nombre = String.valueOf(a.get("usuario"));
            long dur = Math.max(5_000, fin - ini);
            String disp = String.valueOf(a.getOrDefault("dispositivo", "Navegador"));
            long t1 = num(a.get("tecleadas")), p1 = num(a.get("pegadas")), c1 = num(a.get("citadas")), b1 = num(a.get("borradas"));
            // Lineas viejas (antes de separar tecleado y pegado): todo lo escrito cuenta como tecleado.
            if (a.get("tecleadas") == null && a.get("pegadas") == null) t1 = num(a.get("escritas"));
            if (s != null && ini - num(s.get("fin")) <= 15 * 60_000L && disp.equals(s.get("dispositivo"))) {
                s.put("fin", Math.max(num(s.get("fin")), fin));
                s.put("ms", num(s.get("ms")) + dur);
            } else {
                s = new LinkedHashMap<>();
                s.put("inicio", ini);
                s.put("fin", fin);
                s.put("ms", dur);
                s.put("dispositivo", disp);
                s.put("letrasTecleadas", 0L);
                s.put("letrasPegadas", 0L);
                s.put("letrasCitadas", 0L);
                s.put("letrasBorradas", 0L);
                sesiones.add(s);
            }
            s.put("letrasTecleadas", num(s.get("letrasTecleadas")) + t1);
            s.put("letrasPegadas", num(s.get("letrasPegadas")) + p1);
            s.put("letrasCitadas", num(s.get("letrasCitadas")) + c1);
            s.put("letrasBorradas", num(s.get("letrasBorradas")) + b1);
            if (a.get("pegados") instanceof List<?> pl) for (Object o : pl) if (o instanceof Map<?, ?> pm) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("t", num(pm.get("t")));
                g.put("letras", num(pm.get("letras")));
                grandes.add(g);
            }
            tTotalMs += dur; tec += t1; peg += p1; cit += c1; bor += b1; opsN += num(a.get("operaciones"));
            if (primera == 0) primera = ini;
            ultima = Math.max(ultima, fin);
        }
        for (Map<String, Object> x : sesiones) x.put("minutosActivos", Math.max(1, Math.round(num(x.remove("ms")) / 60_000.0)));
        List<Version> vs = repo.historial(d.id);
        long suyas = vs.stream().filter(v -> usuarioId.equals(v.autorId)).count();
        Espacio e = espacios.requerir(d.espacioId);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("recibo", "NOM · Recibo de proceso de escritura");
        r.put("formato", 2);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", d.id);
        doc.put("nombre", d.nombre);
        doc.put("tipo", d.modo == null ? "TEXTO" : d.modo.name());
        doc.put("espacio", e.nombre);
        r.put("documento", doc);
        Map<String, Object> per = new LinkedHashMap<>();
        per.put("id", usuarioId);
        per.put("nombre", nombre == null ? "?" : nombre);
        r.put("persona", per);
        r.put("servidor", nodo.equipo());
        r.put("primeraActividad", primera);
        r.put("ultimaActividad", ultima);
        r.put("sesiones", sesiones);
        Map<String, Object> tot = new LinkedHashMap<>();
        tot.put("sesiones", (long) sesiones.size());
        tot.put("minutosActivos", sesiones.stream().mapToLong(x -> num(x.get("minutosActivos"))).sum());
        tot.put("letrasTecleadas", tec);
        tot.put("letrasPegadas", peg);
        // Fase 9: citas textuales insertadas con su fuente (no son ni tecleado ni pegado sin fuente).
        tot.put("letrasCitadas", cit);
        tot.put("letrasBorradas", bor);
        tot.put("operaciones", opsN);
        tot.put("pegadosGrandes", (long) grandes.size());
        tot.put("porcentajeTecleado", tec + peg + cit == 0 ? 100L : Math.round(tec * 100.0 / (tec + peg + cit)));
        tot.put("porcentajeCitado", tec + peg + cit == 0 ? 0L : Math.round(cit * 100.0 / (tec + peg + cit)));
        r.put("totales", tot);
        r.put("pegadosGrandes", grandes);
        Map<String, Object> ver = new LinkedHashMap<>();
        ver.put("total", (long) vs.size());
        ver.put("guardadasPorLaPersona", suyas);
        ver.put("ultima", (long) d.version);
        r.put("versiones", ver);
        String firma = Huella.sha256(r);
        String clave = d.id + "|" + usuarioId;
        Object[] previo = ultimosRecibos.get(clave);
        if (previo != null && firma.equals(previo[0])) return (Map<String, Object>) previo[1];
        r.put("generado", System.currentTimeMillis());
        String h = Huella.sha256(r);
        r.put("hash", h);
        Map<String, Object> reg = new LinkedHashMap<>();
        reg.put("documentoId", d.id);
        reg.put("usuarioId", usuarioId);
        reg.put("generado", r.get("generado"));
        reg.put("documento", d.nombre);
        reg.put("persona", per.get("nombre"));
        repo.guardarRecibo(h, reg);
        if (ultimosRecibos.size() > 2_000) ultimosRecibos.clear();
        ultimosRecibos.put(clave, new Object[] { firma, r });
        return r;
    }

    /** La persona ve su propio recibo; el propietario del espacio, el de cualquiera. */
    public Map<String, Object> recibo(Usuario u, String docId, String usuarioId) {
        Documento d = requerir(docId);
        Espacio e = espacios.requerir(d.espacioId);
        Permiso p = espacios.exigir(e, u, Permiso.LECTURA);
        String quien = usuarioId == null || usuarioId.isBlank() ? u.id : usuarioId;
        if (!quien.equals(u.id) && p != Permiso.PROPIETARIO)
            throw ErrorNom.prohibido("Solo el propietario del espacio ve el recibo de otras personas");
        topes.exigir("recibo|" + u.id, 15, "Muchos recibos seguidos: espera un momento");
        return construirRecibo(d, quien);
    }

    /** Publico: ¿este recibo lo emitio este servidor y nadie lo cambio? */
    public Map<String, Object> verificarRecibo(Map<String, Object> recibo) {
        if (recibo == null || !(recibo.get("hash") instanceof String h)) throw ErrorNom.invalido("Ese archivo no es un recibo de NOM", null);
        Map<String, Object> sin = new LinkedHashMap<>(recibo);
        sin.remove("hash");
        String calculado = Huella.sha256(sin);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("hash", h);
        if (!calculado.equals(h)) {
            r.put("valido", false);
            r.put("motivo", "El contenido no coincide con su huella: el recibo fue modificado después de emitirse.");
            return r;
        }
        Map<String, Object> reg = repo.recibo(h);
        if (reg == null) {
            r.put("valido", false);
            r.put("motivo", "Este servidor no emitió ese recibo (o se emitió en otro servidor).");
            return r;
        }
        r.put("valido", true);
        r.put("emitido", reg.get("generado"));
        r.put("documento", reg.get("documento"));
        r.put("persona", reg.get("persona"));
        r.put("servidor", nodo.equipo());
        return r;
    }

    // ------------------------------------------------------------ 3.3 mapa de aportes

    /** Cuanto aporto cada persona (de la bitacora) y cuanto de su texto sigue en el documento. */
    public Map<String, Object> aportes(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.LECTURA);
        topes.exigir("aportes|" + u.id, 30, "Muchas consultas de aportes seguidas: espera un momento");
        cerrarRachas(docId, true);
        Map<String, Map<String, Object>> per = new LinkedHashMap<>();
        Map<String, String> nodoUsuario = new HashMap<>();
        List<Map<String, Object>> act = repo.actividad(docId, 200_000);
        Collections.reverse(act);
        for (Map<String, Object> a : act) {
            String uid = String.valueOf(a.get("usuarioId"));
            Map<String, Object> m = per.computeIfAbsent(uid, k -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("usuarioId", uid);
                for (String c : new String[] { "escritas", "borradas", "tecleadas", "pegadas", "operaciones", "minutos", "enDocumento" }) x.put(c, 0L);
                return x;
            });
            m.put("usuario", a.get("usuario"));
            m.put("color", a.get("color"));
            for (String c : new String[] { "escritas", "borradas", "tecleadas", "pegadas", "operaciones" }) m.put(c, num(m.get(c)) + num(a.get(c)));
            if (a.get("tecleadas") == null && a.get("pegadas") == null) m.put("tecleadas", num(m.get("tecleadas")) + num(a.get("escritas")));
            long fin = num(a.get("t")), ini = a.get("inicio") != null ? num(a.get("inicio")) : fin;
            m.put("ms", num(m.get("ms")) + Math.max(5_000, fin - ini));
            m.put("ultima", fin);
            if (a.get("cliente") != null && !"".equals(a.get("cliente"))) nodoUsuario.put(String.valueOf(a.get("cliente")), uid);
        }
        long total = 0, sinAutor = 0;
        EstadoDocumento est;
        synchronized (candado(docId)) { est = repo.estado(docId); }
        for (Secuencia s : est.seq.values()) {
            for (var c : s.caracteres().entrySet()) {
                if (Secuencia.FIN.equals(c.getKey()) || !c.getValue().visible()) continue;
                total++;
                String n = c.getKey().substring(c.getKey().indexOf('@') + 1);
                String uid = nodoUsuario.get(n);
                Map<String, Object> m = uid == null ? null : per.get(uid);
                if (m == null) sinAutor++; else m.put("enDocumento", num(m.get("enDocumento")) + 1);
            }
        }
        List<Map<String, Object>> l = new ArrayList<>(per.values());
        for (Map<String, Object> m : l) m.put("minutos", Math.max(1, Math.round(num(m.remove("ms")) / 60_000.0)));
        l.sort((a, b) -> Long.compare(num(b.get("enDocumento")) * 4 + num(b.get("escritas")), num(a.get("enDocumento")) * 4 + num(a.get("escritas"))));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("personas", l);
        r.put("letrasEnDocumento", total);
        r.put("sinAutor", sinAutor);
        return r;
    }

    // ------------------------------------------------------------ 5.5 presentar en otra pantalla

    private static final class Proyeccion {
        final String codigo, docId, espacioId, usuarioId;
        volatile String pagina;
        volatile int paso;
        volatile Map<String, Object> marcas;
        volatile long visto = System.currentTimeMillis();

        Proyeccion(String codigo, String docId, String espacioId, String usuarioId) {
            this.codigo = codigo; this.docId = docId; this.espacioId = espacioId; this.usuarioId = usuarioId;
        }
    }

    private final Map<String, Proyeccion> proyecciones = new ConcurrentHashMap<>();

    private Proyeccion proyeccionDe(String docId, String usuarioId) {
        for (Proyeccion p : proyecciones.values()) if (p.docId.equals(docId) && p.usuarioId.equals(usuarioId)) return p;
        return null;
    }

    private static Map<String, Object> estadoProyeccion(Proyeccion p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("codigo", p.codigo);
        m.put("pagina", p.pagina);
        m.put("paso", p.paso);
        if (p.marcas != null) m.put("marcas", p.marcas);
        return m;
    }

    /** Quien presenta pide un codigo: el proyector (otro navegador) lo abre sin iniciar sesion. */
    public synchronized Map<String, Object> iniciarProyeccion(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.LECTURA);
        Proyeccion p = proyeccionDe(docId, u.id);
        if (p == null) {
            String c;
            do { c = cuentas.codigo(6); } while (proyecciones.containsKey(c));
            p = new Proyeccion(c, docId, d.espacioId, u.id);
            proyecciones.put(c, p);
        }
        p.visto = System.currentTimeMillis();
        return estadoProyeccion(p);
    }

    public Map<String, Object> moverProyeccion(Usuario u, String docId, String pagina, int paso) {
        if (pagina != null && (pagina.length() > 64 || !pagina.matches("[A-Za-z0-9_.:-]+"))) throw ErrorNom.invalido("Diapositiva no válida", "pagina");
        permiso(u, requerir(docId), Permiso.LECTURA);
        Proyeccion p = proyeccionDe(docId, u.id);
        if (p == null) { iniciarProyeccion(u, docId); p = proyeccionDe(docId, u.id); }
        boolean otra = pagina != null && !pagina.equals(p.pagina);
        p.pagina = pagina;
        p.paso = Math.max(0, paso);
        p.visto = System.currentTimeMillis();
        if (otra) p.marcas = null;   // los trazos de la pluma son de cada diapositiva
        difusor.avisarProyectores(p.codigo, "diapositiva", estadoProyeccion(p));
        return estadoProyeccion(p);
    }

    /**
     * 8.3 Puntero láser y pluma: se reenvían a los proyectores (no se guardan en el documento).
     * marcas = { puntero: { x, y } | null, trazos: [[x, y, x, y, …], …], color }. Con tope de tamaño.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> marcarProyeccion(Usuario u, String docId, Map<String, Object> marcas) {
        permiso(u, requerir(docId), Permiso.LECTURA);
        Proyeccion p = proyeccionDe(docId, u.id);
        if (p == null) throw new ErrorNom(ErrorNom.NO_EXISTE, "No estás presentando este documento en otra pantalla");
        Map<String, Object> m = new LinkedHashMap<>();
        Object pu = marcas == null ? null : marcas.get("puntero");
        if (pu instanceof Map<?, ?> pm && pm.get("x") instanceof Number x && pm.get("y") instanceof Number y)
            m.put("puntero", Map.of("x", x.doubleValue(), "y", y.doubleValue()));
        List<List<Double>> trazos = new ArrayList<>();
        if (marcas != null && marcas.get("trazos") instanceof List<?> l) {
            for (Object t : l) {
                if (trazos.size() >= 60) break;
                if (!(t instanceof List<?> pts)) continue;
                List<Double> tr = new ArrayList<>();
                for (Object v : pts) { if (tr.size() >= 800) break; if (v instanceof Number n) tr.add(Math.round(n.doubleValue() * 10) / 10.0); }
                if (tr.size() >= 2) trazos.add(tr);
            }
        }
        m.put("trazos", trazos);
        Object color = marcas == null ? null : marcas.get("color");
        m.put("color", color instanceof String c && c.matches("#[0-9a-fA-F]{6}") ? c : "#F2385A");
        p.marcas = m;
        p.visto = System.currentTimeMillis();
        difusor.avisarProyectores(p.codigo, "marcas", m);
        return Map.of("ok", true);
    }

    public void terminarProyeccion(Usuario u, String docId) {
        Proyeccion p = proyeccionDe(docId, u.id);
        if (p == null) return;
        proyecciones.remove(p.codigo);
        difusor.avisarProyectores(p.codigo, "fin", Map.of("ok", true));
    }

    private Proyeccion proyeccionVigente(String codigo) {
        final Proyeccion p = codigo == null ? null : proyecciones.get(codigo.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""));
        Documento d = p == null ? null : repo.porId(p.docId).orElse(null);
        // Si quien presenta ya no puede ver el documento (le quitaron el acceso, se movió a otro espacio o se
        // fue a la papelera), su código deja de servir.
        boolean vale = p != null && d != null && d.eliminado <= 0 && p.espacioId.equals(d.espacioId)
                && espacios.repositorio().porId(d.espacioId).map(e -> e.permisoDe(p.usuarioId) != null).orElse(false);
        if (!vale) {
            if (p != null) proyecciones.remove(p.codigo);
            throw new ErrorNom(ErrorNom.NO_EXISTE, "Ese código no corresponde a ninguna presentación activa");
        }
        return p;
    }

    /** Lo que no se muestra a quien solo mira (pantalla de proyección o enlace para ver): notas del orador y partes asignadas. */
    private static boolean campoPrivado(String k) { return k.startsWith("nota:") || k.startsWith("dueno:"); }

    /**
     * La parte de un lote que puede ver una pantalla de proyección (5.5) o quien solo puede ver: sin comentarios, sin notas del orador, sin
     * dueños de partes y sin el archivo de Office original (que trae sus propios comentarios y notas). null si no queda nada.
     */
    private static Map<String, Object> paraProyectores(EstadoDocumento est, List<Operacion> ops, String cliente) {
        List<Operacion> r = new ArrayList<>();
        for (Operacion op : ops) {
            if ("_origen".equals(op.bloque())) continue;
            // Lo que vuelve a verse (deshacer un borrado, restaurar) no viaja en la copia de las pantallas: que la vuelvan a pedir.
            if (op.esSecuencia() ? op.s() != null && "v".equals(op.s().get("k")) && Boolean.TRUE.equals(op.s().get("v"))
                    : op.campos() != null && op.campos().containsKey("eliminado") && !Boolean.TRUE.equals(op.campos().get("eliminado")))
                return Map.of("recargar", true);
            if (op.esSecuencia()) { if (!"comentario".equals(est.valor(op.bloque(), "tipo"))) r.add(new Operacion(op.id(), op.bloque(), op.campos(), op.t(), op.n(), op.s(), null)); continue; }
            Map<String, Object> c = op.campos();
            if (c == null || "comentario".equals(c.containsKey("tipo") ? c.get("tipo") : est.valor(op.bloque(), "tipo"))) continue;
            if (c.keySet().stream().anyMatch(ServicioDocumentos::campoPrivado)) {
                c = new LinkedHashMap<>(c);
                c.keySet().removeIf(ServicioDocumentos::campoPrivado);
                if (c.isEmpty()) continue;
            }
            r.add(new Operacion(op.id(), op.bloque(), c, op.t(), op.n(), null, null));
        }
        return r.isEmpty() ? null : Map.of("ops", r, "cliente", cliente == null ? "" : cliente);
    }

    /** Una copia del estado para quien solo mira: sin comentarios, notas del orador, dueños ni el original de Office. */
    private static EstadoDocumento paraMirar(EstadoDocumento copia, boolean sinAnimaciones) {
        // Lo borrado no se muestra: los bloques eliminados no viajan y el texto oculto va sin su contenido.
        Set<String> eliminados = new HashSet<>();
        copia.bloques.forEach((id, campos) -> {
            Registro r = campos.get("eliminado");
            if (!Operacion.DOC.equals(id) && r != null && Boolean.TRUE.equals(r.v)) eliminados.add(id);
        });
        copia.bloques.entrySet().removeIf(en -> "_origen".equals(en.getKey()) || eliminados.contains(en.getKey())
                || (en.getValue().get("tipo") != null && "comentario".equals(en.getValue().get("tipo").v)));
        copia.seq.keySet().removeIf(eliminados::contains);
        copia.seq.replaceAll((b, sq) -> sq.sinOcultos());
        Map<String, Registro> meta = copia.bloques.get(Operacion.DOC);
        if (meta != null) meta.keySet().removeIf(k -> campoPrivado(k) || (sinAnimaciones && k.startsWith("anim:")));
        return copia;
    }

    /** Publico (con el codigo): la presentacion y en que diapositiva va. */
    public Map<String, Object> verProyeccion(String codigo) {
        Proyeccion p = proyeccionVigente(codigo);
        Documento d = requerir(p.docId);
        Map<String, Object> r = new LinkedHashMap<>(estadoProyeccion(p));
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("id", d.id);
        doc.put("nombre", d.nombre);
        doc.put("modo", d.modo);
        r.put("documento", doc);
        // (sin comentarios, notas del orador ni el original de Office: la pantalla del proyector la ve la sala)
        synchronized (candado(d.id)) { r.put("estado", paraMirar(repo.estado(d.id).copia(), false)); }
        return r;
    }

    public void suscribirProyeccion(String codigo, Canal canal) {
        Proyeccion p = proyeccionVigente(codigo);
        difusor.suscribirProyector(p.espacioId, p.docId, p.codigo, p.usuarioId, canal);
        try { canal.enviar("diapositiva", estadoProyeccion(p)); } catch (java.io.IOException ignorado) { }
    }

    // ------------------------------------------------------------ 8.5 papelera

    /** Dias que un documento pasa en la papelera antes de borrarse solo. */
    public static final int DIAS_PAPELERA = 30;
    private static final long DIA = 86_400_000L;
    private volatile long ultimaDepuracion;

    private Documento requerirEnPapelera(String id) {
        Documento d = repo.porId(id).orElseThrow(() -> ErrorNom.noEncontrado("El documento"));
        if (d.eliminado <= 0) throw new ErrorNom(ErrorNom.CONFLICTO, "Ese documento no está en la papelera");
        return d;
    }

    /** Lo que hay en la papelera del espacio (lo ve quien puede editar). */
    public List<Map<String, Object>> papelera(Usuario u, String espacioId) {
        espacios.exigir(espacios.requerir(espacioId), u, Permiso.EDICION);
        long ahora = System.currentTimeMillis();
        List<Map<String, Object>> r = new ArrayList<>();
        for (Documento d : repo.delEspacio(espacioId)) {
            if (d.eliminado <= 0) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.id);
            m.put("nombre", d.nombre);
            m.put("modo", d.modo);
            m.put("eliminado", d.eliminado);
            m.put("eliminadoPor", d.eliminadoPor);
            if (d.llave != null) m.put("llave", d.llave);
            m.put("dias", Math.max(0, DIAS_PAPELERA - (ahora - d.eliminado) / DIA));
            r.add(m);
        }
        r.sort((a, b) -> Long.compare(num(b.get("eliminado")), num(a.get("eliminado"))));
        return r;
    }

    /** Saca un documento de la papelera (vuelve a su espacio tal como estaba). */
    public Documento sacarDePapelera(Usuario u, String docId) {
        Documento d = requerirEnPapelera(docId);
        Espacio e = espacios.requerir(d.espacioId);
        Permiso p = espacios.exigir(e, u, Permiso.EDICION);
        d.eliminado = 0;
        d.eliminadoPor = null;
        repo.guardar(d);
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "creado", "id", d.id));
        return vistaPara(d, u, p);
    }

    /** Borrar para siempre: solo el propietario del espacio. */
    public void borrarParaSiempre(Usuario u, String docId) {
        Documento d = requerirEnPapelera(docId);
        espacios.exigir(espacios.requerir(d.espacioId), u, Permiso.PROPIETARIO);
        borrarDeVerdad(d);
    }

    /**
     * Borrar la cuenta (la pide su dueno, con su contrasena ya comprobada). Sus espacios se borran
     * con todos sus documentos y versiones; de los espacios de otros solo se le quita el acceso (lo
     * que escribio ahi se queda: es del espacio). No se puede deshacer.
     */
    public Map<String, Object> eliminarCuenta(Usuario u) {
        int nEsp = 0, nDoc = 0;
        for (Espacio e : new java.util.ArrayList<>(espacios.todos())) {
            if (u.id.equals(e.propietarioId)) {
                for (Documento d : repo.delEspacio(e.id)) { borrarDeVerdad(d); nDoc++; }
                espacios.borrar(e);
                nEsp++;
            } else espacios.quitarCuenta(e, u.id);
        }
        cuentas.borrar(u);
        usoCache.clear();
        return Map.of("espacios", nEsp, "documentos", nDoc);
    }

    /**
     * F.5 «Descargar los datos de mi cuenta»: lo que este servidor guarda de la cuenta, sin la huella
     * de la contrasena ni del codigo: datos, preferencias, aceptacion de terminos, espacios con su
     * permiso, documentos que creo y su actividad (resumida).
     */
    public Map<String, Object> datosDeCuenta(Usuario u) {
        topes.exigir("datosCuenta|" + u.id, 6, "Acabas de descargar los datos de tu cuenta: espera un momento");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("descargado", System.currentTimeMillis());
        r.put("servidor", nodo.equipo());
        Map<String, Object> c = new LinkedHashMap<>(ServicioCuentas.publico(u));
        c.put("preferencias", u.preferencias);
        c.put("aceptoVersion", u.aceptoVersion);
        c.put("aceptoFecha", u.aceptoFecha);
        c.put("tieneCodigoRecuperacion", u.hashRecuperacion != null);
        c.put("bloqueadoHasta", u.bloqueadoHasta);
        r.put("cuenta", c);
        List<Map<String, Object>> esp = new ArrayList<>(), docs = new ArrayList<>(), act = new ArrayList<>();
        for (Espacio e : espacios.todos()) {
            Permiso p = e.permisoDe(u.id);
            if (p == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id);
            m.put("nombre", e.nombre);
            m.put("permiso", p);
            m.put("propietario", u.id.equals(e.propietarioId));
            m.put("creado", e.creado);
            if (e.avisos != null && e.avisos.get(u.id) != null) m.put("avisos", e.avisos.get(u.id));
            esp.add(m);
            for (Documento d : repo.delEspacio(e.id)) {
                if (u.id.equals(d.autorId)) {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("id", d.id);
                    x.put("nombre", d.nombre);
                    x.put("espacio", e.nombre);
                    x.put("tipo", d.modo);
                    x.put("creado", d.creado);
                    x.put("modificado", d.modificado);
                    x.put("enPapelera", d.eliminado > 0);
                    docs.add(x);
                }
                try {
                    cerrarRachas(d.id, true);
                    for (Map<String, Object> a : repo.actividad(d.id, 5000)) {
                        if (!u.id.equals(String.valueOf(a.get("usuarioId")))) continue;
                        Map<String, Object> x = new LinkedHashMap<>();
                        x.put("documento", d.nombre);
                        x.put("inicio", a.get("inicio"));
                        x.put("fin", a.get("t"));
                        x.put("dispositivo", a.get("dispositivo"));
                        for (String k : List.of("operaciones", "escritas", "borradas", "tecleadas", "pegadas", "citadas")) x.put(k, a.get(k));
                        act.add(x);
                    }
                } catch (RuntimeException ex) { log.aviso("Actividad ilegible de {}", d.id); }
            }
        }
        r.put("espacios", esp);
        r.put("documentosCreados", docs);
        r.put("actividad", act);
        r.put("nota", "Sin la huella de la contraseña ni del código de recuperación. El contenido de cada documento se descarga desde el documento (Office o .nom) o con «Descargar todo» del espacio.");
        return r;
    }

    public Map<String, Object> vaciarPapelera(Usuario u, String espacioId) {
        espacios.exigir(espacios.requerir(espacioId), u, Permiso.PROPIETARIO);
        int n = 0;
        for (Documento d : repo.delEspacio(espacioId)) if (d.eliminado > 0) { borrarDeVerdad(d); n++; }
        return Map.of("borrados", n);
    }

    private void borrarDeVerdad(Documento d) {
        synchronized (candado(d.id)) {
            sucios.remove(d.id);
            repo.borrar(d.id);
        }
        cerrarProyeccionesDe(d.id);
        motores.remove(d.id);
        usoCache.clear();
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "borrado", "id", d.id));
    }

    /** Lo que lleva mas de 30 dias en la papelera se borra solo (se revisa cada hora, con el autoguardado). */
    public int depurarPapelera() {
        long ahora = System.currentTimeMillis();
        if (ahora - ultimaDepuracion < 3_600_000L) return 0;
        ultimaDepuracion = ahora;
        int n = 0;
        for (Espacio e : espacios.todos())
            for (Documento d : repo.delEspacio(e.id))
                if (d.eliminado > 0 && ahora - d.eliminado > DIAS_PAPELERA * DIA) { borrarDeVerdad(d); n++; }
        if (n > 0) log.info("Papelera: {} documentos de hace más de {} días se borraron", n, DIAS_PAPELERA);
        return n;
    }

    // ------------------------------------------------------------ 8.5 nombre, copia, mover, carpetas, destacados

    private static String nombreValido(String nombre) {
        nombre = nombre == null ? "" : nombre.trim();
        if (!ServicioEspacios.cifrado(nombre)) nombre = Textos.limpio(nombre).trim();
        if (nombre.isEmpty()) throw ErrorNom.invalido("Escribe un nombre", "nombre");
        if (nombre.length() > (ServicioEspacios.cifrado(nombre) ? 600 : 120)) throw ErrorNom.invalido("Máximo 120 caracteres", "nombre");
        return nombre;
    }

    /** Cambiar el nombre desde la lista (el nombre vive en el documento: se manda como cambio a quien lo tenga abierto). */
    public Documento renombrar(Usuario u, String docId, String nombre) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.EDICION);
        String nuevo = nombreValido(nombre);
        if (espacios.requerir(d.espacioId).e2e && !ServicioEspacios.cifrado(nuevo))
            throw ErrorNom.invalido("En un espacio cifrado el nombre se cifra en tu equipo (actualiza la app)", "nombre");
        Operacion op;
        synchronized (candado(docId)) {
            EstadoDocumento est = repo.estado(docId);
            String n = nodoServidor();
            long t = est.reloj + 1;
            op = new Operacion(n + ":nom" + t, Operacion.DOC, Map.of("nombre", nuevo), t, n);
            motor(docId).fusionar(est, op);
            d.modificado = System.currentTimeMillis();
            d.pendienteVersion = true;
            sincronizarMeta(d, est);
            sucios.add(docId);
            repo.guardar(d);
        }
        difusor.ops(docId, Map.of("ops", List.of(op), "cliente", "servidor"));
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
        return vistaPara(d, u, p);
    }

    /**
     * Hacer una copia (en el mismo espacio o en otro donde la persona pueda editar). Tambien sirve
     * para guardar un documento como plantilla del espacio y para crear uno nuevo desde una plantilla.
     */
    public Documento copiar(Usuario u, String docId, String espacioDestino, String nombre, boolean comoPlantilla) {
        Documento origen = requerir(docId);
        permiso(u, origen, Permiso.LECTURA);
        String destinoId = espacioDestino == null || espacioDestino.isBlank() ? origen.espacioId : espacioDestino;
        Espacio e = espacios.requerir(destinoId);
        Permiso p = espacios.exigir(e, u, Permiso.EDICION);
        revisarCuota(e);
        // Fase 15: un documento cifrado solo se copia dentro de su espacio (la llave es de ese espacio).
        Espacio eo = espacios.requerir(origen.espacioId);
        if ((eo.e2e || e.e2e) && !destinoId.equals(origen.espacioId))
            throw ErrorNom.invalido("Un documento cifrado de extremo a extremo no se copia a otro espacio: descárgalo (.nom) e impórtalo allá", null);
        if (eo.e2e && (nombre == null || !ServicioEspacios.cifrado(nombre.trim())))
            throw ErrorNom.invalido("En un espacio cifrado, el nombre de la copia se cifra en tu equipo (actualiza la app)", "nombre");
        String nuevo = nombre == null || nombre.isBlank()
                ? (comoPlantilla || origen.plantilla ? origen.nombre : "Copia de " + origen.nombre) : nombre.trim();
        if (eo.e2e && ServicioEspacios.cifrado(nuevo)) {
            if (nuevo.length() > 600) throw ErrorNom.invalido("El nombre es demasiado largo", "nombre");
        } else {
            nuevo = Textos.cortar(Textos.limpio(nuevo), 120);
        }
        EstadoDocumento est;
        synchronized (candado(docId)) { est = repo.estado(docId).copia(); }
        // quien solo puede ver copia lo mismo que ve (sin lo borrado ni lo privado)
        if (soloMira(eo, u.id)) paraMirar(est, false);
        // lo que el documento tiene en el almacén de binarios (imágenes, el Office original) va también al otro espacio
        if (!destinoId.equals(origen.espacioId)) {
            Set<String> bins = new HashSet<>();
            refsBinarios(est, bins);
            copiaBinarios.copiar(origen.espacioId, destinoId, bins);
        }
        long ahora = System.currentTimeMillis();
        Documento d = new Documento();
        d.id = cifrado.id();
        d.espacioId = destinoId;
        d.nombre = nuevo;
        d.modo = origen.modo;
        d.autorId = u.id;
        d.creado = ahora;
        d.modificado = ahora;
        d.ultimoEditorId = u.id;
        d.plantilla = comoPlantilla;
        d.llave = origen.llave;
        d.carpeta = destinoId.equals(origen.espacioId) && !comoPlantilla && !origen.plantilla ? origen.carpeta : null;
        String n = nodoServidor();
        long t = est.reloj + 1;
        motor(d.id).fusionar(est, new Operacion(n + ":copia" + t, Operacion.DOC, Map.of("nombre", nuevo), t, n));
        sincronizarMeta(d, est);
        repo.guardarEstado(d.id, est);
        crecidoSinGuardar.remove(d.id);
        repo.guardar(d);
        nuevaVersion(d, est, u, comoPlantilla ? "Plantilla hecha de «" + origen.nombre + "»"
                : origen.plantilla ? "Desde la plantilla «" + origen.nombre + "»" : "Copia de «" + origen.nombre + "»");
        usoCache.clear();
        difusor.avisarEspacio(destinoId, "documentos", Map.of("accion", "creado", "id", d.id));
        return vistaPara(d, u, p);
    }

    /** Mover a otro espacio (hay que poder editar en los dos). */
    public Documento mover(Usuario u, String docId, String espacioDestino) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.EDICION);
        // Sacar un documento de su espacio es cosa del propietario del espacio (como borrarlo para siempre); quien edita
        // puede hacer una copia.
        if (p != Permiso.PROPIETARIO)
            throw ErrorNom.prohibido("Solo el propietario del espacio saca un documento de él. Puedes hacer una copia en otro de tus espacios.");
        Espacio destino = espacios.requerir(espacioDestino == null ? "" : espacioDestino);
        Permiso enDestino = espacios.exigir(destino, u, Permiso.EDICION);
        if (destino.id.equals(d.espacioId)) return vistaPara(d, u, p);
        if (destino.e2e || espacios.requerir(d.espacioId).e2e)
            throw ErrorNom.invalido("Un documento cifrado de extremo a extremo no se mueve a otro espacio (ni uno normal a uno cifrado)", null);
        revisarCuota(destino);
        // sus binarios (los del estado y los de sus versiones: restaurar una versión vieja también tiene que verse) van al
        // espacio nuevo antes de moverlo; en el de antes se quedan hasta que la limpieza vea que ya nadie los usa
        Set<String> bins = new HashSet<>();
        synchronized (candado(docId)) { refsBinarios(repo.estado(docId), bins); }
        for (Version v : repo.historial(docId)) {
            try { refsEn(repo.fotoVersion(docId, v.numero), bins); } catch (RuntimeException ex) { /* una versión ilegible no detiene la mudanza */ }
        }
        copiaBinarios.copiar(d.espacioId, destino.id, bins);
        String antes = d.espacioId;
        d.espacioId = destino.id;
        d.carpeta = null;
        repo.guardar(d);
        usoCache.clear();
        difusor.avisarDocumento(docId, "movido", Map.of("espacioId", destino.id, "espacio", destino.nombre, "por", u.nombre));
        // Quien lo tenía abierto y no es del espacio nuevo deja de recibir sus cambios en vivo (y sus proyectores).
        difusor.cerrarDocumento(docId, uid -> destino.permisoDe(uid) == null);
        proyecciones.values().removeIf(x -> x.docId.equals(docId));
        difusor.avisarEspacio(antes, "documentos", Map.of("accion", "eliminado", "id", d.id));
        difusor.avisarEspacio(destino.id, "documentos", Map.of("accion", "creado", "id", d.id));
        return vistaPara(d, u, enDestino);
    }

    private static String carpetaValida(String c) {
        if (c == null) return null;
        c = Textos.limpio(c).trim().replaceAll("\\s+", " ");
        if (c.isEmpty()) return null;
        if (c.length() > 60) throw ErrorNom.invalido("El nombre de la carpeta es muy largo (máximo 60)", "carpeta");
        return c;
    }

    /** Poner un documento en una carpeta del espacio (null o vacio: sin carpeta). */
    public Documento fijarCarpeta(Usuario u, String docId, String carpeta) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.EDICION);
        d.carpeta = carpetaValida(carpeta);
        repo.guardar(d);
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
        return vistaPara(d, u, p);
    }

    /** Renombrar una carpeta (o quitarla, con a = null): cambia en todos sus documentos. */
    public Map<String, Object> renombrarCarpeta(Usuario u, String espacioId, String de, String a) {
        espacios.exigir(espacios.requerir(espacioId), u, Permiso.EDICION);
        String origen = carpetaValida(de), nueva = carpetaValida(a);
        if (origen == null) throw ErrorNom.invalido("¿Qué carpeta?", "de");
        int n = 0;
        for (Documento d : repo.delEspacio(espacioId)) {
            if (!origen.equals(d.carpeta)) continue;
            d.carpeta = nueva;
            repo.guardar(d);
            n++;
        }
        difusor.avisarEspacio(espacioId, "documentos", Map.of("accion", "carpetas"));
        return Map.of("documentos", n);
    }

    /** Destacado: una marca personal (cada quien ve solo la suya). */
    public Documento destacar(Usuario u, String docId, boolean si) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.LECTURA);
        List<String> l = d.destacadoPor == null ? new ArrayList<>() : new ArrayList<>(d.destacadoPor);
        l.remove(u.id);
        if (si) l.add(u.id);
        d.destacadoPor = l.isEmpty() ? null : l;
        repo.guardar(d);
        return vistaPara(d, u, p);
    }

    // ------------------------------------------------------------ 8.5 buscar dentro de los documentos

    /** Minusculas y sin acentos, letra por letra (asi las posiciones coinciden con el texto original). */
    private static String normal(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 128) { b.append(Character.toLowerCase(c)); continue; }
            String n = java.text.Normalizer.normalize(String.valueOf(c), java.text.Normalizer.Form.NFD);
            b.append(Character.toLowerCase(n.isEmpty() ? c : n.charAt(0)));
        }
        return b.toString();
    }

    /** Una etiqueta HTML (cada búsqueda termina en el siguiente '<' o '>'). */
    private static final java.util.regex.Pattern SIN_ETIQUETA = java.util.regex.Pattern.compile("<[^<>]*+>");

    /** Todo el texto de un documento: letras del texto, celdas, figuras, notas y ecuaciones (sin comentarios). */
    static String textoBuscable(EstadoDocumento est) {
        StringBuilder sb = new StringBuilder();
        // El texto de un documento de texto vive en la secuencia «cuerpo», que no siempre tiene campos propios (un Word
        // importado no los tiene): una secuencia sin bloque cuenta; solo se salta la de un bloque borrado.
        est.seq.forEach((b, sec) -> { if ((est.vivo(b) || !est.bloques.containsKey(b)) && sb.length() < 400_000) sb.append(sec.textoVisible(200_000)).append('\n'); });
        for (var en : est.bloques.entrySet()) {
            if (sb.length() > 400_000) break;
            String id = en.getKey();
            if (!est.vivo(id) && !Operacion.DOC.equals(id)) continue;
            if ("comentario".equals(est.valor(id, "tipo"))) continue;
            en.getValue().forEach((k, r) -> {
                Object v = r == null ? null : r.v;
                String t = v instanceof String x ? x : v instanceof Number ? String.valueOf(v) : null;
                if (t == null || t.isBlank()) return;
                if (k.equals("texto") || k.equals("titulo") || k.equals("etiqueta") || k.equals("alt") || k.equals("tex") || k.startsWith("c:") || k.startsWith("nota:"))
                    sb.append(t).append('\n');
                else if (k.equals("html"))
                    sb.append(SIN_ETIQUETA.matcher(t).replaceAll(" ").replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")).append('\n');
            });
        }
        return sb.toString();
    }

    /** Busca en el nombre y en el contenido de los documentos del espacio (sin acentos ni mayusculas). */
    private final Topes topes = new Topes();
    /** Búsquedas a la vez en todo el servidor (cada una arma el texto de todos los documentos del espacio). */
    private final java.util.concurrent.Semaphore busquedas = new java.util.concurrent.Semaphore(2, true);

    public List<Map<String, Object>> buscar(Usuario u, String espacioId, String q) {
        espacios.exigir(espacios.requerir(espacioId), u, Permiso.LECTURA);
        String aguja0 = normal(q == null ? "" : q.trim().replaceAll("\\s+", " "));
        if (aguja0.length() < 2) return List.of();
        topes.exigir("buscar|" + u.id, 40, "Muchas búsquedas seguidas: espera un momento");
        boolean turno;
        try { turno = busquedas.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); turno = false; }
        if (!turno) throw new ErrorNom(ErrorNom.DEMASIADOS, "El servidor está buscando mucho a la vez: intenta en un momento");
        try { return buscarConTurno(espacioId, aguja0); } finally { busquedas.release(); }
    }

    private List<Map<String, Object>> buscarConTurno(String espacioId, String aguja) {
        if (aguja.length() > 80) aguja = aguja.substring(0, 80);
        List<Map<String, Object>> r = new ArrayList<>();
        for (Documento d : repo.delEspacio(espacioId)) {
            if (d.eliminado > 0) continue;
            String texto;
            synchronized (candado(d.id)) { texto = textoBuscable(repo.estado(d.id)); }
            String plano = normal(texto);
            int i = plano.indexOf(aguja);
            boolean enNombre = normal(d.nombre).contains(aguja);
            if (i < 0 && !enNombre) continue;
            int veces = 0;
            for (int k = i; k >= 0 && veces < 99; k = plano.indexOf(aguja, k + aguja.length())) veces++;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.id);
            m.put("nombre", d.nombre);
            m.put("modo", d.modo);
            m.put("modificado", d.modificado);
            m.put("carpeta", d.carpeta);
            m.put("plantilla", d.plantilla);
            m.put("enNombre", enNombre);
            m.put("veces", veces);
            if (i >= 0) {
                int a = Math.max(0, i - 60), b = Math.min(texto.length(), i + aguja.length() + 80);
                m.put("antes", (a > 0 ? "…" : "") + texto.substring(a, i).replaceAll("\\s+", " "));
                m.put("encontrado", texto.substring(i, i + aguja.length()));
                m.put("despues", texto.substring(i + aguja.length(), b).replaceAll("\\s+", " ") + (b < texto.length() ? "…" : ""));
            }
            r.add(m);
            if (r.size() >= 40) break;
        }
        // Primero donde aparece mas veces; luego lo mas reciente.
        r.sort((x, y) -> num(y.get("veces")) != num(x.get("veces")) ? Long.compare(num(y.get("veces")), num(x.get("veces"))) : Long.compare(num(y.get("modificado")), num(x.get("modificado"))));
        return r;
    }

    // ------------------------------------------------------------ 8.5 @menciones en comentarios

    /** Comentarios (nuevos o editados) de este lote que tienen una @. */
    private static List<String[]> comentariosConMencion(EstadoDocumento est, List<Operacion> ops) {
        List<String[]> r = new ArrayList<>();
        for (Operacion op : ops) {
            if (op.campos() == null || !(op.campos().get("texto") instanceof String t) || t.indexOf('@') < 0) continue;
            if (!"comentario".equals(est.valor(op.bloque(), "tipo"))) continue;
            r.add(new String[] { op.bloque(), t });
        }
        return r;
    }

    /** Avisa a cada persona del espacio mencionada con @nombre (una vez por lote). */
    private void avisarMenciones(Usuario autor, Documento d, Espacio e, List<String[]> textos) {
        Map<String, String> nombres = new LinkedHashMap<>();
        for (String uid : e.accesos.keySet()) cuentas.porId(uid).ifPresent(x -> nombres.put(uid, x.nombre));
        Set<String> avisados = new HashSet<>();
        for (String[] c : textos) {
            String tl = c[1].toLowerCase(Locale.ROOT);
            for (var en : nombres.entrySet()) {
                String uid = en.getKey(), nom = en.getValue();
                if (uid.equals(autor.id) || nom == null || nom.isBlank() || avisados.contains(uid)) continue;
                String marca = "@" + nom.toLowerCase(Locale.ROOT);
                for (int i = tl.indexOf(marca); i >= 0; i = tl.indexOf(marca, i + 1)) {
                    int fin = i + marca.length();
                    if (fin < tl.length() && (Character.isLetterOrDigit(tl.charAt(fin)) || tl.charAt(fin) == '_')) continue;
                    avisados.add(uid);
                    Map<String, Object> aviso = new LinkedHashMap<>();
                    aviso.put("tipo", "mencion");
                    aviso.put("docId", d.id);
                    aviso.put("documento", d.nombre);
                    aviso.put("modo", d.modo);
                    aviso.put("comentario", c[0]);
                    aviso.put("por", autor.nombre);
                    aviso.put("color", autor.color);
                    aviso.put("texto", c[1].length() > 160 ? Textos.cortar(c[1], 159) + "…" : c[1]);
                    espacios.agregarAviso(e.id, uid, aviso);
                    difusor.avisarUsuario(uid, "aviso", aviso);
                    break;
                }
            }
        }
    }

    // ------------------------------------------------------------ 8.5 enlace para ver un solo documento

    /** El propietario del espacio crea (o vuelve a mostrar) el enlace para ver sin cuenta. */
    public Map<String, Object> crearEnlaceVer(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.PROPIETARIO);
        if (d.enlaceVer == null) {
            d.enlaceVer = cifrado.token();
            repo.guardar(d);
        }
        indiceVer().put(d.enlaceVer, d.id);
        return Map.of("enlace", d.enlaceVer);
    }

    /** enlace para ver → documento (sin recorrer todos los documentos de todos en cada petición sin sesión). */
    private volatile Map<String, String> indiceVer;

    private Map<String, String> indiceVer() {
        Map<String, String> m = indiceVer;
        if (m == null) {
            synchronized (this) {
                m = indiceVer;
                if (m == null) {
                    m = new ConcurrentHashMap<>();
                    for (Espacio e : espacios.todos()) for (Documento x : repo.delEspacio(e.id)) if (x.enlaceVer != null) m.put(x.enlaceVer, x.id);
                    indiceVer = m;
                }
            }
        }
        return m;
    }

    /** Quitar el enlace: quien lo tenga ya no puede abrirlo. */
    public Map<String, Object> quitarEnlaceVer(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.PROPIETARIO);
        if (d.enlaceVer != null) indiceVer().remove(d.enlaceVer);
        d.enlaceVer = null;
        repo.guardar(d);
        return Map.of("ok", true);
    }

    /** Lo que ve quien abre el enlace: el documento en solo lectura, sin comentarios, partes ni notas del orador. */
    /** El documento de un enlace para ver (o error si ya no sirve). */
    public Documento docDeEnlaceVer(String token) {
        Documento d = null;
        if (token != null && token.length() >= 20 && token.length() <= 64) {
            String id = indiceVer().get(token);
            d = id == null ? null : repo.porId(id).filter(x -> x.eliminado <= 0 && x.enlaceVer != null
                    && java.security.MessageDigest.isEqual(x.enlaceVer.getBytes(java.nio.charset.StandardCharsets.UTF_8), token.getBytes(java.nio.charset.StandardCharsets.UTF_8))).orElse(null);
        }
        if (d == null) throw new ErrorNom(ErrorNom.NO_EXISTE, "Este enlace ya no sirve: el propietario lo quitó o el documento ya no existe");
        return d;
    }

    /** El documento de un código de proyector vigente (o error). */
    public Documento docDeProyeccion(String codigo) {
        return requerir(proyeccionVigente(codigo).docId);
    }

    /** ¿Lo que se le muestra a quien mira (con el enlace o en el proyector: sin el original de Office, comentarios ni
        notas) usa ese binario? */
    public boolean muestraBinario(Documento d, boolean proyeccion, String huella) {
        // Lo que ve quien mira se calcula una vez por versión del documento.
        String k = d.id + (proyeccion ? "|p" : "|v");
        long mod = d.modificado, reloj;
        EstadoDocumento est;
        synchronized (candado(d.id)) { est = repo.estado(d.id); reloj = est.reloj; }
        Object[] c = refsVisibles.get(k);
        if (c != null && (long) c[0] == mod && (long) c[1] == reloj) return ((Set<?>) c[2]).contains(huella);
        EstadoDocumento copia;
        synchronized (candado(d.id)) { copia = repo.estado(d.id).copia(); }
        paraMirar(copia, !proyeccion);
        Set<String> s = new HashSet<>();
        refsBinarios(copia, s);
        if (refsVisibles.size() > 2_000) refsVisibles.clear();
        refsVisibles.put(k, new Object[] { mod, reloj, s });
        return s.contains(huella);
    }

    private final Map<String, Object[]> refsVisibles = new ConcurrentHashMap<>();

    /** Las huellas de los binarios que usan los documentos del espacio: su estado, sus versiones y la papelera. */
    public Set<String> binariosUsados(String espacioId) {
        Set<String> s = new HashSet<>();
        for (Documento d : repo.delEspacio(espacioId)) {
            synchronized (candado(d.id)) { refsBinarios(repo.estado(d.id), s); }
            for (Version v : repo.historial(d.id)) {
                try { refsEn(repo.fotoVersion(d.id, v.numero), s); } catch (RuntimeException e) { /* una versión ilegible no borra nada */ }
            }
        }
        return s;
    }

    static final java.util.regex.Pattern REF_BIN = java.util.regex.Pattern.compile("nom:bin/([0-9a-f]{64})");

    private static void refsBinarios(EstadoDocumento est, Set<String> s) {
        if (est == null) return;
        est.bloques.values().forEach(campos -> campos.values().forEach(r -> refsEn(r == null ? null : r.v, s)));
    }

    private static void refsEn(Object v, Set<String> s) {
        if (v instanceof CharSequence cs) {
            if (cs.length() >= 72 && cs.toString().contains("nom:bin/")) { var m = REF_BIN.matcher(cs); while (m.find()) s.add(m.group(1)); }
        } else if (v instanceof Map<?, ?> m) m.values().forEach(x -> refsEn(x, s));
        else if (v instanceof Iterable<?> it) it.forEach(x -> refsEn(x, s));
        else if (v instanceof Registro r) refsEn(r.v, s);
    }

    public Map<String, Object> verPublico(String token) {
        Documento d = docDeEnlaceVer(token);
        EstadoDocumento copia;
        synchronized (candado(d.id)) { copia = repo.estado(d.id).copia(); }
        // (también sin el archivo de Office original: trae sus propios comentarios, notas y datos del autor)
        paraMirar(copia, true);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("nombre", d.nombre);
        doc.put("modo", d.modo);
        doc.put("modificado", d.modificado);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("documento", doc);
        r.put("espacio", espacios.requerir(d.espacioId).nombre);
        r.put("estado", copia);
        return r;
    }

    // ------------------------------------------------------------ fase 13, parte B: ramas

    private static final List<String> MOTIVOS_RAMA = List.of("cambios", "entrega", "protegido", "telefono");

    /**
     * B.3 ¿Alguien mas cambio el documento despues de la base de quien estuvo sin conexion? base: el
     * reloj mas alto que tenia de cada nodo; nodos: los suyos (no cuentan); desde: cuando se quedo
     * sin conexion (para decir quien, segun la bitacora).
     */
    public Map<String, Object> cambiosDesdeBase(Usuario u, String docId, Map<String, Long> base, List<String> nodos, long desde) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.LECTURA);
        Map<String, Object> r;
        synchronized (candado(docId)) { r = new LinkedHashMap<>(Replica.cambiosDeOtros(repo.estado(docId), base, nodos)); }
        cerrarRachas(docId, true);
        Set<String> personas = new LinkedHashSet<>();
        // (sin cortar en la primera racha vieja: las que se cierran juntas no siempre quedan en orden de hora; ver cambiosDesde)
        if (desde > 0) for (Map<String, Object> a : repo.actividad(docId, 3000)) {
            if (num(a.get("t")) < desde) continue;
            if (u.id.equals(String.valueOf(a.get("usuarioId"))) || a.get("usuario") == null) continue;
            personas.add(String.valueOf(a.get("usuario")));
        }
        r.put("personas", new ArrayList<>(personas));
        r.put("protegido", d.protegido);
        r.put("entregaLimite", d.entregaLimite);
        r.put("entregaVencida", entregaVencida(d) && p != Permiso.PROPIETARIO);
        r.put("permiso", p);
        r.put("nombre", d.nombre);
        return r;
    }

    private static String fechaCorta(long ms) {
        java.time.ZonedDateTime z = java.time.Instant.ofEpochMilli(ms <= 0 ? System.currentTimeMillis() : ms).atZone(java.time.ZoneId.of("America/Mexico_City"));
        String[] meses = { "ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic" };
        return z.getDayOfMonth() + " " + meses[z.getMonthValue() - 1] + " " + String.format(java.util.Locale.ROOT, "%02d:%02d", z.getHour(), z.getMinute());
    }

    /** «Informe final — rama de Ana (sin conexión, 13 nov 10:42)» y sus variantes. */
    static String nombreRama(String original, String autor, long desde, String motivo) {
        String base = original == null ? "Documento" : original;
        String fin = switch (motivo) {
            case "entrega" -> " — " + autor + " (editado después de la fecha límite)";
            case "protegido" -> " — rama de " + autor + " (sin conexión; lo protegieron mientras tanto)";
            default -> " — rama de " + autor + " (sin conexión, " + fechaCorta(desde) + ")";
        };
        String n = base + fin;
        return n.length() > 120 ? Textos.cortar(base, Math.max(1, 120 - fin.length())) + fin : n;
    }

    private static Map<String, Object> opAMapa(Operacion op) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", op.id());
        m.put("bloque", op.bloque());
        m.put("campos", op.campos());
        m.put("t", op.t());
        m.put("n", op.n());
        if (op.s() != null) m.put("s", op.s());
        if (op.m() != null) m.put("m", op.m());
        return m;
    }

    /**
     * B.4 La rama: un documento nuevo en el mismo espacio, con todo lo que la persona tenia en su
     * equipo (la base mas sus cambios, como replica exacta) y ligado al original, que NO se toca.
     * Si el original ya se borro (o esta en la papelera), queda como documento aparte «(recuperado)».
     * Puede crearla quien edita en el espacio aunque el original ya este en solo lectura (fecha limite).
     */
    public Documento crearRama(Usuario u, String docId, String nombre, List<Operacion> ops, Map<String, Long> base,
                               List<String> nodos, List<Operacion> propios, String motivo, long desde) {
        Documento original = repo.porId(docId).orElse(null);
        if (original == null) throw ErrorNom.noEncontrado("El documento original");
        Espacio e = espacios.requerir(original.espacioId);
        Permiso p = espacios.exigir(e, u, Permiso.EDICION);
        boolean recuperado = original.eliminado > 0;
        String m = motivo != null && MOTIVOS_RAMA.contains(motivo) ? motivo : "cambios";
        if (e.e2e && (nombre == null || !ServicioEspacios.cifrado(nombre.trim())))
            throw ErrorNom.invalido("En un espacio cifrado el nombre de la rama se cifra en el equipo", "nombre");
        String n = nombre == null || nombre.isBlank()
                ? (recuperado ? Textos.cortar(original.nombre, 105) + " (recuperado)" : nombreRama(original.nombre, u.nombre, desde, m))
                : nombre.trim();
        // (un nombre cifrado de extremo a extremo no se recorta: se rompería)
        if (!ServicioEspacios.cifrado(n)) n = Textos.cortar(Textos.limpio(n), 120);
        // (la rama es copia del original: su reloj se acota contra el del original)
        long relojOriginal;
        synchronized (candado(original.id)) { relojOriginal = repo.estado(original.id).reloj; }
        Documento d = crearNuevo(u, e.id, n, original.modo == null ? "TEXTO" : original.modo.name(), ops, original.llave, relojOriginal);
        // La copia trae el nombre del original con su reloj: el de la rama va encima.
        renombrar(u, d.id, n);
        d = repo.porId(d.id).orElseThrow();
        d.carpeta = original.carpeta;
        d.llave = original.llave;
        long ahora = System.currentTimeMillis();
        if (!recuperado) {
            d.ramaDe = original.id;
            d.ramaBase = baseAcotada(base);
            d.ramaNodos = nodosAcotados(nodos);
            d.ramaAutorId = u.id;
            d.ramaAutor = u.nombre;
            d.ramaCreada = ahora;
            d.ramaEstado = "abierta";
            d.ramaMotivo = m;
            d.ramaDesde = desde;
        }
        repo.guardar(d);
        if (propios != null && !propios.isEmpty()) {
            List<Map<String, Object>> l = new ArrayList<>();
            // (es solo un registro de lo propio, fuera de la cuota: acotado)
            long peso = 0;
            for (Operacion op : propios) {
                if (op == null) continue;
                peso += pesoAprox(op.campos()) + pesoAprox(op.s()) + 64;
                if (l.size() >= 20_000 || peso > 2_000_000) break;
                l.add(opAMapa(op));
            }
            Map<String, Object> anexo = new LinkedHashMap<>();
            anexo.put("propios", l);
            anexo.put("creada", ahora);
            repo.guardarAnexo(d.id, "rama", anexo);
        }
        // Avisos: a quien la creo y al propietario del espacio.
        if (!recuperado) {
            for (String uid : new LinkedHashSet<>(List.of(u.id, e.propietarioId))) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("tipo", "rama");
                a.put("docId", d.id);
                a.put("documento", d.nombre);
                a.put("originalId", original.id);
                a.put("original", original.nombre);
                a.put("por", u.nombre);
                a.put("motivo", m);
                try { espacios.agregarAviso(e.id, uid, a); difusor.avisarUsuario(uid, "aviso", a); } catch (RuntimeException ex) { log.aviso("No se pudo avisar la rama: {}", ex.getMessage()); }
            }
            difusor.avisarDocumento(original.id, "rama", Map.of("accion", "creada", "id", d.id, "nombre", d.nombre, "autor", u.nombre));
        }
        return conRamas(vistaPara(d, u, p));
    }

    /**
     * La base y los nodos de una rama van en los metadatos, que se guardan junto con los de TODOS los documentos (cada
     * cambio de cualquiera reescribe ese archivo): se guardan acotados. Si a una base le faltan nodos, la fusión solo
     * marca de más lo que pudo cambiar (nada se pierde).
     */
    static final int MAX_NODOS_BASE = 512;

    static Map<String, Long> baseAcotada(Map<String, Long> base) {
        Map<String, Long> r = new LinkedHashMap<>();
        if (base == null) return r;
        for (Map.Entry<String, Long> x : base.entrySet()) {
            if (r.size() >= MAX_NODOS_BASE) break;
            Object v = x.getValue();
            if (x.getKey() != null && x.getKey().matches("[A-Za-z0-9_.:-]{1,64}") && v instanceof Number num && num.longValue() >= 0 && num.longValue() <= MAX_RELOJ)
                r.put(x.getKey(), num.longValue());
        }
        return r;
    }

    static List<String> nodosAcotados(List<String> nodos) {
        List<String> r = new ArrayList<>();
        if (nodos != null) for (Object x : nodos) {
            if (r.size() >= 200) break;
            if (x instanceof String t && t.matches("[A-Za-z0-9_.:-]{1,64}")) r.add(t);
        }
        return r;
    }

    private int ramasAbiertas(Documento d) {
        int n = 0;
        for (Documento x : repo.delEspacio(d.espacioId))
            if (d.id.equals(x.ramaDe) && x.eliminado <= 0 && "abierta".equals(x.ramaEstado)) n++;
        return n;
    }

    private Documento conRamas(Documento copia) {
        copia.ramasAbiertas = ramasAbiertas(copia);
        return copia;
    }

    /** Las ramas de un documento (abiertas y fusionadas; las que estan en la papelera no). */
    public List<Map<String, Object>> ramas(Usuario u, String docId) {
        Documento d = requerir(docId);
        permiso(u, d, Permiso.LECTURA);
        List<Map<String, Object>> r = new ArrayList<>();
        for (Documento x : repo.delEspacio(d.espacioId)) {
            if (!docId.equals(x.ramaDe) || x.eliminado > 0) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", x.id);
            m.put("nombre", x.nombre);
            m.put("autor", x.ramaAutor);
            m.put("autorId", x.ramaAutorId);
            m.put("creada", x.ramaCreada);
            m.put("desde", x.ramaDesde);
            m.put("estado", x.ramaEstado);
            m.put("motivo", x.ramaMotivo);
            m.put("modificado", x.modificado);
            if (x.ramaFusionada > 0) { m.put("fusionada", x.ramaFusionada); m.put("fusionadaPor", x.ramaFusionadaPor); }
            r.add(m);
        }
        r.sort((a, b) -> ("abierta".equals(a.get("estado")) == "abierta".equals(b.get("estado")))
                ? Long.compare(num(b.get("creada")), num(a.get("creada"))) : "abierta".equals(a.get("estado")) ? -1 : 1);
        return r;
    }

    /** Aplica muchas operaciones en lotes (el servidor acepta hasta 300 por envio). */
    private Map<String, Object> aplicarEnLotes(Usuario u, String docId, List<Operacion> ops, String cliente, String dispositivo) {
        // En orden de reloj: cada lote adelanta el reloj del documento solo lo que trae (ver limiteReloj).
        ops = new ArrayList<>(ops);
        ops.sort(java.util.Comparator.comparingLong(Operacion::t));
        int aplicadas = 0, rechazadas = 0;
        String motivo = null;
        for (int i = 0; i < ops.size(); i += 300) {
            Map<String, Object> r = aplicar(u, docId, ops.subList(i, Math.min(ops.size(), i + 300)), cliente, dispositivo);
            aplicadas += (int) num(r.get("aplicadas"));
            if (r.get("rechazadas") instanceof List<?> l) rechazadas += l.size();
            if (motivo == null && r.get("motivo") != null) motivo = String.valueOf(r.get("motivo"));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("aplicadas", aplicadas);
        m.put("rechazadas", rechazadas);
        if (motivo != null) m.put("motivo", motivo);
        return m;
    }

    /**
     * B.5 Fusionar la rama en el original: antes se guarda una version «Antes de fusionar la rama de
     * Ana» (para poder regresar) y luego el original recibe todo lo de la rama (el CRDT junta sin
     * perder lo de los demas; el nombre del original no cambia). elecciones: en los campos que
     * cambiaron los dos lados, cual se queda ("bloque|campo" -> "rama" u "original"). Las partes con
     * dueno se respetan: solo su dueno (o el propietario del espacio) las cambia al fusionar.
     */
    public Map<String, Object> fusionarRama(Usuario u, String ramaId, Map<String, String> elecciones) {
        Documento rama = requerir(ramaId);
        if (rama.ramaDe == null) throw ErrorNom.invalido("Este documento no es una rama", null);
        if ("fusionada".equals(rama.ramaEstado)) throw new ErrorNom(ErrorNom.CONFLICTO, "Esta rama ya se fusionó con el original");
        permiso(u, rama, Permiso.LECTURA);
        Documento original = repo.porId(rama.ramaDe).filter(x -> x.eliminado <= 0).orElse(null);
        if (original == null) throw new ErrorNom(ErrorNom.NO_EXISTE, "El original ya no existe o está en la papelera: deja la rama como documento aparte");
        permiso(u, original, Permiso.EDICION);
        EstadoDocumento er;
        synchronized (candado(ramaId)) { er = repo.estado(ramaId).copia(); }
        Map<String, Object> antes = new LinkedHashMap<>();
        synchronized (candado(original.id)) {
            EstadoDocumento eo = repo.estado(original.id);
            nuevaVersion(original, eo, u, "Antes de fusionar la rama de " + (rama.ramaAutor == null ? "otra persona" : rama.ramaAutor));
            if (elecciones != null) for (String k : elecciones.keySet()) {
                String[] bc = k.split("\\|", 2);
                if (bc.length == 2) antes.put(k, eo.valor(bc[0], bc[1]));
            }
        }
        int versionAntes = original.version;
        // Todo lo de la rama, sin el nombre (gana el del original). Es reacomodo: no lo tecleo quien fusiona.
        List<Operacion> ops = Replica.operaciones(er, Set.of("nombre"), Map.of("o", "r"));
        Map<String, Object> r = new LinkedHashMap<>(aplicarEnLotes(u, original.id, ops, "rama-" + ramaId, "Fusión de una rama"));
        // Donde los dos cambiaron el mismo campo, lo que se eligio.
        if (elecciones != null && !elecciones.isEmpty()) {
            List<Operacion> elegidas = new ArrayList<>();
            synchronized (candado(original.id)) {
                EstadoDocumento eo = repo.estado(original.id);
                long t = eo.reloj;
                String n = nodoServidor();
                for (var x : elecciones.entrySet()) {
                    String[] bc = x.getKey().split("\\|", 2);
                    if (bc.length != 2 || bc[0].length() > 64 || bc[1].length() > 200 || ("_doc".equals(bc[0]) && "nombre".equals(bc[1]))) continue;
                    Object quiero = "rama".equals(x.getValue()) ? er.valor(bc[0], bc[1]) : antes.get(x.getKey());
                    if (java.util.Objects.equals(quiero, eo.valor(bc[0], bc[1]))) continue;
                    Map<String, Object> campos = new LinkedHashMap<>();
                    campos.put(bc[1], quiero);
                    t++;
                    elegidas.add(new Operacion(n + ":elige" + t, bc[0], campos, t, n, null, Map.of("o", "r")));
                }
            }
            if (!elegidas.isEmpty()) {
                Map<String, Object> r2 = aplicarEnLotes(u, original.id, elegidas, "rama-" + ramaId, "Fusión de una rama");
                r.put("elegidas", r2.get("aplicadas"));
            }
        }
        rama.ramaEstado = "fusionada";
        rama.ramaFusionada = System.currentTimeMillis();
        rama.ramaFusionadaPor = u.nombre;
        repo.guardar(rama);
        difusor.avisarDocumento(original.id, "rama", Map.of("accion", "fusionada", "id", ramaId, "por", u.nombre));
        difusor.avisarDocumento(ramaId, "rama", Map.of("accion", "fusionada", "id", ramaId, "por", u.nombre));
        difusor.avisarEspacio(original.espacioId, "documentos", Map.of("accion", "actualizado", "id", ramaId));
        r.put("original", original.id);
        r.put("versionAntes", versionAntes);
        return r;
    }

    /** B.5 Dejar la rama como documento aparte: se quita el lazo con el original (no se borra nada). */
    public Documento apartarRama(Usuario u, String ramaId) {
        Documento d = requerir(ramaId);
        Permiso p = permiso(u, d, Permiso.EDICION);
        if (d.ramaDe == null) throw ErrorNom.invalido("Este documento no es una rama", null);
        String de = d.ramaDe;
        d.ramaDe = null;
        d.ramaEstado = null;
        d.ramaBase = null;
        d.ramaNodos = null;
        repo.guardar(d);
        difusor.avisarDocumento(de, "rama", Map.of("accion", "aparte", "id", ramaId));
        difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
        return vistaPara(d, u, p);
    }

    // ------------------------------------------------------------ 6.5 sincronizar con otro servidor

    /** Copia del estado, para mandarlo a otro servidor. */
    public EstadoDocumento estadoParaCopiar(String docId) {
        synchronized (candado(docId)) { return repo.estado(docId).copia(); }
    }

    /** Operaciones que llegan de otro servidor: se integran sin revisar permisos (ya los reviso aquel). */
    public int fusionarExterno(String docId, List<Operacion> ops, String quien) {
        exigirTamanoEnvio(ops, Integer.MAX_VALUE);
        Documento d = requerir(docId);
        // Lo que llega de otro servidor cuenta igual que lo de aquí: la cuota del propietario y el tope por documento.
        revisarCuota(espacios.requerir(d.espacioId));
        List<Operacion> aplicadas = new ArrayList<>();
        synchronized (candado(docId)) {
            EstadoDocumento est = repo.estado(docId);
            MotorCRDT mot = motor(docId);
            long limite = limiteReloj(est.reloj, ops, HOLGURA_REPLICA);
            long base = repo.bytesEstadoReal(docId) + crecidoSinGuardar.getOrDefault(docId, 0L), crecido = 0;
            for (Operacion op : ops) {
                if (base + crecido > MAX_BYTES_ESTADO) break;
                op = sinCambioDeTipo(op);
                if (op != null && op.valida() && relojValido(op, limite) && !mot.fusionar(est, op).isEmpty()) {
                    aplicadas.add(op);
                    crecido += pesoAprox(op.campos()) + pesoAprox(op.s()) + 64;
                }
            }
            if (!aplicadas.isEmpty()) {
                crecidoSinGuardar.merge(docId, crecido, Long::sum);
                d.modificado = System.currentTimeMillis();
                d.pendienteVersion = true;
                if (sincronizarMeta(d, est)) difusor.avisarEspacio(d.espacioId, "documentos", Map.of("accion", "actualizado", "id", d.id));
                repo.guardar(d);
                sucios.add(docId);
                Usuario sync = new Usuario();
                sync.id = "sincronia";
                sync.nombre = quien == null ? "Sincronización" : quien;
                sync.color = "#6B6875";
                anotar(docId, sync, "sincronia", "Sincronización", aplicadas);
            }
        }
        if (!aplicadas.isEmpty()) {
            Map<String, Object> paraProy;
            synchronized (candado(docId)) { paraProy = paraProyectores(repo.estado(docId), aplicadas, "sincronia"); }
            difusor.ops(docId, Map.of("ops", aplicadas, "cliente", "sincronia"), paraProy);
        }
        return aplicadas.size();
    }

    /**
     * Fase 13: la bitacora de un documento despues de 'desde' para mandarla al otro servidor al
     * sincronizar (asi lo que escribio un alias queda a su nombre alla). Sin lo que ya vino de alla.
     */
    List<Map<String, Object>> actividadDesde(String docId, long desde) {
        cerrarRachas(docId, true);
        List<Map<String, Object>> l = new ArrayList<>();
        for (Map<String, Object> a : repo.actividad(docId, 5000)) {
            // (sin cortar en la primera racha vieja: no siempre quedan en orden de hora; ver cambiosDesde)
            if (num(a.get("t")) <= desde) continue;
            String uid = String.valueOf(a.get("usuarioId"));
            if ("sincronia".equals(uid) || Boolean.TRUE.equals(a.get("externo"))) continue;
            Map<String, Object> x = new LinkedHashMap<>(a);
            x.remove("cliente");
            cuentas.porId(uid).ifPresent(u -> { if (u.alias) x.put("alias", true); if (u.nube != null) x.put("nube", u.nube); });
            l.add(x);
        }
        Collections.reverse(l);
        return l;
    }

    /**
     * Fase 13: bitacora que llega del telefono que comparte al subir el espacio: lo que escribio cada
     * quien alla (un alias queda como «Colibri 37, sin conexion»; una cuenta que entro con pase, a su
     * nombre, porque tiene el mismo id). Lo manda quien sincroniza (puede editar el espacio).
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> actividadExterna(Usuario u, String docId, List<Object> filas, String via) {
        Documento d = requerir(docId);
        Permiso p = permiso(u, d, Permiso.EDICION);
        Espacio e = espacios.requerir(d.espacioId);
        revisarCuota(e);
        topes.exigir("actext|" + u.id, 60, "Muchas actualizaciones de actividad seguidas: espera un momento");
        int n = 0;
        String viaLimpia = Textos.cortar(Textos.limpio(via == null ? "" : via).trim(), 60);
        String origen = viaLimpia.isEmpty() ? "otro NOM" : viaLimpia;
        long ahora = System.currentTimeMillis();
        for (Object o : filas == null ? List.<Object>of() : filas.subList(0, Math.min(filas.size(), 500))) {
            if (!(o instanceof Map<?, ?> m)) continue;
            Map<String, Object> f = (Map<String, Object>) m;
            String uid = Textos.cortar(Textos.limpio(String.valueOf(f.get("usuarioId"))), 24);
            String nombre = Textos.cortar(Textos.limpio(String.valueOf(f.getOrDefault("usuario", "Alguien"))), 40);
            // A nombre de una cuenta de aquí solo si es quien sube o si sube el propietario del espacio (el que
            // sincroniza su teléfono): un editor no puede escribir filas a nombre de otra persona, que irían a su
            // recibo de proceso y a sus aportes.
            boolean propia = f.get("nube") != null && (uid.equals(u.id) || p == Permiso.PROPIETARIO)
                    && cuentas.porId(uid).filter(x -> !x.sinContrasena()).isPresent();
            Map<String, Object> a = new LinkedHashMap<>();
            // (nunca en el futuro: la bitácora se lee de lo más nuevo a lo más viejo)
            long t = Math.min(num(f.get("t")), ahora), ini = Math.min(num(f.get("inicio")), t);
            a.put("t", t);
            a.put("inicio", ini);
            a.put("usuarioId", propia ? uid : "ext:" + (uid.length() > 24 ? uid.substring(0, 24) : uid));
            a.put("usuario", propia ? nombre : nombre + (Boolean.TRUE.equals(f.get("alias")) ? ", sin conexión" : ""));
            a.put("color", f.get("color") instanceof String c && c.matches("#[0-9A-Fa-f]{6}") ? c : "#6B6875");
            a.put("cliente", "externo");
            a.put("dispositivo", "Teléfono que comparte (" + origen + ")");
            for (String k : List.of("operaciones", "escritas", "borradas", "tecleadas", "pegadas", "citadas")) a.put(k, Math.max(0, num(f.get(k))));
            // (cada elemento acotado: la fila va tal cual a la bitácora del documento)
            a.put("bloques", textosCortos(f.get("bloques"), 12, 64));
            a.put("campos", textosCortos(f.get("campos"), 12, 200));
            a.put("pegados", pegadosLimpios(f.get("pegados")));
            a.put("externo", true);
            a.put("via", origen);
            repo.anotarActividad(docId, a);
            n++;
        }
        return Map.of("anotadas", n);
    }

    private static List<String> textosCortos(Object o, int max, int largo) {
        List<String> r = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) {
            if (r.size() >= max) break;
            if (x instanceof String t && t.length() <= largo) r.add(t);
        }
        return r;
    }

    private static List<Map<String, Object>> pegadosLimpios(Object o) {
        List<Map<String, Object>> r = new ArrayList<>();
        if (o instanceof List<?> l) for (Object x : l) {
            if (r.size() >= 100) break;
            if (!(x instanceof Map<?, ?> m)) continue;
            Map<String, Object> pg = new LinkedHashMap<>();
            pg.put("t", Math.max(0, num(m.get("t"))));
            pg.put("letras", Math.max(0, num(m.get("letras"))));
            r.add(pg);
        }
        return r;
    }

    /** Documento nuevo que llego de otro servidor (lo crea el propietario del espacio). */
    public Documento crearExterno(String espacioId, String nombre, String modo) {
        Espacio e = espacios.requerir(espacioId);
        Usuario duenio = cuentas.porId(e.propietarioId).orElseThrow(() -> ErrorNom.noEncontrado("El propietario"));
        return crear(duenio, espacioId, nombre, modo, List.of());
    }

    /** Lo que guarda el servidor de un registro LWW, para armar operaciones de sincronizacion. */
    public static Map<String, Map<String, Registro>> registros(EstadoDocumento est) { return est.bloques; }
}
