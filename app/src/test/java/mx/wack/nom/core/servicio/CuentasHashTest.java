package mx.wack.nom.core.servicio;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.junit.jupiter.api.Test;

import mx.wack.nom.core.almacen.RepositorioUsuarios;
import mx.wack.nom.core.modelo.Sesion;
import mx.wack.nom.core.modelo.Usuario;

/** Una cuenta con el hash de antes entra igual y queda con el formato nuevo. */
class CuentasHashTest {

    static final class Memoria implements RepositorioUsuarios {
        final Map<String, Usuario> porId = new HashMap<>();
        final Map<String, Sesion> sesiones = new HashMap<>();
        public Optional<Usuario> porId(String id) { return Optional.ofNullable(porId.get(id)); }
        public Optional<Usuario> porNombre(String n) { return porId.values().stream().filter(u -> u.nombre.equalsIgnoreCase(n)).findFirst(); }
        public List<Usuario> todos() { return new ArrayList<>(porId.values()); }
        public void guardar(Usuario u) { porId.put(u.id, u); }
        public void borrar(String id) { porId.remove(id); }
        public Optional<Sesion> sesion(String t) { return Optional.ofNullable(sesiones.get(t)); }
        public void guardarSesion(Sesion s) { sesiones.put(s.token, s); }
        public void borrarSesion(String t) { sesiones.remove(t); }
        public void borrarSesionesDe(String id) { sesiones.values().removeIf(s -> id.equals(s.usuarioId)); }
    }

    private static final String A2 = "a2." + "x".repeat(43), B2 = "a2." + "y".repeat(43), R2 = "r2." + "z".repeat(43), S2 = "r2." + "w".repeat(43);
    private static String pbkdf2(String c, Usuario u, int vueltas) throws Exception {
        return Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(c.toCharArray(), Base64.getDecoder().decode(u.sal), vueltas, 256)).getEncoded());
    }

    /** Una cuenta de antes entra con la prueba, pasa a la forma nueva y ya no acepta la de antes. */
    @Test
    void pasaALaFormaEnQueLaContrasenaNoSaleDelEquipo() throws Exception {
        Memoria repo = new Memoria();
        ServicioCuentas cuentas = new ServicioCuentas(repo, new Cifrado(130_000), 50, 15, 24);
        Usuario u = cuentas.registrar("maestra", "contraseña segura", "WACK");
        String h = pbkdf2("contraseña segura", u, 130_000);
        u.hashContrasena = "pbkdf2$130000$" + h;   // como lo guardaba la versión anterior
        assertTrue(cuentas.sellarHashes() == 1 && cuentas.sellarHashes() == 0);
        assertFalse(u.hashContrasena.contains(h), "lo guardado no es la prueba");

        Map<String, Object> como = cuentas.comoEntra("maestra", "1.2.3.4");
        assertTrue(como.get("v").equals(1) && como.get("sal").equals(u.sal) && como.get("vueltas").equals(130_000));
        assertTrue(cuentas.comoEntra("nadie", "1.2.3.4").equals(Map.of("v", 2)));

        String guardado = u.hashContrasena.substring(u.hashContrasena.lastIndexOf('$') + 1);
        assertThrows(ErrorNom.class, () -> cuentas.iniciarSesion("maestra", null, guardado, null), "lo que hay en la base no sirve para entrar");
        Sesion s = cuentas.iniciarSesion("maestra", null, h, null);
        assertNotNull(s);
        assertTrue(cuentas.cambiarContrasena(u, null, h, A2, null, true, null) == null, "la misma contraseña: no se cierran las sesiones");
        assertTrue(cuentas.sesionVigente(s.token));
        assertTrue(cuentas.comoEntra("maestra", null).equals(Map.of("v", 2)));
        assertNotNull(cuentas.iniciarSesion("maestra", A2));
        assertThrows(ErrorNom.class, () -> cuentas.iniciarSesion("maestra", null, h, null));
        assertThrows(ErrorNom.class, () -> cuentas.iniciarSesion("maestra", "contraseña segura"));
        assertThrows(ErrorNom.class, () -> cuentas.cambiarContrasena(u, A2, "otra contraseña", null), "no regresa a la forma de antes");
        assertNotNull(cuentas.cambiarContrasena(u, A2, B2, null));
        assertFalse(cuentas.sesionVigente(s.token));
    }

    @Test
    void lasLlavesYElCodigoPidenLaContrasena() throws Exception {
        Memoria repo = new Memoria();
        ServicioCuentas cuentas = new ServicioCuentas(repo, new Cifrado(130_000), 50, 15, 24);
        Map<?, ?> m = Muestra.leer();
        String pub = (String) m.get("publica"), priv = (String) m.get("privada");
        Usuario u = cuentas.registrar("maestra", A2, "WACK");
        assertTrue(cuentas.codigoAlRegistrar(u, R2) == null && u.recuperacion2);
        cuentas.guardarLlaves(u, null, new ServicioCuentas.Llaves(pub, priv, priv), null);   // la primera vez no hace falta
        ServicioCuentas.Llaves otra = new ServicioCuentas.Llaves(pub.replaceFirst("\"ec\":\"..", "\"ec\":\"zz"), priv, null);
        assertThrows(ErrorNom.class, () -> cuentas.guardarLlaves(u, null, otra, null));
        assertThrows(ErrorNom.class, () -> cuentas.guardarLlaves(u, B2, otra, null));
        assertTrue(pub.equals(repo.porId(u.id).get().llavePublica));
        cuentas.guardarLlaves(u, A2, otra, null);
        assertTrue(repo.porId(u.id).get().llavePrivadaRecuperacion == null, "la envuelta con el código era de la identidad anterior");
        for (String mala : new String[] { "{}", pub + " ", "{\"kty\":\"EC\"}", pub.replace("\"v\":2", "\"v\":1") })
            assertThrows(ErrorNom.class, () -> cuentas.guardarLlaves(u, A2, new ServicioCuentas.Llaves(mala, priv, null), null));

        assertThrows(ErrorNom.class, () -> cuentas.cambiarCodigo(u, B2, null, S2, null, null));
        assertThrows(ErrorNom.class, () -> cuentas.abrirRecuperacion("maestra", S2, null));
        assertTrue(cuentas.cambiarCodigo(u, A2, null, S2, new ServicioCuentas.Llaves(null, null, priv), null) == null);
        assertThrows(ErrorNom.class, () -> cuentas.abrirRecuperacion("maestra", R2, null));
        assertTrue(priv.equals(cuentas.abrirRecuperacion("maestra", S2, null).get("privadaRecuperacion")));

        Sesion s = cuentas.iniciarSesion("maestra", A2);
        assertTrue(cuentas.recuperar("maestra", S2, B2, R2, new ServicioCuentas.Llaves(pub, priv, priv), null) == null);
        assertFalse(cuentas.sesionVigente(s.token));
        assertNotNull(cuentas.iniciarSesion("maestra", B2));
        assertThrows(ErrorNom.class, () -> cuentas.recuperar("maestra", S2, A2), "el código ya se usó");
        String texto = cuentas.recuperar("maestra", R2, A2);
        assertTrue(texto.matches("([A-Z0-9]{4}-){3}[A-Z0-9]{4}"), "sin código del equipo, lo hace el servidor");
        assertTrue(repo.porId(u.id).get().llavePrivadaContrasena == null, "lo envuelto con la contraseña anterior no se queda");
    }

    @Test
    void laCuentaViejaEntraYSeActualiza() throws Exception {
        Memoria repo = new Memoria();
        Cifrado cifrado = new Cifrado(130_000);
        ServicioCuentas cuentas = new ServicioCuentas(repo, cifrado, 5, 15, 24);
        Usuario u = cuentas.registrar("maestra", "contraseña segura", "WACK");
        // Como lo dejaba la versión anterior: base64 de 120 000 iteraciones, sin prefijo.
        PBEKeySpec spec = new PBEKeySpec("contraseña segura".toCharArray(), Base64.getDecoder().decode(u.sal), 120_000, 256);
        u.hashContrasena = Base64.getEncoder().encodeToString(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded());
        repo.guardar(u);
        String antes = u.hashContrasena;

        assertThrows(ErrorNom.class, () -> cuentas.iniciarSesion("maestra", "otra contraseña"));
        assertTrue(cifrado.necesitaActualizar(repo.porNombre("maestra").get().hashContrasena), "un fallo no la cambia");

        assertNotNull(cuentas.iniciarSesion("maestra", "contraseña segura"));
        Usuario hoy = repo.porNombre("maestra").get();
        assertNotEquals(antes, hoy.hashContrasena);
        assertTrue(hoy.hashContrasena.startsWith("pbkdf2s$130000$"), hoy.hashContrasena);
        assertFalse(cifrado.necesitaActualizar(hoy.hashContrasena));
        assertNotNull(cuentas.iniciarSesion("maestra", "contraseña segura"), "entra con el formato nuevo");
        assertThrows(ErrorNom.class, () -> cuentas.iniciarSesion("maestra", "contraseña insegura"));
    }
}
