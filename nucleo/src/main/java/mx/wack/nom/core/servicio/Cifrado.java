package mx.wack.nom.core.servicio;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;


/**
 * CU-05 Cifrar credenciales. PBKDF2-HMAC-SHA256 con sal aleatoria de 16 bytes.
 * Viene en el JDK, asi que no agrega dependencias.
 *
 * Formato guardado: {@code pbkdf2s$<iteraciones>$<base64 de SHA-256 del PBKDF2>} (600 000 iteraciones: ~0.2 s en la Raspberry Pi 5,
 * ~0.8 s en una laptop sin instrucciones SHA). Lo guardado antes de este formato es solo el base64 de 120 000
 * iteraciones: se sigue aceptando, tarda lo mismo que el nuevo (se completa el trabajo que falta) y la cuenta se
 * pasa al formato nuevo la siguiente vez que entra ({@link #necesitaActualizar}).
 *
 * Se guarda el SHA-256 del resultado y no el resultado: un equipo puede demostrar la contrasena mandando el PBKDF2 que
 * calculo ({@link #coincidePrueba}), y quien lea la base no puede mandar lo que hay en ella. Lo guardado en las formas
 * anteriores ({@code pbkdf2$…} o solo el base64) se convierte con {@link #sellar}, sin saber la contrasena.
 */
public class Cifrado {

    static final int ITERACIONES = 600_000;
    static final int ITERACIONES_ANTES = 120_000;
    private static final String PREFIJO = "pbkdf2s$", PREFIJO_ANTES = "pbkdf2$";
    private static final int BITS = 256;
    private final SecureRandom azar = new SecureRandom();
    private final int iteraciones;

    public Cifrado() { this(ITERACIONES); }

    /** Para pruebas: menos iteraciones (nunca menos que las de antes). */
    public Cifrado(int iteraciones) { this.iteraciones = Math.max(ITERACIONES_ANTES, iteraciones); }

    public String nuevaSal() {
        byte[] s = new byte[16];
        azar.nextBytes(s);
        return Base64.getEncoder().encodeToString(s);
    }

    /** El hash para guardar, en el formato con versión. Borra la contraseña del arreglo al terminar. */
    public String hash(char[] contrasena, String sal) {
        try {
            return PREFIJO + iteraciones + "$" + sello(pbkdf2(contrasena, sal, iteraciones));
        } finally {
            Arrays.fill(contrasena, '\0');   // paso 4: se descarta el texto claro
        }
    }

    private static String sello(byte[] pbkdf2) {
        try { return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(pbkdf2)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Lo guardado en una forma anterior, pasado a la de ahora (o lo mismo, si ya lo estaba o no se entiende). */
    public static String sellar(String guardado) {
        int n = iteracionesDe(guardado);
        if (n == 0 || guardado.startsWith(PREFIJO)) return guardado;
        try { return PREFIJO + n + "$" + sello(Base64.getDecoder().decode(valorDe(guardado))); }
        catch (IllegalArgumentException e) { return guardado; }
    }

    private static String valorDe(String guardado) { return guardado.substring(guardado.lastIndexOf('$') + 1); }

    /** ¿prueba (base64 del PBKDF2, calculado en el equipo) es la de este hash? En tiempo constante. */
    public boolean coincidePrueba(String prueba, String hashGuardado) {
        if (prueba == null || prueba.length() != 44 || iteracionesDe(hashGuardado) == 0) return false;
        try { return MessageDigest.isEqual(sello(Base64.getDecoder().decode(prueba)).getBytes(), valorDe(sellar(hashGuardado)).getBytes()); }
        catch (IllegalArgumentException e) { return false; }
    }

    private static byte[] pbkdf2(char[] contrasena, String sal, int vueltas) {
        try {
            KeySpec spec = new PBEKeySpec(contrasena, Base64.getDecoder().decode(sal), vueltas, BITS);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 no disponible", e);
        }
    }

    /** Iteraciones de un hash guardado (0 si no se entiende). */
    static int iteracionesDe(String guardado) {
        if (guardado == null) return 0;
        if (guardado.indexOf('$') < 0) return ITERACIONES_ANTES;
        if (!guardado.startsWith(PREFIJO) && !guardado.startsWith(PREFIJO_ANTES)) return 0;
        int ini = guardado.indexOf('$') + 1, fin = guardado.indexOf('$', ini);
        if (fin < 0 || fin - ini > 8) return 0;
        try {
            int n = Integer.parseInt(guardado.substring(ini, fin));
            return n >= ITERACIONES_ANTES && n <= 10_000_000 ? n : 0;
        } catch (NumberFormatException e) { return 0; }
    }

    /** Comparacion en tiempo constante (y el mismo tiempo con un hash de antes que con uno nuevo). */
    public boolean coincide(char[] contrasena, String sal, String hashGuardado) {
        try {
            int n = iteracionesDe(hashGuardado);
            if (n == 0 || sal == null) {
                pbkdf2(contrasena, nuevaSal(), iteraciones);   // mismo trabajo, nunca coincide
                return false;
            }
            byte[] calculado = pbkdf2(contrasena, sal, n);
            String guardado = valorDe(sellar(hashGuardado));
            if (n < iteraciones) pbkdf2("relleno".toCharArray(), sal, iteraciones - n);   // tarda lo mismo que uno nuevo
            return MessageDigest.isEqual(sello(calculado).getBytes(), guardado.getBytes());
        } finally {
            Arrays.fill(contrasena, '\0');
        }
    }

    /** Si un hash guardado es de antes (o con menos iteraciones) y conviene rehacerlo al entrar. */
    public boolean necesitaActualizar(String hashGuardado) {
        int n = iteracionesDe(hashGuardado);
        return n != 0 && (n < iteraciones || !hashGuardado.startsWith(PREFIJO));
    }

    public String token() {
        byte[] t = new byte[32];
        azar.nextBytes(t);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(t);
    }

    public String id() {
        byte[] t = new byte[9];
        azar.nextBytes(t);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(t);
    }
}
