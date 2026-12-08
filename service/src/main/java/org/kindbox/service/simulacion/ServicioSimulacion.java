package org.kindbox.service.simulacion;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.kindbox.core.io.FuenteDias;
import org.kindbox.core.io.FuenteTramos;
import org.kindbox.core.io.LectorAverias;
import org.kindbox.core.io.RepositorioDatos;
import org.kindbox.core.metaheuristica.Algoritmo;
import org.kindbox.core.modelo.Almacen;
import org.kindbox.core.modelo.Ciudad;
import org.kindbox.core.modelo.EstadoUnidad;
import org.kindbox.core.modelo.ParametrosOperacion;
import org.kindbox.core.modelo.Pedido;
import org.kindbox.core.modelo.TipoAveria;
import org.kindbox.core.modelo.TipoUnidad;
import org.kindbox.core.modelo.UnidadTransporte;
import org.kindbox.core.simulacion.ColorSemaforo;
import org.kindbox.core.simulacion.ConfiguracionEscenario;
import org.kindbox.core.simulacion.EntregaRegistrada;
import org.kindbox.core.simulacion.EnvioPedido;
import org.kindbox.core.simulacion.EnviosAlmacen;
import org.kindbox.core.simulacion.EstadoCorrida;
import org.kindbox.core.simulacion.EstadoSimulacion;
import org.kindbox.core.simulacion.InstantaneaSimulacion;
import org.kindbox.core.simulacion.MetricasSimulacion;
import org.kindbox.core.simulacion.ModoReloj;
import org.kindbox.core.simulacion.MotorSimulacion;
import org.kindbox.core.simulacion.ObservadorSimulacion;
import org.kindbox.core.simulacion.PlanVigente;
import org.kindbox.core.simulacion.ResultadoSimulacion;
import org.kindbox.core.simulacion.RutaEnvio;
import org.kindbox.core.simulacion.TipoEscenario;
import org.kindbox.core.simulacion.UnidadEnCurso;
import org.kindbox.core.simulacion.VistaAlmacen;
import org.kindbox.service.configuracion.PropiedadesKindBox;
import org.kindbox.service.dto.DetalleCorrida;
import org.kindbox.service.dto.FilaPedido;
import org.kindbox.service.dto.MensajeVisualizador;
import org.kindbox.service.dto.PaginaPedidos;
import org.kindbox.service.dto.ReportePlan;
import org.kindbox.service.dto.RespuestaAveria;
import org.kindbox.service.dto.ResultadoCargaAverias;
import org.kindbox.service.dto.ResumenCorrida;
import org.kindbox.service.dto.SolicitudRitmo;
import org.kindbox.service.dto.RutasPedido;
import org.kindbox.service.dto.SolicitudSimulacion;
import org.kindbox.service.error.ConflictoDeEstado;
import org.kindbox.service.error.ErrorDeDatos;
import org.kindbox.service.error.RecursoNoEncontrado;
import org.kindbox.service.error.SolicitudInvalida;
import org.kindbox.service.io.AnalizadorAverias;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Ciclo de vida de las corridas de simulacion.
 *
 * <p>Arranca cada corrida en un hilo propio, la mantiene en un registro por identificador y
 * la cancela o la limpia cuando toca. <b>Solo admite una corrida activa a la vez</b>: es una
 * decision explicita y no una limitacion tecnica. El escenario de cinco dias del enunciado
 * debe ejecutarse en entre 30 y 60 minutos reales, lo que solo se sostiene si el planificador
 * dispone del equipo entero durante su presupuesto por iteracion; dos corridas simultaneas
 * competirian por los mismos nucleos y ninguna de las dos cumpliria su plazo. Un intento de
 * arrancar una segunda corrida responde 409.</p>
 *
 * <p>Las corridas terminadas se conservan en memoria para que el visualizador pueda volver
 * sobre su resumen final; el registro se poda por antiguedad al superar el maximo
 * configurado.</p>
 */
@Service
public class ServicioSimulacion {

    private static final Logger LOG = LoggerFactory.getLogger(ServicioSimulacion.class);

    /** Cadencia con que se revisan las averias programadas por carga masiva, en milisegundos. */
    private static final long CADENCIA_DESPACHO_AVERIAS_MS = 250L;

    private final org.kindbox.service.operacion.CoordinadorEjecucion coordinador;
    private final RepositorioDatos repositorio;
    private final ParametrosOperacion parametros;
    private final FabricaMotor fabrica;
    private final RegistroAlgoritmos algoritmos;
    private final PublicadorDeEstado publicador;
    private final PropiedadesKindBox propiedades;
    /** Segundo modo de arranque del apartado 7.3.5 del ISA, leido al arrancar el servicio. */
    private final boolean arranqueDesdePlanVigente;

    private final Map<String, Corrida> corridas = new ConcurrentHashMap<>();
    private final List<String> orden = new ArrayList<>();
    private final AtomicInteger contador = new AtomicInteger();

    private final ExecutorService ejecutor = Executors.newCachedThreadPool(tarea -> {
        Thread hilo = new Thread(tarea, "simulacion");
        hilo.setDaemon(true);
        return hilo;
    });
    private final ScheduledExecutorService despachador = Executors.newSingleThreadScheduledExecutor(tarea -> {
        Thread hilo = new Thread(tarea, "despachador-averias");
        hilo.setDaemon(true);
        return hilo;
    });

    public ServicioSimulacion(RepositorioDatos repositorio, ParametrosOperacion parametros,
                              FabricaMotor fabrica, RegistroAlgoritmos algoritmos,
                              PublicadorDeEstado publicador, PropiedadesKindBox propiedades) {
        this(repositorio, parametros, fabrica, algoritmos, publicador, propiedades,
                new org.kindbox.service.operacion.CoordinadorEjecucion());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ServicioSimulacion(RepositorioDatos repositorio, ParametrosOperacion parametros,
                              FabricaMotor fabrica, RegistroAlgoritmos algoritmos,
                              PublicadorDeEstado publicador, PropiedadesKindBox propiedades,
                              org.kindbox.service.operacion.CoordinadorEjecucion coordinador) {
        this.coordinador = coordinador;
        this.repositorio = repositorio;
        this.parametros = parametros;
        this.fabrica = fabrica;
        this.algoritmos = algoritmos;
        this.publicador = publicador;
        this.propiedades = propiedades;
        this.propiedades.validar();
        // Se lee al construir el servicio y no en cada peticion: un valor mal escrito impide
        // arrancar, igual que una clave hgs.* o alns.* mal escrita en RegistroAlgoritmos.
        this.arranqueDesdePlanVigente =
                ConfiguracionEscenario.leerArranqueDesdePlanVigente(System.getProperties());
        this.despachador.scheduleWithFixedDelay(this::despacharAveriasProgramadas,
                CADENCIA_DESPACHO_AVERIAS_MS, CADENCIA_DESPACHO_AVERIAS_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void cerrar() {
        for (Corrida corrida : corridas.values()) {
            if (corrida.enCurso() && corrida.motor() != null) {
                corrida.motor().cancelar();
            }
        }
        despachador.shutdownNow();
        ejecutor.shutdownNow();
    }

    // ------------------------------------------------------------ arranque

    /**
     * Arranca una corrida con la configuracion pedida, completando con los valores por
     * defecto lo que la peticion no traiga.
     *
     * <p>El modo de arranque de cada replanificacion, constructiva o plan vigente, no viaja en
     * la peticion: se toma de la propiedad de sistema
     * {@code arranqueDesdePlanVigente} con que se arranco el servicio, igual que los
     * parametros {@code hgs.*} y {@code alns.*}. Es una variante experimental de los apartados
     * 7.3.5 y 11.4 del ISA y no una opcion de la pantalla de configuracion.</p>
     *
     * @throws ConflictoDeEstado si ya hay una corrida en curso
     * @throws SolicitudInvalida si algun parametro no es admisible
     * @throws ErrorDeDatos      si el escenario no se pudo leer del directorio de datos
     */
    public synchronized ResumenCorrida arrancar(SolicitudSimulacion solicitud) {
        var reserva = coordinador.reservar("simulacion");
        try {
            return arrancarReservada(solicitud, reserva);
        } catch (RuntimeException e) {
            reserva.close();
            throw e;
        }
    }

    private ResumenCorrida arrancarReservada(SolicitudSimulacion solicitud,
            org.kindbox.service.operacion.CoordinadorEjecucion.Reserva reserva) {
        Corrida activa = corridaActiva();
        if (activa != null) {
            throw new ConflictoDeEstado("Ya hay una simulacion en curso (" + activa.id()
                    + "). Cancelela antes de arrancar otra.");
        }
        SolicitudSimulacion peticion = solicitud == null
                ? new SolicitudSimulacion(null, null, null, null, null, null, null, null, null, null)
                : solicitud;

        TipoEscenario tipo = peticion.tipo() == null ? TipoEscenario.SIMULACION_5D : peticion.tipo();
        LocalDateTime inicio = peticion.inicio();
        if (inicio != null && (inicio.getSecond() != 0 || inicio.getNano() != 0)) {
            throw new SolicitudInvalida("El inicio se indica hasta el minuto, sin segundos: " + inicio);
        }
        if (inicio != null && peticion.primerDia() != null && !peticion.primerDia().equals(inicio.toLocalDate())) {
            throw new SolicitudInvalida("El inicio " + inicio + " no cae en el primer dia " + peticion.primerDia());
        }
        LocalDate primerDia = inicio != null ? inicio.toLocalDate()
                : peticion.primerDia() == null ? propiedades.getPrimerDiaPorDefecto() : peticion.primerDia();
        int minutoInicial = inicio == null ? 0 : inicio.getHour() * 60 + inicio.getMinute();
        LocalDate ultimoDia = peticion.ultimoDia() == null
                ? primerDia.plusDays(tipo == TipoEscenario.DIA_A_DIA ? 0 : propiedades.getDiasPorDefecto() - 1L)
                : peticion.ultimoDia();
        if (ultimoDia.isBefore(primerDia)) {
            throw new SolicitudInvalida("El rango de fechas esta invertido: " + primerDia
                    + " es posterior a " + ultimoDia);
        }
        int dias = (int) ChronoUnit.DAYS.between(primerDia, ultimoDia) + 1;
        if (dias <= 0) {
            throw new SolicitudInvalida("El rango debe cubrir al menos un dia");
        }
        int duracion = valorPositivo(peticion.duracionMinutosReales(),
                propiedades.getDuracionMinutosPorDefecto(), "la duracion en minutos reales");
        int salto = valorPositivo(peticion.saltoMinutos(),
                propiedades.getSaltoMinutosPorDefecto(), "el salto de planificacion");
        int cadencia = valorPositivo(peticion.minutosEntreFotografias(),
                propiedades.getMinutosEntreFotografiasPorDefecto(), "la cadencia de fotografias");
        String algoritmo = algoritmos.canonico(peticion.algoritmo() == null
                ? propiedades.getAlgoritmoPorDefecto() : peticion.algoritmo());
        long semilla = peticion.semilla() == null ? propiedades.getSemillaPorDefecto() : peticion.semilla();
        boolean generarAverias = peticion.generarAverias() == null
                ? propiedades.isGenerarAveriasPorDefecto() : peticion.generarAverias();
        if (tipo == TipoEscenario.DIA_A_DIA && dias != 1) {
            throw new SolicitudInvalida("El escenario DIA debe cubrir exactamente un dia");
        }
        if (tipo == TipoEscenario.SIMULACION_5D && dias != 5) {
            throw new SolicitudInvalida("El escenario 5D debe cubrir exactamente cinco dias");
        }

        double factor = factorAceleracion(tipo, dias, duracion);
        ModoReloj reloj = tipo == TipoEscenario.COLAPSO ? ModoReloj.LIBRE : ModoReloj.ACOMPASADO;
        // El colapso se construye con la misma fabrica que usan los experimentos.
        ConfiguracionEscenario configuracion = tipo == TipoEscenario.COLAPSO
                ? ConfiguracionEscenario.colapso(primerDia, salto, algoritmo, semilla, cadencia, generarAverias,
                        propiedades.getAveriasPorUnidadPorTurno(), arranqueDesdePlanVigente)
                        .conMinutoInicial(minutoInicial)
                : new ConfiguracionEscenario(tipo, primerDia, ultimoDia,
                        salto, factor, reloj, algoritmo, semilla, cadencia, generarAverias,
                        propiedades.getAveriasPorUnidadPorTurno(), arranqueDesdePlanVigente, minutoInicial);

        // El colapso no tiene fecha de fin: arranca con el primer mes y el motor pide los
        // siguientes a medida que avanza. Los demas escenarios reciben los pedidos de a un dia.
        RepositorioDatos.DatosEscenario datos;
        FuenteTramos siguientes = null;
        FuenteDias porDias = null;
        try {
            if (tipo == TipoEscenario.COLAPSO) {
                RepositorioDatos.CargaAbierta carga = repositorio.abrir(primerDia);
                datos = carga.inicio();
                siguientes = carga.siguientes();
            } else {
                // Con arranque a media jornada el horizonte se corre y toca el dia siguiente.
                RepositorioDatos.CargaPorDias carga = repositorio.abrirPorDias(primerDia,
                        minutoInicial > 0 ? ultimoDia.plusDays(1) : ultimoDia);
                datos = carga.inicio();
                porDias = carga.siguientes();
            }
            datos = datos.sinPedidosAntesDe(minutoInicial);
            if (porDias != null && datos.pedidos().isEmpty() && !hayPedidosDespues(datos, porDias)) {
                throw new SolicitudInvalida("El rango desde " + configuracion.fechaHoraInicio() + " a " + ultimoDia
                        + " no tiene ningun pedido en " + repositorio.raiz()
                        + ". Revise el directorio de datos o elija otras fechas.");
            }
        } catch (IOException e) {
            throw new ErrorDeDatos("No se pudo leer el escenario desde " + repositorio.raiz()
                    + ": " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new SolicitudInvalida("Escenario invalido: " + e.getMessage(), e);
        }
        if (porDias == null && datos.pedidos().isEmpty()) {
            throw new SolicitudInvalida((siguientes != null
                    ? "El mes de " + primerDia + " no tiene ningun pedido en "
                    : "El rango desde " + configuracion.fechaHoraInicio() + " a " + ultimoDia
                            + " no tiene ningun pedido en ")
                    + repositorio.raiz() + ". Revise el directorio de datos o elija otras fechas.");
        }

        String id = "sim-" + String.format(Locale.ROOT, "%03d", contador.incrementAndGet());
        Corrida corrida = new Corrida(id, configuracion, datos, duracion);
        Algoritmo planificador = algoritmos.crear(algoritmo, semilla);
        List<ObservadorSimulacion> observadores = List.of(corrida, publicador.observadorDe(id));
        MotorSimulacion motor = siguientes != null
                ? fabrica.crearAbierto(datos, configuracion, parametros, planificador, observadores, siguientes)
                : fabrica.crearPorDias(datos, configuracion, parametros, planificador, observadores, porDias);
        // En la web, la simulacion de 5 dias tambien colapsa con el primer pedido vencido.
        // El motor conserva su umbral infinito por defecto porque los experimentos cuentan
        // los incumplimientos de los 5 dias sin detener la corrida.
        if (tipo == TipoEscenario.SIMULACION_5D) {
            motor.umbralIncumplimientos(1);
        }
        corrida.motor(motor);

        corridas.put(id, corrida);
        orden.add(id);
        podar();

        LOG.info("Arranca la corrida {}: {} desde {} al {}, {} pedidos del primer bloque, algoritmo {}, K={}",
                id, tipo, configuracion.fechaHoraInicio(), ultimoDia, datos.pedidos().size(), algoritmo,
                String.format("%.1f", factor));
        ejecutor.submit(() -> ejecutarCorrida(corrida, reserva));

        ResumenCorrida resumen = resumen(corrida);
        publicador.publicar(MensajeVisualizador.TIPO_CORRIDA, id, resumen);
        return resumen;
    }

    // Solo si el primer dia viene vacio: busca un pedido en los dias siguientes del rango.
    private static boolean hayPedidosDespues(RepositorioDatos.DatosEscenario datos, FuenteDias dias)
            throws IOException {
        for (LocalDate dia = datos.primerDia().plusDays(1); !dia.isAfter(datos.ultimoDia()); dia = dia.plusDays(1)) {
            if (!dias.cargar(dia).pedidos().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private void ejecutarCorrida(Corrida corrida,
            org.kindbox.service.operacion.CoordinadorEjecucion.Reserva reserva) {
        Thread.currentThread().setName("simulacion-" + corrida.id());
        corrida.estado(EstadoCorrida.EN_CURSO);
        try {
            ResultadoSimulacion resultado = corrida.motor().ejecutar();
            LOG.info("Termina la corrida {}: {} en el minuto {} ({})", corrida.id(),
                    resultado.estado(), resultado.minutoFinal(), resultado.mensaje());
        } catch (RuntimeException e) {
            corrida.estado(EstadoCorrida.FALLIDA);
            corrida.error("La corrida fallo: " + (e.getMessage() == null ? e.getClass().getSimpleName()
                    : e.getMessage()));
            LOG.error("La corrida {} fallo", corrida.id(), e);
        } finally {
            reserva.close();
        }
    }

    // ------------------------------------------------------------ consultas

    /** Corridas conocidas, de la mas reciente a la mas antigua. */
    public synchronized List<ResumenCorrida> listar() {
        List<ResumenCorrida> lista = new ArrayList<>(orden.size());
        for (int i = orden.size() - 1; i >= 0; i--) {
            Corrida corrida = corridas.get(orden.get(i));
            if (corrida != null) {
                lista.add(resumen(corrida));
            }
        }
        return lista;
    }

    /** Corrida en curso, o {@code null} si no hay ninguna. */
    public Corrida corridaActiva() {
        for (Corrida corrida : corridas.values()) {
            if (corrida.enCurso()) {
                return corrida;
            }
        }
        return null;
    }

    /** Corrida por identificador. */
    public Corrida requerir(String id) {
        if (id == null || id.isBlank()) {
            throw new SolicitudInvalida("El identificador de corrida es obligatorio");
        }
        Corrida corrida = corridas.get(id);
        if (corrida == null) {
            throw new RecursoNoEncontrado("No existe la corrida " + id);
        }
        return corrida;
    }

    /** Cabecera, fotografia actual y, si termino, resumen final. */
    public DetalleCorrida detalle(String id) {
        Corrida corrida = requerir(id);
        return new DetalleCorrida(resumen(corrida), corrida.instantanea(), corrida.resultado(),
                corrida.averiasAplicadas(), corrida.eventos());
    }

    /** Indicadores acumulados de la corrida. */
    public MetricasSimulacion metricas(String id) {
        Corrida corrida = requerir(id);
        ResultadoSimulacion resultado = corrida.resultado();
        if (resultado != null) {
            return resultado.metricas();
        }
        InstantaneaSimulacion instantanea = corrida.instantanea();
        if (instantanea == null) {
            throw new ConflictoDeEstado("La corrida " + id + " aun no ha producido ninguna fotografia");
        }
        return instantanea.metricas();
    }

    /** Resumen final de la corrida, que alimenta el modal de fin de simulacion. */
    public ResultadoSimulacion resultado(String id) {
        Corrida corrida = requerir(id);
        ResultadoSimulacion resultado = corrida.resultado();
        if (resultado == null) {
            throw new ConflictoDeEstado("La corrida " + id + " sigue en curso; su resumen final "
                    + "estara disponible cuando termine");
        }
        return resultado;
    }

    /**
     * Multiplicadores que admite la velocidad de la simulacion, ademas del maximo. El
     * visualizador ofrece solo x1, x2 y x3, y de ellos los que la corrida puede sostener
     * ({@code multiplicadorMaximo} del resumen); los demas se conservan por compatibilidad.
     */
    static final List<Integer> MULTIPLICADORES = List.of(1, 2, 3, 5, 10, 20);

    /**
     * Cambia la velocidad de la simulacion o la pausa sin reiniciar la corrida. Rige para
     * todas las sesiones, que reciben el resumen nuevo por el canal de la corrida.
     *
     * @throws ConflictoDeEstado si la corrida termino o es la operacion dia a dia, que corre
     *                           en tiempo real
     */
    public ResumenCorrida ritmo(String id, SolicitudRitmo solicitud) {
        Corrida corrida = requerir(id);
        MotorSimulacion motor = corrida.motor();
        if (!corrida.enCurso() || motor == null) {
            throw new ConflictoDeEstado("La corrida " + id + " ya termino con estado " + corrida.estado());
        }
        if (corrida.configuracion().tipo() == TipoEscenario.DIA_A_DIA) {
            throw new ConflictoDeEstado("La operacion dia a dia corre en tiempo real: su velocidad no se cambia");
        }
        if (solicitud == null || solicitud.multiplicador() == null && solicitud.maximo() == null
                && solicitud.pausada() == null) {
            throw new SolicitudInvalida("Indique multiplicador, maximo o pausada");
        }
        boolean maximo = Boolean.TRUE.equals(solicitud.maximo());
        if (maximo && solicitud.multiplicador() != null) {
            throw new SolicitudInvalida("Indique multiplicador o maximo, no ambos");
        }
        if (solicitud.multiplicador() != null && !MULTIPLICADORES.contains(solicitud.multiplicador())) {
            throw new SolicitudInvalida("El multiplicador debe ser uno de " + MULTIPLICADORES
                    + " y es " + solicitud.multiplicador());
        }
        double nuevo = maximo ? MotorSimulacion.MAXIMO
                : solicitud.multiplicador() != null ? solicitud.multiplicador()
                : Boolean.FALSE.equals(solicitud.maximo()) && motor.multiplicador() == MotorSimulacion.MAXIMO ? 1.0
                : motor.multiplicador();
        boolean pausa = solicitud.pausada() == null ? motor.pausada() : solicitud.pausada();
        boolean cambiaVelocidad = nuevo != motor.multiplicador();
        boolean cambiaPausa = pausa != motor.pausada();
        motor.ritmo(nuevo, pausa);
        if (cambiaVelocidad) {
            corrida.anotarRitmo(motor.minutoActual(), "Velocidad de la simulacion cambiada a " + textoVelocidad(nuevo));
        }
        if (cambiaPausa) {
            corrida.anotarRitmo(motor.minutoActual(), pausa ? "Simulacion en pausa" : "Simulacion reanudada");
        }
        LOG.info("Ritmo de la corrida {}: {}{}", id, textoVelocidad(nuevo), pausa ? ", en pausa" : "");
        ResumenCorrida resumen = resumen(corrida);
        publicador.publicar(MensajeVisualizador.TIPO_CORRIDA, id, resumen);
        return resumen;
    }

    private static String textoVelocidad(double multiplicador) {
        return multiplicador == MotorSimulacion.MAXIMO ? "maximo" : "x" + (int) multiplicador;
    }

    /** Cancela la corrida, que es el boton Cancelar de la barra superior. */
    public ResumenCorrida cancelar(String id) {
        Corrida corrida = requerir(id);
        if (!corrida.enCurso()) {
            throw new ConflictoDeEstado("La corrida " + id + " ya termino con estado " + corrida.estado());
        }
        corrida.motor().cancelar();
        LOG.info("Cancelacion solicitada para la corrida {}", id);
        return resumen(corrida);
    }

    /**
     * Tabla de pedidos con buscador y paginacion.
     *
     * <p>Se muestran los pedidos ya registrados en el instante simulado en curso, porque un
     * pedido que aun no ha llegado no es visible para el operador. El buscador casa contra el
     * identificador, el cliente, las coordenadas del destino y el plazo.</p>
     *
     * @param id          corrida consultada
     * @param busqueda    texto del buscador, admite nulo
     * @param pagina      numero de pagina, empezando en cero
     * @param tamano      filas por pagina
     * @param soloActivos si se excluyen los pedidos ya entregados
     * @param entregadosUltimosMinutos si se indica, solo los entregados en esos ultimos minutos simulados (ignora
     *                                 soloActivos), del mas reciente al mas antiguo; admite nulo
     */
    public PaginaPedidos pedidos(String id, String busqueda, Integer pagina, Integer tamano, boolean soloActivos,
                                 Integer entregadosUltimosMinutos) {
        Corrida corrida = requerir(id);
        int numeroPagina = pagina == null ? 0 : pagina;
        if (numeroPagina < 0) {
            throw new SolicitudInvalida("El numero de pagina no puede ser negativo: " + numeroPagina);
        }
        int filasPorPagina = tamano == null ? propiedades.getTamanoPaginaPedidos() : tamano;
        if (filasPorPagina <= 0 || filasPorPagina > propiedades.getTamanoMaximoPaginaPedidos()) {
            throw new SolicitudInvalida("El tamano de pagina debe estar entre 1 y "
                    + propiedades.getTamanoMaximoPaginaPedidos() + ": " + filasPorPagina);
        }
        String filtro = busqueda == null ? "" : busqueda.trim().toLowerCase(Locale.ROOT);

        long minuto = minutoSimulado(corrida);
        ParametrosOperacion.Instantanea vigentes = parametros.instantanea();
        Set<Integer> entregados = corrida.entregados();
        EstadoSimulacion mundo = corrida.motor() == null ? null : corrida.motor().estado();

        InstantaneaSimulacion foto = corrida.instantanea();
        Map<Integer, List<EnvioPedido>> envios = foto == null ? Map.of() : EnvioPedido.porPedido(foto);
        List<FilaPedido> filtradas = new ArrayList<>();
        List<Pedido> conocidos = corrida.motor() == null ? corrida.datos().pedidos()
                : corrida.motor().pedidosConocidos();
        for (Pedido pedido : conocidos) {
            if (pedido.minutoRegistro() > minuto) {
                continue;
            }
            boolean entregado = entregados.contains(pedido.id());
            Long minutoEntrega = entregado ? corrida.minutoEntrega(pedido.id()) : null;
            if (entregadosUltimosMinutos != null) {
                if (minutoEntrega == null || minutoEntrega < minuto - entregadosUltimosMinutos) {
                    continue;
                }
            } else if (soloActivos && entregado) {
                continue;
            }
            if (!filtro.isEmpty() && !coincide(pedido, filtro)) {
                continue;
            }
            long holgura = pedido.holgura(minuto);
            filtradas.add(new FilaPedido(pedido.id(), pedido.idCliente(), pedido.cantidad(),
                    pendientesDe(mundo, pedido, entregado), pedido.x(), pedido.y(), pedido.plazoHoras(),
                    corrida.datos().calendario().aFecha(pedido.minutoRegistro()),
                    corrida.datos().calendario().aFecha(pedido.minutoLimite()),
                    holgura, entregado,
                    minutoEntrega == null ? null : corrida.datos().calendario().aFecha(minutoEntrega),
                    corrida.unidadesEntrega(pedido.id()),
                    entregado ? ColorSemaforo.VERDE
                            : ColorSemaforo.deHolgura(holgura, pedido.plazoHoras() * 60L, vigentes),
                    envios.getOrDefault(pedido.id(), List.of())));
        }
        filtradas.sort(entregadosUltimosMinutos != null
                ? Comparator.comparing(FilaPedido::entrega).reversed().thenComparingInt(FilaPedido::id)
                : Comparator.comparingLong(FilaPedido::holguraMinutos).thenComparingInt(FilaPedido::id));

        int total = filtradas.size();
        int totalPaginas = total == 0 ? 0 : (total + filasPorPagina - 1) / filasPorPagina;
        long desplazamiento = (long) numeroPagina * filasPorPagina;
        int desde = (int) Math.min(desplazamiento, total);
        int hasta = Math.min(desde + filasPorPagina, total);
        return new PaginaPedidos(filtradas.subList(desde, hasta), numeroPagina, filasPorPagina,
                total, totalPaginas, filtro, soloActivos);
    }

    // Al terminar la corrida, el plan que devuelve es el reporte de su ultima planificacion estable.
    public ReportePlan reportePlan(String id) {
        Corrida corrida = requerir(id);
        InstantaneaSimulacion foto = corrida.instantanea();
        PlanVigente plan = corrida.motor() == null ? null : corrida.motor().ultimoPlan();
        return new ReportePlan(id, corrida.configuracion().tipo().name(), corrida.estado().name(), !corrida.enCurso(),
                foto == null ? corrida.configuracion().fechaHoraInicio() : foto.fechaHoraSimulada(), plan,
                foto == null ? null : foto.metricas());
    }

    // Envios del almacen segun la ultima fotografia y entregas de las ultimas horas.
    public EnviosAlmacen enviosAlmacen(String id, int idAlmacen, Integer horas) {
        Corrida corrida = requerir(id);
        int ventana = horasDeVentana(horas);
        InstantaneaSimulacion foto = corrida.instantanea();
        if (foto == null) {
            throw new ConflictoDeEstado("La corrida " + id + " todavia no tiene fotografia");
        }
        VistaAlmacen almacen = foto.almacenes().stream().filter(a -> a.id() == idAlmacen).findFirst()
                .orElseThrow(() -> new RecursoNoEncontrado("No existe el almacen " + idAlmacen));
        List<EntregaRegistrada> entregas = corrida.motor() == null ? List.of() : corrida.motor().entregasRecientes();
        return EnviosAlmacen.de(foto, entregas, almacen, ventana);
    }

    // La ventana va de 1 a 24 horas, que es lo que guarda el registro de entregas.
    public static int horasDeVentana(Integer horas) {
        int valor = horas == null ? 4 : horas;
        if (valor < 1 || valor * 60L > EstadoSimulacion.MINUTOS_REGISTRO_ENTREGAS) {
            throw new SolicitudInvalida("Las horas de la ventana deben estar entre 1 y 24: " + valor);
        }
        return valor;
    }

    // Solo cuentan los pedidos ya registrados en el minuto simulado, como en el listado.
    public RutasPedido rutasPedido(String id, int idPedido, Integer paquete) {
        Corrida corrida = requerir(id);
        long minuto = minutoSimulado(corrida);
        List<Pedido> conocidos = corrida.motor() == null ? corrida.datos().pedidos()
                : corrida.motor().pedidosConocidos();
        Pedido pedido = conocidos.stream().filter(p -> p.id() == idPedido && p.minutoRegistro() <= minuto)
                .findFirst().orElseThrow(() -> new RecursoNoEncontrado(
                        "No existe el pedido " + idPedido + " en la corrida " + id));
        InstantaneaSimulacion foto = corrida.instantanea();
        List<RutaEnvio> rutas = foto == null ? List.of() : EnvioPedido.rutas(foto, idPedido);
        return RutasPedido.de(pedido.id(), pedido.x(), pedido.y(), pedido.cantidad(), rutas, paquete);
    }

    private static boolean coincide(Pedido pedido, String filtro) {
        if (String.valueOf(pedido.id()).contains(filtro)) {
            return true;
        }
        if (pedido.idCliente().toLowerCase(Locale.ROOT).contains(filtro)) {
            return true;
        }
        String direccion = "(" + pedido.x() + "," + pedido.y() + ")";
        if (direccion.contains(filtro) || (pedido.x() + "," + pedido.y()).contains(filtro)) {
            return true;
        }
        return (pedido.plazoHoras() + "h").contains(filtro);
    }

    /** Estado y color de cada almacen: el de la corrida en curso, o el de reposo si no hay ninguna. */
    public List<VistaAlmacen> almacenes() {
        Corrida corrida = corridaActiva();
        if (corrida == null) {
            corrida = ultimaCorrida();
        }
        if (corrida != null && corrida.instantanea() != null && mismaRed(corrida.instantanea().almacenes())) {
            return corrida.instantanea().almacenes();
        }
        ParametrosOperacion.Instantanea vigentes = parametros.instantanea();
        List<VistaAlmacen> vistas = new ArrayList<>();
        for (Almacen almacen : Almacen.todos()) {
            int disponible = almacen.central() ? -1 : almacen.capacidad();
            vistas.add(new VistaAlmacen(almacen.id(), almacen.nombre(), Ciudad.x(almacen.nodo()),
                    Ciudad.y(almacen.nodo()), almacen.central(), disponible,
                    almacen.central() ? -1 : almacen.capacidad(),
                    almacen.central() ? ColorSemaforo.VERDE
                            : ColorSemaforo.deInventario(almacen.capacidad(), vigentes)));
        }
        return vistas;
    }

    // La ultima corrida pudo terminar con otra red: tras editarla ya no describe el reposo.
    private static boolean mismaRed(List<VistaAlmacen> vistas) {
        List<Almacen> red = Almacen.todos();
        if (vistas.size() != red.size()) {
            return false;
        }
        for (int i = 0; i < vistas.size(); i++) {
            VistaAlmacen vista = vistas.get(i);
            Almacen almacen = red.get(i);
            if (vista.id() != almacen.id() || vista.x() != Ciudad.x(almacen.nodo()) || vista.y() != Ciudad.y(almacen.nodo())
                    || (!almacen.central() && vista.capacidad() != almacen.capacidad())) {
                return false;
            }
        }
        return true;
    }

    // -------------------------------------------------------------- averias

    /**
     * Registro individual de una averia, tal como llega del panel lateral del visualizador.
     *
     * @throws ConflictoDeEstado si la corrida ya termino, o si la unidad esta averiada o en
     *                           mantenimiento y por tanto el motor descartaria la averia
     * @throws SolicitudInvalida si la placa no pertenece a la flota o el tipo no es 1, 2 ni 3
     */
    public RespuestaAveria registrarAveria(String id, String placa, Integer tipoPedido) {
        Corrida corrida = requerir(id);
        exigirEnCurso(corrida);
        String codigo = placa == null ? "" : placa.trim().toUpperCase(Locale.ROOT);
        if (!codigosDeFlota(corrida).contains(codigo)) {
            throw new SolicitudInvalida("La unidad " + placa + " no pertenece a la flota del escenario");
        }
        if (tipoPedido == null) {
            throw new SolicitudInvalida("Falta el tipo de averia: debe ser 1, 2 o 3");
        }
        TipoAveria tipo;
        try {
            tipo = TipoAveria.porCodigo(tipoPedido);
        } catch (IllegalArgumentException e) {
            throw new SolicitudInvalida("Tipo de averia invalido: " + tipoPedido + ". Debe ser 1, 2 o 3", e);
        }
        String conflicto = conflictoDeUnidad(corrida.motor().estado(), codigo);
        if (conflicto != null) {
            throw new ConflictoDeEstado(conflicto);
        }
        try {
            corrida.motor().registrarAveria(codigo, tipo);
        } catch (IllegalArgumentException e) {
            throw new SolicitudInvalida(e.getMessage(), e);
        }
        long minuto = minutoSimulado(corrida);
        long reincorporacion = tipo.minutoReincorporacion(minuto);
        return new RespuestaAveria(codigo, tipo.codigo(), minuto,
                corrida.datos().calendario().aFecha(minuto), reincorporacion,
                "La unidad " + codigo + " queda inmovilizada por una averia de tipo " + tipo.codigo()
                        + " y vuelve a estar disponible el "
                        + corrida.datos().calendario().fechaTexto(reincorporacion));
    }

    /**
     * Carga masiva de averias desde un archivo con el formato {@code ##d##h##m:TTNN:T}.
     *
     * <p>Las que caen en un minuto ya recorrido se aplican de inmediato; las demas quedan en
     * la cola de la corrida y se aplican cuando el reloj simulado alcanza su instante.</p>
     *
     * @param id            corrida sobre la que se registran
     * @param nombreArchivo nombre con que se subio, que acompana a los mensajes de error
     * @param contenido     texto del archivo
     */
    public ResultadoCargaAverias cargarAverias(String id, String nombreArchivo, String contenido) {
        Corrida corrida = requerir(id);
        exigirEnCurso(corrida);
        if (contenido == null || contenido.isBlank()) {
            throw new SolicitudInvalida("El archivo de averias esta vacio");
        }
        AnalizadorAverias analizador = new AnalizadorAverias(corrida.datos().calendario(),
                YearMonth.from(corrida.datos().primerDia()), corrida.motor().minutoFin());
        AnalizadorAverias.Lectura lectura;
        try {
            lectura = analizador.analizar(contenido, nombreArchivo, codigosDeFlota(corrida));
        } catch (IllegalArgumentException e) {
            // El lector del nucleo se detiene en el primer registro mal formado e indica la
            // linea y el registro completo; ese mensaje es justo lo que el operador necesita.
            throw new SolicitudInvalida(e.getMessage(), e);
        } catch (IOException e) {
            throw new ErrorDeDatos("No se pudo procesar el archivo de averias: " + e.getMessage(), e);
        }
        if (lectura.averias().isEmpty()) {
            throw new SolicitudInvalida("El archivo no trae ninguna averia valida. "
                    + "El formato de cada linea es ##d##h##m:TTNN:T. "
                    + String.join(" | ", lectura.avisos()));
        }
        long minuto = minutoSimulado(corrida);
        int aplicadas = 0;
        int programadas = 0;
        List<String> avisos = new ArrayList<>(lectura.avisos());
        for (LectorAverias.AveriaProgramada averia : lectura.averias()) {
            if (averia.minutoAveria() <= minuto) {
                String conflicto = conflictoDeUnidad(corrida.motor().estado(), averia.codigoUnidad());
                if (conflicto != null) {
                    // El motor la descartaria en silencio; el operador debe saber por que.
                    avisos.add(conflicto);
                    continue;
                }
                try {
                    corrida.motor().registrarAveria(averia.codigoUnidad(), averia.tipo());
                    aplicadas++;
                } catch (IllegalArgumentException e) {
                    avisos.add(averia.codigoUnidad() + ": " + e.getMessage());
                }
            } else {
                corrida.averiasProgramadas().add(averia);
                programadas++;
            }
        }
        LOG.info("Carga masiva de averias en {}: {} aplicadas, {} programadas, {} avisos",
                id, aplicadas, programadas, avisos.size());
        return new ResultadoCargaAverias(lectura.averias().size(), aplicadas, programadas, avisos);
    }

    /** Aplica las averias programadas cuyo instante ya alcanzo el reloj simulado. */
    private void despacharAveriasProgramadas() {
        for (Corrida corrida : corridas.values()) {
            if (!corrida.enCurso() || corrida.motor() == null || corrida.averiasProgramadas().isEmpty()) {
                continue;
            }
            long minuto = minutoSimulado(corrida);
            LectorAverias.AveriaProgramada cabeza;
            while ((cabeza = corrida.averiasProgramadas().peek()) != null && cabeza.minutoAveria() <= minuto) {
                corrida.averiasProgramadas().poll();
                try {
                    corrida.motor().registrarAveria(cabeza.codigoUnidad(), cabeza.tipo());
                } catch (RuntimeException e) {
                    LOG.warn("No se pudo aplicar la averia programada de {}: {}",
                            cabeza.codigoUnidad(), e.toString());
                }
            }
        }
    }

    // ------------------------------------------------------------ internos

    /** Cabecera de la corrida, con todo lo que pinta la barra superior del visualizador. */
    public ResumenCorrida resumen(Corrida corrida) {
        InstantaneaSimulacion instantanea = corrida.instantanea();
        Map<String, Integer> activas = new LinkedHashMap<>();
        for (TipoUnidad tipo : TipoUnidad.values()) {
            activas.put(tipo.name(), instantanea == null ? 0 : instantanea.unidadesActivasDeTipo(tipo));
        }
        ConfiguracionEscenario configuracion = corrida.configuracion();
        ResultadoSimulacion resultado = corrida.resultado();
        MotorSimulacion motor = corrida.motor();
        List<String> avisos = corrida.datos().avisos();
        if (motor != null && (motor.abierto() || motor.cargaPorDias())) {
            avisos = new ArrayList<>(avisos);
            avisos.addAll(motor.avisosDeCarga());
        }
        long milisegundos = resultado != null ? resultado.milisegundosReales()
                : instantanea == null ? 0L : instantanea.milisegundosReales();
        return new ResumenCorrida(corrida.id(), configuracion.tipo(), configuracion.algoritmo(),
                corrida.estado(), configuracion.primerDia(), configuracion.ultimoDia(),
                corrida.duracionMinutosReales(), configuracion.saltoMinutos(),
                configuracion.factorAceleracion(), configuracion.minutosEntreFotografias(),
                configuracion.semilla(), instantanea == null ? 0L : instantanea.minutoSimulado(),
                motor == null ? corrida.datos().minutoFin() : motor.horizonteCargado(),
                instantanea == null ? configuracion.fechaHoraInicio() : instantanea.fechaHoraSimulada(),
                configuracion.fechaHoraInicio(), configuracion.minutoInicial(),
                milisegundos, motor == null ? corrida.datos().pedidos().size() : motor.estado().cantidadPedidos(),
                corrida.datos().unidades().size(),
                activas, instantanea == null ? 0 : instantanea.metricas().unidadesEntregadas(),
                fabrica.descripcion(), corrida.error(),
                avisos, motor == null || motor.multiplicador() == MotorSimulacion.MAXIMO ? null : motor.multiplicador(),
                motor != null && motor.pausada(),
                configuracion.tipo() == TipoEscenario.DIA_A_DIA ? null : configuracion.multiplicadorMaximoAlcanzable());
    }

    /**
     * Instante simulado en curso, leido del motor mismo y no de la ultima fotografia.
     *
     * <p>La fotografia se emite con la cadencia configurada, de modo que puede ir varios
     * minutos simulados por detras del reloj del motor; una averia despachada contra ella se
     * aplicaria tarde. {@code minutoActual()} del motor no tiene ese desfase.</p>
     */
    private static long minutoSimulado(Corrida corrida) {
        if (corrida.motor() != null) {
            return corrida.motor().minutoActual();
        }
        InstantaneaSimulacion instantanea = corrida.instantanea();
        return instantanea == null ? 0L : instantanea.minutoSimulado();
    }

    private void exigirEnCurso(Corrida corrida) {
        if (!corrida.enCurso()) {
            throw new ConflictoDeEstado("La corrida " + corrida.id()
                    + " ya termino con estado " + corrida.estado() + "; no admite mas averias");
        }
    }

    /**
     * Unidades del producto P que al pedido aun le faltan, que es lo que muestra la columna
     * de pendientes de la tabla del panel lateral.
     *
     * <p>No basta con mirar si el pedido esta entregado: un pedido puede repartirse entre
     * varias unidades, de modo que uno a medias ya tiene una parte entregada y otra por
     * entregar, y contarlo entero como pendiente exagera lo que falta por hacer. La cifra
     * buena la lleva el estado del mundo simulado, que descuenta cada entrega parcial. Solo
     * mientras la corrida no tiene motor se cae en la cantidad pedida, que es lo unico que se
     * conoce en ese momento.</p>
     */
    static int pendientesDe(EstadoSimulacion mundo, Pedido pedido, boolean entregado) {
        if (entregado) {
            return 0;
        }
        if (mundo == null) {
            return pedido.cantidad();
        }
        int indice = mundo.indiceDePedido(pedido.id());
        return indice < 0 ? pedido.cantidad() : mundo.noEntregadoDe(indice);
    }

    /**
     * Motivo por el que la unidad no admite una averia nueva, o {@code null} si la admite.
     *
     * <p>El motor descarta en silencio la averia que cae sobre una unidad ya averiada o en
     * mantenimiento preventivo. Sin esta consulta previa el visualizador recibia un 200 con un
     * mensaje que anunciaba una inmovilizacion que nunca llego a ocurrir.</p>
     *
     * <p>La lectura se hace sin tomar el candado del motor, que es lo correcto para una
     * consulta de cortesia como esta: sirve para dar un 409 en el caso claro, y la decision
     * ultima sobre si la averia se aplica sigue siendo del motor.</p>
     */
    static String conflictoDeUnidad(EstadoSimulacion mundo, String codigo) {
        int indice = mundo == null ? -1 : mundo.indiceDeUnidad(codigo);
        return indice < 0 ? null : conflictoDeUnidad(mundo.unidad(indice));
    }

    /** Motivo por el que la unidad no admite una averia nueva, o {@code null} si la admite. */
    static String conflictoDeUnidad(UnidadEnCurso unidad) {
        if (unidad.averia() != null) {
            return "La unidad " + unidad.codigo() + " ya esta inmovilizada por una averia de tipo "
                    + unidad.averia().codigo() + ". Espere a que se reincorpore para registrar otra.";
        }
        if (unidad.unidad().estado() == EstadoUnidad.EN_MANTENIMIENTO) {
            return "La unidad " + unidad.codigo() + " esta en mantenimiento preventivo y no circula, "
                    + "de modo que no puede averiarse.";
        }
        return null;
    }

    private static Set<String> codigosDeFlota(Corrida corrida) {
        Set<String> codigos = new LinkedHashSet<>();
        for (UnidadTransporte unidad : corrida.datos().unidades()) {
            codigos.add(unidad.codigo());
        }
        return codigos;
    }

    private Corrida ultimaCorrida() {
        synchronized (this) {
            for (int i = orden.size() - 1; i >= 0; i--) {
                Corrida corrida = corridas.get(orden.get(i));
                if (corrida != null) {
                    return corrida;
                }
            }
        }
        return null;
    }

    /** Retira las corridas terminadas mas antiguas cuando el registro supera el maximo. */
    private void podar() {
        int maximo = Math.max(1, propiedades.getCorridasEnMemoria());
        int i = 0;
        while (orden.size() > maximo && i < orden.size()) {
            String candidato = orden.get(i);
            Corrida corrida = corridas.get(candidato);
            if (corrida == null || !corrida.enCurso()) {
                orden.remove(i);
                corridas.remove(candidato);
            } else {
                i++;
            }
        }
    }

    /**
     * Factor K de la corrida. En el colapso el reloj es libre y K solo fija el presupuesto de
     * cada busqueda, de modo que es constante: si dependiese del rango o de la duracion, la
     * fecha de fin elegida cambiaria la calidad del planificador y con ella el instante de
     * colapso.
     */
    static double factorAceleracion(TipoEscenario tipo, int dias, int duracionMinutosReales) {
        return switch (tipo) {
            case DIA_A_DIA -> 1.0;
            case COLAPSO -> ConfiguracionEscenario.FACTOR_COLAPSO;
            case SIMULACION_5D -> (double) dias * 1440.0 / duracionMinutosReales;
        };
    }

    private static int valorPositivo(Integer valor, int porDefecto, String que) {
        int elegido = valor == null ? porDefecto : valor;
        if (elegido <= 0) {
            throw new SolicitudInvalida("El valor de " + que + " debe ser positivo: " + elegido);
        }
        return elegido;
    }
}
