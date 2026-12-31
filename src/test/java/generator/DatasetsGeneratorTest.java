package generator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DatasetsGeneratorTest {

    @Test
    void generateAndLoadDimensionTableCreates100Departments(@TempDir Path tempDir) throws Exception {
        File dir = tempDir.toFile();
        DatasetsGenerator.generateDimensionTable(dir);

        File dimFile = new File(dir, "departments.csv");
        assertTrue(dimFile.exists() && dimFile.length() > 0);

        Map<Integer, String> table = DatasetsGenerator.loadDimensionTable(dir);
        assertEquals(100, table.size());
        assertEquals("Department_Name_1_Extended_Info", table.get(1));
        assertEquals("Department_Name_100_Extended_Info", table.get(100));
    }

    @Test
    void generateSampleDatasetCreatesAllSixFormatVariants(@TempDir Path tempDir) throws Exception {
        File dir = tempDir.toFile();
        DatasetsGenerator.generateSampleDataset(dir, "UNIT", 32 * 1024L);

        List<String> expectedFiles = List.of(
                "departments.csv",
                "data_UNIT_NONE.csv",
                "data_UNIT_GZIP.csv.gz",
                "data_UNIT_NONE.json",
                "data_UNIT_GZIP.json.gz",
                "data_UNIT_NONE.parquet",
                "data_UNIT_SNAPPY.parquet"
        );

        for (String name : expectedFiles) {
            File f = new File(dir, name);
            assertTrue(f.exists(), "Brak oczekiwanego pliku: " + name);
            assertTrue(f.length() > 0, "Plik nie powinien być pusty: " + name);
        }
    }

    @Test
    void generateParameterizedDatasetRespectsRecordCountColumnsAndTypes(@TempDir Path tempDir) throws Exception {
        File dir = tempDir.toFile();
        DatasetsGenerator.GeneratorConfig cfg = new DatasetsGenerator.GeneratorConfig(
                dir,
                "CUSTOM",
                25L,
                0L,
                6,
                List.of(
                        DatasetsGenerator.ColumnType.LONG,
                        DatasetsGenerator.ColumnType.STRING,
                        DatasetsGenerator.ColumnType.DOUBLE,
                        DatasetsGenerator.ColumnType.INT,
                        DatasetsGenerator.ColumnType.BOOLEAN
                ),
                123L
        );

        DatasetsGenerator.generateParameterizedDataset(cfg);

        File csvFile = new File(dir, "data_CUSTOM_NONE.csv");
        File jsonFile = new File(dir, "data_CUSTOM_NONE.json");
        File parquetFile = new File(dir, "data_CUSTOM_SNAPPY.parquet");

        assertTrue(csvFile.exists() && csvFile.length() > 0);
        assertTrue(jsonFile.exists() && jsonFile.length() > 0);
        assertTrue(parquetFile.exists() && parquetFile.length() > 0);

        List<String> csvLines = java.nio.file.Files.readAllLines(csvFile.toPath());
        assertEquals(25, csvLines.size(), "Oczekiwano dokładnie 25 rekordów w CSV");
        assertEquals(6, csvLines.get(0).split(",").length, "Oczekiwano dokładnie 6 kolumn w CSV");

        List<String> jsonLines = java.nio.file.Files.readAllLines(jsonFile.toPath());
        assertEquals(25, jsonLines.size(), "Oczekiwano dokładnie 25 rekordów w NDJSON");
        assertTrue(jsonLines.get(0).contains("\"col_5\""), "Oczekiwano 6. kolumny col_5 w JSON");
    }
}
