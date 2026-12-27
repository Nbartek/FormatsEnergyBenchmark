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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class RaplEnergyProfile implements InternalProfiler {

    private static final Path DEFAULT_POWERCAP_DIR = Path.of("/sys/class/powercap");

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
    private final Map<String, Long> beforeReadings = new HashMap<>();
    private final OperatingSystemMXBean osBean;
    private long cpuTimeBeforeNs = -1L;
    private long wallTimeBeforeNs = -1L;

    public RaplEnergyProfile() {
        this(DEFAULT_POWERCAP_DIR);
    }

    RaplEnergyProfile(Path powercapBaseDir) {
        java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        this.osBean = (bean instanceof OperatingSystemMXBean sunBean) ? sunBean : null;
        discoverRaplZones(powercapBaseDir);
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
        if (diff < 0) { // Obsługa przekręcenia licznika sprzętowego (wrap-around)
            diff += maxEnergyRangeUj;
        }
        return diff / 1_000_000.0; // Konwersja z mikro-dżuli (uJ) na Dżule (J)
    }

    List<RaplZone> getDiscoveredZones() {
        return Collections.unmodifiableList(zones);
    }

    @Override
    public String getDescription() {
        return "Intel RAPL Sysfs Energy (PKG/DRAM/CORE) & Process CPU Profiler";
    }

    @Override
    public void beforeIteration(BenchmarkParams benchmarkParams, IterationParams iterationParams) {
        beforeReadings.clear();
        for (RaplZone z : zones) {
            try {
                long val = Long.parseLong(Files.readString(z.energyPath).trim());
                beforeReadings.put(z.energyPath.toString(), val);
            } catch (IOException ignored) {
            }
        }

        wallTimeBeforeNs = System.nanoTime();
        cpuTimeBeforeNs = (osBean != null) ? osBean.getProcessCpuTime() : -1L;
    }

    @Override
    public Collection<? extends Result> afterIteration(BenchmarkParams benchmarkParams, IterationParams iterationParams, IterationResult result) {
        List<Result> results = new ArrayList<>();
        Map<String, Double> domainJoules = new LinkedHashMap<>();

        for (RaplZone z : zones) {
            try {
                long after = Long.parseLong(Files.readString(z.energyPath).trim());
                Long before = beforeReadings.get(z.energyPath.toString());
                if (before != null) {
                    double joules = computeEnergyJoules(before, after, z.maxEnergyRange);
                    domainJoules.merge(z.name, joules, Double::sum);
                }
            } catch (IOException ignored) {
            }
        }

        for (Map.Entry<String, Double> entry : domainJoules.entrySet()) {
            results.add(new ScalarResult("RAPL_" + entry.getKey() + "_Energy", entry.getValue(), "Joules", AggregationPolicy.AVG));
        }

        long wallDeltaNs = System.nanoTime() - wallTimeBeforeNs;
        if (osBean != null && cpuTimeBeforeNs >= 0 && wallDeltaNs > 0) {
            long cpuTimeAfterNs = osBean.getProcessCpuTime();
            if (cpuTimeAfterNs >= cpuTimeBeforeNs) {
                long cpuDeltaNs = cpuTimeAfterNs - cpuTimeBeforeNs;
                double cpuSeconds = cpuDeltaNs / 1_000_000_000.0;
                int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
                double cpuUsagePercent = (cpuDeltaNs * 100.0) / (wallDeltaNs * (double) processors);
                results.add(new ScalarResult("CPU_Process_Time", cpuSeconds, "s", AggregationPolicy.AVG));
                results.add(new ScalarResult("CPU_Usage_Percent", cpuUsagePercent, "%", AggregationPolicy.AVG));
            }
        }

        return results;
    }
}
