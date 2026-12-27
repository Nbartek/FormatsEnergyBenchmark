package processor;

import java.io.File;
import java.io.IOException;
import java.util.Map;

public interface DataProcessor {
    // Operacja intensywna I/O (Filtrowanie kolumnowe: active == true && score > 500)
    long filterOperation(File file, boolean compressed) throws IOException;

    // Operacja intensywna CPU (Agregacja i obliczenia matematyczne na kolumnach dla grup)
    Map<String, Double> aggregateOperation(File file, boolean compressed) throws IOException;

    // Operacja o profilu mieszanym (Hash Join z tabelą wymiarów w pamięci i zliczanie długości)
    long joinOperation(File file, boolean compressed, Map<Integer, String> dimensionTable) throws IOException;
}