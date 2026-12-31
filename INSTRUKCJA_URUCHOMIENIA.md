# Instrukcja uruchomienia — FormatsEnergyBenchmark

Ten dokument opisuje krok po kroku sposób przygotowania środowiska, uruchomienia testów, wygenerowania danych, przeprowadzenia pomiarów energetycznych (JMH + Intel RAPL + JoularJX) oraz wygenerowania wykresów w Pythonie.

---

## 1. Wymagania wstępne

- **System operacyjny**: Linux z interfejsem `powercap` / `intel-rapl` (`/sys/class/powercap/intel-rapl/`).
- **Java**: **JDK 25** (np. `/home/bartekmint/.jdks/openjdk-25.0.2`).
  > **Uwaga:** Jeśli domyślne `java` w systemie to starsza wersja (np. JDK 21), ustaw zmienną `JAVA_HOME` przed uruchomieniem Mavena lub Javy z terminala.
- **Maven**: Apache Maven 3.8+.
- **Python**: Python 3.10+ wraz ze środowiskiem wirtualnym (`src/main/.venv`) oraz pakietami z `requirements.txt` (`pandas`, `matplotlib`, `numpy`).
- **Narzędzia systemowe**: `cpupower` (do zarządzania governorem CPU).
- **Agent JoularJX**: plik `lib/joularjx.jar` oraz konfiguracja `config.properties` w katalogu głównym projektu.

---

## 2. Konfiguracja systemu (wymagana po każdym restarcie komputera)

Liczniki sprzętowe Intel RAPL w `/sys/class/powercap/intel-rapl/` domyślnie są czytelne wyłącznie dla użytkownika `root`. Aby uniknąć uruchamiania całego procesu Java/IDE z `sudo`, oraz aby ustabilizować częstotliwość procesora podczas benchmarku, wykonaj **po każdym restarcie komputera** następujące dwa polecenia:

```bash
# 1. Nadanie uprawnień do odczytu liczników energii RAPL bez uruchamiania benchmarku w sudo
sudo chmod -R a+r /sys/class/powercap/intel-rapl/

# 2. Ustawienie governora CPU w tryb performance (stabilizacja częstotliwości zegara)
sudo cpupower frequency-set -g performance
```

### Weryfikacja konfiguracji przed pomiarem

```bash
# Sprawdzenie dostępnych stref RAPL i możliwości ich odczytu bez sudo
for d in /sys/class/powercap/intel-rapl:*; do
  echo "$d -> $(cat "$d/name"): $(cat "$d/energy_uj") uJ"
done

# Sprawdzenie aktywnego governora CPU (powinno wypisać: performance)
cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor
```

### Dobre praktyki izolacji środowiska
- Zamknij zbędne aplikacje (przeglądarkę, komunikatory, aktualizacje w tle).
- Pracuj na zasilaniu sieciowym (nie na baterii).
- Po zakończeniu serii eksperymentów możesz przywrócić domyślny tryb oszczędzania energii:
  ```bash
  sudo cpupower frequency-set -g schedutil
  ```

---

## 3. Ustawienie JDK 25 w terminalu

W bieżącej sesji terminala wskaż instalację JDK 25:

```bash
export JAVA_HOME=/home/bartekmint/.jdks/openjdk-25.0.2
export PATH="$JAVA_HOME/bin:$PATH"
java -version
```

W **IntelliJ IDEA** sprawdź, czy Project SDK jest ustawiony na `openjdk-25` (`File -> Project Structure -> Project -> SDK`).

---

## 4. Testy jednostkowe i budowanie projektu

### Uruchomienie testów jednostkowych (JUnit 5)

```bash
mvn test
```

Testy weryfikują w izolowanym katalogu tymczasowym:
- poprawność i identyczność wyników dla wszystkich 6 wariantów (`CSV`, `CSV.GZ`, `JSON`, `JSON.GZ`, `PARQUET NONE`, `PARQUET SNAPPY`) w operacjach `filter`, `aggregate` i `join`,
- poprawność generowania i odczytu tabeli wymiarów (`departments.csv`),
- mechanizm obliczania energii RAPL (w tym obsługę przepełnienia licznika *wrap-around*) oraz odczyt metryk CPU.

### Zbudowanie wykonywalnego pliku JAR (`target/benchmarks.jar`)

```bash
mvn clean package
```

> Jeśli chcesz pominąć testy przy ponownym pakowaniu: `mvn clean package -DskipTests`.

---

## 5. Generowanie zbiorów danych

Zbiory danych trafiają do katalogu `datasets/`. Dla każdego rozmiaru bazowego powstają 6 plików:
- `data_<SIZE>MB_NONE.csv`, `data_<SIZE>MB_GZIP.csv.gz`
- `data_<SIZE>MB_NONE.json`, `data_<SIZE>MB_GZIP.json.gz`
- `data_<SIZE>MB_NONE.parquet`, `data_<SIZE>MB_SNAPPY.parquet`
- oraz wspólna tabela wymiarów `departments.csv`.

### Uruchomienie generatora
- **Z IntelliJ IDEA**: uruchom metodę `main` w klasie [DatasetsGenerator.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/generator/DatasetsGenerator.java).
- **Z terminala** (po zbudowaniu projektu):
  ```bash
  # Domyślny zakres benchmarku (10, 50, 100, 500, 1000 MB, 10 kolumn DataRecord)
  java --enable-native-access=ALL-UNNAMED -cp target/benchmarks.jar generator.DatasetsGenerator

  # Własne progi rozmiarów (np. z dodatkowymi punktami 1 MB i 5 MB)
  java --enable-native-access=ALL-UNNAMED -cp target/benchmarks.jar generator.DatasetsGenerator --sizes=1,5,10,50,100,500,1000

  # Tryb sparametryzowany: zadana liczba rekordów, kolumn i typów danych
  java --enable-native-access=ALL-UNNAMED -cp target/benchmarks.jar generator.DatasetsGenerator \
    --records=100000 --columns=12 --types=long,string,double,int,boolean --label=custom
  ```

### Pełny zakres rozmiarów eksperymentalnych
Domyślnie aktywny jest pełny zestaw rozmiarów opisany w `description.md` (`10, 50, 100, 500, 1000` MB) zarówno w [DatasetsGenerator.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/generator/DatasetsGenerator.java), jak i w [EnergyBenchmark.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/benchmark/EnergyBenchmark.java). Przy szybkich testach możesz zawęzić rozmiar parametrem JMH `-p sizeMB=10,50`.

> **Wskazówka:** `EnergyBenchmark` automatycznie wywołuje `DatasetsGenerator.generateAll(...)` w `@Setup(Level.Trial)`, jeśli dla danego rozmiaru brakuje plików w `datasets/`.

---

## 6. Uruchamianie benchmarków (JMH + RAPL + JoularJX)

> **Ważne:** Uruchamiaj zawsze z **katalogu głównego projektu**, ponieważ ścieżki `lib/joularjx.jar`, `config.properties`, `datasets/` oraz `benchmark_results.csv` są względne wobec katalogu roboczego.

### Sposób A — Z IntelliJ IDEA (zalecany do szybkiej pracy)
1. Upewnij się, że `Working directory` w konfiguracji uruchomieniowej wskazuje katalog główny projektu (`FormatsEnergyBenchmark`).
2. Uruchom `main()` w klasie [EnergyBenchmark.java](file:///home/bartekmint/IdeaProjects/FormatsEnergyBenchmark/src/main/java/benchmark/EnergyBenchmark.java).

### Sposób B — Z terminala (przez zbudowany `target/benchmarks.jar`)

Pełne uruchomienie zgodnie z konfiguracją klasy `EnergyBenchmark` (5 warmupów, 10 iteracji pomiarowych, profiler `RaplEnergyProfile` + agent `JoularJX`, eksport do `benchmark_results.csv`):

```bash
java --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow \
  -cp target/benchmarks.jar benchmark.EnergyBenchmark
```

Lub bezpośrednio przez `org.openjdk.jmh.Main` (pozwala wygodnie nadpisywać parametry z linii poleceń, np. wybrać pojedynczy format lub szybki przebieg testowy):

```bash
# Szybki test dymny (1 warmup, 1 iteracja, tylko PARQUET 10 MB, bez nadpisywania benchmark_results.csv)
java --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow \
  -jar target/benchmarks.jar EnergyBenchmark \
  -wi 1 -i 1 -f 1 -p sizeMB=10 -p format=PARQUET \
  -prof benchmark.RaplEnergyProfile \
  -rf csv -rff /tmp/smoke_results.csv
```

### Pliki wynikowe po benchmarku
- `benchmark_results.csv` — tabela wyników JMH (czas wykonania `s/op`, energia `RAPL_PKG_Energy`, `RAPL_DRAM_Energy`/`RAPL_CORE_Energy`, czas i użycie CPU `CPU_Process_Time`, `CPU_Usage_Percent` oraz przedziały błędu `Score Error (99.9%)`).
- `joularjx-result/<PID>-<TIMESTAMP>/` — szczegółowe raporty energetyczne na poziomie metod (w tym przefiltrowane metody z pakietów `benchmark` i `processor` w podkatalogu `app/`).

---

## 7. Generowanie wykresów (Python)

### Przygotowanie środowiska Python (jeśli brak `.venv`)

W projekcie znajduje się gotowe środowisko wirtualne `src/main/.venv`. Jeśli uruchamiasz projekt na nowym komputerze, utwórz środowisko i zainstaluj zależności:

```bash
python3 -m venv src/main/.venv
src/main/.venv/bin/pip install -r requirements.txt
```

### Uruchomienie skryptu generującego wykresy

```bash
src/main/.venv/bin/python src/main/ResultsPlots.py --forks 1
```

Skrypt automatycznie:
1. Wczytuje `benchmark_results.csv` z katalogu głównego projektu i wykonuje automatyczną walidację danych (`validation_report.csv`: energia ≥ 0, `CORE ≤ PKG`, monotoniczność, `CV < 10%`, moc średnia `E/t`).
2. Generuje wykresy PNG (300 DPI) na skali logarytmicznej osi X w katalogu `plots/` dla każdej operacji i metryki (`PKG`, `DRAM`, `DRAM_Share`, `CORE`, czas wykonania, `CPU%`, czas CPU) wraz z opisem słupków błędu i liczebności próby `n`.
3. Wyznacza i zaznacza na wykresach energii **statystycznie istotne punkty przecięcia** (`|Δ| > 2 SE`, zmiana znaku, sensowne pary) oraz zapisuje je w `plots/summary_intersections.csv`.
4. Zestawia rzeczywiste rozmiary plików i stopnie kompresji z katalogu `datasets/` w `plots/dataset_sizes.csv`.

### Opcjonalne parametry skryptu

```bash
# Własny plik wejściowy, katalog wyjściowy, słupki ±1 SD oraz tryb wartości względnych względem CSV (NONE)
src/main/.venv/bin/python src/main/ResultsPlots.py \
  --input benchmark_results.csv \
  --output-dir plots \
  --forks 1 \
  --error-bars sd \
  --datasets-dir datasets \
  --relative
```

---

## 8. Rozwiązywanie typowych problemów

| Problem | Przyczyna | Rozwiązanie |
|---|---|---|
| Brak metryk `RAPL_*` w wynikach lub ostrzeżenie `[RaplEnergyProfile] UWAGA: ...` | Brak uprawnień odczytu do `/sys/class/powercap/intel-rapl/` (resetują się po restarcie) | Uruchom `sudo chmod -R a+r /sys/class/powercap/intel-rapl/` |
| Brak domeny `RAPL_DRAM_Energy` (jest `PKG` i `CORE`) | Ograniczenie sprzętowe procesora (np. mobilne procesory AMD Ryzen udostępniają `package-0` i `core`, ale nie eksportują licznika `dram`) | Zachowanie normalne; na procesorach Intel/serwerowych wspierających strefę `dram` metryka pojawi się automatycznie |
| Błąd kompilacji `invalid target release: 25` | Maven używa systemowego JDK 21 zamiast JDK 25 | Ustaw `export JAVA_HOME=/home/bartekmint/.jdks/openjdk-25.0.2` |
| Puste pliki w `joularjx-result/.../app/` | Zła wartość `filter-method-names` w `config.properties` | Upewnij się, że `config.properties` zawiera `filter-method-names=benchmark,processor` |
| Ostrzeżenia `Restricted method` lub `sun.misc.Unsafe` na JDK 25 | Ograniczenia dostępu natywnego (Snappy) i JMH w JDK 24/25 | Używaj flag `--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow` (w `EnergyBenchmark` są już zaszyte w `@Fork`) |
