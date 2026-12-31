package generator;

import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import model.DataRecord;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.reflect.ReflectData;
import org.apache.parquet.avro.AvroParquetWriter;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.zip.GZIPOutputStream;

public class DatasetsGenerator {

    private static final String[] CATEGORIES = {"ELECTRONICS", "BOOKS", "CLOTHING", "HOME", "SPORTS", "TOYS"};
    private static final String[] REGIONS = {"EU-CENTRAL", "US-EAST", "US-WEST", "AP-SOUTH", "SA-EAST"};
    private static final File DEFAULT_DATA_DIR = new File("datasets");

    public enum ColumnType {
        LONG, INT, DOUBLE, BOOLEAN, STRING;

        public static ColumnType parse(String raw) {
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "LONG", "INT64" -> LONG;
                case "INT", "INTEGER", "INT32" -> INT;
                case "DOUBLE", "FLOAT64", "FLOAT" -> DOUBLE;
                case "BOOL", "BOOLEAN" -> BOOLEAN;
                case "STRING", "STR", "TEXT" -> STRING;
                default -> throw new IllegalArgumentException("Nieobsługiwany typ kolumny: " + raw
                        + " (dozwolone: long, int, double, boolean, string)");
            };
        }
    }

    public record GeneratorConfig(
            File dataDir,
            String sizeLabel,
            long targetRecords,
            long targetBytes,
            int columnCount,
            List<ColumnType> columnTypes,
            long seed
    ) {
        public GeneratorConfig {
            if (dataDir == null) {
                dataDir = DEFAULT_DATA_DIR;
            }
            if (sizeLabel == null || sizeLabel.isBlank()) {
                sizeLabel = targetRecords > 0 ? (targetRecords + "rows") : ((targetBytes / (1024L * 1024L)) + "MB");
            }
            if (targetRecords <= 0 && targetBytes <= 0) {
                throw new IllegalArgumentException("Wymagane targetRecords > 0 lub targetBytes > 0");
            }
            if (columnCount < 1) {
                throw new IllegalArgumentException("Liczba kolumn musi być >= 1 (otrzymano: " + columnCount + ")");
            }
            if (columnTypes == null || columnTypes.isEmpty()) {
                columnTypes = List.of(ColumnType.LONG, ColumnType.STRING, ColumnType.DOUBLE, ColumnType.INT, ColumnType.BOOLEAN);
            } else {
                columnTypes = List.copyOf(columnTypes);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args == null || args.length == 0) {
            // Pełny zakres rozmiarów z opisu projektu (w MB):
            int[] sizesInMB = {10, 50, 100, 500, 1000};
            generateAll(sizesInMB);
            return;
        }

        File outputDir = DEFAULT_DATA_DIR;
        int[] sizesInMB = null;
        long records = 0L;
        long sizeMbCustom = 0L;
        int columns = -1;
        List<ColumnType> types = null;
        String label = null;
        long seed = 42L;

        for (String arg : args) {
            if (arg.equals("--help") || arg.equals("-h")) {
                printUsage();
                return;
            } else if (arg.startsWith("--sizes=")) {
                sizesInMB = Arrays.stream(arg.substring("--sizes=".length()).split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .mapToInt(Integer::parseInt)
                        .toArray();
            } else if (arg.startsWith("--records=")) {
                records = Long.parseLong(arg.substring("--records=".length()).trim());
            } else if (arg.startsWith("--size-mb=")) {
                sizeMbCustom = Long.parseLong(arg.substring("--size-mb=".length()).trim());
            } else if (arg.startsWith("--columns=")) {
                columns = Integer.parseInt(arg.substring("--columns=".length()).trim());
            } else if (arg.startsWith("--types=")) {
                types = Arrays.stream(arg.substring("--types=".length()).split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .map(ColumnType::parse)
                        .toList();
            } else if (arg.startsWith("--output-dir=")) {
                outputDir = new File(arg.substring("--output-dir=".length()).trim());
            } else if (arg.startsWith("--label=")) {
                label = arg.substring("--label=".length()).trim();
            } else if (arg.startsWith("--seed=")) {
                seed = Long.parseLong(arg.substring("--seed=".length()).trim());
            } else {
                throw new IllegalArgumentException("Nieznany parametr: " + arg + " (użyj --help)");
            }
        }

        boolean customSchemaRequested = records > 0 || sizeMbCustom > 0 || columns > 0 || (types != null && !types.isEmpty());
        if (customSchemaRequested) {
            int effectiveColumns = columns > 0 ? columns : (types != null && !types.isEmpty() ? types.size() : 10);
            long targetBytes = sizeMbCustom > 0 ? sizeMbCustom * 1024L * 1024L : 0L;
            long targetRecords = records > 0 ? records : (targetBytes == 0L ? 10_000L : 0L);
            String effectiveLabel = (label != null && !label.isBlank())
                    ? label
                    : (targetRecords > 0
                        ? targetRecords + "rows_" + effectiveColumns + "cols"
                        : sizeMbCustom + "MB_" + effectiveColumns + "cols");
            GeneratorConfig cfg = new GeneratorConfig(
                    outputDir, effectiveLabel, targetRecords, targetBytes, effectiveColumns, types, seed
            );
            generateParameterizedDataset(cfg);
        } else {
            int[] targetSizes = (sizesInMB != null && sizesInMB.length > 0)
                    ? sizesInMB
                    : new int[]{10, 50, 100, 500, 1000};
            generateAll(outputDir, targetSizes);
        }
    }

    private static void printUsage() {
        System.out.println("""
                DatasetsGenerator — generator zbiorów danych tabelarycznych (CSV, JSON, Parquet + GZIP/Snappy)

                Tryb 1 (domyślny schemat DataRecord 10 kolumn pod EnergyBenchmark):
                  java -cp target/benchmarks.jar generator.DatasetsGenerator [--sizes=10,50,100,500,1000] [--output-dir=datasets]

                Tryb 2 (sparametryzowany — liczba rekordów, liczba kolumn, typy danych):
                  java -cp target/benchmarks.jar generator.DatasetsGenerator \\
                    --records=100000 --columns=12 --types=long,string,double,int,boolean \\
                    [--size-mb=50] [--label=custom] [--seed=42] [--output-dir=datasets]

                Dozwolone typy w --types: long, int, double, boolean, string.
                """);
    }

    public static void generateParameterizedDataset(GeneratorConfig config) throws Exception {
        File dataDir = config.dataDir();
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }

        List<ColumnType> resolvedTypes = new ArrayList<>(config.columnCount());
        for (int i = 0; i < config.columnCount(); i++) {
            resolvedTypes.add(config.columnTypes().get(i % config.columnTypes().size()));
        }

        List<String> colNames = new ArrayList<>(config.columnCount());
        Schema avroSchema = buildDynamicAvroSchema(resolvedTypes, colNames);

        String label = config.sizeLabel();
        File csvNone = new File(dataDir, "data_" + label + "_NONE.csv");
        File csvGz = new File(dataDir, "data_" + label + "_GZIP.csv.gz");
        File jsonNone = new File(dataDir, "data_" + label + "_NONE.json");
        File jsonGz = new File(dataDir, "data_" + label + "_GZIP.json.gz");
        File parquetNone = new File(dataDir, "data_" + label + "_NONE.parquet");
        File parquetSnappy = new File(dataDir, "data_" + label + "_SNAPPY.parquet");

        JsonMapper jsonMapper = new JsonMapper();
        Random rand = new Random(config.seed());

        long rowsWritten = 0L;
        long csvBytes = 0L;

        try (
                BufferedWriter csvWriter = Files.newBufferedWriter(csvNone.toPath(), StandardCharsets.UTF_8);
                BufferedWriter csvGzWriter = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(csvGz)), StandardCharsets.UTF_8));
                BufferedWriter jsonWriter = Files.newBufferedWriter(jsonNone.toPath(), StandardCharsets.UTF_8);
                BufferedWriter jsonGzWriter = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(jsonGz)), StandardCharsets.UTF_8));
                ParquetWriter<GenericRecord> pwNone = createParquetWriter(parquetNone, avroSchema, CompressionCodecName.UNCOMPRESSED);
                ParquetWriter<GenericRecord> pwSnappy = createParquetWriter(parquetSnappy, avroSchema, CompressionCodecName.SNAPPY)
        ) {
            while (shouldContinue(rowsWritten, csvBytes, config)) {
                rowsWritten++;
                StringBuilder csvLine = new StringBuilder();
                Map<String, Object> jsonRow = new LinkedHashMap<>(config.columnCount());
                GenericRecord avroRec = new GenericData.Record(avroSchema);

                for (int c = 0; c < config.columnCount(); c++) {
                    String colName = colNames.get(c);
                    ColumnType colType = resolvedTypes.get(c);
                    Object val = generateTypedValue(colType, rowsWritten, c, rand);

                    if (c > 0) {
                        csvLine.append(',');
                    }
                    csvLine.append(val);
                    jsonRow.put(colName, val);
                    avroRec.put(colName, val);
                }

                String csvStr = csvLine.toString();
                csvWriter.write(csvStr);
                csvWriter.newLine();
                csvGzWriter.write(csvStr);
                csvGzWriter.newLine();
                csvBytes += csvStr.getBytes(StandardCharsets.UTF_8).length + 1L;

                String jsonStr = jsonMapper.writeValueAsString(jsonRow);
                jsonWriter.write(jsonStr);
                jsonWriter.newLine();
                jsonGzWriter.write(jsonStr);
                jsonGzWriter.newLine();

                pwNone.write(avroRec);
                pwSnappy.write(avroRec);
            }
        }
        System.out.println("=== Wygenerowano sparametryzowany zbiór '" + label + "': rekordy=" + rowsWritten
                + ", kolumny=" + config.columnCount() + ", typy=" + resolvedTypes + " ===");
    }

    private static boolean shouldContinue(long rowsWritten, long csvBytes, GeneratorConfig config) {
        if (config.targetRecords() > 0 && config.targetBytes() > 0) {
            return rowsWritten < config.targetRecords() && csvBytes < config.targetBytes();
        }
        if (config.targetRecords() > 0) {
            return rowsWritten < config.targetRecords();
        }
        return csvBytes < config.targetBytes();
    }

    private static Schema buildDynamicAvroSchema(List<ColumnType> types, List<String> colNamesOut) {
        List<Schema.Field> fields = new ArrayList<>(types.size());
        for (int i = 0; i < types.size(); i++) {
            String name = "col_" + i;
            colNamesOut.add(name);
            Schema.Type avroType = switch (types.get(i)) {
                case LONG -> Schema.Type.LONG;
                case INT -> Schema.Type.INT;
                case DOUBLE -> Schema.Type.DOUBLE;
                case BOOLEAN -> Schema.Type.BOOLEAN;
                case STRING -> Schema.Type.STRING;
            };
            fields.add(new Schema.Field(name, Schema.create(avroType), null, (Object) null));
        }
        Schema record = Schema.createRecord("ParameterizedRecord", null, "model", false);
        record.setFields(fields);
        return record;
    }

    private static Object generateTypedValue(ColumnType type, long rowId, int colIndex, Random rand) {
        return switch (type) {
            case LONG -> colIndex == 0 ? rowId : (1700000000000L + rand.nextInt(10_000_000));
            case INT -> rand.nextInt(1000);
            case DOUBLE -> Math.round(rand.nextDouble() * 10000.0) / 100.0;
            case BOOLEAN -> rand.nextBoolean();
            case STRING -> (colIndex % 2 == 0)
                    ? CATEGORIES[rand.nextInt(CATEGORIES.length)]
                    : "Payload_Col" + colIndex + "_" + rand.nextInt(99999);
        };
    }

    public static void generateAll(int[] sizesInMB) throws Exception {
        generateAll(DEFAULT_DATA_DIR, sizesInMB);
    }

    public static void generateAll(File dataDir, int[] sizesInMB) throws Exception {
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        generateDimensionTable(dataDir);

        for (int sizeMb : sizesInMB) {
            System.out.println("=== Generowanie zbiorów dla rozmiaru bazowego: " + sizeMb + " MB ===");
            File baseCsv = new File(dataDir, "data_" + sizeMb + "MB_NONE.csv");

            if (!baseCsv.exists()) {
                generateBaseCsvByBytes(baseCsv, sizeMb * 1024L * 1024L);
            }

            convertFormats(baseCsv, dataDir, sizeMb + "MB");
        }
        System.out.println("=== Zakończono generowanie wszystkich zbiorów danych ===");
    }

    public static void generateSampleDataset(File dataDir, String sizeLabel, long targetBytes) throws Exception {
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        generateDimensionTable(dataDir);
        File baseCsv = new File(dataDir, "data_" + sizeLabel + "_NONE.csv");
        generateBaseCsvByBytes(baseCsv, targetBytes);
        convertFormats(baseCsv, dataDir, sizeLabel);
    }

    public static void generateDimensionTable() throws IOException {
        generateDimensionTable(DEFAULT_DATA_DIR);
    }

    public static void generateDimensionTable(File dataDir) throws IOException {
        if (!dataDir.exists()) {
            dataDir.mkdirs();
        }
        File dimFile = new File(dataDir, "departments.csv");
        if (dimFile.exists()) return;
        try (BufferedWriter writer = Files.newBufferedWriter(dimFile.toPath(), StandardCharsets.UTF_8)) {
            for (int i = 1; i <= 100; i++) {
                writer.write(i + ",Department_Name_" + i + "_Extended_Info\n");
            }
        }
    }

    public static Map<Integer, String> loadDimensionTable() throws IOException {
        return loadDimensionTable(DEFAULT_DATA_DIR);
    }

    public static Map<Integer, String> loadDimensionTable(File dataDir) throws IOException {
        Map<Integer, String> map = new HashMap<>();
        File dimFile = new File(dataDir, "departments.csv");
        try (BufferedReader reader = Files.newBufferedReader(dimFile.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] parts = line.split(",");
                map.put(Integer.parseInt(parts[0]), parts[1]);
            }
        }
        return map;
    }

    private static void generateBaseCsvByBytes(File file, long targetBytes) throws IOException {
        Random rand = new Random(42); // Stały seed dla powtarzalności eksperymentów
        CsvMapper mapper = new CsvMapper();
        CsvSchema schema = mapper.schemaFor(DataRecord.class).withoutHeader();
        ObjectWriter writer = mapper.writer(schema);

        long currentBytes = 0;
        long id = 1;

        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(file), 65536)) {
            while (currentBytes < targetBytes) {
                DataRecord record = new DataRecord(
                        id++,
                        CATEGORIES[rand.nextInt(CATEGORIES.length)],
                        Math.round(rand.nextDouble() * 10000.0) / 100.0,
                        rand.nextInt(1000),
                        rand.nextBoolean(),
                        1700000000000L + rand.nextInt(10000000),
                        REGIONS[rand.nextInt(REGIONS.length)],
                        Math.round(rand.nextDouble() * 230.0) / 100.0,
                        "Payload_Text_For_Simulation_Of_IO_Bottleneck_" + rand.nextInt(99999),
                        rand.nextInt(100) + 1
                );
                byte[] bytes = writer.writeValueAsBytes(record);
                bos.write(bytes);
                currentBytes += bytes.length;
            }
        }
    }

    private static void convertFormats(File baseCsv, File dataDir, String sizeLabel) throws Exception {
        CsvMapper csvMapper = new CsvMapper();
        CsvSchema csvSchema = csvMapper.schemaFor(DataRecord.class).withoutHeader();
        JsonMapper jsonMapper = new JsonMapper();

        File csvGz = new File(dataDir, "data_" + sizeLabel + "_GZIP.csv.gz");
        File jsonNone = new File(dataDir, "data_" + sizeLabel + "_NONE.json");
        File jsonGz = new File(dataDir, "data_" + sizeLabel + "_GZIP.json.gz");
        File parquetNone = new File(dataDir, "data_" + sizeLabel + "_NONE.parquet");
        File parquetSnappy = new File(dataDir, "data_" + sizeLabel + "_SNAPPY.parquet");

        if (csvGz.exists() && jsonNone.exists() && jsonGz.exists() && parquetNone.exists() && parquetSnappy.exists()) {
            return;
        }

        Schema avroSchema = ReflectData.get().getSchema(DataRecord.class);

        try (
                BufferedReader csvReader = Files.newBufferedReader(baseCsv.toPath(), StandardCharsets.UTF_8);
                BufferedWriter csvGzWriter = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(csvGz)), StandardCharsets.UTF_8));
                BufferedWriter jsonWriter = Files.newBufferedWriter(jsonNone.toPath(), StandardCharsets.UTF_8);
                BufferedWriter jsonGzWriter = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(new FileOutputStream(jsonGz)), StandardCharsets.UTF_8));
                ParquetWriter<GenericRecord> pwNone = createParquetWriter(parquetNone, avroSchema, CompressionCodecName.UNCOMPRESSED);
                ParquetWriter<GenericRecord> pwSnappy = createParquetWriter(parquetSnappy, avroSchema, CompressionCodecName.SNAPPY)
        ) {
            String line;
            while ((line = csvReader.readLine()) != null) {
                csvGzWriter.write(line);
                csvGzWriter.newLine();

                DataRecord r = csvMapper.readerFor(DataRecord.class).with(csvSchema).readValue(line);

                String jsonLine = jsonMapper.writeValueAsString(r);
                jsonWriter.write(jsonLine);
                jsonWriter.newLine();
                jsonGzWriter.write(jsonLine);
                jsonGzWriter.newLine();

                GenericRecord avroRec = new GenericData.Record(avroSchema);
                avroRec.put("id", r.id);
                avroRec.put("category", r.category);
                avroRec.put("amount", r.amount);
                avroRec.put("score", r.score);
                avroRec.put("active", r.active);
                avroRec.put("timestamp", r.timestamp);
                avroRec.put("region", r.region);
                avroRec.put("tax", r.tax);
                avroRec.put("notes", r.notes);
                avroRec.put("departmentId", r.departmentId);

                pwNone.write(avroRec);
                pwSnappy.write(avroRec);
            }
        }
    }

    // Zapis Parquet przez LocalOutputFile (bez Hadoop FileSystem — działa na JDK 25)
    private static ParquetWriter<GenericRecord> createParquetWriter(File file, Schema schema, CompressionCodecName codec) throws IOException {
        if (file.exists()) {
            file.delete();
        }
        return AvroParquetWriter.<GenericRecord>builder(new LocalOutputFile(file.toPath()))
                .withSchema(schema)
                .withCompressionCodec(codec)
                .build();
    }
}
