package io.github.shikharsinha7.ledgercore.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DeliveryScheduleTest {

    @Test
    void theWaitsGrowThenStayAtSixHoursUntilTheTenthFailureEndsIt() {
        assertThat(IntStream.rangeClosed(1, 10).mapToObj(DeliverySchedule::waitAfter)).containsExactly(
                Optional.of(Duration.ofSeconds(1)), Optional.of(Duration.ofSeconds(5)),
                Optional.of(Duration.ofSeconds(30)), Optional.of(Duration.ofMinutes(2)),
                Optional.of(Duration.ofMinutes(10)), Optional.of(Duration.ofHours(1)), Optional.of(Duration.ofHours(6)),
                Optional.of(Duration.ofHours(6)), Optional.of(Duration.ofHours(6)), Optional.empty());
    }
}
