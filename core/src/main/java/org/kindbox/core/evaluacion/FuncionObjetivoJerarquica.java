package org.kindbox.core.evaluacion;

import java.util.Arrays;
import java.util.Map;
import org.kindbox.core.modelo.TipoUnidad;
import org.kindbox.core.problema.InstanciaPlanificacion;
import org.kindbox.core.problema.Parada;
import org.kindbox.core.problema.Ruta;
import org.kindbox.core.problema.Solucion;
import org.kindbox.core.problema.TipoParada;
import org.kindbox.core.problema.ValorObjetivo;

/**
 * Funcion objetivo jerarquica H/U/S, con urgencia efectiva antes del costo.
 *
 * <p>El nivel 1, dominante, minimiza {@code H}, el numero de pedidos que quedan con
 * remanente sin asignar. A igual H se minimiza la urgencia de los no atendidos; despues, el
 * numero de pedidos asignados que llegan con menos margen que una fraccion de su plazo
 * ({@link #FRACCION_MARGEN_PLAZO} por defecto, y {@link #FRACCION_MARGEN_PRIORIDAD_ALTA} en los
 * prioritarios de plazo corto); y despues se minimiza {@code S}, la suma sobre las
 * unidades de los kilometros recorridos por el costo por kilometro de su tipo. La
 * comparacion lexicografica vive en {@link ValorObjetivo}: una solucion con {@code H} mayor
 * que cero nunca se prefiere a una con {@code H} igual a cero, sea cual sea su costo.</p>
 *
 * <p>El termino de penalizacion recoge la desviacion respecto del plan vigente del apartado
 * 11.4, multiplicada por {@link #PESO_ESTABILIDAD}. Es un termino blando: no participa en la
 * comparacion de niveles, solo desempata dentro del nivel 2, de modo que la estabilidad del
 * plan nunca prevalece sobre el cumplimiento de un plazo.</p>
 *
 * <h2>Determinismo</h2>
 * <p>El apartado 12.4 del ISA exige que los dos algoritmos produzcan identico valor objetivo
 * ante la misma solucion, de modo que el resultado no puede depender del orden en que se
 * recorra ninguna coleccion. Dos precauciones lo garantizan. La suma en coma flotante de
 * {@code S} no acumula ruta a ruta, sino que acumula kilometros enteros por tipo de unidad y
 * multiplica al final en el orden fijo del enumerado, con lo que ni el orden de las rutas ni
 * su reparticion cambian el ultimo bit del resultado. Y {@code H} se recalcula a partir de
 * las entregas de las rutas y de las cantidades pendientes de la instancia, sin confiar en el
 * banco que cada algoritmo lleve por su cuenta.</p>
 *
 * <p>La clase no guarda estado mutable, de modo que una sola instancia puede compartirse entre los
 * dos algoritmos y entre hilos.</p>
 */
public final class FuncionObjetivoJerarquica implements FuncionObjetivo {

    /** Fraccion del plazo que un pedido debe conservar como margen si no se configura otra. */
    public static final double FRACCION_MARGEN_PLAZO = 0.10;

    /**
     * Fraccion de margen de los pedidos de prioridad alta, P1 (4 h) y P2 (8 h): 48 y 96 minutos.
     * Un plan los programaba a minutos del plazo, y un bloqueo que se activaba despues de
     * planificar en su ultimo tramo los dejaba sin entrega posible. 48 minutos cubren un desvio
     * de unos 10 km en bicicleta o 20 km en moto, y dejan a un P1 tres horas y doce minutos para
     * llegar, suficientes para cruzar la ciudad en auto desde el central. Solo cambia el nivel
     * de margen, no el orden de la funcion objetivo.
     */
    public static final double FRACCION_MARGEN_PRIORIDAD_ALTA = 0.20;

    /** Plazo maximo, en horas, de un pedido de prioridad alta: P1 y P2. */
    public static final int PLAZO_PRIORIDAD_ALTA_HORAS = 8;

    /** Tipos de unidad en orden fijo, para que la suma de {@code S} sea reproducible. */
    private static final TipoUnidad[] TIPOS = TipoUnidad.values();

    private final double fraccionMargenPlazo;
    private final double fraccionMargenPrioridadAlta;

    /** Objetivo con los margenes por defecto: 10 % del plazo y 20 % en P1 y P2. */
    public FuncionObjetivoJerarquica() {
        this(FRACCION_MARGEN_PLAZO, FRACCION_MARGEN_PRIORIDAD_ALTA);
    }

    /**
     * Objetivo con la misma fraccion de margen para todas las prioridades.
     *
     * @param fraccionMargenPlazo fraccion del plazo total de cada pedido que su ultima llegada
     *                            debe dejar libre antes del limite; cero anula el nivel
     */
    public FuncionObjetivoJerarquica(double fraccionMargenPlazo) {
        this(fraccionMargenPlazo, fraccionMargenPlazo);
    }

    /**
     * @param fraccionMargenPlazo         fraccion del plazo que debe quedar libre en general
     * @param fraccionMargenPrioridadAlta la de los pedidos de plazo de hasta
     *                                    {@value #PLAZO_PRIORIDAD_ALTA_HORAS} h; las dos en cero anulan el nivel
     */
    public FuncionObjetivoJerarquica(double fraccionMargenPlazo, double fraccionMargenPrioridadAlta) {
        this.fraccionMargenPlazo = exigirFraccionMargen(fraccionMargenPlazo);
        this.fraccionMargenPrioridadAlta = exigirFraccionMargen(fraccionMargenPrioridadAlta);
    }

    /** Valida una fraccion de margen del plazo, en {@code [0, 0.5]}. */
    public static double exigirFraccionMargen(double fraccion) {
        if (!(fraccion >= 0.0 && fraccion <= 0.5)) {
            throw new IllegalArgumentException("La fraccion de margen del plazo debe estar entre 0 y 0.5: " + fraccion);
        }
        return fraccion;
    }

    /**
     * Margen minimo, en minutos, que la ultima llegada del pedido debe dejar antes de su
     * limite. Es proporcional a su plazo total y no un numero fijo de minutos, porque un margen
     * de dos horas es holgado para un pedido de 36 h e imposible para uno de 4 h.
     */
    public static long margenExigido(InstanciaPlanificacion instancia, int pedido, double fraccion) {
        // La tolerancia evita que el error de coma flotante sume un minuto: 0.1 * 720 no da 72 exacto.
        return (long) Math.ceil(fraccion * instancia.pedidoPlazoHoras(pedido) * 60.0 - 1e-9);
    }

    /**
     * Margen minimo con la fraccion que corresponde a la prioridad del pedido: la de prioridad
     * alta si su plazo es de hasta {@value #PLAZO_PRIORIDAD_ALTA_HORAS} h, la general si no.
     * ALNS y HGS lo usan igual que este objetivo, de modo que los tres cuentan lo mismo.
     */
    public static long margenExigido(InstanciaPlanificacion instancia, int pedido, double fraccion,
                                     double fraccionPrioridadAlta) {
        boolean alta = instancia.pedidoPlazoHoras(pedido) <= PLAZO_PRIORIDAD_ALTA_HORAS;
        return margenExigido(instancia, pedido, alta ? fraccionPrioridadAlta : fraccion);
    }

    /** Fraccion del plazo que este objetivo exige como margen. */
    public double fraccionMargenPlazo() {
        return fraccionMargenPlazo;
    }

    /** Fraccion del plazo que este objetivo exige como margen a P1 y P2. */
    public double fraccionMargenPrioridadAlta() {
        return fraccionMargenPrioridadAlta;
    }

    @Override
    public ValorObjetivo evaluar(InstanciaPlanificacion instancia, Solucion solucion) {
        final int cantidadPedidos = instancia.cantidadPedidos();
        int[] entregado = new int[cantidadPedidos];
        long[] ultimaLlegada = new long[cantidadPedidos];
        Arrays.fill(ultimaLlegada, Long.MIN_VALUE);
        int[] kilometrosPorTipo = new int[TIPOS.length];

        for (Ruta ruta : solucion.rutas()) {
            int kilometros = 0;
            for (Parada parada : ruta.paradas()) {
                kilometros += parada.kmDesdeAnterior();
                if (parada.tipo() == TipoParada.ENTREGA) {
                    int indice = instancia.indiceDePedido(parada.idPedido());
                    // Un pedido ajeno a esta fotografia no aporta a H: ya fue atendido antes.
                    if (indice >= 0) {
                        entregado[indice] += parada.cantidad();
                        ultimaLlegada[indice] = Math.max(ultimaLlegada[indice], parada.minutoLlegada());
                    }
                }
            }
            kilometrosPorTipo[ruta.tipoUnidad().ordinal()] += kilometros;
        }

        int pedidosNoAtendidos = 0;
        int pedidosSinMargen = 0;
        double urgencia = 0.0;
        for (int i = 0; i < cantidadPedidos; i++) {
            if (entregado[i] < instancia.pedidoCantidad(i)) {
                pedidosNoAtendidos++;
                urgencia += ValorObjetivo.urgenciaDe(instancia.pedidoMinutoLimiteEfectivo(i) - instancia.minutoActual());
            } else if (instancia.pedidoMinutoLimite(i) - ultimaLlegada[i]
                    < margenExigido(instancia, i, fraccionMargenPlazo, fraccionMargenPrioridadAlta)) {
                pedidosSinMargen++;
            }
        }

        double costo = 0.0;
        for (TipoUnidad tipo : TIPOS) {
            costo += kilometrosPorTipo[tipo.ordinal()] * tipo.costoPorKm();
        }

        double penalizacion = PESO_ESTABILIDAD * desviacionDelPlanVigente(instancia, solucion);
        return new ValorObjetivo(pedidosNoAtendidos, urgencia, costo, penalizacion, pedidosSinMargen);
    }

    @Override
    public double costoRuta(Ruta ruta) {
        return ruta.kilometros() * ruta.tipoUnidad().costoPorKm();
    }

    /**
     * Numero de asignaciones del plan vigente que el plan nuevo no respeta. Se cuenta sobre
     * las entradas del plan vigente y no sobre las del nuevo porque un pedido admite entregas
     * parciales repartidas entre varias unidades: preguntar si la unidad que lo tenia
     * asignada sigue atendiendolo es una pregunta bien definida, mientras que preguntar cual
     * es "la" unidad de un pedido repartido dependeria del orden de las rutas.
     *
     * <p>Las claves del plan nuevo se ordenan en un arreglo de enteros largos y se consultan
     * por busqueda binaria, de modo que no interviene ninguna tabla asociativa cuyo recorrido
     * pudiera alterar el resultado.</p>
     */
    @Override
    public int desviacionDelPlanVigente(InstanciaPlanificacion instancia, Solucion solucion) {
        Map<Integer, String> vigente = instancia.asignacionVigente();
        if (vigente.isEmpty()) {
            return 0;
        }

        int cantidadEntregas = 0;
        for (Ruta ruta : solucion.rutas()) {
            cantidadEntregas += ruta.cantidadEntregas();
        }
        long[] claves = new long[cantidadEntregas];
        int n = 0;
        for (Ruta ruta : solucion.rutas()) {
            int indiceUnidad = instancia.indiceDeUnidad(ruta.codigoUnidad());
            for (Parada parada : ruta.paradas()) {
                if (parada.tipo() == TipoParada.ENTREGA) {
                    claves[n++] = clave(parada.idPedido(), indiceUnidad);
                }
            }
        }
        Arrays.sort(claves, 0, n);

        int desviacion = 0;
        for (Map.Entry<Integer, String> asignacion : vigente.entrySet()) {
            int indiceUnidad = instancia.indiceDeUnidad(asignacion.getValue());
            // Una unidad que ya no esta disponible no puede honrar su asignacion previa.
            if (indiceUnidad < 0 || Arrays.binarySearch(claves, 0, n, clave(asignacion.getKey(), indiceUnidad)) < 0) {
                desviacion++;
            }
        }
        return desviacion;
    }

    /** Empaqueta el par pedido-unidad en un entero largo comparable. */
    private static long clave(int idPedido, int indiceUnidad) {
        return ((long) idPedido << 32) | (indiceUnidad & 0xFFFFFFFFL);
    }
}
