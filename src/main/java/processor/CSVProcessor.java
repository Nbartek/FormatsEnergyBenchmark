package processor;

import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import model.DataRecord;

import java.io.*;
import java.util.Map;
import java.util. Spliterators;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.GZIPInputStream;

public class CSVProcessor implements DataProcessor {
    private final CsvMapper mapper = new CsvMapper();
    private final CsvSchema schema = mapper.schemaFor(DataRecord.class).withoutHeader();

    private Stream<DataRecord> createStream(File file, boolean compressed) throws IOException {
        InputStream is = new BufferedInputStream(new FileInputStream(file), 65536);
        if (compressed) {
            is = new GZIPInputStream(is, 65536);
        }
        MappingIterator<DataRecord> iterator = mapper.readerFor(DataRecord.class).with(schema).readValues(is);
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, 0), false)
                .onClose(() -> {
                    try { iterator.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
                });
    }

    @Override
    public long filterOperation(File file, boolean compressed) throws IOException {
        try (Stream<DataRecord> stream = createStream(file, compressed)) {
            return stream.filter(r -> r.active && r.score > 500).count();
        }
    }

    @Override
    public Map<String, Double> aggregateOperation(File file, boolean compressed) throws IOException {
        try (Stream<DataRecord> stream = createStream(file, compressed)) {
            return stream.collect(Collectors.groupingBy(
                    r -> r.category,
                    Collectors.summingDouble(r -> Math.sqrt(r.amount * r.tax) + Math.sin(r.score))
            ));
        }
    }

    @Override
    public long joinOperation(File file, boolean compressed, Map<Integer, String> dimensionTable) throws IOException {
        try (Stream<DataRecord> stream = createStream(file, compressed)) {
            return stream.mapToLong(r -> {
                String deptName = dimensionTable.getOrDefault(r.departmentId, "UNKNOWN");
                return (r.category + "_" + deptName).length();
            }).sum();
        }
    }
}