package org.kindbox.service.dto;

/**
 * Cuerpo de {@code PUT /api/simulaciones/{id}/ritmo}: velocidad de la simulacion y pausa,
 * que se cambian con la corrida en curso. Los campos ausentes conservan su valor.
 *
 * <p>No es la velocidad de los vehiculos (Km/h), que se cambia en {@code /api/parametros}.</p>
 *
 * @param multiplicador veces la velocidad base de la corrida: 1, 2, 3, 5, 10 o 20
 * @param maximo        {@code true} para correr tan rapido como planifique el algoritmo;
 *                      excluye a {@code multiplicador}
 * @param pausada       si la corrida queda en pausa
 */
public record SolicitudRitmo(Integer multiplicador, Boolean maximo, Boolean pausada) {
}
