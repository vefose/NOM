package mx.wack.nom.core.servicio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/** La conexión va a la IP revisada, sin volver a buscar el nombre, y no se cree una respuesta cortada. */
class ConexionFijaTest {

    private final AtomicReference<String> pedido = new AtomicReference<>("");

    /** Un sitio que contesta lo que se le diga y guarda lo que le pidieron. */
    private ConexionFija sitio(String respuesta, String ruta) throws Exception {
        ServerSocket s = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Thread h = new Thread(() -> {
            try (s; Socket c = s.accept()) {
                c.setSoTimeout(1500);
                byte[] b = new byte[8192];
                StringBuilder t = new StringBuilder();
                int n;
                while ((n = c.getInputStream().read(b)) > 0) {
                    t.append(new String(b, 0, n, StandardCharsets.UTF_8));
                    int i = t.indexOf("\r\n\r\n");
                    if (i >= 0 && (!t.toString().startsWith("PUT") || t.length() >= i + 4 + 5)) break;
                }
                pedido.set(t.toString());
                c.getOutputStream().write(respuesta.getBytes(StandardCharsets.ISO_8859_1));
            } catch (IOException e) { /* la prueba lo nota */ }
        });
        h.setDaemon(true);
        h.start();
        // Este nombre no existe: si la conexión lo buscara, fallaría.
        ConexionFija c = new ConexionFija(new URL("http://sitio-que-no-existe.invalid:" + s.getLocalPort() + ruta), new InetAddress[] { InetAddress.getLoopbackAddress() });
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        return c;
    }

    @Test
    void vaALaIpRevisadaConElNombreDelSitio() throws Exception {
        ConexionFija c = sitio("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 4\r\n\r\nholaX", "/a?b=1");
        c.setRequestProperty("Accept", "text/plain");
        assertEquals(200, c.getResponseCode());
        assertArrayEquals("hola".getBytes(), c.getInputStream().readAllBytes());
        assertEquals("text/plain", c.getContentType());
        assertEquals(4, c.getContentLengthLong());
        assertTrue(pedido.get().startsWith("GET /a?b=1 HTTP/1.1\r\nHost: sitio-que-no-existe.invalid:"), pedido.get());
        assertTrue(pedido.get().contains("\r\nAccept: text/plain\r\n"));
    }

    @Test
    void enTrozosYHastaElFinal() throws Exception {
        assertEquals("hola mundo", new String(sitio("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhola \r\n5;x=1\r\nmundo\r\n0\r\n\r\n", "/").getInputStream().readAllBytes()));
        assertEquals("todo", new String(sitio("HTTP/1.0 200 OK\r\n\r\ntodo", "/").getInputStream().readAllBytes()));
    }

    @Test
    void mandaCuerpoYLeeErrores() throws Exception {
        ConexionFija c = sitio("HTTP/1.1 409 Conflict\r\nContent-Length: 2\r\n\r\nno", "/x");
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(5);
        try (OutputStream o = c.getOutputStream()) { o.write("cinco".getBytes()); }
        assertEquals(409, c.getResponseCode());
        assertEquals("no", new String(c.getErrorStream().readAllBytes()));
        assertTrue(pedido.get().contains("\r\nContent-Length: 5\r\n") && pedido.get().endsWith("\r\n\r\ncinco"), pedido.get());
    }

    @Test
    void noSigueRedirecciones() throws Exception {
        ConexionFija c = sitio("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1/\r\nContent-Length: 0\r\n\r\n", "/");
        assertEquals(302, c.getResponseCode());
        assertEquals("http://127.0.0.1/", c.getHeaderField("location"));
    }

    @Test
    void rechazaLoCortadoYLoQueNoEsHttp() throws Exception {
        for (String r : new String[] { "HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\ncorto", "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n9\r\ncorto", "hola\r\n\r\n", "HTTP/1.1 200 OK\r\nContent-Length: -1\r\n\r\n", "" })
            assertThrows(IOException.class, () -> sitio(r, "/").getInputStream().readAllBytes(), r);
    }
}
