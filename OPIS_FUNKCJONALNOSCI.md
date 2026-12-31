# Opis funkcji i funkcjonalności — FormatsEnergyBenchmark

Dokument przedstawia architekturę frameworka **FormatsEnergyBenchmark**, szczegółowy opis wszystkich klas, metod, konfiguracji i skryptu analitycznego oraz podsumowanie zgodności implementacji z założeniami z [description.md](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/description.md).

---

## 1. Przegląd architektury

Framework bada wpływ formatu danych (**CSV**, **JSON**, **Parquet**) oraz kompresji (**NONE**, **GZIP**, **Snappy**) na zużycie energii i wydajność podczas lokalnego przetwarzania zbiorów danych tabelarycznych z wykorzystaniem **Java Streams API**.

```mermaid
flowchart LR
    GEN["DatasetsGenerator\n(generator danych)"] --> DATA["datasets/\nCSV, JSON, Parquet\n+ departments.csv"]
    DATA --> PROC["DataProcessor\nCSV / JSON / Parquet\n(Java Streams API)"]
    PROC --> JMH["EnergyBenchmark\n(JMH: Warmup 5, Meas 10)"]
    RAPL["/sys/class/powercap/intel-rapl"] --> PROF["RaplEnergyProfile\n(PKG / DRAM / CORE + CPU)"]
    RAPL --> JLX["JoularJX Agent\n(lib/joularjx.jar)"]
    PROF --> JMH
    JLX --> JLXOUT["joularjx-result/\n(energia per metoda)"]
    JMH --> CSV["benchmark_results.csv"]
    CSV --> PY["src/main/ResultsPlots.py"]
    PY --> PLOTS["plots/\nwykresy PNG + punkty przecięcia"]
```

### Struktura projektu

| Ścieżka | Rola |
|---|---|
| `src/main/java/model/DataRecord.java` | Model pojedynczego rekordu tabelarycznego (10 kolumn różnych typów) |
| `src/main/java/generator/DatasetsGenerator.java` | Deterministyczny generator zbiorów danych i konwerter formatów |
| `src/main/java/processor/DataProcessor.java` | Wspólny interfejs 3 operacji analitycznych |
| `src/main/java/processor/CSVProcessor.java` | Strumieniowe przetwarzanie CSV / CSV.GZ (Jackson CSV) |
| `src/main/java/processor/JSONProcessor.java` | Strumieniowe przetwarzanie JSON Lines / JSON.GZ (Jackson JSON) |
| `src/main/java/processor/ParquetProcessor.java` | Strumieniowe przetwarzanie Parquet z projekcją kolumnową (AvroParquet bez Hadoop FS) |
| `src/main/java/benchmark/RaplEnergyProfile.java` | Własny profiler JMH odczytujący liczniki RAPL (sysfs) oraz metryki CPU procesu |
| `src/main/java/benchmark/EnergyBenchmark.java` | Definicja benchmarków JMH, parametrów macierzy eksperymentu i integracji z JoularJX |
| `src/main/ResultsPlots.py` | Analiza `benchmark_results.csv`, wyznaczanie punktów przecięcia i generowanie wykresów |
| `config.properties` | Konfiguracja agenta JoularJX |
| `src/main/resources/logback.xml` | Wyciszenie logowania SLF4J/Logback podczas pomiarów |
| `src/test/java/` | Testy jednostkowe JUnit 5 (`ProcessorsTest`, `DatasetsGeneratorTest`, `RaplEnergyProfileTest`) |

---

## 2. Szczegółowy opis komponentów i funkcji

### 2.1. Model danych — `model.DataRecord`
Plik: [DataRecord.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/model/DataRecord.java)

Reprezentuje wiersz zbioru danych tabelarycznych z ustaloną kolejnością kolumn (`@JsonPropertyOrder`) dla spójnej serializacji CSV/JSON/Avro:

| Kolumna | Typ Java | Zastosowanie w eksperymentach |
|---|---|---|
| `id` | `long` | Unikalny identyfikator rekordu |
| `category` | `String` | Klucz grupowania w agregacji i składowa wyniku w operacji join (6 wartości) |
| `amount` | `double` | Argument obliczeń matematycznych w agregacji |
| `score` | `int` | Predykat w filtrowaniu (`score > 500`) oraz argument `Math.sin(score)` w agregacji |
| `active` | `boolean` | Predykat w filtrowaniu (`active == true`) |
| `timestamp` | `long` | Symulowany znacznik czasu (obciążenie szerokości wiersza) |
| `region` | `String` | Dane opisowe (5 regionów) |
| `tax` | `double` | Argument obliczeń matematycznych w agregacji (`amount * tax`) |
| `notes` | `String` | Dłuższy tekst (`Payload_Text_For_Simulation_Of_IO_Bottleneck_*`) symulujący narzut I/O dla formatów wierszowych |
| `departmentId` | `int` | Klucz obcy (1..100) łączony z tabelą wymiarów `departments.csv` |

---

### 2.2. Generator danych — `generator.DatasetsGenerator`
Plik: [DatasetsGenerator.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/generator/DatasetsGenerator.java)

Odpowiada za deterministyczne (`new Random(42)`) wygenerowanie identycznych danych we wszystkich 6 badanych wariantach oraz umożliwia pełną parametryzację (pkt 14):

- `main(String[] args)` — bez argumentów generuje pełny zestaw bazowy (`{10, 50, 100, 500, 1000}` MB) w schemacie `DataRecord`. Obsługuje również parametry CLI:
  - tryb bazowy: `--sizes=1,5,10,50,100,500,1000`, `--output-dir=...`
  - tryb sparametryzowany: `--records=N` (lub `--size-mb=M`), `--columns=K`, `--types=long,string,double,int,boolean`, `--label=...`, `--seed=...`, `--output-dir=...`
- `generateParameterizedDataset(GeneratorConfig config)` — dynamicznie buduje schemat Avro i generuje spójne pliki CSV / CSV.GZ / JSON (NDJSON) / JSON.GZ / Parquet (NONE & SNAPPY) dla zadanej liczby rekordów, liczby kolumn i typów danych (`LONG`, `INT`, `DOUBLE`, `BOOLEAN`, `STRING`).
- `generateAll(int[] sizesInMB)` / `generateAll(File dataDir, int[] sizesInMB)` — tworzy tabelę wymiarów, generuje bazowy plik `data_<SIZE>MB_NONE.csv`, a następnie konwertuje go do pozostałych 5 wariantów. Pomija istniejące pliki.
- `generateSampleDataset(File dataDir, String sizeLabel, long targetBytes)` — generuje mały zestaw testowy o zadanym rozmiarze w bajtach (wykorzystywane w testach jednostkowych).
- `generateDimensionTable(...)` i `loadDimensionTable(...)` — tworzy i wczytuje do pamięci mapę `Map<Integer, String>` ze 100 działami (`departments.csv`) na potrzeby operacji join.
- `createParquetWriter(...)` — tworzy `AvroParquetWriter` w oparciu o `org.apache.parquet.io.LocalOutputFile` (omija Hadoop `FileSystem` i działa poprawnie na JDK 25).

---

### 2.3. Procesory danych — pakiet `processor`

#### Interfejs `processor.DataProcessor`
Plik: [DataProcessor.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/processor/DataProcessor.java)

Definiuje trzy operacje analityczne odpowiadające profilom obciążenia z `description.md`:
1. **`filterOperation(File file, boolean compressed)`** *(profil I/O-intensive)* — zlicza rekordy spełniające warunek `active == true && score > 500`. W formacie kolumnowym Parquet wczytywane są wyłącznie 2 kolumny (`active`, `score`), omijając m.in. szerokie pole `notes`.
2. **`aggregateOperation(File file, boolean compressed)`** *(profil CPU-intensive)* — grupuje rekordy według `category` i sumuje wyrażenie matematyczne `Math.sqrt(amount * tax) + Math.sin(score)`.
3. **`joinOperation(File file, boolean compressed, Map<Integer, String> dimensionTable)`** *(profil mieszany)* — wykonuje hash join po `departmentId` z tabelą wymiarów w pamięci i sumuje długości połączonych łańcuchów `category + "_" + deptName`.

#### Implementacje procesorów
- **`CSVProcessor`** ([CSVProcessor.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/processor/CSVProcessor.java)) — otwiera buforowany strumień (`64 KB`), opcjonalnie owinięty w `GZIPInputStream`, dekoduje wiersze przez Jackson `CsvMapper` (`MappingIterator`) i eksponuje je jako `Stream<DataRecord>`.
- **`JSONProcessor`** ([JSONProcessor.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/processor/JSONProcessor.java)) — analogiczne strumieniowe przetwarzanie plików JSON Lines (`.json` / `.json.gz`) przez `JsonMapper`.
- **`ParquetProcessor`** ([ParquetProcessor.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/processor/ParquetProcessor.java)) — wykorzystuje `AvroParquetReader` z `LocalInputFile`, `PlainParquetConfiguration` oraz `.withDataModel(GenericData.get())`. Dla każdej operacji definiuje minimalną projekcję kolumnową Avro (**Projection Pushdown**: `FILTER_PROJECTION`, `AGGREGATE_PROJECTION`, `JOIN_PROJECTION`), a w `filterOperation()` przekazuje również predykat `FilterCompat.Filter` (**Predicate Pushdown**: `active == true && score > 500`) do czytnika Parquet. Kompresja (`NONE` vs `SNAPPY`) jest rozpoznawana automatycznie z metadanych pliku Parquet.

> **Dlaczego zależności Hadoop widnieją w `pom.xml` na JDK 25?**  
> Kod aplikacji nie używa Hadoop `FileSystem` ani `UserGroupInformation` (które powodują błędy na JDK 24/25) — wszystkie operacje dyskowe Parquet realizuje bezpośrednio przez `LocalInputFile`, `LocalOutputFile` i `PlainParquetConfiguration`. Artefakty `hadoop-common` oraz `hadoop-mapreduce-client-core` są wymagane na classpathie wyłącznie z powodu wewnętrznych sygnatur klas biblioteki `parquet-avro 1.15.2` (np. `ParquetReadOptions$Builder` referencjonujący `FileInputFormat`).

---

### 2.4. Profiler energii i CPU — `benchmark.RaplEnergyProfile`
Plik: [RaplEnergyProfile.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/benchmark/RaplEnergyProfile.java)

Implementuje interfejs `org.openjdk.jmh.profile.InternalProfiler` i mierzy zużycie energii oraz obciążenie CPU w oknie ściśle zsynchronizowanym z iteracją JMH:

- `discoverRaplZones(Path powercapBaseDir)` — skanuje katalog `/sys/class/powercap` w poszukiwaniu stref `intel-rapl:*`, wybiera domeny po nazwie z pliku `name` (`package*` → `PKG`, `dram` → `DRAM`, pozostałe np. `core` → `CORE`) oraz odczytuje `max_energy_range_uj` osobno dla każdej strefy.
- `markIterationStart()` / `markIterationEnd()` / `recordInvocation()` — wywoływane odpowiednio w `@Setup(Level.Iteration)` (już **po** `System.gc()` i `Thread.sleep(500)`), w metodach `@Benchmark` oraz w `@TearDown(Level.Iteration)`, dzięki czemu narzut GC i pauzy nie wchodzi do pomiaru, a energia i czas CPU są normalizowane na pojedyncze wywołanie operacji (`Joules/op`, `s/op`).
- `afterIteration(...)` — oblicza różnice z obsługą przepełnienia licznika (*wrap-around*) osobno dla każdej domeny w `computeEnergyJoules(...)`, normalizuje przez liczbę wywołań i zwraca `ScalarResult` (`RAPL_PKG_Energy`, `RAPL_DRAM_Energy`, `RAPL_CORE_Energy`, `CPU_Process_Time`, `CPU_Usage_Percent` znormalizowane względem wszystkich wątków logicznych CPU).
- Opcjonalny zapis surowych odczytów per iteracja (`-Drapl.rawCsv=<ścieżka>`) — poza oknem pomiarowym dopisuje surowe wartości każdej iteracji (czas, liczba wywołań, energia całkowita i per op, średnia moc `E/t`) do pliku CSV do analizy rozkładów.

---

### 2.5. Benchmark JMH — `benchmark.EnergyBenchmark`
Plik: [EnergyBenchmark.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/benchmark/EnergyBenchmark.java)

Konfiguruje i uruchamia eksperymenty w oparciu o JMH:
- **Tryb pomiaru**: `Mode.AverageTime` (`s/op`) — małe zbiory (10–100 MB) wykonują wiele wywołań w 1-sekundowej iteracji (stabilny odczyt RAPL w scenariuszu ciepłego page cache), duże zbiory (500–1000 MB) wykonują min. 1 pełne przejście na iterację.
- **Metodologia**: `@Warmup(iterations = 5, time = 1s)` + `@Measurement(iterations = 10, time = 1s)` + `@Fork(1)`.
- **Parametry JVM procesu potomnego**:
  - `-Xms4G -Xmx4G` (stały rozmiar sterty eliminujący narzut jej rozszerzania),
  - `-javaagent:lib/joularjx.jar` (profilowanie pomocnicze na poziomie metod),
  - `--enable-native-access=ALL-UNNAMED` i `--sun-misc-unsafe-memory-access=allow` (zgodność ze Snappy i JMH na JDK 25).
- **Cykl życia**:
  - `@Setup(Level.Trial)` — weryfikuje/dogenerowuje dane, ładuje `departments.csv` i tworzy odpowiedni `DataProcessor`.
  - `@Setup(Level.Iteration)` — wywołuje `System.gc()`, pauzę `500 ms`, a następnie `RaplEnergyProfile.markIterationStart()`.
  - `@TearDown(Level.Iteration)` — wywołuje `RaplEnergyProfile.markIterationEnd()`.
- **Metody `@Benchmark`**: `filterIOIntensive`, `aggregateCPUIntensive`, `joinMixedProfile` (przekazują wynik do `Blackhole` i rejestrują wywołanie w `RaplEnergyProfile.recordInvocation()`).
- **`main(String[] args)`**: konfiguruje `Runner` z profilerem `RaplEnergyProfile` i zapisuje wyniki zbiorcze do `benchmark_results.csv`.

---

### 2.6. Konfiguracja agenta JoularJX — `config.properties`
Plik: [config.properties](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/config.properties)

- `filter-method-names=benchmark,processor` — ogranicza raport aplikacji (`app/`) do klas benchmarku i procesorów danych.
- `powermonitor-path=/sys/class/powercap/intel-rapl:0/energy_uj` — ścieżka głównej strefy RAPL (pakiet CPU).
- `save-runtime-data=true`, `track-consumption-evolution=true`, `hide-agent-consumption=true` — zapis danych przebiegu czasowego przy wykluczeniu narzutu samego agenta.

---

### 2.7. Wizualizacja i analiza — `src/main/ResultsPlots.py`
Plik: [ResultsPlots.py](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/ResultsPlots.py)

Skrypt w Pythonie (`pandas`, `matplotlib`, `numpy`) przetwarzający `benchmark_results.csv`:
- **Automatyczna walidacja danych (`validate_benchmark_data`)**: weryfikuje przed generowaniem wykresów (1) energię ≥ 0, (2) `CORE ≤ PKG`, (3) monotoniczność energii względem rozmiaru, (4) `CV < 10%` (konfigurowalne), (5) wiarygodną moc średnią `E/t` (`[1, 300] W`) i zapisuje `validation_report.csv`.
- **Wykrywanie istotnych punktów przecięcia (`find_significant_intersections`)**: wyłącznie na wykresach energii (`RAPL_*_Energy`), dla sensownych par (`wierszowy vs kolumnowy` lub `z kompresją vs bez`), ze zmianą znaku różnicy oraz `|Δ| > 2 SE` w obu sąsiednich punktach; szacowane interpolacją liniową.
- **Wyjście**:
  - wykresy porównawcze `plots/<prefix>_<metric>_<operation>.png` (300 DPI) na skali logarytmicznej osi X (10, 50, 100, 500, 1000 MB) z poprawną legendą linii przerywanych, opisem słupków błędu (`ci999`/`ci95`/`sd`/`se`), liczebnością próby `n`, udziałem DRAM (`RAPL_DRAM_Share`) oraz opcjonalnym trybem wartości względnych (`--relative`),
  - `plots/summary_intersections.csv` — zestawienie istotnych punktów przecięcia,
  - `plots/dataset_sizes.csv` — zestawienie rzeczywistych rozmiarów plików i stopni kompresji dla katalogu `datasets/`.

---

## 3. Zgodność z wytycznymi z `description.md`

| Obszar z `description.md` | Realizacja w projekcie | Uwagi |
|---|---|---|
| Formaty i kompresja (CSV/JSON + GZIP, Parquet + Snappy) | ✅ Pełna | Wszystkie 6 wariantów generowane i testowane pod kątem identyczności wyników |
| Operacje: filtrowanie kolumnowe (I/O), agregacja (CPU), join (mieszany) | ✅ Pełna | Lokalne przetwarzanie w oparciu o Java Streams API + projekcja kolumnowa w Parquet |
| Skala danych: 10, 50, 100, 500, 1000 MB | ✅ Pełna | Aktywny pełny zestaw `{10, 50, 100, 500, 1000}` MB w `DatasetsGenerator` i `EnergyBenchmark` |
| Pomiar energii RAPL (PKG + DRAM) | ✅ Gotowe | `RaplEnergyProfile` obsługuje `PKG`, `DRAM` i pozostałe strefy (np. `CORE`). Obecność `DRAM` zależy od wsparcia sprzętowego procesora (na AMD Ryzen 7 3700U Linux eksportuje `PKG` i `CORE`) |
| Agent JVM JoularJX | ✅ Pełna | Zintegrowany w `@Fork` oraz skonfigurowany w `config.properties` dla pakietów `benchmark,processor` |
| Metodologia JMH (warmup ≥ 5, measurement ≥ 10, statystyki) | ✅ Pełna | 5 warmupów, 10 iteracji pomiarowych, raportowanie średnich i `Score Error (99.9%)` |
| Pomiar czasu wykonania i użycia CPU | ✅ Pełna | Czas (`s/op`) z JMH oraz `CPU_Process_Time` / `CPU_Usage_Percent` w `RaplEnergyProfile` |
| Wizualizacja z punktami przecięcia | ✅ Pełna | `ResultsPlots.py` generuje krzywe skalowania dla każdej operacji i metryki oraz zaznacza punkty przecięcia |
| Rozszerzenie Apache Spark | ⏳ Opcjonalne | Wskazane w `description.md` jako ewentualne rozszerzenie przyszłe |
