package io.github.shikharsinha7.ledgercore.webhooks;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * When a failed delivery is tried again: 1 s, 5 s, 30 s, 2 min, 10 min, 1 h, 6 h, then every 6 h, until the 10th
 * failure makes it {@code DEAD}. Short waits first, for a blip; long ones later, so an endpoint that's down for a day
 * isn't hammered, and still gets about a day and a half of chances.
 */
public final class DeliverySchedule {

    /** The 10th failed attempt is the last: the delivery becomes DEAD. */
    public static final int MAX_ATTEMPTS = 10;

    private static final List<Duration> WAITS = List.of(Duration.ofSeconds(1), Duration.ofSeconds(5),
            Duration.ofSeconds(30), Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofHours(1),
            Duration.ofHours(6));

    private DeliverySchedule() {
    }

    /** The wait after the {@code failures}-th failed attempt, or empty when that was the last one. */
    public static Optional<Duration> waitAfter(int failures) {
        if (failures >= MAX_ATTEMPTS) {
            return Optional.empty();
        }
        return Optional.of(WAITS.get(Math.min(failures, WAITS.size()) - 1));
    }
}
