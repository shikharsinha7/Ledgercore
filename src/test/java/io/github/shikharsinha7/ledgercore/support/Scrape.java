package io.github.shikharsinha7.ledgercore.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One read of {@code /actuator/prometheus}, parsed: the samples exactly as Prometheus would store them, with their
 * Prometheus names ({@code ledger_requests_total}, not Micrometer's {@code ledger.requests}).
 */
public final class Scrape {

    /** {@code name{label="value",...} 12.0}, or {@code name 12.0} without labels. */
    private static final Pattern SAMPLE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\\{(.*)})?\\s+(\\S+)$");
    private static final Pattern LABEL = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"((?:[^\"\\\\]|\\\\.)*)\"");

    public record Sample(String name, Map<String, String> labels, double value) {
    }

    private final List<Sample> samples = new ArrayList<>();

    private Scrape(String text) {
        for (String line : text.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            Matcher sample = SAMPLE.matcher(line.strip());
            if (!sample.matches()) {
                throw new IllegalArgumentException("not a Prometheus sample: " + line);
            }
            Map<String, String> labels = new LinkedHashMap<>();
            if (sample.group(2) != null) {
                Matcher label = LABEL.matcher(sample.group(2));
                while (label.find()) {
                    labels.put(label.group(1), label.group(2));
                }
            }
            samples.add(new Sample(sample.group(1), labels, Double.parseDouble(sample.group(3))));
        }
    }

    /** Reads the app's metrics now. */
    public static Scrape of(Http http) {
        Http.Response response = http.get("/actuator/prometheus");
        if (response.status() != 200) {
            throw new IllegalStateException("/actuator/prometheus answered " + response.status());
        }
        return new Scrape(response.body());
    }

    /** Every sample name in the scrape. */
    public Set<String> names() {
        Set<String> names = new TreeSet<>();
        samples.forEach(s -> names.add(s.name()));
        return names;
    }

    public List<Sample> samples(String name) {
        return samples.stream().filter(s -> s.name().equals(name)).toList();
    }

    /**
     * The value of the one sample with this name whose labels include these (name, value pairs); 0 when there is none
     * (a counter that hasn't been incremented yet doesn't exist). Fails if more than one sample matches.
     */
    public double value(String name, String... labels) {
        List<Sample> matching = samples(name).stream().filter(s -> hasLabels(s, labels)).toList();
        if (matching.size() > 1) {
            throw new IllegalArgumentException(matching.size() + " samples match " + name + " " + List.of(labels));
        }
        return matching.isEmpty() ? 0 : matching.getFirst().value();
    }

    private static boolean hasLabels(Sample sample, String[] labels) {
        for (int i = 0; i < labels.length; i += 2) {
            if (!labels[i + 1].equals(sample.labels().get(labels[i]))) {
                return false;
            }
        }
        return true;
    }
}
