package benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmh.results.Result;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class RaplEnergyProfileTest {

    @Test
    void computeEnergyJoulesHandlesNormalDeltaAndCounterWrapAround() {
        assertEquals(2.5, RaplEnergyProfile.computeEnergyJoules(1_000_000L, 3_500_000L, 100_000_000L), 1e-9);
        assertEquals(1.5, RaplEnergyProfile.computeEnergyJoules(99_000_000L, 500_000L, 100_000_000L), 1e-9);
    }

    @Test
    void normalizeZoneNameMapsStandardDomains() {
        assertEquals("PKG", RaplEnergyProfile.normalizeZoneName("package-0"));
        assertEquals("DRAM", RaplEnergyProfile.normalizeZoneName("dram"));
        assertEquals("CORE", RaplEnergyProfile.normalizeZoneName("core"));
    }

    @Test
    void profilerReadsSimulatedRaplZonesAndReportsEnergyAndCpuMetrics(@TempDir Path tempDir) throws Exception {
        Path pkgDir = Files.createDirectory(tempDir.resolve("intel-rapl:0"));
        Files.writeString(pkgDir.resolve("name"), "package-0\n");
        Files.writeString(pkgDir.resolve("energy_uj"), "10000000\n");
        Files.writeString(pkgDir.resolve("max_energy_range_uj"), "100000000\n");

        Path dramDir = Files.createDirectory(tempDir.resolve("intel-rapl:0:1"));
        Files.writeString(dramDir.resolve("name"), "dram\n");
        Files.writeString(dramDir.resolve("energy_uj"), "5000000\n");
        Files.writeString(dramDir.resolve("max_energy_range_uj"), "50000000\n");

        RaplEnergyProfile profiler = new RaplEnergyProfile(tempDir);
        assertEquals(2, profiler.getDiscoveredZones().size());

        profiler.beforeIteration(null, null);

        // Symulacja zużycia energii: PKG +4.25 J, DRAM +1.20 J
        Files.writeString(pkgDir.resolve("energy_uj"), "14250000\n");
        Files.writeString(dramDir.resolve("energy_uj"), "6200000\n");

        Collection<? extends Result> results = profiler.afterIteration(null, null, null);
        Map<String, Double> scores = results.stream()
                .collect(Collectors.toMap(Result::getLabel, Result::getScore));

        assertEquals(4.25, scores.get("RAPL_PKG_Energy"), 1e-6);
        assertEquals(1.20, scores.get("RAPL_DRAM_Energy"), 1e-6);
        assertTrue(scores.containsKey("CPU_Process_Time"), "Brak metryki CPU_Process_Time");
        assertTrue(scores.containsKey("CPU_Usage_Percent"), "Brak metryki CPU_Usage_Percent");
    }

    @Test
    void profilerSynchronizesWithSetupTearDownWindowAndNormalizesByInvocations(@TempDir Path tempDir) throws Exception {
        Path pkgDir = Files.createDirectory(tempDir.resolve("intel-rapl:0"));
        Files.writeString(pkgDir.resolve("name"), "package-0\n");
        Files.writeString(pkgDir.resolve("energy_uj"), "10000000\n");
        Files.writeString(pkgDir.resolve("max_energy_range_uj"), "100000000\n");

        Path dramDir = Files.createDirectory(tempDir.resolve("intel-rapl:0:1"));
        Files.writeString(dramDir.resolve("name"), "dram\n");
        Files.writeString(dramDir.resolve("energy_uj"), "5000000\n");
        Files.writeString(dramDir.resolve("max_energy_range_uj"), "50000000\n");

        RaplEnergyProfile profiler = new RaplEnergyProfile(tempDir);
        profiler.beforeIteration(null, null);

        // Narzut GC + Thread.sleep(500) PRZED oknem pomiarowym (+5.0 J PKG, +1.5 J DRAM) — musi zostać pominięty
        Files.writeString(pkgDir.resolve("energy_uj"), "15000000\n");
        Files.writeString(dramDir.resolve("energy_uj"), "6500000\n");

        RaplEnergyProfile.markIterationStart();

        // Właściwa iteracja: 4 wywołania operacji, łącznie +2.4 J PKG i +0.6 J DRAM
        for (int i = 0; i < 4; i++) {
            RaplEnergyProfile.recordInvocation();
        }
        Files.writeString(pkgDir.resolve("energy_uj"), "17400000\n");
        Files.writeString(dramDir.resolve("energy_uj"), "7100000\n");

        RaplEnergyProfile.markIterationEnd();

        // Narzut PO zakończeniu iteracji (+3.0 J PKG, +0.9 J DRAM) — musi zostać pominięty
        Files.writeString(pkgDir.resolve("energy_uj"), "20400000\n");
        Files.writeString(dramDir.resolve("energy_uj"), "8000000\n");

        Collection<? extends Result> results = profiler.afterIteration(null, null, null);
        Map<String, Double> scores = results.stream()
                .collect(Collectors.toMap(Result::getLabel, Result::getScore));

        assertEquals(0.60, scores.get("RAPL_PKG_Energy"), 1e-6);
        assertEquals(0.15, scores.get("RAPL_DRAM_Energy"), 1e-6);
    }

    @Test
    void staticLifecycleHooksAreSafeWhenProfilerIsInactive() {
        assertDoesNotThrow(() -> {
            RaplEnergyProfile.markIterationStart();
            RaplEnergyProfile.recordInvocation();
            RaplEnergyProfile.markIterationEnd();
        });
    }

    @Test
    void profilerHandlesMissingPowercapDirectoryGracefully(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("non-existent-powercap");
        RaplEnergyProfile profiler = new RaplEnergyProfile(missing);
        assertTrue(profiler.getDiscoveredZones().isEmpty());
    }

    @Test
    void profilerSkipsZoneWithInvalidEnergyReadingAndKeepsValidZones(@TempDir Path tempDir) throws Exception {
        Path pkgDir = Files.createDirectory(tempDir.resolve("intel-rapl:0"));
        Files.writeString(pkgDir.resolve("name"), "package-0\n");
        Files.writeString(pkgDir.resolve("energy_uj"), "10000000\n");
        Files.writeString(pkgDir.resolve("max_energy_range_uj"), "100000000\n");

        Path brokenPsysDir = Files.createDirectory(tempDir.resolve("intel-rapl:1"));
        Files.writeString(brokenPsysDir.resolve("name"), "psys\n");
        Files.writeString(brokenPsysDir.resolve("energy_uj"), "\n");

        RaplEnergyProfile profiler = new RaplEnergyProfile(tempDir);
        assertEquals(1, profiler.getDiscoveredZones().size());
        assertEquals("PKG", profiler.getDiscoveredZones().get(0).name);
    }

    @Test
    void profilerAppendsRawPerIterationReadingsWhenRawCsvConfigured(@TempDir Path tempDir) throws Exception {
        Path pkgDir = Files.createDirectory(tempDir.resolve("intel-rapl:0"));
        Files.writeString(pkgDir.resolve("name"), "package-0\n");
        Files.writeString(pkgDir.resolve("energy_uj"), "20000000\n");
        Files.writeString(pkgDir.resolve("max_energy_range_uj"), "100000000\n");

        Path rawCsv = tempDir.resolve("raw_iterations.csv");
        RaplEnergyProfile profiler = new RaplEnergyProfile(tempDir, rawCsv);

        profiler.beforeIteration(null, null);
        RaplEnergyProfile.markIterationStart();
        RaplEnergyProfile.recordInvocation();
        RaplEnergyProfile.recordInvocation();
        Files.writeString(pkgDir.resolve("energy_uj"), "23000000\n");
        RaplEnergyProfile.markIterationEnd();
        profiler.afterIteration(null, null, null);

        assertTrue(Files.exists(rawCsv));
        var lines = Files.readAllLines(rawCsv);
        assertEquals(2, lines.size(), "Oczekiwano nagłówka i jednego wiersza iteracji");
        assertTrue(lines.get(0).startsWith("Benchmark,Params,Iteration,Invocations,"));
        assertTrue(lines.get(1).contains(",2,"));
        assertTrue(lines.get(1).contains(",PKG,3.000000,1.500000,"));
    }
}
