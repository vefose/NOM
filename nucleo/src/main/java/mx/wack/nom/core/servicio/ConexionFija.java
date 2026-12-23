package mx.wack.nom.core.servicio;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.IDN;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Una petición HTTP a direcciones IP ya revisadas. HttpURLConnection vuelve a buscar el nombre al conectarse, y esa segunda
 * respuesta puede ser otra; aquí se conecta justo a las que se revisaron. El certificado se comprueba contra el nombre del
 * sitio, no contra la IP. No sigue redirecciones, no usa proxy y no reutiliza conexiones.
 */
final class ConexionFija extends HttpURLConnection {
    private static final int MAX_LINEA = 16 * 1024, MAX_LINEAS = 200;
    private final InetAddress[] ips;
    private Socket socket;
    private InputStream entrada, cuerpo;
    private final List<String[]> cabeceras = new ArrayList<>();
    private boolean enviada, respondida;

    ConexionFija(URL url, InetAddress[] ips) {
        super(url);
        this.ips = ips.clone();
        this.instanceFollowRedirects = false;
    }

    private String host() {
        String h = url.getHost();
        return h.startsWith("[") ? h : IDN.toASCII(h);
    }

    @Override public void connect() throws IOException {
        if (connected) return;
        boolean tls = url.getProtocol().equalsIgnoreCase("https");
        int puerto = url.getPort() > 0 ? url.getPort() : tls ? 443 : 80;
        IOException ultimo = null;
        for (InetAddress ip : ips) {
            Socket s = new Socket(java.net.Proxy.NO_PROXY);
            try {
                s.connect(new InetSocketAddress(ip, puerto), getConnectTimeout());
                s.setSoTimeout(getReadTimeout());
                if (tls) {
                    String h = host();
                    SSLSocket ss = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, h.startsWith("[") ? h.substring(1, h.length() - 1) : h, puerto, true);
                    SSLParameters p = ss.getSSLParameters();
                    p.setEndpointIdentificationAlgorithm("HTTPS");
                    ss.setSSLParameters(p);
                    ss.startHandshake();
                    s = ss;
                }
                socket = s;
                entrada = new java.io.BufferedInputStream(s.getInputStream(), 16 * 1024);
                connected = true;
                return;
            } catch (IOException e) {
                ultimo = e;
                try { s.close(); } catch (IOException x) { /* ya estaba cerrado */ }
            }
        }
        throw ultimo != null ? ultimo : new IOException("Sin direcciones");
    }

    private OutputStream enviarCabeceras() throws IOException {
        Map<String, List<String>> pedidas = connected ? Map.of() : getRequestProperties();
        StringBuilder t = new StringBuilder();
        String ruta = url.getFile();
        t.append(method).append(' ').append(ruta.isEmpty() ? "/" : ruta.startsWith("?") ? "/" + ruta : ruta).append(" HTTP/1.1\r\n");
        t.append("Host: ").append(host()).append(url.getPort() > 0 && url.getPort() != url.getDefaultPort() ? ":" + url.getPort() : "").append("\r\n");
        for (var en : pedidas.entrySet()) for (String v : en.getValue()) t.append(en.getKey()).append(": ").append(v).append("\r\n");
        if (doOutput) t.append("Content-Length: ").append(Math.max(0, fixedContentLengthLong >= 0 ? fixedContentLengthLong : fixedContentLength)).append("\r\n");
        t.append("Accept-Encoding: identity\r\nConnection: close\r\n");
        String todo = t.toString();
        // Nada de lo anterior puede partir la petición en dos.
        if (todo.replace("\r\n", "").matches("(?s).*[\\r\\n\\x00].*") || ruta.matches("(?s).*[\\s\\x00-\\x1f].*")) throw new IOException("La dirección no es válida");
        connect();
        enviada = true;
        OutputStream o = socket.getOutputStream();
        o.write((todo + "\r\n").getBytes(StandardCharsets.UTF_8));
        o.flush();
        return o;
    }

    @Override public OutputStream getOutputStream() throws IOException {
        if (enviada) throw new IOException("La petición ya se envió");
        if (!doOutput || (fixedContentLength < 0 && fixedContentLengthLong < 0)) throw new IOException("Falta decir el tamaño");
        return new FilterOutputStream(enviarCabeceras()) {
            @Override public void write(byte[] b, int d, int n) throws IOException { out.write(b, d, n); }
            @Override public void close() throws IOException { out.flush(); }   // (la respuesta llega por la misma conexión)
        };
    }

    private String linea() throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int c;
        while ((c = entrada.read()) != '\n') {
            if (c < 0) throw new EOFException("La respuesta se cortó");
            if (o.size() >= MAX_LINEA) throw new IOException("La respuesta no es válida");
            o.write(c);
        }
        String t = new String(o.toByteArray(), StandardCharsets.ISO_8859_1);
        return t.endsWith("\r") ? t.substring(0, t.length() - 1) : t;
    }

    private void leerRespuesta() throws IOException {
        if (respondida) return;
        if (!enviada) enviarCabeceras();
        String estado;
        do {
            estado = linea();
            if (!estado.matches("HTTP/1\\.[01] [1-5][0-9]{2}( .*)?")) throw new IOException("La respuesta no es válida");
            responseCode = Integer.parseInt(estado.substring(9, 12));
            responseMessage = estado.length() > 13 ? estado.substring(13) : "";
            cabeceras.clear();
            String l;
            while (!(l = linea()).isEmpty()) {
                int i = l.indexOf(':');
                if (i <= 0 || cabeceras.size() >= MAX_LINEAS) throw new IOException("La respuesta no es válida");
                cabeceras.add(new String[] { l.substring(0, i).trim(), l.substring(i + 1).trim() });
            }
        } while (responseCode < 200);
        respondida = true;
        String te = getHeaderField("Transfer-Encoding"), cl = getHeaderField("Content-Length");
        if (method.equals("HEAD") || responseCode == 204 || responseCode == 304) cuerpo = new ByteArrayInputStream(new byte[0]);
        else if (te != null && te.toLowerCase(Locale.ROOT).endsWith("chunked")) cuerpo = new Cuerpo(-1);
        else if (te != null) throw new IOException("La respuesta no es válida");
        else if (cl != null) {
            if (!cl.matches("[0-9]{1,18}")) throw new IOException("La respuesta no es válida");
            cuerpo = new Cuerpo(Long.parseLong(cl));
        } else cuerpo = entrada;
    }

    /** El cuerpo con tamaño dicho, o en trozos (faltan < 0 al empezar). Cortado a la mitad es un error, no un final. */
    private final class Cuerpo extends InputStream {
        private final boolean trozos;
        private long faltan;
        private boolean fin, primero = true;
        Cuerpo(long n) { trozos = n < 0; faltan = Math.max(0, n); }
        @Override public int read() throws IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 255; }
        @Override public int read(byte[] b, int d, int n) throws IOException {
            if (n == 0) return 0;
            if (!fin && faltan == 0) {
                if (!trozos) fin = true;
                else {
                    if (!primero && !linea().isEmpty()) throw new IOException("La respuesta no es válida");
                    primero = false;
                    String l = linea();
                    int i = l.indexOf(';');
                    if (i >= 0) l = l.substring(0, i);
                    l = l.trim();
                    if (!l.matches("[0-9a-fA-F]{1,15}")) throw new IOException("La respuesta no es válida");
                    faltan = Long.parseLong(l, 16);
                    if (faltan == 0) fin = true;
                }
            }
            if (fin) return -1;
            int r = entrada.read(b, d, (int) Math.min(n, faltan));
            if (r < 0) throw new EOFException("La respuesta se cortó");
            faltan -= r;
            return r;
        }
    }

    @Override public int getResponseCode() throws IOException { leerRespuesta(); return responseCode; }
    @Override public InputStream getInputStream() throws IOException {
        leerRespuesta();
        if (responseCode >= 400) throw new IOException("Error " + responseCode);
        return cuerpo;
    }
    @Override public InputStream getErrorStream() { return respondida && responseCode >= 400 ? cuerpo : null; }
    @Override public String getHeaderField(String n) {
        String r = null;
        if (n != null) for (String[] c : cabeceras) if (c[0].equalsIgnoreCase(n)) r = c[1];
        return r;
    }
    @Override public String getHeaderField(int i) { return i >= 0 && i < cabeceras.size() ? cabeceras.get(i)[1] : null; }
    @Override public String getHeaderFieldKey(int i) { return i >= 0 && i < cabeceras.size() ? cabeceras.get(i)[0] : null; }
    @Override public boolean usingProxy() { return false; }
    @Override public void disconnect() {
        try { if (socket != null) socket.close(); } catch (IOException e) { /* ya estaba cerrada */ }
    }
}
