package mx.wack.nom.core.servicio;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import mx.wack.nom.core.crdt.Operacion;
import mx.wack.nom.core.modelo.Espacio;

/** Lo que el servidor acepta en un espacio cifrado de extremo a extremo, con lo que escribe e2e.js de verdad. */
class EspacioCifradoTest {

    private static Espacio cifrado() { Espacio e = new Espacio(); e.e2e = true; e.epoca = 3; return e; }
    private static Operacion campos(Map<String, Object> c) { return new Operacion("a", "b1", c, 1, "n"); }
    private static Operacion seq(Map<String, Object> s) { return new Operacion("a", "b1", Map.of(), 1, "n", s, null); }
    private static void no(Operacion op) { assertThrows(ErrorNom.class, () -> ServicioDocumentos.exigirCifradas(cifrado(), List.of(op))); }
    private static void si(Operacion op) { assertDoesNotThrow(() -> ServicioDocumentos.exigirCifradas(cifrado(), List.of(op))); }

    @Test @SuppressWarnings("unchecked")
    void aceptaLoQueEscribeLaPagina() throws Exception {
        Map<?, ?> m = Muestra.leer();
        assertTrue(ServicioEspacios.envueltaValida((String) m.get("envuelta")));
        assertTrue(ServicioEspacios.valorCifrado((String) m.get("nombre"), 600));
        assertTrue(ServicioCuentas.publicaValida((String) m.get("publica")));
        si(seq((Map<String, Object>) ((Map<?, ?>) m.get("op")).get("s")));
        for (String t : new String[] { null, "", "{}", "x".repeat(3000), m.get("envuelta") + "x" }) assertFalse(ServicioEspacios.envueltaValida(t));
    }

    @Test
    void nadaEnClaro() {
        si(campos(Map.of("tipo", "texto", "x", 3, "dueno:p1", "u", "texto", "e2e:abc")));
        no(campos(Map.of("texto", "hola")));
        no(campos(Map.of("datos", List.of("hola"))));
        no(seq(Map.of("k", "i", "x", "hola")));
        no(seq(Map.of("k", "i", "x", "hola", "cx", 0)));
        no(seq(Map.of("k", "i", "e", Map.of("tipo", "imagen"))));
        no(seq(Map.of("k", "f", "a", Map.of("enlace", "https://x.mx"), "r", List.of())));
        si(seq(Map.of("k", "f", "a", Map.of("negrita", false, "dueno", "u", "color", "e2a:abc"), "r", List.of())));
        si(seq(Map.of("k", "v", "v", false, "r", List.of())));
        assertDoesNotThrow(() -> ServicioDocumentos.exigirCifradas(new Espacio(), List.of(campos(Map.of("texto", "hola")))));
    }

    @Test
    void soloConLaLlaveDeAhora() {
        assertDoesNotThrow(() -> ServicioEspacios.exigirEpoca(cifrado(), 3));
        assertDoesNotThrow(() -> ServicioEspacios.exigirEpoca(new Espacio(), null));
        for (Object v : new Object[] { null, 2, 4, "3" }) {
            ErrorNom e = assertThrows(ErrorNom.class, () -> ServicioEspacios.exigirEpoca(cifrado(), v));
            assertEquals(ErrorNom.CONFLICTO, e.estado);
            assertEquals(Map.of("epoca", 3), e.extra);
        }
    }
}
