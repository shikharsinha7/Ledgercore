package io.github.shikharsinha7.ledgercore.support;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/** Reads a meter's current value, for tests that check what the code counted. Names are Micrometer's (dots). */
public final class Meters {

    private Meters() {
    }

    /** The counter with this name and these labels (name, value pairs); 0 if it doesn't exist yet. */
    public static double count(MeterRegistry registry, String name, String... tags) {
        Counter counter = registry.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    /** The gauge's value now. Fails if the gauge doesn't exist. */
    public static double gauge(MeterRegistry registry, String name, String... tags) {
        Gauge gauge = registry.get(name).tags(tags).gauge();
        return gauge.value();
    }
}
