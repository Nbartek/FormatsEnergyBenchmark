package processor;

import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import generator.DatasetsGenerator;
import model.DataRecord;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProcessorsTest {

    @TempDir
    static Path tempDir;

    private static File csvNone;
    private static File csvGz;
    private static File jsonNone;
    private static File jsonGz;
    private static File parquetNone;
    private static File parquetSnappy;
    private static Map<Integer, String> dimensionTable;

    private final DataProcessor csvProcessor = new CSVProcessor();
    private final DataProcessor jsonProcessor = new JSONProcessor();
    private final DataProcessor parquetProcessor = new ParquetProcessor();

    @BeforeAll
    static void setUpData() throws Exception {
        File dir = tempDir.toFile();
        DatasetsGenerator.generateSampleDataset(dir, "TEST", 64 * 1024L);
        dimensionTable = DatasetsGenerator.loadDimensionTable(dir);

        csvNone = new File(dir, "data_TEST_NONE.csv");
        csvGz = new File(dir, "data_TEST_GZIP.csv.gz");
        jsonNone = new File(dir, "data_TEST_NONE.json");
        jsonGz = new File(dir, "data_TEST_GZIP.json.gz");
        parquetNone = new File(dir, "data_TEST_NONE.parquet");
        parquetSnappy = new File(dir, "data_TEST_SNAPPY.parquet");
    }

    @Test
    void filterOperationReturnsIdenticalCountsAcrossAllFormatsAndCompressions() throws Exception {
        long expected = csvProcessor.filterOperation(csvNone, false);
        assertTrue(expected > 0, "Oczekiwano co najmniej jednego rekordu spełniającego warunek filtra");

        assertEquals(expected, csvProcessor.filterOperation(csvGz, true), "CSV GZIP");
        assertEquals(expected, jsonProcessor.filterOperation(jsonNone, false), "JSON NONE");
        assertEquals(expected, jsonProcessor.filterOperation(jsonGz, true), "JSON GZIP");
        assertEquals(expected, parquetProcessor.filterOperation(parquetNone, false), "PARQUET NONE");
        assertEquals(expected, parquetProcessor.filterOperation(parquetSnappy, true), "PARQUET SNAPPY");
    }

    @Test
    void aggregateOperationReturnsIdenticalSumsAcrossAllFormatsAndCompressions() throws Exception {
        Map<String, Double> expected = csvProcessor.aggregateOperation(csvNone, false);
        assertFalse(expected.isEmpty(), "Wynik agregacji nie powinien być pusty");

        assertMapsClose(expected, csvProcessor.aggregateOperation(csvGz, true), "CSV GZIP");
        assertMapsClose(expected, jsonProcessor.aggregateOperation(jsonNone, false), "JSON NONE");
        assertMapsClose(expected, jsonProcessor.aggregateOperation(jsonGz, true), "JSON GZIP");
        assertMapsClose(expected, parquetProcessor.aggregateOperation(parquetNone, false), "PARQUET NONE");
        assertMapsClose(expected, parquetProcessor.aggregateOperation(parquetSnappy, true), "PARQUET SNAPPY");
    }

    @Test
    void joinOperationReturnsIdenticalTotalsAcrossAllFormatsAndCompressions() throws Exception {
        long expected = csvProcessor.joinOperation(csvNone, false, dimensionTable);
        assertTrue(expected > 0, "Wynik operacji join powinien być dodatni");

        assertEquals(expected, csvProcessor.joinOperation(csvGz, true, dimensionTable), "CSV GZIP");
        assertEquals(expected, jsonProcessor.joinOperation(jsonNone, false, dimensionTable), "JSON NONE");
        assertEquals(expected, jsonProcessor.joinOperation(jsonGz, true, dimensionTable), "JSON GZIP");
        assertEquals(expected, parquetProcessor.joinOperation(parquetNone, false, dimensionTable), "PARQUET NONE");
        assertEquals(expected, parquetProcessor.joinOperation(parquetSnappy, true, dimensionTable), "PARQUET SNAPPY");
    }

    @Test
    void dataRecordCsvRoundTripPreservesAllFields() throws Exception {
        CsvMapper mapper = new CsvMapper();
        CsvSchema schema = mapper.schemaFor(DataRecord.class).withoutHeader();

        DataRecord original = new DataRecord(
                42L, "BOOKS", 123.45, 777, true,
                1700000001234L, "EU-CENTRAL", 2.15, "Sample_Payload", 17
        );

        String csvLine = mapper.writer(schema).writeValueAsString(original);
        DataRecord parsed = mapper.readerFor(DataRecord.class).with(schema).readValue(csvLine);

        assertEquals(original.id, parsed.id);
        assertEquals(original.category, parsed.category);
        assertEquals(original.amount, parsed.amount, 1e-9);
        assertEquals(original.score, parsed.score);
        assertEquals(original.active, parsed.active);
        assertEquals(original.timestamp, parsed.timestamp);
        assertEquals(original.region, parsed.region);
        assertEquals(original.tax, parsed.tax, 1e-9);
        assertEquals(original.notes, parsed.notes);
        assertEquals(original.departmentId, parsed.departmentId);
    }

    private static void assertMapsClose(Map<String, Double> expected, Map<String, Double> actual, String label) {
        assertEquals(expected.keySet(), actual.keySet(), "Klucze kategorii dla " + label);
        for (Map.Entry<String, Double> entry : expected.entrySet()) {
            assertEquals(entry.getValue(), actual.get(entry.getKey()), 1e-6,
                    "Wartość agregacji dla " + label + " / " + entry.getKey());
        }
    }
}
