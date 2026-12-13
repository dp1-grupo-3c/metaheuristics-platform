package org.kindbox.service.dto;

import java.util.Map;

// Cuerpo de PUT /api/parametros/flota: cantidad, capacidad y velocidad por tipo, opcionales por tipo.
public record SolicitudFlota(Map<String, UnidadesTipo> unidades) {

    // Number para poder rechazar una cantidad con decimales en lugar de truncarla.
    public record UnidadesTipo(Number cantidad, Number kmPorHora, Number capacidad) {
    }
}
