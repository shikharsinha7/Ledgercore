import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.ToDoubleFunction;

/**
 * Turns load/bench.sh's results.csv into the benchmark table, in Markdown:
 *
 * <pre>java load/BenchmarkTable.java docs/benchmarks/&lt;date&gt;/results.csv</pre>
 *
 * One row per strategy and traffic shape. Warm-up runs are left out. Throughput and latency are the median of the
 * measured runs with the lowest and highest in brackets; failed attempts and 503s are medians; wrong outcomes are the
 * total over all runs, and anything but 0 there means the numbers in that row don't count.
 *
 * <p>A single Java file with no dependencies, run straight from source (Java 11 and later can do that): it isn't part
 * of the app or its build.
 */
public class BenchmarkTable {

    private static final List<String> STRATEGIES = List.of("PESSIMISTIC", "OPTIMISTIC", "SERIALIZABLE");
    private static final List<String> SHAPES = List.of("uniform", "hot", "duplicates");

    /** One measured run: the columns of results.csv by name. */
    record Run(Map<String, String> columns) {
        String text(String column) {
            String value = columns.get(column);
            if (value == null) {
                throw new IllegalArgumentException("results.csv has no column " + column);
            }
            return value;
        }

        double number(String column) {
            return Double.parseDouble(text(column));
        }

        double failedAttempts() {
            return number("serialization_failures") + number("optimistic_conflicts") + number("lock_timeouts")
                    + number("deadlocks");
        }

        double wrongOutcomes() {
            return number("wrong") + number("reconciliation_findings");
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("usage: java load/BenchmarkTable.java <results.csv>");
            System.exit(2);
        }
        List<Run> runs = read(Path.of(args[0])).stream().filter(r -> !r.text("label").equals("warmup")).toList();
        if (runs.isEmpty()) {
            System.err.println("no measured runs in " + args[0]);
            System.exit(1);
        }

        Map<String, List<Run>> rows = new LinkedHashMap<>();
        runs.stream()
                .sorted(Comparator.comparingInt((Run r) -> order(SHAPES, r.text("shape")))
                        .thenComparingInt(r -> order(STRATEGIES, r.text("strategy"))))
                .forEach(r -> rows.computeIfAbsent(r.text("strategy") + " " + r.text("shape") + " " + r.text("vus"),
                        k -> new ArrayList<>()).add(r));

        Run first = runs.getFirst();
        System.out.printf("%s VUs, %s s per run, %s accounts per run.%n%n", first.text("vus"), first.text("seconds"),
                first.text("accounts"));
        System.out.println("| Strategy | Traffic | VUs | Posted/s | p50 ms | p99 ms | Failed attempts | 503s "
                + "| Wrong outcomes | Runs |");
        System.out.println("|---|---|---|---|---|---|---|---|---|---|");
        for (List<Run> row : rows.values()) {
            Run any = row.getFirst();
            System.out.printf("| %s | %s | %s | %s | %s | %s | %s | %s | %s | %d |%n",
                    any.text("strategy"), any.text("shape"), any.text("vus"),
                    spread(row, r -> r.number("posted_per_s")),
                    spread(row, r -> r.number("p50_ms")),
                    spread(row, r -> r.number("p99_ms")),
                    whole(median(row, Run::failedAttempts)),
                    whole(median(row, r -> r.number("try_again"))),
                    whole(row.stream().mapToDouble(Run::wrongOutcomes).sum()),
                    row.size());
        }
        System.out.println();
        System.out.println("Failed attempts: serialization failures, optimistic conflicts, lock timeouts and deadlocks, "
                + "each followed by a retry or by a 503. Duplicates: every key sent three times; Posted/s counts first "
                + "answers only, so it doesn't compare with the other two shapes.");
    }

    private static List<Run> read(Path csv) throws IOException {
        List<String> lines = Files.readAllLines(csv).stream().filter(l -> !l.isBlank()).toList();
        if (lines.isEmpty()) {
            return List.of();
        }
        String[] header = lines.getFirst().split(",");
        List<Run> runs = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] values = line.split(",", -1);
            if (values.length != header.length) {
                throw new IllegalArgumentException("expected " + header.length + " columns: " + line);
            }
            Map<String, String> columns = new LinkedHashMap<>();
            for (int i = 0; i < header.length; i++) {
                columns.put(header[i], values[i]);
            }
            runs.add(new Run(columns));
        }
        return runs;
    }

    /** "median (lowest-highest)", or just the value for a single run. Plain ASCII, so any terminal shows it. */
    private static String spread(List<Run> row, ToDoubleFunction<Run> value) {
        double[] sorted = row.stream().mapToDouble(value).sorted().toArray();
        String median = decimal(median(sorted));
        return sorted.length == 1 ? median
                : median + " (" + decimal(sorted[0]) + "-" + decimal(sorted[sorted.length - 1]) + ")";
    }

    private static double median(List<Run> row, ToDoubleFunction<Run> value) {
        return median(row.stream().mapToDouble(value).sorted().toArray());
    }

    private static double median(double[] sorted) {
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
    }

    private static String decimal(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static String whole(double value) {
        return String.format(Locale.ROOT, "%.0f", value);
    }

    private static int order(List<String> known, String value) {
        int index = known.indexOf(value);
        return index < 0 ? known.size() : index;
    }
}
