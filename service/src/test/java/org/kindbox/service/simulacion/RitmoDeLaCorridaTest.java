package org.kindbox.service.simulacion;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kindbox.core.datagen.GeneradorBloqueos;
import org.kindbox.core.datagen.GeneradorMantenimiento;
import org.kindbox.core.datagen.GeneradorVentas;
import org.kindbox.core.datagen.PerfilDemanda;
import org.kindbox.core.io.LectorFlota;
import org.kindbox.core.io.RepositorioDatos;
import org.kindbox.core.modelo.ParametrosOperacion;
import org.kindbox.core.simulacion.ConfiguracionEscenario;
import org.kindbox.core.simulacion.ObservadorSimulacion;
import org.kindbox.core.simulacion.TipoEscenario;
import org.kindbox.service.configuracion.PropiedadesKindBox;
import org.kindbox.service.dto.MensajeVisualizador;
import org.kindbox.service.dto.ResumenCorrida;
import org.kindbox.service.dto.SolicitudRitmo;
import org.kindbox.service.dto.SolicitudSimulacion;
import org.kindbox.service.error.ConflictoDeEstado;
import org.kindbox.service.error.SolicitudInvalida;

/** Velocidad de la simulacion y pausa con la corrida en curso. */
class RitmoDeLaCorridaTest {

    static final YearMonth MES = YearMonth.of(2026, 9);
    static final LocalDate DIA = LocalDate.of(2026, 9, 1);

    @TempDir
    Path raiz;
    ServicioSimulacion servicio;
    final List<Object> publicados = new ArrayList<>();

    @BeforeEach
    void preparar() throws IOException {
        new GeneradorVentas(PerfilDemanda.LIGERO.conPedidosPorDiaInicial(8.0), MES)
                .escribirMes(MES, raiz.resolve(RepositorioDatos.DIRECTORIO_VENTAS));
        new GeneradorBloqueos(7L, 1.0).escribirMes(MES, raiz.resolve(RepositorioDatos.DIRECTORIO_BLOQUEOS));
        GeneradorMantenimiento.escribirPar(GeneradorMantenimiento.primerMesDelPar(MES),
                raiz.resolve(RepositorioDatos.DIRECTORIO_MANTENIMIENTO));
        Files.writeString(raiz.resolve(LectorFlota.NOMBRE_ARCHIVO), "TA01\nTM01\nTB01\n");
        PublicadorDeEstado publicador = new PublicadorDeEstado() {
            @Override
            public ObservadorSimulacion observadorDe(String id) {
                return new ObservadorSimulacion() { };
            }

            @Override
            public void publicar(String tipo, String id, Object carga) {
                if (MensajeVisualizador.TIPO_CORRIDA.equals(tipo)) {
                    synchronized (publicados) {
                        publicados.add(carga);
                    }
                }
            }
        };
        servicio = new ServicioSimulacion(new RepositorioDatos(raiz), new ParametrosOperacion(), new FabricaMotor(),
                new RegistroAlgoritmos(), publicador, new PropiedadesKindBox());
    }

    @AfterEach
    void cerrar() {
        servicio.cerrar();
    }

    ResumenCorrida arrancar(TipoEscenario tipo) {
        return servicio.arrancar(new SolicitudSimulacion(tipo, DIA, null, 30, null, null, null, null, false, null));
    }

    @Test
    void la5DArrancaAx1YElColapsoEnMaximo() {
        ResumenCorrida cinco = arrancar(TipoEscenario.SIMULACION_5D);
        assertEquals(1.0, cinco.multiplicador());
        assertFalse(cinco.pausada());
        servicio.cancelar(cinco.id());
        esperarFin(cinco.id());
        ResumenCorrida colapso = arrancarCuandoSeLibere(TipoEscenario.COLAPSO);
        assertNull(colapso.multiplicador(), "el colapso conserva su reloj libre");
        servicio.cancelar(colapso.id());
    }

    // Recien arrancada la corrida esta PREPARADA: se espera a un estado final, no solo a dejar EN_CURSO.
    void esperarFin(String id) {
        long limite = System.currentTimeMillis() + 10_000;
        while (servicio.listar().stream().anyMatch(r -> r.id().equals(id)
                        && (r.estado().name().equals("EN_CURSO") || r.estado().name().equals("PREPARADA")))
                && System.currentTimeMillis() < limite) {
            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
        }
    }

    // La reserva se libera al cerrar el hilo de la corrida, un instante despues de su estado final.
    ResumenCorrida arrancarCuandoSeLibere(TipoEscenario tipo) {
        long limite = System.currentTimeMillis() + 10_000;
        while (true) {
            try {
                return arrancar(tipo);
            } catch (ConflictoDeEstado e) {
                if (System.currentTimeMillis() > limite) {
                    throw e;
                }
                java.util.concurrent.locks.LockSupport.parkNanos(20_000_000L);
            }
        }
    }

    @Test
    void cambiaLaVelocidadYLaPausaSinReiniciarYAvisaATodasLasSesiones() {
        ResumenCorrida resumen = arrancar(TipoEscenario.SIMULACION_5D);
        String id = resumen.id();
        try {
            ResumenCorrida x5 = servicio.ritmo(id, new SolicitudRitmo(5, null, null));
            assertEquals(5.0, x5.multiplicador());
            assertEquals(id, x5.id(), "la misma corrida, sin reiniciar");

            ResumenCorrida pausada = servicio.ritmo(id, new SolicitudRitmo(null, null, true));
            assertTrue(pausada.pausada());
            assertEquals(5.0, pausada.multiplicador(), "pausar conserva la velocidad");

            ResumenCorrida maximo = servicio.ritmo(id, new SolicitudRitmo(null, true, false));
            assertNull(maximo.multiplicador(), "el maximo viaja como null");
            assertFalse(maximo.pausada());

            synchronized (publicados) {
                assertTrue(publicados.size() >= 4, "cada cambio se publica por el canal de la corrida");
            }
            var mensajes = servicio.detalle(id).eventos().stream().map(e -> e.mensaje()).toList();
            assertTrue(mensajes.contains("Velocidad de la simulacion cambiada a x5"), mensajes.toString());
            assertTrue(mensajes.contains("Simulacion en pausa"), mensajes.toString());
            assertTrue(mensajes.contains("Simulacion reanudada"), mensajes.toString());
        } finally {
            servicio.cancelar(id);
        }
    }

    @Test
    void rechazaValoresInvalidosYCorridasTerminadas() {
        ResumenCorrida resumen = arrancar(TipoEscenario.SIMULACION_5D);
        String id = resumen.id();
        assertThrows(SolicitudInvalida.class, () -> servicio.ritmo(id, new SolicitudRitmo(4, null, null)));
        assertThrows(SolicitudInvalida.class, () -> servicio.ritmo(id, new SolicitudRitmo(5, true, null)));
        assertThrows(SolicitudInvalida.class, () -> servicio.ritmo(id, new SolicitudRitmo(null, null, null)));
        assertThrows(SolicitudInvalida.class, () -> servicio.ritmo(id, null));
        servicio.cancelar(id);
        esperarFin(id);
        assertThrows(ConflictoDeEstado.class, () -> servicio.ritmo(id, new SolicitudRitmo(2, null, null)));
    }

    @Test
    void elPresupuestoAceleradoTienePisoDeDosSegundosYNuncaSuperaAlDeX1() {
        var cinco = ConfiguracionEscenario.simulacion5D(DIA, 30, 30, "ALNS", 1L);
        assertEquals(4_500L, cinco.presupuestoPlanificacion(1.0).milisegundosTotales());
        assertEquals(2_250L, cinco.presupuestoPlanificacion(2.0).milisegundosTotales());
        for (double m : new double[] {5.0, 10.0, 20.0, Double.POSITIVE_INFINITY}) {
            assertEquals(ConfiguracionEscenario.PRESUPUESTO_MINIMO_ACELERADO_MS,
                    cinco.presupuestoPlanificacion(m).milisegundosTotales(), "x" + m);
        }
        // Con un salto corto el de x1 ya es menor que el piso: acelerar no lo sube.
        var saltoCorto = ConfiguracionEscenario.simulacion5D(DIA, 30, 10, "ALNS", 1L);
        assertEquals(1_500L, saltoCorto.presupuestoPlanificacion(20.0).milisegundosTotales());
        // El colapso conserva su presupuesto, del que depende el instante de colapso.
        var colapso = ConfiguracionEscenario.colapso(DIA, 30, "ALNS", 1L);
        assertEquals(4_500L, colapso.presupuestoPlanificacion(Double.POSITIVE_INFINITY).milisegundosTotales());
        assertEquals(4_500L, colapso.presupuestoPlanificacion(1.0).milisegundosTotales());
    }
}
