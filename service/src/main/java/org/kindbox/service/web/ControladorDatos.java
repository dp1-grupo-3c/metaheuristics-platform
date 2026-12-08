package org.kindbox.service.web;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.stream.Stream;
import jakarta.servlet.http.HttpServletResponse;
import org.kindbox.core.io.RepositorioDatos;
import org.kindbox.service.dto.SolicitudBloqueo;
import org.kindbox.service.dto.VistaRegistroBloqueo;
import org.kindbox.service.error.ConflictoDeEstado;
import org.kindbox.service.error.ErrorDeDatos;
import org.kindbox.service.error.RecursoNoEncontrado;
import org.kindbox.service.error.SolicitudInvalida;
import org.kindbox.service.operacion.CoordinadorEjecucion;
import org.kindbox.service.operacion.ServicioOperacion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

// Carga de los archivos de datos al directorio configurado, sin pasar por un escenario.
@RestController
@RequestMapping("/api/datos")
public class ControladorDatos {

    private static final Logger LOG = LoggerFactory.getLogger(ControladorDatos.class);

    private final RepositorioDatos repositorio;
    private final CoordinadorEjecucion coordinador;
    // Null en las pruebas que no levantan la operacion diaria.
    private final ServicioOperacion operacion;

    public ControladorDatos(RepositorioDatos repositorio, CoordinadorEjecucion coordinador) {
        this(repositorio, coordinador, null);
    }

    @Autowired
    public ControladorDatos(RepositorioDatos repositorio, CoordinadorEjecucion coordinador,
                            ServicioOperacion operacion) {
        this.repositorio = repositorio;
        this.coordinador = coordinador;
        this.operacion = operacion;
    }

    @GetMapping
    public RepositorioDatos.Inventario inventario() {
        try {
            return repositorio.inventario();
        } catch (IOException e) {
            throw new ErrorDeDatos("No se pudo listar el directorio de datos " + repositorio.raiz(), e);
        }
    }

    /**
     * Una simulacion lee sus datos al arrancar, de modo que con una en curso se rechaza el
     * cambio. La operacion diaria si lo admite: ver {@link #aplicarEnOperacion()}.
     */
    private void exigirSinSimulacion(String que) {
        String activa = coordinador.ejecucionActiva();
        if (activa != null && !coordinador.operacionEnCurso()) {
            throw new ConflictoDeEstado("Hay una ejecucion activa de " + activa
                    + "; " + que + " solo se puede cargar sin simulaciones en curso");
        }
    }

    /**
     * Tras guardar, la operacion en curso relee bloqueos y mantenimiento, que rigen de
     * inmediato. La flota y las ventas no cambian la operacion: rigen desde la proxima.
     */
    private void aplicarEnOperacion() {
        if (operacion != null && coordinador.operacionEnCurso() && operacion.recargarEntorno()) {
            LOG.info("Bloqueos y mantenimiento recargados en la operacion diaria en curso");
        }
    }

    @PostMapping("/flota")
    public RepositorioDatos.ArchivoGuardado flota(@RequestParam("archivo") MultipartFile archivo) {
        exigirSinSimulacion("la flota");
        return guardar(archivo, "flota.txt", repositorio::guardarFlota);
    }

    @PostMapping("/ventas")
    public RepositorioDatos.ArchivoGuardado ventas(@RequestParam("archivo") MultipartFile archivo,
                                                   @RequestParam(name = "mes", required = false) String mes) {
        exigirSinSimulacion("un archivo de ventas");
        YearMonth periodo = mes == null || mes.isBlank() ? null : mes(mes);
        return guardar(archivo, "ventas.txt", origen -> repositorio.guardarVentas(periodo, origen));
    }

    // Contenido de un archivo del inventario, por la ruta que lista GET /api/datos.
    @GetMapping("/archivo")
    public void archivo(@RequestParam("ruta") String ruta, HttpServletResponse respuesta) throws IOException {
        byte[] contenido = editarBloqueos(() -> repositorio.contenido(ruta));
        respuesta.setContentType("text/plain;charset=UTF-8");
        respuesta.setHeader("Content-Disposition", "inline; filename=\"" + Path.of(ruta).getFileName() + "\"");
        respuesta.getOutputStream().write(contenido);
    }

    @PutMapping("/archivo")
    public RepositorioDatos.ArchivoGuardado reemplazar(@RequestParam("ruta") String ruta,
                                                       @RequestParam("archivo") MultipartFile archivo) {
        exigirSinSimulacion("un archivo de datos");
        return guardar(archivo, Path.of(ruta).getFileName().toString(), origen -> repositorio.reemplazar(ruta, origen));
    }

    @DeleteMapping("/archivo")
    public void eliminar(@RequestParam("ruta") String ruta) {
        exigirSinSimulacion("un archivo de datos");
        editarBloqueos(() -> {
            repositorio.eliminar(ruta);
            return null;
        });
        LOG.info("Archivo de datos {} borrado", ruta);
        aplicarEnOperacion();
    }

    @PostMapping("/bloqueos")
    public RepositorioDatos.ArchivoGuardado bloqueos(@RequestParam("archivo") MultipartFile archivo,
                                                     @RequestParam(name = "mes", required = false) String mes) {
        exigirSinSimulacion("un archivo de bloqueos");
        YearMonth periodo = mes == null || mes.isBlank() ? null : mes(mes);
        return guardar(archivo, "bloqueos.txt", origen -> repositorio.guardarBloqueos(periodo, origen));
    }

    // Se agrega al archivo del mes; rige desde la siguiente corrida o, en la operacion diaria, de inmediato.
    @PostMapping("/bloqueos/manual")
    public List<RepositorioDatos.ArchivoGuardado> bloqueoManual(@RequestBody SolicitudBloqueo solicitud) {
        exigirSinSimulacion("un bloqueo");
        int[] coordenadas = coordenadas(solicitud);
        List<RepositorioDatos.ArchivoGuardado> guardados = editarBloqueos(
                () -> repositorio.agregarBloqueo(coordenadas, solicitud.inicio(), solicitud.fin()));
        LOG.info("Bloqueo manual de {} a {} agregado a {}", solicitud.inicio(), solicitud.fin(), guardados);
        aplicarEnOperacion();
        return guardados;
    }

    // Bloqueos guardados del mes, con la linea que usan PUT y DELETE.
    @GetMapping("/bloqueos/registros")
    public List<VistaRegistroBloqueo> registrosBloqueo(@RequestParam("mes") String mes) {
        YearMonth periodo = mes(mes);
        return editarBloqueos(() -> repositorio.registrosBloqueo(periodo)).stream()
                .map(VistaRegistroBloqueo::de).toList();
    }

    // Cambia el bloqueo de esa linea; registro, si llega, debe coincidir con el listado.
    @PutMapping("/bloqueos/registros/{mes}/{linea}")
    public List<RepositorioDatos.ArchivoGuardado> reemplazarBloqueo(@PathVariable("mes") String mes,
                                                                    @PathVariable("linea") int linea,
                                                                    @RequestParam(name = "registro", required = false) String registro,
                                                                    @RequestBody SolicitudBloqueo solicitud) {
        exigirSinSimulacion("un bloqueo");
        YearMonth periodo = mes(mes);
        int[] coordenadas = coordenadas(solicitud);
        List<RepositorioDatos.ArchivoGuardado> guardados = editarBloqueos(() -> repositorio.reemplazarBloqueo(
                periodo, linea, registro, coordenadas, solicitud.inicio(), solicitud.fin()));
        LOG.info("Bloqueo de la linea {} de {} reemplazado; archivos {}", linea, periodo, guardados);
        aplicarEnOperacion();
        return guardados;
    }

    @DeleteMapping("/bloqueos/registros/{mes}/{linea}")
    public RepositorioDatos.ArchivoGuardado quitarBloqueo(@PathVariable("mes") String mes,
                                                          @PathVariable("linea") int linea,
                                                          @RequestParam(name = "registro", required = false) String registro) {
        exigirSinSimulacion("un bloqueo");
        YearMonth periodo = mes(mes);
        RepositorioDatos.ArchivoGuardado guardado = editarBloqueos(() -> repositorio.quitarBloqueo(periodo, linea, registro));
        LOG.info("Bloqueo de la linea {} de {} borrado; quedan {}", linea, periodo, guardado.registros());
        aplicarEnOperacion();
        return guardado;
    }

    // Tambien traduce los errores de ver, reemplazar y borrar archivos.
    private interface EdicionBloqueos<T> {
        T aplicar() throws IOException;
    }

    // Traduce los errores del repositorio a respuestas HTTP.
    private <T> T editarBloqueos(EdicionBloqueos<T> edicion) {
        try {
            return edicion.aplicar();
        } catch (NoSuchElementException e) {
            throw new RecursoNoEncontrado(e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new SolicitudInvalida(e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ConflictoDeEstado(e.getMessage());
        } catch (IOException e) {
            throw new ErrorDeDatos("No se pudo acceder al directorio de datos " + repositorio.raiz(), e);
        }
    }

    private static int[] coordenadas(SolicitudBloqueo solicitud) {
        if (solicitud == null || solicitud.nodos() == null || solicitud.nodos().size() < 2) {
            throw new SolicitudInvalida("Un bloqueo necesita al menos dos nodos");
        }
        if (solicitud.inicio() == null || solicitud.fin() == null) {
            throw new SolicitudInvalida("Faltan el inicio y el fin del bloqueo");
        }
        if (solicitud.inicio().getSecond() != 0 || solicitud.inicio().getNano() != 0
                || solicitud.fin().getSecond() != 0 || solicitud.fin().getNano() != 0) {
            throw new SolicitudInvalida("El inicio y el fin se indican hasta el minuto, sin segundos");
        }
        int[] coordenadas = new int[solicitud.nodos().size() * 2];
        for (int i = 0; i < solicitud.nodos().size(); i++) {
            SolicitudBloqueo.Nodo nodo = solicitud.nodos().get(i);
            if (nodo == null || nodo.x() == null || nodo.y() == null) {
                throw new SolicitudInvalida("Al nodo " + (i + 1) + " le falta una coordenada");
            }
            coordenadas[2 * i] = nodo.x();
            coordenadas[2 * i + 1] = nodo.y();
        }
        return coordenadas;
    }

    @PostMapping("/mantenimiento")
    public RepositorioDatos.ArchivoGuardado mantenimiento(@RequestParam("archivo") MultipartFile archivo) {
        exigirSinSimulacion("el mantenimiento");
        return guardar(archivo, "mantenimiento.txt",
                origen -> repositorio.guardarMantenimiento(origen.getFileName().toString(), origen));
    }

    private interface Guardado {
        RepositorioDatos.ArchivoGuardado en(Path origen) throws IOException;
    }

    // El archivo recibido se deja con su nombre original para que los errores lo citen.
    private RepositorioDatos.ArchivoGuardado guardar(MultipartFile archivo, String nombrePorDefecto, Guardado guardado) {
        if (archivo == null || archivo.isEmpty()) {
            throw new SolicitudInvalida("No llego ningun archivo en la parte 'archivo'");
        }
        Path directorio = null;
        try {
            directorio = Files.createTempDirectory("kindbox-carga-");
            Path origen = directorio.resolve(nombreLocal(archivo.getOriginalFilename(), nombrePorDefecto));
            try (InputStream entrada = archivo.getInputStream()) {
                Files.copy(entrada, origen);
            }
            RepositorioDatos.ArchivoGuardado resultado = guardado.en(origen);
            LOG.info("Archivo de datos {} guardado con {} registros", resultado.ruta(), resultado.registros());
            aplicarEnOperacion();
            return resultado;
        } catch (NoSuchElementException e) {
            throw new RecursoNoEncontrado(e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new SolicitudInvalida(e.getMessage(), e);
        } catch (IllegalStateException e) {
            throw new ConflictoDeEstado(e.getMessage());
        } catch (IOException e) {
            throw new ErrorDeDatos("No se pudo guardar el archivo en el directorio de datos "
                    + repositorio.raiz(), e);
        } finally {
            borrar(directorio);
        }
    }

    // Solo el ultimo segmento del nombre: algunos navegadores envian la ruta completa.
    private static String nombreLocal(String original, String porDefecto) {
        if (original == null) {
            return porDefecto;
        }
        String nombre = original.substring(Math.max(original.lastIndexOf('/'), original.lastIndexOf('\\')) + 1).trim();
        return nombre.isEmpty() || nombre.equals(".") || nombre.equals("..") ? porDefecto : nombre;
    }

    private static YearMonth mes(String texto) {
        try {
            return YearMonth.parse(texto.trim());
        } catch (DateTimeParseException e) {
            throw new SolicitudInvalida("El mes \"" + texto + "\" no sigue el formato AAAA-MM, por ejemplo 2026-01", e);
        }
    }

    private static void borrar(Path directorio) {
        if (directorio == null) {
            return;
        }
        try (Stream<Path> flujo = Files.walk(directorio)) {
            flujo.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            LOG.warn("No se pudo borrar el temporal {}: {}", directorio, e.getMessage());
        }
    }
}
