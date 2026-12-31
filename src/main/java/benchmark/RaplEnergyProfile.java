package benchmark;

import com.sun.management.OperatingSystemMXBean;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.profile.InternalProfiler;
import org.openjdk.jmh.results.AggregationPolicy;
import org.openjdk.jmh.results.IterationResult;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.results.ScalarResult;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class RaplEnergyProfile implements InternalProfiler {

    private static final Path DEFAULT_POWERCAP_DIR = Path.of("/sys/class/powercap");
    private static final String RAW_CSV_PROPERTY = "rapl.rawCsv";
    private static final Object RAW_CSV_LOCK = new Object();
    private static final String RAW_CSV_HEADER =
            "Benchmark,Params,Iteration,Invocations,WallTime_s,CPU_Process_Time_s_per_op,CPU_Usage_Percent,Domain,Energy_Total_J,Energy_Per_Op_J,Power_Avg_W\n";
    private static volatile RaplEnergyProfile activeInstance;

    static class RaplZone {
        final String name; // np. "PKG", "DRAM", "CORE"
        final Path energyPath;
        final long maxEnergyRange;

        RaplZone(String name, Path energyPath, long maxEnergyRange) {
            this.name = name;
            this.energyPath = energyPath;
            this.maxEnergyRange = maxEnergyRange;
        }
    }

    private final List<RaplZone> zones = new ArrayList<>();
    private final Map<String, Long> startReadings = new HashMap<>();
    private final Map<String, Long> endReadings = new HashMap<>();
    private final OperatingSystemMXBean osBean;
    private final AtomicLong iterationInvocations = new AtomicLong(0L);
    private final AtomicInteger iterationCounter = new AtomicInteger(0);
    private final Path rawCsvPath;

    private long cpuTimeStartNs = -1L;
    private long cpuTimeEndNs = -1L;
    private long wallTimeStartNs = -1L;
    private long wallTimeEndNs = -1L;
    private volatile boolean windowEnded = false;

    public RaplEnergyProfile() {
        this(DEFAULT_POWERCAP_DIR, resolveRawCsvPathFromProperty());
    }

    RaplEnergyProfile(Path powercapBaseDir) {
        this(powercapBaseDir, null);
    }

    RaplEnergyProfile(Path powercapBaseDir, Path rawCsvPath) {
        java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        this.osBean = (bean instanceof OperatingSystemMXBean sunBean) ? sunBean : null;
        this.rawCsvPath = rawCsvPath;
        discoverRaplZones(powercapBaseDir);
    }

    private static Path resolveRawCsvPathFromProperty() {
        String configured = System.getProperty(RAW_CSV_PROPERTY);
        if (configured == null || configured.isBlank()) {
            return null;
        }
        return Path.of(configured.trim());
    }

    private void discoverRaplZones(Path powercapBaseDir) {
        File baseDir = powercapBaseDir.toFile();
        if (!baseDir.exists() || !baseDir.isDirectory()) return;

        File[] files = baseDir.listFiles((dir, name) -> name.startsWith("intel-rapl:"));
        if (files == null) return;

        Arrays.sort(files, Comparator.comparing(File::getName));
        boolean foundUnreadable = false;

        for (File f : files) {
            try {
                Path namePath = f.toPath().resolve("name");
                Path energyPath = f.toPath().resolve("energy_uj");
                Path maxPath = f.toPath().resolve("max_energy_range_uj");

                if (Files.exists(energyPath) && !Files.isReadable(energyPath)) {
                    foundUnreadable = true;
                    continue;
                }

                if (Files.exists(namePath) && Files.exists(energyPath) && Files.isReadable(energyPath)) {
                    // Weryfikacja, czy plik energy_uj faktycznie zwraca poprawny odczyt liczbowy
                    // (niektóre domeny Intel, np. psys, potrafią istnieć i być czytelne, ale zwracać błąd odczytu/pusty wynik)
                    Long.parseLong(Files.readString(energyPath).trim());
                    String rawName = Files.readString(namePath).trim().toLowerCase(Locale.ROOT);
                    String normalizedName = normalizeZoneName(rawName);
                    long maxEnergyRange = Files.exists(maxPath) && Files.isReadable(maxPath)
                            ? Long.parseLong(Files.readString(maxPath).trim())
                            : Long.MAX_VALUE;
                    zones.add(new RaplZone(normalizedName, energyPath, maxEnergyRange));
                }
            } catch (Exception ignored) {
            }
        }

        if (foundUnreadable && zones.isEmpty()) {
            System.err.println("[RaplEnergyProfile] UWAGA: Wykryto strefy RAPL, ale brak uprawnień do odczytu energy_uj. "
                    + "Uruchom po restarcie systemu: sudo chmod -R a+r /sys/class/powercap/intel-rapl/");
        }
    }

    static String normalizeZoneName(String rawName) {
        if (rawName.startsWith("package")) return "PKG";
        if (rawName.equals("dram")) return "DRAM";
        return rawName.toUpperCase(Locale.ROOT);
    }

    static double computeEnergyJoules(long beforeUj, long afterUj, long maxEnergyRangeUj) {
        long diff = afterUj - beforeUj;
        if (diff < 0 && maxEnergyRangeUj > 0 && maxEnergyRangeUj < Long.MAX_VALUE) {
            // Obsługa przekręcenia licznika sprzętowego (wrap-around) osobno dla każdej domeny
            diff += maxEnergyRangeUj;
        }
        return diff / 1_000_000.0; // Konwersja z mikro-dżuli (uJ) na Dżule (J)
    }

    List<RaplZone> getDiscoveredZones() {
        return Collections.unmodifiableList(zones);
    }

    /**
     * Wywoływane z {@code @Setup(Level.Iteration)} po zakończeniu GC i pauzy stabilizującej,
     * aby okno pomiarowe RAPL/CPU obejmowało wyłącznie właściwą iterację benchmarku.
     */
    public static void markIterationStart() {
        RaplEnergyProfile profiler = activeInstance;
        if (profiler != null) {
            profiler.captureStartSnapshot();
        }
    }

    /**
     * Rejestruje pojedyncze wykonanie operacji {@code @Benchmark} w bieżącej iteracji
     * na potrzeby normalizacji energii i czasu CPU na jedno wywołanie (J/op, s/op).
     */
    public static void recordInvocation() {
        RaplEnergyProfile profiler = activeInstance;
        if (profiler != null) {
            profiler.iterationInvocations.incrementAndGet();
        }
    }

    /**
     * Wywoływane z {@code @TearDown(Level.Iteration)} bezpośrednio po zakończeniu iteracji benchmarku.
     */
    public static void markIterationEnd() {
        RaplEnergyProfile profiler = activeInstance;
        if (profiler != null) {
            profiler.captureEndSnapshot();
        }
    }

    private synchronized void captureStartSnapshot() {
        startReadings.clear();
        endReadings.clear();
        iterationInvocations.set(0L);
        windowEnded = false;

        for (RaplZone z : zones) {
            try {
                long val = Long.parseLong(Files.readString(z.energyPath).trim());
                startReadings.put(z.energyPath.toString(), val);
            } catch (IOException | NumberFormatException ignored) {
            }
        }

        wallTimeStartNs = System.nanoTime();
        cpuTimeStartNs = (osBean != null) ? osBean.getProcessCpuTime() : -1L;
    }

    private synchronized void captureEndSnapshot() {
        wallTimeEndNs = System.nanoTime();
        cpuTimeEndNs = (osBean != null) ? osBean.getProcessCpuTime() : -1L;

        endReadings.clear();
        for (RaplZone z : zones) {
            try {
                long val = Long.parseLong(Files.readString(z.energyPath).trim());
                endReadings.put(z.energyPath.toString(), val);
            } catch (IOException | NumberFormatException ignored) {
            }
        }

        windowEnded = true;
    }

    @Override
    public String getDescription() {
        return "Intel RAPL Sysfs Energy (PKG/DRAM/CORE) & Process CPU Profiler (per-iteration synchronized)";
    }

    @Override
    public void beforeIteration(BenchmarkParams benchmarkParams, IterationParams iterationParams) {
        activeInstance = this;
        // Odczyt awaryjny (nadpisywany przez markIterationStart() w @Setup(Level.Iteration))
        captureStartSnapshot();
    }

    @Override
    public Collection<? extends Result> afterIteration(BenchmarkParams benchmarkParams, IterationParams iterationParams, IterationResult result) {
        try {
            Map<String, Long> startCopy;
            Map<String, Long> endCopy;
            long wallDeltaNs;
            long cpuStart;
            long cpuEnd;

            synchronized (this) {
                if (!windowEnded) {
                    captureEndSnapshot();
                }
                startCopy = new HashMap<>(startReadings);
                endCopy = new HashMap<>(endReadings);
                wallDeltaNs = wallTimeEndNs - wallTimeStartNs;
                cpuStart = cpuTimeStartNs;
                cpuEnd = cpuTimeEndNs;
            }

            long invocations = Math.max(1L, iterationInvocations.get());
            int iterNum = iterationCounter.incrementAndGet();
            List<Result> results = new ArrayList<>();
            Map<String, Double> domainJoules = new LinkedHashMap<>();

            for (RaplZone z : zones) {
                String key = z.energyPath.toString();
                Long before = startCopy.get(key);
                Long after = endCopy.get(key);
                if (before != null && after != null) {
                    double joules = computeEnergyJoules(before, after, z.maxEnergyRange);
                    domainJoules.merge(z.name, joules, Double::sum);
                }
            }

            for (Map.Entry<String, Double> entry : domainJoules.entrySet()) {
                double joulesPerOp = entry.getValue() / invocations;
                results.add(new ScalarResult("RAPL_" + entry.getKey() + "_Energy", joulesPerOp, "Joules/op", AggregationPolicy.AVG));
            }

            double cpuSecondsPerOp = Double.NaN;
            double cpuUsagePercent = Double.NaN;
            if (osBean != null && cpuStart >= 0 && cpuEnd >= cpuStart && wallDeltaNs > 0) {
                long cpuDeltaNs = cpuEnd - cpuStart;
                cpuSecondsPerOp = (cpuDeltaNs / 1_000_000_000.0) / invocations;
                int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
                cpuUsagePercent = (cpuDeltaNs * 100.0) / (wallDeltaNs * (double) processors);
                results.add(new ScalarResult("CPU_Process_Time", cpuSecondsPerOp, "s/op", AggregationPolicy.AVG));
                results.add(new ScalarResult("CPU_Usage_Percent", cpuUsagePercent, "%", AggregationPolicy.AVG));
            }

            if (rawCsvPath != null && !domainJoules.isEmpty()) {
                appendRawIterationRows(benchmarkParams, iterNum, invocations, wallDeltaNs / 1_000_000_000.0,
                        cpuSecondsPerOp, cpuUsagePercent, domainJoules);
            }

            return results;
        } finally {
            activeInstance = null;
        }
    }

    private void appendRawIterationRows(
            BenchmarkParams benchmarkParams,
            int iteration,
            long invocations,
            double wallSeconds,
            double cpuSecondsPerOp,
            double cpuUsagePercent,
            Map<String, Double> domainJoules
    ) {
        String benchmarkName = (benchmarkParams != null) ? benchmarkParams.getBenchmark() : "UNKNOWN";
        String paramsText = formatParams(benchmarkParams);

        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> entry : domainJoules.entrySet()) {
            double totalJ = entry.getValue();
            double perOpJ = totalJ / invocations;
            double powerW = wallSeconds > 0.0 ? (totalJ / wallSeconds) : Double.NaN;
            sb.append(csvEscape(benchmarkName)).append(',')
                    .append(csvEscape(paramsText)).append(',')
                    .append(iteration).append(',')
                    .append(invocations).append(',')
                    .append(String.format(Locale.ROOT, "%.6f", wallSeconds)).append(',')
                    .append(Double.isFinite(cpuSecondsPerOp) ? String.format(Locale.ROOT, "%.6f", cpuSecondsPerOp) : "").append(',')
                    .append(Double.isFinite(cpuUsagePercent) ? String.format(Locale.ROOT, "%.4f", cpuUsagePercent) : "").append(',')
                    .append(csvEscape(entry.getKey())).append(',')
                    .append(String.format(Locale.ROOT, "%.6f", totalJ)).append(',')
                    .append(String.format(Locale.ROOT, "%.6f", perOpJ)).append(',')
                    .append(Double.isFinite(powerW) ? String.format(Locale.ROOT, "%.4f", powerW) : "")
                    .append('\n');
        }

        synchronized (RAW_CSV_LOCK) {
            try {
                Path parent = rawCsvPath.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                boolean writeHeader = !Files.exists(rawCsvPath) || Files.size(rawCsvPath) == 0L;
                if (writeHeader) {
                    Files.writeString(rawCsvPath, RAW_CSV_HEADER, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                }
                Files.writeString(rawCsvPath, sb.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ignored) {
            }
        }
    }

    private static String formatParams(BenchmarkParams benchmarkParams) {
        if (benchmarkParams == null) {
            return "";
        }
        Collection<String> keys = benchmarkParams.getParamsKeys();
        if (keys == null || keys.isEmpty()) {
            return "";
        }
        List<String> sortedKeys = new ArrayList<>(keys);
        Collections.sort(sortedKeys);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sortedKeys.size(); i++) {
            String k = sortedKeys.get(i);
            if (i > 0) sb.append(';');
            sb.append(k).append('=').append(benchmarkParams.getParam(k));
        }
        return sb.toString();
    }

    private static String csvEscape(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }
}
