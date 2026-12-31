package processor;

import org.apache.avro.Schema;
import org.apache.avro.SchemaBuilder;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.avro.AvroReadSupport;
import org.apache.parquet.filter2.compat.FilterCompat;
import org.apache.parquet.hadoop.ParquetReader;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Spliterators;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static org.apache.parquet.filter2.predicate.FilterApi.and;
import static org.apache.parquet.filter2.predicate.FilterApi.booleanColumn;
import static org.apache.parquet.filter2.predicate.FilterApi.eq;
import static org.apache.parquet.filter2.predicate.FilterApi.gt;
import static org.apache.parquet.filter2.predicate.FilterApi.intColumn;

public class ParquetProcessor implements DataProcessor {

    private static final Schema FILTER_PROJECTION = SchemaBuilder.record("DataRecord").namespace("model")
            .fields()
            .requiredBoolean("active")
            .requiredInt("score")
            .endRecord();

    // Predicate Pushdown: filtrowanie po statystykach grup wierszy oraz na poziomie czytnika Parquet
    private static final FilterCompat.Filter FILTER_PREDICATE = FilterCompat.get(
            and(eq(booleanColumn("active"), Boolean.TRUE), gt(intColumn("score"), 500))
    );

    private static final Schema AGGREGATE_PROJECTION = SchemaBuilder.record("DataRecord").namespace("model")
            .fields()
            .requiredString("category")
            .requiredDouble("amount")
            .requiredDouble("tax")
            .requiredInt("score")
            .endRecord();

    private static final Schema JOIN_PROJECTION = SchemaBuilder.record("DataRecord").namespace("model")
            .fields()
            .requiredString("category")
            .requiredInt("departmentId")
            .endRecord();

    private Stream<GenericRecord> createStream(File file, Schema projectionSchema, FilterCompat.Filter filter) throws IOException {
        // Używamy PlainParquetConfiguration i LocalInputFile - ZERO wywołań do Hadoopa!
        org.apache.parquet.conf.ParquetConfiguration conf = new org.apache.parquet.conf.PlainParquetConfiguration();
        conf.set(AvroReadSupport.AVRO_REQUESTED_PROJECTION, projectionSchema.toString());

        ParquetReader.Builder<GenericRecord> builder = AvroParquetReader.<GenericRecord>builder(
                        new org.apache.parquet.io.LocalInputFile(file.toPath()), conf)
                .withDataModel(GenericData.get());
        if (filter != null) {
            builder = builder.withFilter(filter);
        }
        ParquetReader<GenericRecord> reader = builder.build();

        Iterator<GenericRecord> iterator = new Iterator<>() {
            private GenericRecord nextRecord = null;
            private boolean finished = false;

            @Override
            public boolean hasNext() {
                if (finished) return false;
                if (nextRecord != null) return true;
                try {
                    nextRecord = reader.read();
                    if (nextRecord == null) {
                        finished = true;
                        return false;
                    }
                    return true;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public GenericRecord next() {
                if (!hasNext()) throw new NoSuchElementException();
                GenericRecord current = nextRecord;
                nextRecord = null;
                return current;
            }
        };

        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, 0), false)
                .onClose(() -> {
                    try { reader.close(); } catch (IOException e) { throw new UncheckedIOException(e); }
                });
    }

    @Override
    public long filterOperation(File file, boolean compressed) throws IOException {
        try (Stream<GenericRecord> stream = createStream(file, FILTER_PROJECTION, FILTER_PREDICATE)) {
            return stream.filter(r -> (Boolean) r.get("active") && (Integer) r.get("score") > 500).count();
        }
    }

    @Override
    public Map<String, Double> aggregateOperation(File file, boolean compressed) throws IOException {
        try (Stream<GenericRecord> stream = createStream(file, AGGREGATE_PROJECTION, null)) {
            return stream.collect(Collectors.groupingBy(
                    r -> r.get("category").toString(),
                    Collectors.summingDouble(r -> {
                        double amount = (Double) r.get("amount");
                        double tax = (Double) r.get("tax");
                        int score = (Integer) r.get("score");
                        return Math.sqrt(amount * tax) + Math.sin(score);
                    })
            ));
        }
    }

    @Override
    public long joinOperation(File file, boolean compressed, Map<Integer, String> dimensionTable) throws IOException {
        try (Stream<GenericRecord> stream = createStream(file, JOIN_PROJECTION, null)) {
            return stream.mapToLong(r -> {
                int deptId = (Integer) r.get("departmentId");
                String cat = r.get("category").toString();
                String deptName = dimensionTable.getOrDefault(deptId, "UNKNOWN");
                return (cat + "_" + deptName).length();
            }).sum();
        }
    }
}