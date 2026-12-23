package mx.wack.nom.servidor.api;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import mx.wack.nom.core.crdt.Operacion;
import mx.wack.nom.core.modelo.Documento;
import mx.wack.nom.core.modelo.Permiso;
import mx.wack.nom.core.modelo.Usuario;
import mx.wack.nom.core.modelo.Version;
import mx.wack.nom.servidor.seguridad.FiltroSesion;
import mx.wack.nom.core.servicio.Difusor;
import mx.wack.nom.core.servicio.ServicioDocumentos;

@RestController
@RequestMapping("/api/documentos")
public class DocumentosApi {

    public record Lote(String cliente, List<Operacion> ops, String dispositivo, Integer epoca) { }
    /** cursor: dónde está el cursor de texto ({ a, f }: ids de caracteres), para pintarlo en los demás equipos. */
    public record Presencia(String cliente, String bloque, String modo, Map<String, Object> cursor, Boolean salir) { }
    public record Etiqueta(String etiqueta) { }
    public record Proteccion(boolean protegido, String confirmacion) { }
    public record Entrega(Long limite) { }
    public record Diapositiva(String pagina, Integer paso) { }
    public record Nombre(String nombre) { }
    public record Copia(String espacioId, String nombre, Boolean plantilla) { }
    public record Destino(String espacioId) { }
    public record Carpeta(String carpeta) { }
    public record Destacado(Boolean destacado) { }
    /** Fase 13, parte B. */
    public record Base(Map<String, Long> base, List<String> nodos, Long desde) { }
    public record NuevaRama(String nombre, List<Operacion> ops, Map<String, Long> base, List<String> nodos, List<Operacion> propios, String motivo, Long desde, Integer epoca) { }
    public record Fusion(Map<String, String> elecciones) { }
    public record AccionRama(String accion) { }
    public record ActividadExterna(List<Object> filas, String via) { }

    private final ServicioDocumentos documentos;
    private final Difusor difusor;

    public DocumentosApi(ServicioDocumentos documentos, Difusor difusor) {
        this.documentos = documentos;
        this.difusor = difusor;
    }

    @GetMapping("/{id}")
    public Map<String, Object> abrir(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.abrir(u, id);
    }

    // ---- fase 13, parte B: ramas de lo editado sin Internet

    /** ¿Alguien mas lo cambio desde la base de quien estuvo sin conexion? */
    @PostMapping("/{id}/cambios-desde")
    public Map<String, Object> cambiosDesde(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Base b) {
        return documentos.cambiosDesdeBase(u, id, b.base(), b.nodos(), b.desde() == null ? 0 : b.desde());
    }

    @PostMapping("/{id}/ramas")
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    public Documento nuevaRama(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody NuevaRama r) {
        documentos.exigirEpoca(id, r.epoca());
        return documentos.crearRama(u, id, r.nombre(), r.ops(), r.base(), r.nodos(), r.propios(), r.motivo(), r.desde() == null ? 0 : r.desde());
    }

    /** Lo que llega del telefono que comparte al sincronizar: quien escribio que alla. */
    @PostMapping("/{id}/actividad-externa")
    public Map<String, Object> actividadExterna(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody ActividadExterna a) {
        return documentos.actividadExterna(u, id, a.filas(), a.via());
    }

    @GetMapping("/{id}/ramas")
    public List<Map<String, Object>> ramas(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.ramas(u, id);
    }

    @PostMapping("/{id}/fusionar")
    public Map<String, Object> fusionar(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody(required = false) Fusion f) {
        return documentos.fusionarRama(u, id, f == null ? null : f.elecciones());
    }

    @PutMapping("/{id}/rama")
    public Documento rama(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody AccionRama a) {
        if (a == null || !"aparte".equals(a.accion())) throw mx.wack.nom.core.servicio.ErrorNom.invalido("¿Qué hacer con la rama? (aparte)", "accion");
        return documentos.apartarRama(u, id);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> eliminar(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        documentos.eliminar(u, id);
        return Map.of("ok", true);
    }

    // ---- 8.5 papelera, nombre, copia, mover, carpeta, destacado y enlace para ver

    @PostMapping("/{id}/restaurar")
    public Documento restaurarDePapelera(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.sacarDePapelera(u, id);
    }

    @DeleteMapping("/{id}/definitivo")
    public Map<String, Object> borrarParaSiempre(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        documentos.borrarParaSiempre(u, id);
        return Map.of("ok", true);
    }

    @PutMapping("/{id}/nombre")
    public Documento renombrar(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Nombre n) {
        return documentos.renombrar(u, id, n.nombre());
    }

    @PostMapping("/{id}/copia")
    public Documento copiar(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Copia c) {
        return documentos.copiar(u, id, c.espacioId(), c.nombre(), Boolean.TRUE.equals(c.plantilla()));
    }

    @PutMapping("/{id}/espacio")
    public Documento mover(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Destino d) {
        return documentos.mover(u, id, d.espacioId());
    }

    @PutMapping("/{id}/carpeta")
    public Documento carpeta(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Carpeta c) {
        return documentos.fijarCarpeta(u, id, c.carpeta());
    }

    @PutMapping("/{id}/destacado")
    public Documento destacar(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Destacado d) {
        return documentos.destacar(u, id, Boolean.TRUE.equals(d.destacado()));
    }

    @PostMapping("/{id}/enlace-ver")
    public Map<String, Object> crearEnlaceVer(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.crearEnlaceVer(u, id);
    }

    @DeleteMapping("/{id}/enlace-ver")
    public Map<String, Object> quitarEnlaceVer(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.quitarEnlaceVer(u, id);
    }

    @PostMapping("/{id}/ops")
    public Map<String, Object> ops(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id,
                                   @RequestBody Lote lote) {
        documentos.exigirEpoca(id, lote.epoca());
        return documentos.aplicar(u, id, lote.ops(), lote.cliente(), lote.dispositivo());
    }

    /** Bitacora de cambios del documento (lo mas nuevo primero). */
    @GetMapping("/{id}/actividad")
    public List<Map<String, Object>> actividad(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.actividad(u, id);
    }

    @GetMapping(value = "/{id}/eventos", produces = "text/event-stream")
    public SseEmitter eventos(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id,
                              @RequestParam(defaultValue = "") String cliente, jakarta.servlet.http.HttpServletRequest req) {
        Documento d = documentos.requerir(id);
        documentos.permiso(u, d, Permiso.LECTURA);
        CanalSse canal = new CanalSse();
        difusor.suscribir(u, (String) req.getAttribute("nom.token"), d.espacioId, id, cliente, canal);
        return canal.emisor;
    }

    @PostMapping("/{id}/presencia")
    public Map<String, Object> presencia(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id,
                                         @RequestBody Presencia p) {
        // 3.4 Al cerrar el documento, el cliente lo avisa: ahí termina su visita.
        if (Boolean.TRUE.equals(p.salir())) { documentos.salir(u, id, p.cliente()); return Map.of("ok", true); }
        documentos.permiso(u, documentos.requerir(id), Permiso.LECTURA);
        difusor.actualizarPresencia(u.id, id, p.cliente(), p.bloque(), p.modo(), p.cursor());
        return Map.of("ok", true);
    }

    @GetMapping("/{id}/versiones")
    public List<Version> versiones(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.historial(u, id);
    }

    @PostMapping("/{id}/versiones")
    public Version guardarVersion(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id,
                                  @RequestBody(required = false) Etiqueta e) {
        return documentos.guardarVersion(u, id, e == null ? null : e.etiqueta());
    }

    @GetMapping("/{id}/versiones/{numero}")
    public Map<String, Map<String, Object>> foto(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u,
                                                 @PathVariable String id, @PathVariable int numero) {
        return documentos.foto(u, id, numero);
    }

    /** 1.2 Marca "no borrar" (solo el propietario del espacio; para quitarla, escribir BORRAR). */
    @PutMapping("/{id}/proteccion")
    public Documento proteger(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Proteccion p) {
        return documentos.proteger(u, id, p.protegido(), p.confirmacion());
    }

    /** 3.2 Recibo de proceso de escritura (el propio, o el de cualquiera si eres el propietario). */
    @GetMapping("/{id}/recibo")
    public Map<String, Object> recibo(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id,
                                      @RequestParam(required = false) String usuario) {
        return documentos.recibo(u, id, usuario);
    }

    /** 3.3 Mapa de aportes. */
    @GetMapping("/{id}/aportes")
    public Map<String, Object> aportes(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.aportes(u, id);
    }

    /** 3.6 Entrega con fecha limite (limite 0 la quita). */
    @PutMapping("/{id}/entrega")
    public Map<String, Object> entrega(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Entrega e) {
        return documentos.fijarEntrega(u, id, e.limite() == null ? 0 : e.limite());
    }

    /** 5.5 Presentar en otra pantalla: codigo para el proyector y en que diapositiva va. */
    @PostMapping("/{id}/proyeccion")
    public Map<String, Object> iniciarProyeccion(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        return documentos.iniciarProyeccion(u, id);
    }

    @PutMapping("/{id}/proyeccion")
    public Map<String, Object> moverProyeccion(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Diapositiva d) {
        return documentos.moverProyeccion(u, id, d.pagina(), d.paso() == null ? 0 : d.paso());
    }

    /** 8.3 Puntero láser y pluma en la pantalla del proyector. */
    @PutMapping("/{id}/proyeccion/marcas")
    public Map<String, Object> marcarProyeccion(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id, @RequestBody Map<String, Object> marcas) {
        return documentos.marcarProyeccion(u, id, marcas);
    }

    @DeleteMapping("/{id}/proyeccion")
    public Map<String, Object> terminarProyeccion(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id) {
        documentos.terminarProyeccion(u, id);
        return Map.of("ok", true);
    }

    @PostMapping("/{id}/versiones/{numero}/restaurar")
    public Version restaurar(@RequestAttribute(FiltroSesion.ATRIBUTO) Usuario u, @PathVariable String id,
                             @PathVariable int numero) {
        return documentos.restaurar(u, id, numero);
    }
}
