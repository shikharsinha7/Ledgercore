package io.github.shikharsinha7.ledgercore;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Marks a test class that runs against the full app and a real PostgreSQL 16.
 *
 * <p>Every class with this annotation has the same Spring test configuration, so Spring builds the context once and
 * caches it: all of them share one application context and one PostgreSQL container. A class that combined
 * {@code @SpringBootTest} options differently would get its own context and start a second container.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // The expiry sweeper's schedule is off: a hold a test moves past its deadline must stay ACTIVE until the
        // test acts on it. ExpirySweeperTest calls the sweeper directly; ExpirySweepScheduleTest checks the schedule.
        // The outbox publisher's schedule is off too: the publisher tests run their own publishers on a database of
        // their own, and a publisher here would be the one holding the lock.
        properties = {"ledger.holds.sweep=false", "ledger.events.publish=false",
                "ledger.admin-token=" + LedgerIntegrationTest.ADMIN_TOKEN})
@Import(TestcontainersConfiguration.class)
public @interface LedgerIntegrationTest {

    /** The admin token the test app accepts on {@code /admin}. */
    String ADMIN_TOKEN = "test-admin-token";
}
