package mx.wack.nom.core.servicio;

import java.io.InputStream;
import java.util.Map;

import tools.jackson.databind.ObjectMapper;

/** Lo que escribe e2e.js de verdad (lo genera e2e-llaves.test.js con NOM_MUESTRA): el servidor tiene que aceptarlo tal cual. */
final class Muestra {
    private Muestra() { }

    static Map<?, ?> leer() throws Exception {
        try (InputStream e = Muestra.class.getResourceAsStream("/e2e-muestra.json")) { return new ObjectMapper().readValue(e, Map.class); }
    }
}
