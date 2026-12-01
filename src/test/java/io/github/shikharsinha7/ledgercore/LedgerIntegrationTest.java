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
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
public @interface LedgerIntegrationTest {
}
