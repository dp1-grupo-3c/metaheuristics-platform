package org.kindbox.experiments;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.kindbox.core.io.RepositorioDatos;
import org.kindbox.core.metaheuristica.Algoritmo;
import org.kindbox.core.metaheuristica.FabricaAlgoritmos;
import org.kindbox.core.modelo.ParametrosOperacion;
import org.kindbox.core.simulacion.ConfiguracionEscenario;
import org.kindbox.core.simulacion.InstantaneaSimulacion;
import org.kindbox.core.simulacion.ModoReloj;
import org.kindbox.core.simulacion.MotorSimulacion;
import org.kindbox.core.simulacion.ObservadorSimulacion;
import org.kindbox.core.simulacion.ResultadoSimulacion;
import org.kindbox.core.simulacion.TipoEscenario;

/**
 * Fase 0 del ajuste de la aceleracion: mide de donde sale el atraso del reloj simulado en la
 * simulacion 5D acompasada, sin tocar el motor.
 *
 * <p>Reproduce la configuracion del servicio (K de la corrida de 5 dias, reloj acompasado,
 * cadencia de fotografias, arranque desde el plan vigente segun la propiedad de sistema) pero
 * permite recorrer menos dias para que la medicion sea corta. Por cada replanificacion anota el
 * motivo, el presupuesto, el tiempo del algoritmo y el tiempo de pared completo, que incluye
 * construir la instancia y comprometer el plan. Por cada fotografia anota el atraso respecto
 * del reloj ideal y calcula la velocidad lograda igual que el visualizador (ventanas de 30 s).</p>
 *
 * <p>Uso: {@code MedirRitmo <raizDatos> [primerDia] [dias] [multiplicador] [duracion5D]
 * [salto] [algoritmo] [semilla] [cadencia] [csvSalida]}. Por defecto: 2026-09-01, 1 dia, x1,
 * 30 minutos (K=240), salto 30, ALNS, semilla 20262, fotografia cada 5 minutos.</p>
 */
public final class MedirRitmo implements ObservadorSimulacion {

    private static final long VENTANA_VELOCIDAD_MS = 30_000L;

    private record Replan(long minuto, String motivos, long presupuestoMs, long algoritmoMs,
                          long paredMs, long atrasoAntesMs) { }

    private record Foto(long minuto, long realMs) { }

    private final double msPorMinutoIdeal;
    private final long minutoInicio;
    private final long presupuestoMs;
    private final List<Replan> replans = new ArrayList<>();
    private final List<Foto> fotos = new ArrayList<>();
    private long nanoArranque;
    private long nanoInicioReplan;
    private long minutoReplan;
    private String motivosReplan;
    private long atrasoAntesReplan;

    private MedirRitmo(double msPorMinutoIdeal, long minutoInicio, long presupuestoMs) {
        this.msPorMinutoIdeal = msPorMinutoIdeal;
        this.minutoInicio = minutoInicio;
        this.presupuestoMs = presupuestoMs;
    }

    public static void main(String[] a) throws Exception {
        Path raiz = Path.of(a.length > 0 ? a[0] : "data_dp1");
        LocalDate primerDia = LocalDate.parse(a.length > 1 ? a[1] : "2026-09-01");
        int dias = a.length > 2 ? Integer.parseInt(a[2]) : 1;
        double multiplicador = a.length > 3 ? Double.parseDouble(a[3]) : 1.0;
        int duracion = a.length > 4 ? Integer.parseInt(a[4]) : 30;
        int salto = a.length > 5 ? Integer.parseInt(a[5]) : 30;
        String nombreAlgoritmo = FabricaAlgoritmos.canonico(a.length > 6 ? a[6] : "ALNS");
        long semilla = a.length > 7 ? Long.parseLong(a[7]) : 20262L;
        int cadencia = a.length > 8 ? Integer.parseInt(a[8]) : 5;
        Path csv = a.length > 9 ? Path.of(a[9]) : null;

        // K de la corrida de 5 dias del servicio, aunque se recorran menos dias.
        double k = ConfiguracionEscenario.HORIZONTE_5D_MINUTOS / (double) duracion;
        boolean desdePlanVigente = ConfiguracionEscenario.leerArranqueDesdePlanVigente(System.getProperties());
        ConfiguracionEscenario configuracion = new ConfiguracionEscenario(TipoEscenario.SIMULACION_5D,
                primerDia, primerDia.plusDays(dias - 1L), salto, k, ModoReloj.ACOMPASADO, nombreAlgoritmo,
                semilla, cadencia, true, 0.02, desdePlanVigente, 0);

        RepositorioDatos.CargaPorDias carga = new RepositorioDatos(raiz).abrirPorDias(primerDia,
                configuracion.ultimoDia());
        Algoritmo algoritmo = FabricaAlgoritmos.crear(nombreAlgoritmo, semilla);
        long presupuesto = configuracion.presupuestoPlanificacion(multiplicador).milisegundosTotales();
        double msPorMinuto = configuracion.milisegundosPorMinutoSimulado() / multiplicador;

        System.out.printf(Locale.ROOT,
                "MedirRitmo: %d dia(s) desde %s, K=%.1f, x%s -> x%.0f del reloj (%.1f ms por minuto simulado)%n"
                        + "  salto %d min = %.0f ms de ventana real, presupuesto por llamada %d ms, %s, "
                        + "arranque desde plan vigente=%s, fotografia cada %d min, replanificacion por bloqueos=%s%n",
                dias, primerDia, k, fmt(multiplicador), k * multiplicador, msPorMinuto,
                salto, salto * msPorMinuto, presupuesto, nombreAlgoritmo, desdePlanVigente, cadencia,
                System.getProperty(org.kindbox.core.simulacion.MotorEjecucion.PROPIEDAD_REPLANIFICACION_BLOQUEOS,
                        "filtrada"));

        MedirRitmo medidor = new MedirRitmo(msPorMinuto, configuracion.minutoInicial(), presupuesto);
        MotorSimulacion motor = new MotorSimulacion(carga.inicio(), configuracion, new ParametrosOperacion(),
                algoritmo, List.of(medidor), carga.siguientes());
        motor.ritmo(multiplicador, false);
        medidor.nanoArranque = System.nanoTime();
        ResultadoSimulacion resultado = motor.ejecutar();
        long paredTotal = (System.nanoTime() - medidor.nanoArranque) / 1_000_000L;

        medidor.informar(resultado, paredTotal);
        System.out.println("Compromisos anticipados en que el plan vigente reparado fue mejor: "
                + motor.anticipadosDescartados());
        if (csv != null) {
            medidor.escribirCsv(csv);
            System.out.println("Detalle por replanificacion: " + csv.toAbsolutePath());
        }
    }

    // --- Observador -------------------------------------------------------------------

    @Override
    public void alIniciarReplanificacion(long minuto, String motivos) {
        nanoInicioReplan = System.nanoTime();
        minutoReplan = minuto;
        motivosReplan = motivos;
        atrasoAntesReplan = atrasoMs(minuto, (nanoInicioReplan - nanoArranque) / 1_000_000L);
    }

    @Override
    public void alReplanificar(long minutoSimulado, String algoritmo, int pedidosPendientes,
                               int pedidosNoAtendidos, double costo, long milisegundos) {
        long pared = (System.nanoTime() - nanoInicioReplan) / 1_000_000L;
        replans.add(new Replan(minutoReplan, motivosReplan, presupuestoMs, milisegundos, pared, atrasoAntesReplan));
    }

    private int planes;
    private int planesInfactibles;
    private String primerInfactible;

    @Override
    public void alPublicarPlan(long minutoSimulado, org.kindbox.core.problema.InstanciaPlanificacion instancia,
                               org.kindbox.core.metaheuristica.ResultadoPlanificacion plan) {
        planes++;
        var comprobacion = new org.kindbox.core.evaluacion.VerificadorRestricciones().verificar(instancia, plan.solucion());
        if (!comprobacion.factible()) {
            planesInfactibles++;
            if (primerInfactible == null) primerInfactible = "minuto " + minutoSimulado + ": " + comprobacion;
        }
    }

    @Override
    public void alTomarFotografia(InstantaneaSimulacion i) {
        fotos.add(new Foto(i.minutoSimulado(), i.milisegundosReales()));
    }

    private long atrasoMs(long minuto, long realMs) {
        return realMs - Math.round((minuto - minutoInicio) * msPorMinutoIdeal);
    }

    // --- Informe ----------------------------------------------------------------------

    private void informar(ResultadoSimulacion r, long paredTotal) {
        long minutos = r.minutoFinal() - minutoInicio;
        double idealMs = minutos * msPorMinutoIdeal;
        System.out.printf(Locale.ROOT, "%n%s en el minuto %d tras %d ms de pared (ideal %.0f ms)%n",
                r.estado(), r.minutoFinal(), paredTotal, idealMs);
        System.out.printf(Locale.ROOT, "  velocidad media lograda / ideal = %.3f%n", idealMs / paredTotal);
        var met = r.metricas();
        System.out.printf(Locale.ROOT,
                "  calidad: registrados=%d entregados=%d pendientes=%d incumplidos=%d km=%d costo=S/ %.2f%n",
                met.pedidosRegistrados(), met.pedidosEntregados(), met.pedidosPendientes(), met.pedidosIncumplidos(),
                met.kilometrosTotales(), met.costoAcumulado());
        System.out.printf(Locale.ROOT, "  planes comprometidos=%d, infactibles segun VerificadorRestricciones=%d%s%n",
                planes, planesInfactibles, primerInfactible == null ? "" : " (primero: " + primerInfactible + ")");
        System.out.println("  replanificacion asincrona="
                + System.getProperty(org.kindbox.core.simulacion.MotorEjecucion.PROPIEDAD_REPLANIFICACION_ASINCRONA, "true")
                + " (con asincrona, 'pared por llamada' va del lanzamiento al compromiso, no es tiempo de reloj detenido)");

        // Replanificaciones por motivo.
        Map<String, Integer> porMotivo = new TreeMap<>();
        for (Replan p : replans) {
            for (String m : p.motivos().split("\\|")) porMotivo.merge(m, 1, Integer::sum);
        }
        long periodicas = replans.stream().filter(p -> p.motivos().equals("PERIODICA")).count();
        System.out.printf(Locale.ROOT, "%nReplanificaciones: %d (solo periodicas: %d, con otro motivo: %d)%n",
                replans.size(), periodicas, replans.size() - periodicas);
        System.out.println("  por motivo: " + porMotivo);

        long sumaPared = replans.stream().mapToLong(Replan::paredMs).sum();
        long sumaAlg = replans.stream().mapToLong(Replan::algoritmoMs).sum();
        System.out.printf(Locale.ROOT, "  tiempo de pared en replanificar: %d ms (%.1f %% de la corrida)%n",
                sumaPared, 100.0 * sumaPared / paredTotal);
        System.out.printf(Locale.ROOT, "    del algoritmo: %d ms; fuera del algoritmo (instancia + comprometer): %d ms%n",
                sumaAlg, sumaPared - sumaAlg);
        System.out.println("  pared por llamada (ms):     " + resumen(replans.stream().map(Replan::paredMs).toList()));
        System.out.println("  algoritmo por llamada (ms): " + resumen(replans.stream().map(Replan::algoritmoMs).toList()));
        long excedidas = replans.stream().filter(p -> p.paredMs() > p.presupuestoMs() + 100).count();
        System.out.printf(Locale.ROOT, "  llamadas que exceden el presupuesto (%d ms) en mas de 100 ms: %d%n",
                presupuestoMs, excedidas);
        System.out.printf(Locale.ROOT, "  llamadas cuya pared supera la ventana real del salto: %s%n",
                ventanaExcedida());

        // Atraso respecto del reloj ideal, en las fotografias.
        List<Long> atrasos = new ArrayList<>();
        for (Foto f : fotos) atrasos.add(atrasoMs(f.minuto(), f.realMs()));
        System.out.println("\nAtraso de las fotografias respecto del reloj ideal (ms): " + resumen(atrasos));
        if (!atrasos.isEmpty()) {
            System.out.printf(Locale.ROOT, "  atraso final: %d ms%n", atrasos.get(atrasos.size() - 1));
        }

        // Velocidad lograda como la calcula el visualizador: ventana de 30 s de servidor.
        List<Double> ventanas = new ArrayList<>();
        for (int j = 0; j < fotos.size(); j++) {
            Foto ultima = fotos.get(j);
            int i = j;
            while (i > 0 && fotos.get(i - 1).realMs() >= ultima.realMs() - VENTANA_VELOCIDAD_MS) i--;
            Foto primera = fotos.get(i);
            long dMs = ultima.realMs() - primera.realMs();
            if (dMs >= 10_000L) {
                ventanas.add((ultima.minuto() - primera.minuto()) * msPorMinutoIdeal / dMs);
            }
        }
        System.out.println("Velocidad lograda / ideal en ventanas de 30 s (como el visualizador): "
                + resumenD(ventanas));
        int rafagas = 0;
        for (int j = 1; j < fotos.size(); j++) {
            if (fotos.get(j).realMs() - fotos.get(j - 1).realMs() < 50) rafagas++;
        }
        System.out.printf(Locale.ROOT, "Fotografias en rafaga (< 50 ms de la anterior): %d de %d%n",
                rafagas, fotos.size());
    }

    private String ventanaExcedida() {
        if (replans.size() < 2) return "sin datos";
        int n = 0;
        for (Replan p : replans) {
            if (p.paredMs() > replanVentanaMs()) n++;
        }
        return n + " de " + replans.size() + " (ventana " + replanVentanaMs() + " ms)";
    }

    private long replanVentanaMs() {
        // Ventana entre dos periodicas: el salto en ms reales al ritmo pedido.
        long salto = 0;
        for (int i = 1; i < replans.size(); i++) {
            long d = replans.get(i).minuto() - replans.get(i - 1).minuto();
            if (d > 0 && (salto == 0 || d < salto) && replans.get(i).motivos().equals("PERIODICA")
                    && replans.get(i - 1).motivos().equals("PERIODICA")) salto = d;
        }
        return Math.round(salto * msPorMinutoIdeal);
    }

    private void escribirCsv(Path csv) throws IOException {
        if (csv.getParent() != null) Files.createDirectories(csv.getParent());
        try (PrintWriter w = new PrintWriter(Files.newBufferedWriter(csv))) {
            w.println("minuto,motivos,presupuesto_ms,algoritmo_ms,pared_ms,fuera_algoritmo_ms,atraso_antes_ms");
            for (Replan p : replans) {
                w.printf(Locale.ROOT, "%d,%s,%d,%d,%d,%d,%d%n", p.minuto(), p.motivos(), p.presupuestoMs(),
                        p.algoritmoMs(), p.paredMs(), p.paredMs() - p.algoritmoMs(), p.atrasoAntesMs());
            }
        }
    }

    private static String resumen(List<Long> v) {
        if (v.isEmpty()) return "sin datos";
        List<Long> s = new ArrayList<>(v);
        Collections.sort(s);
        double media = s.stream().mapToLong(Long::longValue).average().orElse(0);
        return String.format(Locale.ROOT, "n=%d media=%.0f p50=%d p95=%d max=%d", s.size(), media,
                s.get(s.size() / 2), s.get((int) Math.min(s.size() - 1, Math.round(s.size() * 0.95))),
                s.get(s.size() - 1));
    }

    private static String resumenD(List<Double> v) {
        if (v.isEmpty()) return "sin datos";
        List<Double> s = new ArrayList<>(v);
        Collections.sort(s);
        double media = s.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        return String.format(Locale.ROOT, "n=%d media=%.3f min=%.3f p50=%.3f max=%.3f", s.size(), media,
                s.get(0), s.get(s.size() / 2), s.get(s.size() - 1));
    }

    private static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }
}
