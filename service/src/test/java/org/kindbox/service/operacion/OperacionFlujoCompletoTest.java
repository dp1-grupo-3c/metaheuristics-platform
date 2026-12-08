package org.kindbox.service.operacion;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kindbox.core.configuracion.ParametrosMundo;
import org.kindbox.core.io.RepositorioDatos;
import org.kindbox.core.modelo.Ciudad;
import org.kindbox.core.modelo.ParametrosOperacion;
import org.kindbox.core.modelo.TipoAveria;
import org.kindbox.service.configuracion.ServicioParametrosMundo;
import org.kindbox.service.simulacion.RegistroAlgoritmos;
import org.kindbox.service.web.ControladorDatos;
import org.kindbox.service.web.ControladorMundo;
import org.kindbox.service.web.ControladorOperacion;
import org.kindbox.service.web.ControladorParametros;
import org.kindbox.service.web.ManejadorDeErrores;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Recorrido de punta a punta de la operacion diaria por HTTP, como lo hace la web: pedidos,
 * averias y cada seccion de la configuracion con la operacion en curso, comprobando en la
 * vista de la operacion (la que dibujan el mapa y los paneles) que el cambio se refleja.
 */
class OperacionFlujoCompletoTest {
    // 12:00 en Lima.
    static final Instant AHORA = Instant.parse("2026-10-28T17:00:00Z");

    @TempDir Path raiz;
    ServicioOperacion servicio;
    CoordinadorEjecucion coordinador;
    MockMvc mvc;
    ObjectMapper json;
    String id;

    @BeforeEach void preparar() throws Exception {
        Files.writeString(raiz.resolve("flota.txt"), "TA01\nTA02\n");
        RepositorioDatos repositorio = new RepositorioDatos(raiz);
        coordinador = new CoordinadorEjecucion();
        servicio = new ServicioOperacion(repositorio, new RegistroAlgoritmos(), coordinador,
                Clock.fixed(AHORA, ZoneOffset.UTC), false);
        json = Jackson2ObjectMapperBuilder.json().build();
        var mundo = new ServicioParametrosMundo(raiz.resolve("mundo.json"), new ObjectMapper());
        mvc = MockMvcBuilders.standaloneSetup(new ControladorOperacion(servicio),
                        new ControladorDatos(repositorio, coordinador, servicio),
                        new ControladorMundo(mundo, coordinador),
                        new ControladorParametros(new ParametrosOperacion(), repositorio, coordinador))
                .setControllerAdvice(new ManejadorDeErrores())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
        var respuesta = mvc.perform(post("/api/operaciones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"presupuestoPlanificacionMs\":50}"))
                .andExpect(status().isCreated()).andReturn();
        id = json.readTree(respuesta.getResponse().getContentAsString()).path("contextoId").asText();
    }

    // Mapa, almacenes y atributos de averia son globales: ninguna otra prueba debe verlos cambiados.
    @AfterEach void cerrar() {
        servicio.close();
        ParametrosMundo.delEnunciado().aplicarAlNucleo();
        TipoAveria.restablecerAtributos();
    }

    JsonNode vista() throws Exception {
        servicio.actualizar();
        return json.readTree(mvc.perform(get("/api/operaciones/{id}", id)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    JsonNode unidad(JsonNode vista, String codigo) {
        for (JsonNode u : vista.path("instantanea").path("unidades")) {
            if (u.path("codigo").asText().equals(codigo)) return u;
        }
        return fail("No esta la unidad " + codigo);
    }

    @Test void registrarPedidoLoMuestraEnLaVistaYEnElListado() throws Exception {
        mvc.perform(post("/api/operaciones/{id}/pedidos", id).contentType(MediaType.APPLICATION_JSON).content("""
                {"solicitudId":"p1","codigoCliente":"c1","nombreCliente":"Ana","telefonoCliente":"999",
                 "direccion":"Calle Uno","x":28,"y":14,"cantidad":2,"prioridad":"NORMAL"}"""))
                .andExpect(status().isAccepted());
        JsonNode v = vista();
        assertEquals(1, v.path("pedidos").size());
        assertEquals("Ana", v.path("pedidos").get(0).path("nombreCliente").asText());
        mvc.perform(get("/api/operaciones/{id}/comandos/p1", id)).andExpect(jsonPath("$.estado").value("APLICADO"));
        mvc.perform(get("/api/operaciones/{id}/pedidos", id).param("soloActivos", "true"))
                .andExpect(jsonPath("$.totalPedidos").value(1));
    }

    @Test void registrarAveriaDeshabilitaLaUnidadConLosAtributosVigentes() throws Exception {
        // La configuracion de averias cambia en caliente y rige para la siguiente averia.
        mvc.perform(put("/api/parametros/averias").contentType(MediaType.APPLICATION_JSON)
                .content("{\"tipo\":1,\"minutosEnElLugar\":90}")).andExpect(status().isOk());
        mvc.perform(post("/api/operaciones/{id}/averias", id).contentType(MediaType.APPLICATION_JSON)
                .content("{\"solicitudId\":\"a1\",\"placa\":\"TA01\",\"tipo\":1}")).andExpect(status().isAccepted());
        assertEquals("AVERIADA", unidad(vista(), "TA01").path("estado").asText());
        var incidente = servicio.detalle(id).incidentes().getFirst();
        assertEquals(Duration.ofMinutes(90), Duration.between(incidente.inicio(), incidente.reincorporacion()));
    }

    @Test void semaforoYVelocidadLleganALaOperacion() throws Exception {
        mvc.perform(put("/api/operaciones/{id}/parametros", id).contentType(MediaType.APPLICATION_JSON).content("""
                {"solicitudId":"s1","ambar":300,"verde":600,"ocupacionAmbar":40,"ocupacionRojo":90,
                 "velocidades":{"MOTO":30}}""")).andExpect(status().isAccepted());
        JsonNode p = vista().path("parametros");
        assertEquals(300, p.path("umbralSemaforoAmbar").asInt());
        assertEquals(600, p.path("umbralSemaforoVerde").asInt());
        assertEquals(40, p.path("umbralOcupacionAmbar").asInt());
        assertEquals(90, p.path("umbralOcupacionRojo").asInt());
        mvc.perform(get("/api/operaciones/{id}/comandos/s1", id)).andExpect(jsonPath("$.estado").value("APLICADO"));
    }

    @Test void unBloqueoManualRigeDeInmediatoEnLaOperacion() throws Exception {
        assertEquals(0, vista().path("instantanea").path("bloqueosVigentes").size());
        mvc.perform(post("/api/datos/bloqueos/manual").contentType(MediaType.APPLICATION_JSON).content("""
                {"nodos":[{"x":12,"y":20},{"x":15,"y":20}],"inicio":"2026-10-28T11:00","fin":"2026-10-28T20:00"}"""))
                .andExpect(status().isOk());
        JsonNode bloqueos = vista().path("instantanea").path("bloqueosVigentes");
        assertEquals(1, bloqueos.size());
        // Quitarlo tambien rige de inmediato.
        mvc.perform(delete("/api/datos/bloqueos/registros/{mes}/{linea}", "2026-10", 1)).andExpect(status().isOk());
        assertEquals(0, vista().path("instantanea").path("bloqueosVigentes").size());
    }

    @Test void unMantenimientoDeHoyRetiraLaUnidadDeInmediato() throws Exception {
        assertNotEquals("EN_MANTENIMIENTO", unidad(vista(), "TA02").path("estado").asText());
        mvc.perform(multipart("/api/datos/mantenimiento")
                        .file(new MockMultipartFile("archivo", "mant.preventivo.10.11", "text/plain", "20261028:TA02\n".getBytes())))
                .andExpect(status().isOk());
        assertEquals("EN_MANTENIMIENTO", unidad(vista(), "TA02").path("estado").asText());
    }

    @Test void mapaYAlmacenesSeGuardanPendientesSinTocarLaOperacion() throws Exception {
        mvc.perform(put("/api/parametros/mundo").contentType(MediaType.APPLICATION_JSON).content("""
                {"mapa":{"largoKm":90,"anchoKm":60},
                 "almacenes":[{"id":0,"x":30,"y":15},{"id":1,"x":80,"y":55,"capacidad":400},
                              {"id":2,"x":57,"y":27,"capacidad":1500}]}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pendiente").value(true))
                .andExpect(jsonPath("$.mapa.largoKm").value(90));
        assertEquals(70, Ciudad.LARGO_KM, "La operacion sigue con el mapa con que arranco");
        assertEquals("EN_CURSO", vista().path("estado").asText());
        mvc.perform(get("/api/parametros/mundo")).andExpect(jsonPath("$.pendiente").value(true));

        // Al iniciar la siguiente ejecucion el cambio rige y deja de estar pendiente.
        mvc.perform(post("/api/operaciones/{id}/detener", id)).andExpect(status().isOk());
        mvc.perform(post("/api/operaciones").contentType(MediaType.APPLICATION_JSON)
                .content("{\"presupuestoPlanificacionMs\":50}")).andExpect(status().isCreated());
        assertEquals(90, Ciudad.LARGO_KM);
        mvc.perform(get("/api/parametros/mundo")).andExpect(jsonPath("$.pendiente").value(false));
    }

    @Test void flotaYVentasSeGuardanParaLaProximaOperacion() throws Exception {
        mvc.perform(put("/api/parametros/flota").contentType(MediaType.APPLICATION_JSON)
                .content("{\"unidades\":{\"AUTO\":{\"cantidad\":3}}}")).andExpect(status().isOk());
        mvc.perform(multipart("/api/datos/ventas")
                        .file(new MockMultipartFile("archivo", "ventas.202610.txt", "text/plain",
                                "01d01h30m:56,30,c4910,02,36\n".getBytes()))
                        .param("mes", "2026-10"))
                .andExpect(status().isOk());
        // La operacion en curso conserva sus dos unidades.
        assertEquals(2, vista().path("instantanea").path("unidades").size());
    }

    @Test void conUnaSimulacionEnCursoLosDatosSiguenBloqueados() throws Exception {
        servicio.detener(id);
        try (var reserva = coordinador.reservar("simulacion")) {
            mvc.perform(post("/api/datos/bloqueos/manual").contentType(MediaType.APPLICATION_JSON).content("""
                    {"nodos":[{"x":12,"y":20},{"x":15,"y":20}],"inicio":"2026-10-28T11:00","fin":"2026-10-28T20:00"}"""))
                    .andExpect(status().isConflict());
            mvc.perform(put("/api/parametros/mundo").contentType(MediaType.APPLICATION_JSON).content(
                    "{\"mapa\":{\"largoKm\":70,\"anchoKm\":50},\"almacenes\":[]}")).andExpect(status().isConflict());
        }
    }
}
