package org.kindbox.core.simulacion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** Velocidad mas alta que el reloj acompasado puede sostener con el presupuesto de planificacion. */
class MultiplicadorMaximoTest {

    private static final LocalDate DIA = LocalDate.of(2026, 9, 1);

    @Test
    void cincoDiasEnTreintaMinutosNoLlegaAx3() {
        // Ventana de 7 500 ms por salto entre el piso de 2 000 ms por 1,3 planificaciones.
        double maximo = ConfiguracionEscenario.simulacion5D(DIA, 30, 30, "ALNS", 1L).multiplicadorMaximoAlcanzable();
        assertEquals(7_500.0 / (2_000.0 * ConfiguracionEscenario.REPLANIFICACIONES_POR_SALTO), maximo, 1e-9);
        assertTrue(maximo >= 2.0 && maximo < 3.0, "x2 debe ser alcanzable y x3 no: " + maximo);
    }

    @Test
    void unaCorridaMasLargaAdmiteMasAceleracion() {
        double treinta = ConfiguracionEscenario.simulacion5D(DIA, 30, 30, "ALNS", 1L).multiplicadorMaximoAlcanzable();
        double sesenta = ConfiguracionEscenario.simulacion5D(DIA, 60, 30, "ALNS", 1L).multiplicadorMaximoAlcanzable();
        assertEquals(2.0 * treinta, sesenta, 1e-9);
        assertTrue(sesenta >= 5.0, "con 60 minutos x5 debe ser alcanzable: " + sesenta);
    }

    @Test
    void nuncaEsMenorQueUno() {
        // El colapso no baja su presupuesto al acelerar, de modo que apenas admite x1.
        double colapso = ConfiguracionEscenario.colapso(DIA, 30, "ALNS", 1L).multiplicadorMaximoAlcanzable();
        assertTrue(colapso >= 1.0, "minimo x1: " + colapso);
    }
}
