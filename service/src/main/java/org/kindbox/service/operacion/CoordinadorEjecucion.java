package org.kindbox.service.operacion;

import java.util.LinkedHashMap;
import java.util.Map;
import org.kindbox.service.error.ConflictoDeEstado;
import org.springframework.stereotype.Component;

@Component
public class CoordinadorEjecucion {
    /** Tipo de la reserva de la operacion diaria. */
    public static final String OPERACION = "operaciones diarias";

    private Reserva activa;
    // Cambios guardados durante la operacion que rigen desde la siguiente reserva, por clave.
    private final Map<String, Runnable> diferidos = new LinkedHashMap<>();

    public synchronized Reserva reservar(String tipo) {
        if (activa != null) throw new ConflictoDeEstado("Ya hay una ejecucion activa de " + activa.tipo);
        for (Runnable cambio : diferidos.values()) cambio.run();
        diferidos.clear();
        activa = new Reserva(tipo);
        return activa;
    }

    // Tipo de la ejecucion que tiene la reserva, o null si no hay ninguna.
    public synchronized String ejecucionActiva() {
        return activa == null ? null : activa.tipo;
    }

    public synchronized boolean operacionEnCurso() {
        return activa != null && OPERACION.equals(activa.tipo);
    }

    // Aplaza un cambio hasta la siguiente reserva; uno nuevo con la misma clave reemplaza al anterior.
    public synchronized void diferir(String clave, Runnable cambio) {
        diferidos.put(clave, cambio);
    }

    public synchronized boolean pendiente(String clave) {
        return diferidos.containsKey(clave);
    }

    public final class Reserva implements AutoCloseable {
        private final String tipo;

        private Reserva(String tipo) { this.tipo = tipo; }

        @Override
        public void close() {
            synchronized (CoordinadorEjecucion.this) {
                if (activa == this) activa = null;
            }
        }
    }
}
