package mx.wack.nom.core.servicio;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;


import mx.wack.nom.core.almacen.RepositorioUsuarios;
import mx.wack.nom.core.modelo.Preferencias;
import mx.wack.nom.core.modelo.Sesion;
import mx.wack.nom.core.modelo.Usuario;

/**
 * Modulo 1 - Gestion de cuentas (CU-01 a CU-05, CU-27). Diagramas A1 y A2.
 * Las cuentas viven en la base de datos (RepositorioUsuariosJdbc) en la computadora, y en
 * archivos JSON en el teléfono. La misma lógica para los dos.
 *
 * No hay administrador general: cada cuenta controla solo sus espacios y documentos, y quién
 * entra a cada espacio (Lectura / Edición / Propietario) lo decide su propietario.
 */
public class ServicioCuentas {

    private static final Bitacora log = Bitacora.de(ServicioCuentas.class);
    /** Colores de avatar: saturados, distinguibles entre si y legibles con texto blanco. */
    private static final String[] COLORES = {
        "#E8590C", "#2F9E44", "#1C7ED6", "#AE3EC9", "#D6336C", "#0C8599", "#F08C00", "#6741D9"
    };

    private final RepositorioUsuarios repo;
    private final Cifrado cifrado;
    private final int maxIntentos;
    private final int minutosBloqueo;
    private final int horasSesion;

    public ServicioCuentas(RepositorioUsuarios repo, Cifrado cifrado,
                           int maxIntentos, int minutosBloqueo, int horasSesion) {
        this.repo = repo;
        this.cifrado = cifrado;
        this.maxIntentos = maxIntentos;
        this.minutosBloqueo = minutosBloqueo;
        this.horasSesion = horasSesion;
    }

    // ------------------------------------------------------------ limites contra el abuso
    /** Fallos de contrasena de una cuenta desde un mismo lugar (direccion de red), y su bloqueo. */
    private static final class Fallos { int n; long desde; long bloqueadoHasta; }
    private final Map<String, Fallos> fallos = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, java.util.ArrayDeque<Long>> registros = new java.util.HashMap<>();
    private int registrosHoraLugar = 30, registrosHoraTotal = 300;
    /**
     * Tope por DISPOSITIVO (13-nov-2026): la app manda un identificador de su equipo (en Android, el
     * ANDROID_ID resumido; en el navegador, un numero al azar guardado ahi). Con el, la red de la
     * escuela (todos con la misma IP) ya no se bloquea: el tope por red sube a uno que solo frena a un
     * programa. Sin identificador (apps viejas, programas) queda el tope de antes por red.
     * El identificador solo se guarda en memoria una hora; nunca se escribe al disco.
     */
    private int registrosHoraEquipo = 5, registrosHoraRedConEquipo = 200;
    private static final long HORA = 3_600_000L;

    /** Cuantas cuentas nuevas se aceptan por hora desde una misma red y en total (0 = sin limite). */
    public void limitarRegistros(int porLugar, int total) { registrosHoraLugar = porLugar; registrosHoraTotal = total; }

    /** Cuantas cuentas nuevas por hora desde un mismo dispositivo y, si traen dispositivo, desde una misma red. */
    public void limitarRegistrosPorEquipo(int porEquipo, int porRedConEquipo) { registrosHoraEquipo = porEquipo; registrosHoraRedConEquipo = porRedConEquipo; }

    /** Un identificador de dispositivo valido: 16 a 64 letras, numeros, guion o guion bajo. */
    public static boolean equipoValido(String q) { return q != null && q.matches("[A-Za-z0-9_-]{16,64}"); }

    private static String lugar(String origen) { return origen == null || origen.isBlank() ? "?" : origen; }

    /**
     * El bloqueo por intentos fallidos es de la cuenta DESDE un lugar: quien falla cinco veces queda
     * fuera 15 minutos desde su red, pero no puede dejar fuera al dueno, que entra desde la suya.
     * Si llueven fallos desde muchos lugares (mas de diez veces el limite en una hora) si se bloquea
     * la cuenta entera. Sin lugar conocido (el telefono como servidor) cuenta todo junto, como antes.
     */
    private void exigirSinBloqueo(Usuario u, String origen, long ahora) {
        long hasta = u.estaBloqueado(ahora) ? u.bloqueadoHasta : 0;
        Fallos f = fallos.get(u.id + "|" + lugar(origen));
        if (f != null && f.bloqueadoHasta > ahora) hasta = Math.max(hasta, f.bloqueadoHasta);
        if (hasta > ahora) {
            long min = Math.max(1, (hasta - ahora + 59_999) / 60_000);
            throw new ErrorNom(ErrorNom.BLOQUEADO, "Cuenta bloqueada por seguridad. Intenta de nuevo en " + min + " min.", null, Map.of("bloqueadoHasta", hasta));
        }
    }

    /** Anota un fallo. Devuelve cuantos intentos le quedan a ese lugar; si se acabaron, bloquea y lanza BLOQUEADO. */
    private int fallo(Usuario u, String origen, long ahora) {
        if (fallos.size() > 20_000) fallos.values().removeIf(x -> x.bloqueadoHasta < ahora && ahora - x.desde > HORA);
        Fallos f = fallos.computeIfAbsent(u.id + "|" + lugar(origen), k -> new Fallos());
        Fallos todos = fallos.computeIfAbsent(u.id, k -> new Fallos());
        long ventana = minutosBloqueo * 60_000L;
        if (ahora - f.desde > ventana) { f.n = 0; f.desde = ahora; }
        if (ahora - todos.desde > HORA) { todos.n = 0; todos.desde = ahora; }
        f.n++; todos.n++;
        boolean cuentaEntera = todos.n > maxIntentos * 10;
        if (f.n > maxIntentos || cuentaEntera) {
            long hasta = ahora + ventana;
            f.bloqueadoHasta = hasta; f.n = 0;
            if (cuentaEntera) {
                todos.n = 0;
                u.bloqueadoHasta = hasta;
                try { repo.guardar(u); } catch (RuntimeException e) { log.error("No se pudo persistir el bloqueo; se rechaza igual (falla cerrada)", e); }
            }
            log.aviso("Cuenta bloqueada por intentos fallidos: {}{}", u.nombre, cuentaEntera ? " (desde todos lados)" : "");
            throw new ErrorNom(ErrorNom.BLOQUEADO, "Acceso bloqueado por " + minutosBloqueo + " minutos tras demasiados intentos.", null, Map.of("bloqueadoHasta", hasta));
        }
        return maxIntentos + 1 - f.n;
    }

    private void acierto(Usuario u, String origen) {
        fallos.remove(u.id + "|" + lugar(origen));
        fallos.remove(u.id);
        u.intentosFallidos = 0;
        u.bloqueadoHasta = 0;
    }

    // ------------------------------------------------------------ comprobar contraseñas sin detener a los demás
    /**
     * Comprobar una contraseña tarda ~0.1-0.3 s de un núcleo. Se hace fuera del candado general (las demás cuentas
     * entran a la vez), con pocos turnos a la vez para que el servidor siga atendiendo lo demás, y los intentos de una
     * MISMA cuenta van de uno en uno (así el tope de intentos no se rebasa mandando varios juntos).
     */
    private final java.util.concurrent.Semaphore turnos = new java.util.concurrent.Semaphore(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), true);
    private final Map<String, Object> candadosCuenta = new java.util.concurrent.ConcurrentHashMap<>();
    /** Fallos por red en los últimos 10 minutos (también con nombres que no existen). */
    private final Map<String, java.util.ArrayDeque<Long>> fallosRed = new java.util.HashMap<>();
    private int fallosRedTope = 200;
    private static final long DIEZ_MINUTOS = 600_000L;
    /** Una contraseña al azar: quien escribe un nombre que no existe espera lo mismo que con uno que sí. */
    private volatile String[] relleno;

    /** Cuántos intentos fallidos se aceptan desde una misma red en 10 minutos (0 = sin límite). */
    public void limitarFallosPorRed(int tope) { fallosRedTope = tope; }

    private Object candadoDe(String usuarioId) {
        if (candadosCuenta.size() > 50_000) candadosCuenta.clear();
        return candadosCuenta.computeIfAbsent(usuarioId, k -> new Object());
    }

    private boolean comprobar(char[] secreto, String sal, String hash) {
        boolean turno;
        try { turno = turnos.tryAcquire(4, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); turno = false; }
        if (!turno) {
            java.util.Arrays.fill(secreto, '\0');
            throw new ErrorNom(ErrorNom.DEMASIADOS, "Hay muchas personas entrando a la vez: intenta de nuevo en unos segundos");
        }
        try { return cifrado.coincide(secreto, sal, hash); } finally { turnos.release(); }
    }

    /** Sal y hash nuevos para una contraseña ya comprobada, con turno (null si no hay turno: se hará la próxima vez). */
    private String[] rehacerHash(String contrasena) {
        boolean turno;
        try { turno = turnos.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); turno = false; }
        if (!turno) return null;
        try {
            String sal = cifrado.nuevaSal();
            return new String[] { sal, cifrado.hash(contrasena.toCharArray(), sal) };
        } finally { turnos.release(); }
    }

    private void comprobarRelleno(String secreto) {
        String[] r = relleno;
        if (r == null) {
            String sal = cifrado.nuevaSal();
            r = relleno = new String[] { sal, cifrado.hash(cifrado.token().toCharArray(), sal) };
        }
        comprobar(secreto.toCharArray(), r[0], r[1]);
    }

    /** Muchos fallos desde una misma red (con cualquier nombre): se espera un rato antes de dejar probar más. */
    private synchronized void exigirRedSinAbuso(String origen, long ahora) {
        if (origen == null || origen.isBlank() || fallosRedTope <= 0) return;
        java.util.ArrayDeque<Long> l = fallosRed.get(origen);
        if (l == null) return;
        while (!l.isEmpty() && ahora - l.peekFirst() > DIEZ_MINUTOS) l.pollFirst();
        if (l.size() >= fallosRedTope) throw new ErrorNom(ErrorNom.DEMASIADOS, "Demasiados intentos fallidos desde esta red: espera unos minutos.");
    }

    private synchronized void anotarFalloRed(String origen, long ahora) {
        if (origen == null || origen.isBlank()) return;
        java.util.ArrayDeque<Long> l = fallosRed.computeIfAbsent(origen, x -> new java.util.ArrayDeque<>());
        l.addLast(ahora);
        while (l.size() > Math.max(fallosRedTope, 1) + 1) l.pollFirst();
        if (fallosRed.size() > 5_000) fallosRed.values().removeIf(q -> q.isEmpty() || ahora - q.peekLast() > DIEZ_MINUTOS);
    }

    /** Tope de cuentas nuevas por hora (un programa no debe poder llenar el disco registrando cuentas). */
    private void anotarRegistro(String origen, String equipo, long ahora) {
        if (origen == null || origen.isBlank()) return;   // el propio equipo (pruebas, administracion)
        boolean conEquipo = equipoValido(equipo);
        String kEquipo = conEquipo ? "equipo:" + equipo : null;
        String[] claves = conEquipo ? new String[] { kEquipo, origen, "*" } : new String[] { origen, "*" };
        for (String k : claves) {
            int tope = "*".equals(k) ? registrosHoraTotal : k.equals(kEquipo) ? registrosHoraEquipo : conEquipo ? registrosHoraRedConEquipo : registrosHoraLugar;
            java.util.ArrayDeque<Long> l = registros.computeIfAbsent(k, x -> new java.util.ArrayDeque<>());
            while (!l.isEmpty() && ahora - l.peekFirst() > HORA) l.pollFirst();
            if (tope > 0 && l.size() >= tope)
                throw new ErrorNom(ErrorNom.DEMASIADOS, "Se crearon demasiadas cuentas " + ("*".equals(k) ? "" : k.equals(kEquipo) ? "desde este dispositivo " : "desde esta red ") + "en la última hora. Intenta más tarde.");
        }
        for (String k : claves) registros.get(k).addLast(ahora);
        if (registros.size() > 5_000) registros.values().removeIf(java.util.ArrayDeque::isEmpty);
    }

    /**
     * Alias nuevos por hora (fase 13): con un código vigente cualquiera crea uno sin escribir nada, así que sin
     * tope un programa podría crear cuentas sin fin. Por red alcanza para un salón entero (todos salen con la
     * misma IP) varias veces; el total frena a un programa. Sin lugar conocido (el propio equipo) no cuenta.
     */
    private final Map<String, java.util.ArrayDeque<Long>> aliasHora = new java.util.HashMap<>();
    private int aliasHoraLugar = 300, aliasHoraTotal = 3000;

    public void limitarAlias(int porLugar, int total) { aliasHoraLugar = porLugar; aliasHoraTotal = total; }

    private void anotarAlias(String origen, long ahora) {
        if (origen == null || origen.isBlank()) return;
        for (String k : new String[] { origen, "*" }) {
            int tope = "*".equals(k) ? aliasHoraTotal : aliasHoraLugar;
            java.util.ArrayDeque<Long> l = aliasHora.computeIfAbsent(k, x -> new java.util.ArrayDeque<>());
            while (!l.isEmpty() && ahora - l.peekFirst() > HORA) l.pollFirst();
            if (tope > 0 && l.size() >= tope)
                throw new ErrorNom(ErrorNom.DEMASIADOS, "Entraron demasiadas personas nuevas " + ("*".equals(k) ? "" : "desde esta red ") + "en la última hora. Intenta más tarde.");
        }
        aliasHora.get(origen).addLast(ahora);
        aliasHora.get("*").addLast(ahora);
        if (aliasHora.size() > 5_000) aliasHora.values().removeIf(java.util.ArrayDeque::isEmpty);
    }

    /** Pedidos de pases (dar o presentar) por hora: por red y en total. */
    private final Map<String, java.util.ArrayDeque<Long>> pasesHora = new java.util.HashMap<>();
    private int pasesHoraLugar = 60, pasesHoraTotal = 1000;

    public void limitarPases(int porLugar, int total) { pasesHoraLugar = porLugar; pasesHoraTotal = total; }

    /** A.2 Limite contra el abuso de /api/cuentas/pase (un programa no debe poder pedir pases sin fin). */
    public synchronized void limitarPases(String origen) {
        long ahora = System.currentTimeMillis();
        for (String k : new String[] { lugar(origen), "*" }) {
            int tope = "*".equals(k) ? pasesHoraTotal : pasesHoraLugar;
            java.util.ArrayDeque<Long> l = pasesHora.computeIfAbsent(k, x -> new java.util.ArrayDeque<>());
            while (!l.isEmpty() && ahora - l.peekFirst() > HORA) l.pollFirst();
            if (tope > 0 && l.size() >= tope) throw new ErrorNom(ErrorNom.DEMASIADOS, "Se pidieron demasiados pases en la última hora. Intenta más tarde.");
        }
        pasesHora.get(lugar(origen)).addLast(ahora);
        pasesHora.get("*").addLast(ahora);
        if (pasesHora.size() > 5_000) pasesHora.values().removeIf(java.util.ArrayDeque::isEmpty);
    }

    /** CU-01 Crear usuario. */
    public Usuario registrar(String nombre, String contrasena, String empresa) { return registrar(nombre, contrasena, empresa, null); }

    /** F.5 Crear la cuenta aceptando los Terminos y el Aviso de privacidad vigentes (se guarda que version y cuando). */
    public synchronized Usuario registrar(String nombre, String contrasena, String empresa, String origen, String acepto) {
        return registrar(nombre, contrasena, empresa, origen, acepto, null);
    }

    /** Igual, con el identificador del dispositivo que crea la cuenta (tope por dispositivo). */
    public synchronized Usuario registrar(String nombre, String contrasena, String empresa, String origen, String acepto, String equipo) {
        if (acepto == null || !acepto.equals(mx.wack.nom.core.Version.LEGAL))
            throw ErrorNom.invalido("Para crear la cuenta, lee y acepta los Términos y el Aviso de privacidad (si usas una app anterior, actualízala)", "acepto");
        Usuario u = registrarCon(nombre, contrasena, empresa, origen, equipo);
        u.aceptoVersion = acepto;
        u.aceptoFecha = System.currentTimeMillis();
        repo.guardar(u);
        return u;
    }

    // ------------------------------------------------------------ la contrasena no sale del equipo
    /** Lo que manda el equipo en lugar de la contrasena («a2.») y del codigo de recuperacion («r2.»): 256 bits (claves.js). */
    static boolean esAcceso(String t) { return t != null && t.matches("a2\\.[A-Za-z0-9_-]{43}"); }
    static boolean esRecuperacion(String t) { return t != null && t.matches("r2\\.[A-Za-z0-9_-]{43}"); }

    /** Las cuentas guardadas en una forma anterior pasan a una que no sirve para entrar aunque alguien lea la base. */
    public synchronized int sellarHashes() {
        int n = 0;
        for (Usuario u : repo.todos()) {
            String h = Cifrado.sellar(u.hashContrasena), r = Cifrado.sellar(u.hashRecuperacion);
            if (java.util.Objects.equals(h, u.hashContrasena) && java.util.Objects.equals(r, u.hashRecuperacion)) continue;
            u.hashContrasena = h;
            u.hashRecuperacion = r;
            repo.guardar(u);
            n++;
        }
        if (n > 0) log.info("Contraseñas guardadas: {} cuenta(s) pasaron al formato de ahora", n);
        return n;
    }

    private final Map<String, java.util.ArrayDeque<Long>> preguntas = new java.util.HashMap<>();

    /**
     * Como entra una cuenta: v 2 = con el secreto que saca su equipo. Solo las de antes contestan v 1, con la sal y las
     * vueltas para calcular ahi mismo la prueba (tampoco ellas mandan la contrasena). Un nombre que no existe contesta v 2.
     */
    public Map<String, Object> comoEntra(String nombre, String origen) {
        if (nombre == null || nombre.isBlank()) throw ErrorNom.invalido("Escribe tu usuario", "nombre");
        long ahora = System.currentTimeMillis();
        exigirRedSinAbuso(origen, ahora);
        synchronized (this) {
            if (origen != null && !origen.isBlank() && fallosRedTope > 0) {
                java.util.ArrayDeque<Long> l = preguntas.computeIfAbsent(origen, x -> new java.util.ArrayDeque<>());
                while (!l.isEmpty() && ahora - l.peekFirst() > DIEZ_MINUTOS) l.pollFirst();
                if (l.size() >= fallosRedTope * 3) throw new ErrorNom(ErrorNom.DEMASIADOS, "Demasiados intentos desde esta red: espera unos minutos.");
                l.addLast(ahora);
                if (preguntas.size() > 5_000) preguntas.values().removeIf(q -> q.isEmpty() || ahora - q.peekLast() > DIEZ_MINUTOS);
            }
            Usuario u = repo.porNombre(nombre).filter(x -> !x.sinContrasena() && !x.acceso2).orElse(null);
            int vueltas = u == null ? 0 : Cifrado.iteracionesDe(u.hashContrasena);
            return vueltas == 0 ? Map.of("v", 2) : Map.of("v", 1, "sal", u.sal, "vueltas", vueltas);
        }
    }

    // ------------------------------------------------------------ fase 15: llaves de la cuenta
    /** La identidad publica tal como la escribe e2e.js: ECDH P-384, ML-KEM-1024, ECDSA P-384 y su firma, con su largo exacto. */
    private static final java.util.regex.Pattern PUBLICA = java.util.regex.Pattern.compile(
            "\\{\"v\":2,\"ec\":\"[\\w-]{130}\",\"pq\":\"[\\w-]{2091}\",\"fi\":\"[\\w-]{130}\",\"s\":\"[\\w-]{128}\"\\}");
    private static final java.util.regex.Pattern PRIVADA = java.util.regex.Pattern.compile(
            "\\{\"v\":2,\"alg\":\"(gcm|ctr)\",\"iv\":\"[\\w-]{16,22}\",\"ct\":\"[\\w-]{100,5600}\"\\}");
    public static boolean publicaValida(String t) { return t != null && PUBLICA.matcher(t).matches(); }

    /** Lo que manda el equipo al guardar llaves o cambiar la contrasena (null = eso no cambia). */
    public record Llaves(String publica, String privadaContrasena, String privadaRecuperacion) { }

    private static String llaveValida(String t, java.util.regex.Pattern forma, String campo) {
        if (t == null || t.isBlank()) return null;
        if (!forma.matcher(t).matches()) throw ErrorNom.invalido("Llave no válida (si usas una app anterior, actualízala)", campo);
        return t;
    }

    private static void ponerLlaves(Usuario u, Llaves l) {
        if (l == null) return;
        String p = llaveValida(l.publica(), PUBLICA, "publica"), pc = llaveValida(l.privadaContrasena(), PRIVADA, "privadaContrasena"),
                pr = llaveValida(l.privadaRecuperacion(), PRIVADA, "privadaRecuperacion");
        boolean otra = p != null && !p.equals(u.llavePublica);
        if (otra && pc == null) throw ErrorNom.invalido("Falta la llave privada envuelta", "privadaContrasena");
        if (otra) u.llavePrivadaRecuperacion = null;   // la de antes era la pareja de otra identidad
        if (p != null) u.llavePublica = p;
        if (pc != null) u.llavePrivadaContrasena = pc;
        if (pr != null) u.llavePrivadaRecuperacion = pr;
    }

    /**
     * Guarda la identidad de la cuenta (la genera y la envuelve su equipo; aqui solo se guarda). Para cambiar una que ya
     * existe hace falta la contrasena: con una sesion robada no se puede poner otra llave y recibir las de los espacios.
     */
    public Map<String, Object> guardarLlaves(Usuario u, String actual, Llaves l, String origen) {
        if (u.sinContrasena()) {
            // Un alias guarda su llave privada en su equipo: aqui solo va la publica, para que le den las de los espacios.
            synchronized (this) {
                if (!u.alias) throw ErrorNom.prohibido("Las llaves de esta cuenta se guardan en su nube");
                u.llavePublica = llaveValida(l.publica(), PUBLICA, "publica");
                repo.guardar(u);
                return llaves(u);
            }
        }
        synchronized (candadoDe(u.id)) {
            if (u.llavePublica != null || u.llavePrivadaContrasena != null) exigirContrasena(u, actual, null, origen, "actual");
            synchronized (this) {
                Usuario hoy = repo.porId(u.id).orElse(u);
                ponerLlaves(hoy, l);
                repo.guardar(hoy);
                return llaves(hoy);
            }
        }
    }

    public Map<String, Object> llaves(Usuario u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("publica", u.llavePublica);
        m.put("privadaContrasena", u.llavePrivadaContrasena);
        m.put("privadaRecuperacion", u.llavePrivadaRecuperacion);
        return m;
    }

    /** La llave publica de otra cuenta (para envolverle la llave de un espacio). */
    public Map<String, Object> publica(String idONombre) {
        Usuario o = idONombre == null ? null : repo.porId(idONombre).or(() -> repo.porNombre(idONombre)).orElse(null);
        if (o == null) throw ErrorNom.noEncontrado("La cuenta");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.id);
        m.put("nombre", o.nombre);
        m.put("publica", o.llavePublica);
        return m;
    }

    /** F.5 La cuenta acepta la version vigente de los Terminos y del Aviso (cuando cambian). */
    public synchronized Map<String, Object> aceptar(Usuario u, String version) {
        if (version == null || !version.equals(mx.wack.nom.core.Version.LEGAL)) throw ErrorNom.invalido("Esa no es la versión vigente de los Términos", "version");
        u.aceptoVersion = version;
        u.aceptoFecha = System.currentTimeMillis();
        repo.guardar(u);
        return Map.of("aceptoVersion", u.aceptoVersion, "aceptoFecha", u.aceptoFecha);
    }

    /** origen: la direccion de red de quien lo pide (null = este mismo equipo). */
    public synchronized Usuario registrar(String nombre, String contrasena, String empresa, String origen) {
        return registrarCon(nombre, contrasena, empresa, origen, null);
    }

    private Usuario registrarCon(String nombre, String contrasena, String empresa, String origen, String equipo) {
        nombre = nombre == null ? "" : nombre.trim();
        if (nombre.isEmpty()) throw ErrorNom.invalido("Escribe un nombre de usuario", "nombre");
        if (contrasena == null || contrasena.isEmpty()) throw ErrorNom.invalido("Escribe una contraseña", "contrasena");
        // Letras del alfabeto latino (con acentos y ñ), números, punto y guiones: un nombre no puede imitar a otro con
        // letras de otro alfabeto que se ven iguales (ni con letras anchas o ligaduras).
        if (!nombre.matches("[\\p{IsLatin}0-9._-]{3,24}") || !java.text.Normalizer.isNormalized(nombre, java.text.Normalizer.Form.NFKC))
            throw ErrorNom.invalido("Usa de 3 a 24 letras, números, punto, guion o guion bajo, sin espacios", "nombre");
        if (contrasena.length() < 8)
            throw ErrorNom.invalido("La contraseña necesita al menos 8 caracteres", "contrasena");
        if (contrasena.length() > 1024) throw ErrorNom.invalido("La contraseña es demasiado larga", "contrasena");
        empresa = empresa == null ? null : Textos.limpio(empresa).trim();
        if (empresa != null && empresa.length() > 80) throw ErrorNom.invalido("La escuela, empresa o equipo admite hasta 80 caracteres", "empresa");
        if (repo.porNombre(nombre).isPresent())
            throw new ErrorNom(ErrorNom.CONFLICTO, "El nombre ya está en uso", "nombre");
        anotarRegistro(origen, equipo, System.currentTimeMillis());

        Usuario u = new Usuario();
        u.id = cifrado.id();
        u.nombre = nombre;
        u.nombreClave = nombre.toLowerCase(Locale.ROOT);
        u.empresa = empresa == null || empresa.isEmpty() ? null : empresa;
        u.sal = cifrado.nuevaSal();
        u.hashContrasena = cifrado.hash(contrasena.toCharArray(), u.sal);
        u.acceso2 = esAcceso(contrasena);
        u.creado = System.currentTimeMillis();
        u.color = COLORES[Math.floorMod(u.nombreClave.hashCode(), COLORES.length)];
        repo.guardar(u);
        log.info("Usuario registrado: {}", u.nombre);
        return u;
    }

    // ------------------------------------------------------------ invitados (modo salon)
    private static final String ALFABETO = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

    /** Texto al azar con letras y numeros que no se confunden (sin 0/O ni 1/I/L). */
    public String codigo(int largo) {
        String t = cifrado.token();
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (sb.length() < largo) {
            if (i >= t.length()) { t = cifrado.token(); i = 0; }
            char c = Character.toUpperCase(t.charAt(i++));
            if (ALFABETO.indexOf(c) >= 0) sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ alias (fase 13: sin Internet no hay cuentas)
    /** Animales para los alias: nombres cortos, faciles de decir en voz alta en el salon. */
    private static final String[] ANIMALES = {
        "Ajolote", "Colibrí", "Quetzal", "Jaguar", "Nutria", "Tlacuache", "Coyote", "Tucán", "Iguana", "Mariposa",
        "Delfín", "Búho", "Zorro", "Venado", "Tortuga", "Pelícano", "Flamenco", "Lince", "Puma", "Ocelote",
        "Cenzontle", "Gaviota", "Garza", "Pingüino", "Koala", "Panda", "Castor", "Mapache", "Ardilla", "Conejo",
        "Halcón", "Águila", "Cóndor", "Ballena", "Manatí", "Jilguero", "Lagartija", "Camaleón", "Liebre", "Tejón",
        "Armadillo", "Correcaminos", "Golondrina", "Luciérnaga", "Abeja", "Grillo", "Pulpo", "Caracol", "Foca", "Cacomixtle",
    };

    /** Un nombre de alias que nadie mas tiene en este servidor: "Colibrí 37". */
    private String nombreAlias() {
        for (int i = 0; i < 200; i++) {
            String n = ANIMALES[azar.nextInt(ANIMALES.length)] + " " + (10 + azar.nextInt(90));
            if (repo.porNombre(n).isEmpty()) return n;
        }
        return ANIMALES[azar.nextInt(ANIMALES.length)] + " " + codigo(4);
    }

    private final java.security.SecureRandom azar = new java.security.SecureRandom();

    /** SHA-256 en hexadecimal (la llave del alias es larga y al azar: no hace falta un hash lento). */
    static String sha256(String t) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(t.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static void exigirLlave(String llave) {
        if (llave == null || !llave.matches("[A-Za-z0-9_-]{32,128}"))
            throw ErrorNom.invalido("Falta la llave de este equipo (actualiza la app o recarga la página)", "llave");
    }

    /**
     * Un alias nuevo: nombre y color al azar, sin contrasena. Lo que el equipo guarda es la llave
     * (al azar, larga): con ella vuelve a entrar como el mismo alias. espacioId: el espacio al que
     * queda ligado (quien llega con el QR); null + dueno: el dueno del telefono que comparte.
     */
    public synchronized Sesion crearAlias(String espacioId, String llave, boolean dueno) { return crearAlias(espacioId, llave, dueno, null); }

    /** origen: la red de quien entra (para el tope de alias nuevos por hora; null = este mismo equipo). */
    public synchronized Sesion crearAlias(String espacioId, String llave, boolean dueno, String origen) {
        if (llave != null) exigirLlave(llave);
        if (!dueno) anotarAlias(origen, System.currentTimeMillis());
        Usuario u = new Usuario();
        u.id = cifrado.id();
        u.nombre = nombreAlias();
        u.nombreClave = u.nombre.toLowerCase(Locale.ROOT);
        u.sal = cifrado.nuevaSal();
        // Contrasena al azar que nadie conoce (la base pide una): el alias entra solo con su llave.
        u.hashContrasena = cifrado.hash(cifrado.token().toCharArray(), u.sal);
        u.creado = System.currentTimeMillis();
        u.color = COLORES[azar.nextInt(COLORES.length)];
        u.invitadoDe = espacioId;
        u.alias = true;
        u.dueno = dueno;
        u.hashLlave = llave == null ? null : sha256(llave);
        repo.guardar(u);
        log.info("Alias {} {}", u.nombre, dueno ? "(dueño del teléfono)" : "en el espacio " + espacioId);
        return nuevaSesion(u, u.creado);
    }

    /** Volver a entrar como el mismo alias, con la llave que guardo su equipo. */
    public synchronized Sesion entrarAlias(String id, String llave, String origen) {
        exigirLlave(llave);
        Usuario u = id == null ? null : repo.porId(id).orElse(null);
        long ahora = System.currentTimeMillis();
        if (u == null || !u.alias || u.retirada || u.hashLlave == null)
            throw new ErrorNom(ErrorNom.SIN_SESION, "Este equipo ya no tiene ese alias. Entra con uno nuevo.");
        exigirSinBloqueo(u, origen, ahora);
        if (!java.security.MessageDigest.isEqual(sha256(llave).getBytes(java.nio.charset.StandardCharsets.UTF_8), u.hashLlave.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            fallo(u, origen, ahora);
            throw new ErrorNom(ErrorNom.SIN_SESION, "Este equipo ya no tiene ese alias. Entra con uno nuevo.");
        }
        acierto(u, origen);
        return nuevaSesion(u, ahora);
    }

    /** El alias del dueno del telefono (o null si todavia no hay). */
    public Optional<Usuario> duenoDelTelefono() {
        for (Usuario u : repo.todos()) if (u.alias && u.dueno && !u.retirada) return Optional.of(u);
        return Optional.empty();
    }

    /**
     * Modo salon de antes: entrar "con apodo". Ya no se escribe el nombre (asi nadie se hace pasar
     * por otro): se da un alias al azar ligado al espacio. Se conserva para las apps anteriores.
     */
    public synchronized Sesion crearInvitado(String apodo, String espacioId) {
        return crearAlias(espacioId, null, false);
    }

    /**
     * A.2 Una cuenta de la nube que llego con un pase firmado (ya revisado): se crea o se actualiza su
     * copia aqui con el MISMO id, asi lo que escriba aqui queda a su nombre al subir a la nube.
     */
    public synchronized Sesion desdePase(Map<String, Object> pase) {
        String uid = String.valueOf(pase.get("uid")), nube = String.valueOf(pase.get("nube"));
        String nombre = String.valueOf(pase.get("nombre")).trim();
        Object c = pase.get("color");
        Usuario u = repo.porId(uid).orElse(null);
        if (u != null && !nube.equals(u.nube))
            throw new ErrorNom(ErrorNom.CONFLICTO, "Ya hay una cuenta distinta con ese identificador en este equipo");
        boolean nueva = u == null;
        if (nueva) {
            u = new Usuario();
            u.id = uid;
            u.sal = cifrado.nuevaSal();
            u.hashContrasena = cifrado.hash(cifrado.token().toCharArray(), u.sal);
            u.creado = System.currentTimeMillis();
            u.nube = nube;
        }
        // El nombre de la nube, salvo que aqui ya lo use otra cuenta (entonces con una marca).
        Usuario otro = repo.porNombre(nombre).orElse(null);
        if (otro != null && !otro.id.equals(u.id)) {
            String base = nombre.length() > 18 ? nombre.substring(0, 18) : nombre;
            for (int i = 0; i < 20 && repo.porNombre(nombre).filter(x -> !x.id.equals(uid)).isPresent(); i++) nombre = base + "·" + codigo(3);
        }
        u.nombre = nombre;
        u.nombreClave = nombre.toLowerCase(Locale.ROOT);
        if (c instanceof String cs && cs.matches("#[0-9A-Fa-f]{6}")) u.color = cs;
        else if (u.color == null) u.color = COLORES[Math.floorMod(u.nombreClave.hashCode(), COLORES.length)];
        repo.guardar(u);
        log.info("Cuenta de {} {} con pase: {}", nube, nueva ? "copiada" : "actualizada", u.nombre);
        return nuevaSesion(u, System.currentTimeMillis());
    }

    /**
     * Telefono que comparte (fase 13): ya no hay cuentas con contrasena. Las de antes se retiran: no
     * vuelven a entrar (sin contrasena ni sesiones) pero se queda su nombre, que aparece como autor de
     * lo que escribieron. Devuelve cuantas se retiraron.
     */
    public synchronized int retirarCuentasConContrasena() {
        int n = 0;
        for (Usuario u : repo.todos()) {
            if (u.alias || u.nube != null || u.retirada || u.esInvitado()) continue;
            u.retirada = true;
            u.sal = cifrado.nuevaSal();
            u.hashContrasena = cifrado.hash(cifrado.token().toCharArray(), u.sal);
            u.hashRecuperacion = null;
            u.salRecuperacion = null;
            repo.guardar(u);
            repo.borrarSesionesDe(u.id);
            n++;
        }
        // Los invitados con apodo de antes pasan a ser alias (sin llave: al vencer su sesion, otro alias).
        for (Usuario u : repo.todos()) if (u.esInvitado() && !u.alias) { u.alias = true; repo.guardar(u); }
        if (n > 0) log.info("Se retiraron {} cuenta(s) con contraseña de este teléfono", n);
        return n;
    }

    // ------------------------------------------------------------ recuperar la contrasena
    private static String normalizarCodigo(String c) { return esRecuperacion(c) ? c : c == null ? "" : c.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""); }

    /** Nuevo codigo de recuperacion hecho aqui (para programas; la pagina lo genera en el equipo y aqui llega su secreto). */
    public String nuevoCodigoRecuperacion(Usuario u) {
        String c = codigo(16);
        ponerCodigo(u, c);
        return c.substring(0, 4) + "-" + c.substring(4, 8) + "-" + c.substring(8, 12) + "-" + c.substring(12);
    }

    private void ponerCodigo(Usuario u, String c) {
        if (u.sinContrasena()) throw ErrorNom.prohibido("Los alias y las cuentas de invitado no tienen contraseña");
        String sal = cifrado.nuevaSal(), hash = cifrado.hash(c.toCharArray(), sal);
        synchronized (this) {
            u.salRecuperacion = sal;
            u.hashRecuperacion = hash;
            u.recuperacion2 = esRecuperacion(c);
            repo.guardar(u);
        }
    }

    /** Al registrarse: el secreto del codigo que genero el equipo. Devuelve null, o el codigo si hubo que hacerlo aqui. */
    public String codigoAlRegistrar(Usuario u, String recuperacion) {
        if (recuperacion == null || recuperacion.isBlank()) return nuevoCodigoRecuperacion(u);
        exigirFormaRecuperacion(recuperacion);
        ponerCodigo(u, recuperacion);
        return null;
    }

    public static void exigirFormaRecuperacion(String r) {
        if (r != null && !r.isBlank() && !esRecuperacion(r)) throw ErrorNom.invalido("Código de recuperación no válido (si usas una app anterior, actualízala)", "recuperacion");
    }

    /**
     * Un codigo nuevo para la cuenta abierta (el anterior deja de servir). Con la contrasena: quien encuentre una sesion
     * abierta no puede hacerse un codigo y quedarse con la cuenta.
     */
    public String cambiarCodigo(Usuario u, String actual, String prueba, String recuperacion, Llaves llaves, String origen) {
        synchronized (candadoDe(u.id)) {
            exigirContrasena(u, actual, prueba, origen, "actual");
            Usuario hoy = repo.porId(u.id).orElse(u);
            synchronized (this) {
                hoy.llavePrivadaRecuperacion = null;   // iba envuelta con el codigo anterior
                ponerLlaves(hoy, llaves);
            }
            return codigoAlRegistrar(hoy, recuperacion);
        }
    }

    /** Comprueba el codigo de recuperacion (los fallos cuentan igual que al iniciar sesion) y hace algo con la cuenta. */
    private <T> T conCodigo(String nombre, String codigo, String origen, java.util.function.Function<Usuario, T> hacer) {
        if (nombre == null || nombre.isBlank()) throw ErrorNom.invalido("Escribe tu usuario", "nombre");
        String limpio = normalizarCodigo(codigo);
        if (!esRecuperacion(limpio) && limpio.length() != 16) throw ErrorNom.invalido("El código de recuperación está incompleto", "codigo");
        long ahora = System.currentTimeMillis();
        exigirRedSinAbuso(origen, ahora);
        Usuario u;
        synchronized (this) { u = repo.porNombre(nombre).filter(x -> !x.sinContrasena() && x.hashRecuperacion != null).orElse(null); }
        if (u == null) {
            comprobarRelleno(limpio);
            anotarFalloRed(origen, ahora);
            throw new ErrorNom(ErrorNom.SIN_SESION, "Usuario o código incorrectos");
        }
        synchronized (candadoDe(u.id)) {
            ahora = System.currentTimeMillis();
            String id = u.id;
            synchronized (this) {
                u = repo.porId(id).filter(x -> !x.sinContrasena() && x.hashRecuperacion != null).orElse(null);
                if (u == null) throw new ErrorNom(ErrorNom.SIN_SESION, "Usuario o código incorrectos");
                exigirSinBloqueo(u, origen, ahora);
            }
            boolean ok = comprobar(limpio.toCharArray(), u.salRecuperacion, u.hashRecuperacion);
            synchronized (this) {
                if (!ok) {
                    anotarFalloRed(origen, ahora);
                    fallo(u, origen, ahora);
                    throw new ErrorNom(ErrorNom.SIN_SESION, "Usuario o código incorrectos");
                }
                acierto(u, origen);
            }
            return hacer.apply(u);
        }
    }

    /** Primer paso al recuperar: con el codigo, la identidad envuelta, para que el equipo la envuelva con lo nuevo. */
    public Map<String, Object> abrirRecuperacion(String nombre, String codigo, String origen) {
        return conCodigo(nombre, codigo, origen, u -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", u.id);
            m.put("nombre", u.nombre);
            m.put("publica", u.llavePublica);
            m.put("privadaRecuperacion", u.llavePrivadaRecuperacion);
            return m;
        });
    }

    /**
     * Cambia la contrasena con el codigo de recuperacion. Cierra todas las sesiones y deja un codigo nuevo: el que manda
     * el equipo o, si no manda, uno hecho aqui (lo devuelve).
     */
    public String recuperar(String nombre, String codigo, String nueva) { return recuperar(nombre, codigo, nueva, null, null, null); }

    public String recuperar(String nombre, String codigo, String nueva, String origen) { return recuperar(nombre, codigo, nueva, null, null, origen); }

    public String recuperar(String nombre, String codigo, String nueva, String recuperacion, Llaves llaves, String origen) {
        if (nueva == null || nueva.length() < 8) throw ErrorNom.invalido("La contraseña nueva necesita al menos 8 caracteres", "nueva");
        if (recuperacion != null) exigirFormaRecuperacion(recuperacion);
        return conCodigo(nombre, codigo, origen, u -> {
            exigirQueNoRegrese(u, nueva);
            String sal = cifrado.nuevaSal(), hash = cifrado.hash(nueva.toCharArray(), sal);
            synchronized (this) {
                // Lo envuelto con la contrasena y el codigo de antes ya no abre con nada que la persona tenga.
                u.llavePrivadaContrasena = null;
                u.llavePrivadaRecuperacion = null;
                ponerLlaves(u, llaves);
                u.sal = sal;
                u.hashContrasena = hash;
                u.acceso2 = esAcceso(nueva);
                repo.guardar(u);
                repo.borrarSesionesDe(u.id);
                log.info("Contraseña recuperada con código: {}", u.nombre);
            }
            return codigoAlRegistrar(u, recuperacion);
        });
    }

    /** Una cuenta que ya no manda su contrasena no vuelve a la forma de antes. */
    private static void exigirQueNoRegrese(Usuario u, String nueva) {
        if (u.acceso2 && !esAcceso(nueva)) throw ErrorNom.invalido("Actualiza la app o recarga la página para cambiar la contraseña", "nueva");
    }

    private Sesion nuevaSesion(Usuario u, long ahora) {
        Sesion s = new Sesion();
        s.token = cifrado.token();
        s.usuarioId = u.id;
        s.creada = ahora;
        s.expira = ahora + horasSesion * 3_600_000L;
        repo.guardarSesion(s);
        return s;
    }

    /** CU-02 Iniciar sesion, con CU-04 (bloqueo) como extension. */
    public Sesion iniciarSesion(String nombre, String contrasena) { return iniciarSesion(nombre, contrasena, null); }

    /** origen: la direccion de red de quien entra (null = no se sabe: los fallos cuentan todos juntos). */
    public Sesion iniciarSesion(String nombre, String contrasena, String origen) { return iniciarSesion(nombre, contrasena, null, origen); }

    /** prueba: en una cuenta de antes, el PBKDF2 de la contrasena calculado en el equipo (comoEntra), en lugar de ella. */
    public Sesion iniciarSesion(String nombre, String contrasena, String prueba, String origen) {
        boolean conPrueba = (contrasena == null || contrasena.isEmpty()) && prueba != null && !prueba.isEmpty();
        if (nombre == null || nombre.isBlank() || (!conPrueba && (contrasena == null || contrasena.isEmpty())))
            throw ErrorNom.invalido("Escribe tu usuario y tu contraseña", nombre == null || nombre.isBlank() ? "nombre" : "contrasena");
        long ahora = System.currentTimeMillis();
        exigirRedSinAbuso(origen, ahora);
        // Alias, copias de la nube y cuentas retiradas no tienen contrasena que se pueda usar.
        Usuario u;
        synchronized (this) { u = repo.porNombre(nombre).filter(x -> !x.sinContrasena()).orElse(null); }
        if (u == null) {
            // Mensaje generico y el mismo tiempo: no revela si el nombre existe (CU-02, 2a).
            comprobarRelleno(conPrueba ? prueba : contrasena);
            anotarFalloRed(origen, ahora);
            throw new ErrorNom(ErrorNom.SIN_SESION, "Usuario o contraseña incorrectos");
        }
        synchronized (candadoDe(u.id)) {
            ahora = System.currentTimeMillis();
            String id = u.id;
            synchronized (this) {
                u = repo.porId(id).filter(x -> !x.sinContrasena()).orElse(null);
                if (u == null) throw new ErrorNom(ErrorNom.SIN_SESION, "Usuario o contraseña incorrectos");
                exigirSinBloqueo(u, origen, ahora);
            }
            boolean ok = conPrueba ? !u.acceso2 && cifrado.coincidePrueba(prueba, u.hashContrasena) : comprobar(contrasena.toCharArray(), u.sal, u.hashContrasena);
            // Una cuenta con el hash de antes pasa al formato nuevo ahora que se sabe la contraseña.
            String[] nuevo = ok && !conPrueba && cifrado.necesitaActualizar(u.hashContrasena) ? rehacerHash(contrasena) : null;
            synchronized (this) {
                if (!ok) {
                    anotarFalloRed(origen, ahora);
                    int quedan = fallo(u, origen, ahora);
                    throw new ErrorNom(ErrorNom.SIN_SESION, "Usuario o contraseña incorrectos. "
                            + (quedan == 1 ? "Te queda 1 intento." : "Te quedan " + quedan + " intentos."),
                            null, Map.of("intentosRestantes", quedan));
                }
                acierto(u, origen);
                if (nuevo != null) { u.sal = nuevo[0]; u.hashContrasena = nuevo[1]; }
                repo.guardar(u);
                return nuevaSesion(u, ahora);
            }
        }
    }

    /**
     * Comprueba la contrasena de la cuenta abierta (para lo delicado: cambiarla, borrar la cuenta, sus llaves), o la prueba
     * en una cuenta de antes. Llamar con el candado de la cuenta (candadoDe) y SIN el general: el cálculo va afuera.
     */
    private void exigirContrasena(Usuario u, String contrasena, String prueba, String origen, String campo) {
        if (u.sinContrasena()) throw ErrorNom.prohibido("Los alias y las cuentas de invitado no tienen contraseña");
        boolean conPrueba = (contrasena == null || contrasena.isEmpty()) && prueba != null && !prueba.isEmpty(), nueva;
        if (!conPrueba && (contrasena == null || contrasena.isEmpty())) throw ErrorNom.invalido("Escribe tu contraseña actual", campo);
        long ahora = System.currentTimeMillis();
        String sal, hash;
        synchronized (this) {
            exigirSinBloqueo(u, origen, ahora);
            Usuario hoy = repo.porId(u.id).orElse(u);
            sal = hoy.sal;
            hash = hoy.hashContrasena;
            nueva = hoy.acceso2;
        }
        boolean ok = conPrueba ? !nueva && cifrado.coincidePrueba(prueba, hash) : comprobar(contrasena.toCharArray(), sal, hash);
        synchronized (this) {
            if (!ok) {
                fallo(u, origen, ahora);
                throw new ErrorNom(ErrorNom.INVALIDO, "Esa no es tu contraseña actual", campo);
            }
            acierto(u, origen);
        }
    }

    /**
     * Cambiar la contrasena sabiendo la actual. Cierra las demas sesiones (otros equipos tienen que
     * volver a entrar) y devuelve una sesion nueva para este.
     */
    public Sesion cambiarContrasena(Usuario u, String actual, String nueva, String origen) { return cambiarContrasena(u, actual, null, nueva, null, false, origen); }

    /**
     * llaves: la identidad envuelta con la contrasena nueva (en la misma peticion: o cambian las dos cosas o ninguna).
     * mantener: es la MISMA contrasena, que pasa a la forma en que no sale del equipo: no se cierran las sesiones y
     * devuelve null.
     */
    public Sesion cambiarContrasena(Usuario u, String actual, String prueba, String nueva, Llaves llaves, boolean mantener, String origen) {
        if (nueva == null || nueva.length() < 8) throw ErrorNom.invalido("La contraseña nueva necesita al menos 8 caracteres", "nueva");
        synchronized (candadoDe(u.id)) {
            exigirContrasena(u, actual, prueba, origen, "actual");
            String sal = cifrado.nuevaSal(), hash = cifrado.hash(nueva.toCharArray(), sal);
            synchronized (this) {
                Usuario hoy = repo.porId(u.id).orElse(u);
                exigirQueNoRegrese(hoy, nueva);
                boolean pasa = mantener && !hoy.acceso2 && esAcceso(nueva);
                ponerLlaves(hoy, llaves);
                hoy.sal = sal;
                hoy.hashContrasena = hash;
                hoy.acceso2 = esAcceso(nueva);
                repo.guardar(hoy);
                if (pasa) return null;
                repo.borrarSesionesDe(hoy.id);
                log.info("Contraseña cambiada: {}", hoy.nombre);
                return nuevaSesion(hoy, System.currentTimeMillis());
            }
        }
    }

    /** Antes de borrar una cuenta: que quien lo pide sepa su contrasena. */
    public void confirmarParaBorrar(Usuario u, String contrasena, String origen) { confirmarParaBorrar(u, contrasena, null, origen); }

    public void confirmarParaBorrar(Usuario u, String contrasena, String prueba, String origen) {
        synchronized (candadoDe(u.id)) { exigirContrasena(u, contrasena, prueba, origen, "contrasena"); }
    }

    /** Borra la cuenta y sus sesiones. Lo que tenia en los espacios lo quita antes ServicioDocumentos. */
    public synchronized void borrar(Usuario u) {
        repo.borrarSesionesDe(u.id);
        repo.borrar(u.id);
        fallos.keySet().removeIf(k -> k.equals(u.id) || k.startsWith(u.id + "|"));
        log.info("Cuenta borrada: {}", u.nombre);
    }

    // ------------------------------------------------------------ boletos para el canal en vivo
    /**
     * El canal en vivo (EventSource) no puede mandar cabeceras, asi que su identificacion va en la
     * direccion. Para que ahi no viaje el token de la sesion (las direcciones acaban en bitacoras),
     * se pide antes un boleto: sirve una sola vez y dura medio minuto.
     */
    private final Map<String, Object[]> boletos = new java.util.concurrent.ConcurrentHashMap<>();

    public String boleto(String token) {
        long ahora = System.currentTimeMillis();
        if (boletos.size() > 2_000) boletos.values().removeIf(b -> (long) b[1] < ahora);
        String b = cifrado.token();
        boletos.put(b, new Object[] { token, ahora + 30_000L });
        return b;
    }

    /** El token de la sesion a la que pertenece el boleto, si sigue vigente (y el boleto se gasta). */
    public Optional<String> canjearBoleto(String boleto) {
        Object[] b = boleto == null ? null : boletos.remove(boleto);
        return b == null || (long) b[1] < System.currentTimeMillis() ? Optional.empty() : Optional.of((String) b[0]);
    }

    /** CU-03 Cerrar sesion. Si ya habia expirado no es error. */
    public void cerrarSesion(String token) {
        if (token != null) repo.borrarSesion(token);
    }

    /** ¿La sesión sigue abierta? (una sola consulta: la usa el latido de los canales en vivo). */
    public boolean sesionVigente(String token) {
        long ahora = System.currentTimeMillis();
        return token != null && repo.sesion(token).filter(s -> s.vigente(ahora)).isPresent();
    }

    public Optional<Usuario> usuarioDeToken(String token) {
        long ahora = System.currentTimeMillis();
        return repo.sesion(token).filter(s -> s.vigente(ahora)).flatMap(s -> repo.porId(s.usuarioId));
    }

    public Optional<Usuario> porId(String id) { return repo.porId(id); }

    public Optional<Usuario> porNombre(String nombre) { return repo.porNombre(nombre); }

    /** CU-27 Configurar preferencias. */
    public Preferencias guardarPreferencias(Usuario u, Preferencias p) {
        if (p == null) throw ErrorNom.invalido("Faltan las preferencias", null);
        p.validar();
        u.preferencias = p;
        repo.guardar(u);
        return p;
    }

    /** ¿Tiene codigo de recuperacion? (para recordarle que lo genere). */
    public static boolean tieneRecuperacion(Usuario u) { return u.hashRecuperacion != null; }

    public static Map<String, Object> publico(Usuario u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id);
        m.put("nombre", u.nombre);
        m.put("empresa", u.empresa);
        m.put("color", u.color);
        m.put("creado", u.creado);
        if (u.esInvitado()) m.put("invitado", true);
        if (u.alias) m.put("alias", true);
        if (u.dueno) m.put("dueno", true);
        if (u.nube != null) m.put("nube", u.nube);
        if (u.retirada) m.put("retirada", true);
        return m;
    }
}
