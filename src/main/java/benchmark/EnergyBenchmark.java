package benchmark;

import generator.DatasetsGenerator;
import processor.CSVProcessor;
import processor.DataProcessor;
import processor.JSONProcessor;
import processor.ParquetProcessor;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime) // Średni czas na 1 pełne przejście pliku; małe zbiory wykonują wiele wywołań na iterację (stabilny odczyt RAPL)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)       // Zgodnie z metodologią: min. 5 iteracji rozgrzewki JIT
@Measurement(iterations = 10, time = 1, timeUnit = TimeUnit.SECONDS) // Zgodnie z metodologią: min. 10 iteracji pomiarowych (min. 1 s/iter)
@Fork(value = 1, jvmArgsAppend = {
        "-Xms4G", "-Xmx4G", // Stały rozmiar sterty by zminimalizować wpływ skalowania pamięci
        "-javaagent:lib/joularjx.jar", // Podpięcie agenta JoularJX w procesie potomnym (pomocniczo)
        "--enable-native-access=ALL-UNNAMED",       // Ucisza ostrzeżenie Snappy (ładowanie biblioteki C++)
        "--sun-misc-unsafe-memory-access=allow",    // Ucisza ostrzeżenie JMH (sun.misc.Unsafe w JDK 24/25)
})
@State(Scope.Benchmark)
public class EnergyBenchmark {

    @Param({"10", "50", "100", "500", "1000"})
    public int sizeMB;

    @Param({"CSV", "JSON", "PARQUET"})
    public String format;

    @Param({"false", "true"})
    public boolean compressed;

    private File targetFile;
    private DataProcessor processor;
    private Map<Integer, String> dimensionTable;

    @Setup(Level.Trial)
    public void setupTrial() throws Exception {
        // Upewniamy się, że plik dla tego rozmiaru istnieje (jeśli nie, dogeneruje go przed pomiarem)
        DatasetsGenerator.generateAll(new int[]{sizeMB});
        dimensionTable = DatasetsGenerator.loadDimensionTable();

        String fileName = buildFileName(sizeMB, format, compressed);
        targetFile = new File("datasets", fileName);

        if (!targetFile.exists()) {
            throw new IllegalStateException("Brak pliku testowego: " + targetFile.getAbsolutePath());
        }

        switch (format) {
            case "CSV" -> processor = new CSVProcessor();
            case "JSON" -> processor = new JSONProcessor();
            case "PARQUET" -> processor = new ParquetProcessor();
            default -> throw new IllegalArgumentException("Nieznany format: " + format);
        }
    }

    @Setup(Level.Iteration)
    public void setupIteration() throws InterruptedException {
        // Wymuszenie GC i krótka pauza przed pomiarem energii — poza oknem pomiarowym RAPL/CPU
        System.gc();
        Thread.sleep(500);
        // Odczyt początkowy RAPL/CPU dokładnie na granicy startu iteracji (pkt 16)
        RaplEnergyProfile.markIterationStart();
    }

    @TearDown(Level.Iteration)
    public void tearDownIteration() {
        // Odczyt końcowy RAPL/CPU dokładnie na granicy końca iteracji (pkt 16)
        RaplEnergyProfile.markIterationEnd();
    }

    private String buildFileName(int size, String fmt, boolean comp) {
        return switch (fmt) {
            case "CSV" -> comp ? "data_" + size + "MB_GZIP.csv.gz" : "data_" + size + "MB_NONE.csv";
            case "JSON" -> comp ? "data_" + size + "MB_GZIP.json.gz" : "data_" + size + "MB_NONE.json";
            case "PARQUET" -> comp ? "data_" + size + "MB_SNAPPY.parquet" : "data_" + size + "MB_NONE.parquet";
            default -> throw new IllegalArgumentException();
        };
    }

    @Benchmark
    public void filterIOIntensive(Blackhole bh) throws IOException {
        long count = processor.filterOperation(targetFile, compressed);
        RaplEnergyProfile.recordInvocation();
        bh.consume(count);
    }

    @Benchmark
    public void aggregateCPUIntensive(Blackhole bh) throws IOException {
        Map<String, Double> result = processor.aggregateOperation(targetFile, compressed);
        RaplEnergyProfile.recordInvocation();
        bh.consume(result);
    }

    @Benchmark
    public void joinMixedProfile(Blackhole bh) throws IOException {
        long sum = processor.joinOperation(targetFile, compressed, dimensionTable);
        RaplEnergyProfile.recordInvocation();
        bh.consume(sum);
    }

    // Punkt wejścia pozwalający na uruchomienie prosto z IntelliJ
    public static void main(String[] args) throws Exception {
        Options opt = new OptionsBuilder()
                .include(EnergyBenchmark.class.getSimpleName())
                .addProfiler(RaplEnergyProfile.class) // Dołączenie profilera RAPL (PKG + DRAM)
                .resultFormat(ResultFormatType.CSV)
                .result("benchmark_results.csv")       // Eksport średnich i błędów (99.9% CI) do CSV pod wykresy
                .build();

        new Runner(opt).run();
    }
}
