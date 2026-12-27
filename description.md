# FormatsEnergyBenchmark — Opis projektu

## Cel projektu

Celem projektu jest rozwiązanie problemu informatycznego polegającego na braku narzędzi umożliwiających systematyczną analizę wpływu formatu danych na zużycie energii podczas przetwarzania zbiorów danych.

W praktyce wybór formatu (np. CSV, JSON, Parquet) opiera się głównie na wydajności lub kompatybilności, pomijając aspekt efektywności energetycznej, który ma rosnące znaczenie ekonomiczne i środowiskowe. Dotychczasowe prace z zakresu Green IT koncentrują się przeważnie na ogólnym profilowaniu energetycznym aplikacji, nie dostarczając odpowiedzi na pytanie, przy jakim rozmiarze danych i jakiej operacji przewaga energetyczna formatu kolumnowego nad wierszowym zaczyna się ujawniać oraz czy kompresja przesuwa ten punkt równowagi.

---

## Zakres i architektura frameworka

W ramach projektu opracowywany jest framework eksperymentalny zaimplementowany w technologii **Java**, który umożliwia:

1. **Generowanie zbiorów danych tabelarycznych** o zadanej charakterystyce (liczba rekordów, liczba kolumn, typy danych) oraz ich zapis w formatach:
   - **CSV** (bez kompresji oraz z kompresją **GZIP**),
   - **JSON** (bez kompresji oraz z kompresją **GZIP**),
   - **Parquet** (bez kompresji oraz z kompresją **Snappy**).
2. **Przeprowadzanie zestawu operacji analitycznych** obciążających różne zasoby sprzętowe:
   - **Filtrowanie kolumnowe** — operacja intensywna pod względem **I/O**,
   - **Agregacja** — operacja intensywna pod względem **CPU**,
   - **Join** — operacja o **mieszanym profilu obciążenia**.

Badanie dla każdego formatu wariantu bez kompresji oraz z kompresją domyślną (`GZIP` dla CSV i JSON, `Snappy` dla Parquet) pozwala na analizę kompromisu (*trade-off*) pomiędzy oszczędnością energii na operacjach I/O a dodatkowym kosztem energetycznym dekompresji po stronie CPU.

Przetwarzanie danych realizowane jest w **środowisku lokalnym** z wykorzystaniem **Java Streams API**, co zapewnia pełną kontrolę nad warunkami eksperymentalnymi i eliminuje zmienność wynikającą z rozproszonych środowisk obliczeniowych.

---

## Skala danych i macierz eksperymentów

Eksperymenty przeprowadzane są dla zbiorów danych o rozmiarach bazowych:

- `10 MB`
- `50 MB`
- `100 MB`
- `500 MB`
- `1 GB` (`1000 MB`)

Pozwala to na zbudowanie **krzywych skalowania energetycznego** oraz identyfikację **punktów przecięcia** między formatami.

| Format | Wariant nieskompresowany | Wariant skompresowany | Charakterystyka |
|---|---|---|---|
| **CSV** | `NONE` (`.csv`) | `GZIP` (`.csv.gz`) | Format wierszowy, tekstowy |
| **JSON** | `NONE` (`.json`) | `GZIP` (`.json.gz`) | Format wierszowy, tekstowy (JSON Lines) |
| **Parquet** | `NONE` (`.parquet`) | `SNAPPY` (`.parquet`) | Format kolumnowy, binarny |

---

## Pomiar zużycia energii

- **Intel RAPL (*Running Average Power Limit*)**: odczyt sprzętowych liczników energii za pośrednictwem interfejsu `powercap` sysfs systemu Linux (`/sys/class/powercap/intel-rapl/`).
- **Dekompozycja na domeny**: odczyty rejestrowane są z podziałem na domeny **PKG** (cały pakiet procesora) oraz **DRAM** (pamięć operacyjna — o ile udostępniana przez dany procesor), co pozwala wyjaśnić mechanizm obserwowanych różnic — czy dany format zużywa więcej energii po stronie CPU (narzut kodowania/dekodowania), czy po stronie pamięci i operacji I/O.
- **JoularJX**: agent JVM automatyzujący pomiar na poziomie procesu Java, odczytujący dane RAPL w czasie rzeczywistym i przypisujący zużycie energii do monitorowanego procesu.

---

## Metodologia eksperymentalna

- **Framework pomiarowy**: **JMH** (*Java Microbenchmark Harness*), zapewniający powtarzalność i kontrolę warunków benchmarku oraz pomiar czasu wykonania.
- **Rozgrzewka JVM (*warmup*)**: co najmniej **5 iteracji** odrzucanych przed właściwym pomiarem w celu stabilizacji kompilacji JIT.
- **Pomiary właściwe**: minimum **10 powtórzeń** każdego pomiaru właściwego.
- **Izolacja środowiska wykonawczego**: wyłączenie zbędnych procesów i usług systemowych oraz stabilizacja częstotliwości CPU (np. governor `performance`).
- **Raportowanie wyników**: wartości średnie oraz odchylenia standardowe / przedziały ufności.

---

## Analiza i wizualizacja wyników

Zebrane dane:
- zużycie energii w domenach **PKG** i **DRAM** (oraz pozostałych dostępnych, np. `CORE`),
- **czas wykonania**,
- **użycie CPU**,

są analizowane i prezentowane w formie wykresów porównawczych — w szczególności **krzywych zależności energii od rozmiaru danych z zaznaczonymi punktami przecięcia między formatami**, osobno dla każdego typu operacji. Wizualizacja umożliwia identyfikację warunków, w których dany format staje się najbardziej efektywny energetycznie, oraz sformułowanie praktycznych rekomendacji doboru formatu danych w zależności od typu operacji i skali przetwarzania.

---

## Możliwe rozszerzenia

W rozszerzonej wersji projektu możliwe jest powtórzenie wybranych eksperymentów w środowisku **Apache Spark** w celu weryfikacji, czy zaobserwowane zależności przenoszą się na przetwarzanie rozproszone.
