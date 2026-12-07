package io.github.shikharsinha7.ledgercore.mutants;

import io.github.shikharsinha7.ledgercore.config.Transactions;
import io.github.shikharsinha7.ledgercore.idempotency.IdempotencyRepository;
import io.github.shikharsinha7.ledgercore.outbox.OutboxRepository;
import io.github.shikharsinha7.ledgercore.posting.AccountRepository;
import io.github.shikharsinha7.ledgercore.posting.JournalRepository;
import io.github.shikharsinha7.ledgercore.posting.PessimisticStrategy;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mutant: PESSIMISTIC without the key claim. Every request runs as if its key were new, so a retry posts again: a
 * double charge. Each posting is still correct on its own, so no money invariant can see it. Only the checks about
 * keys can: a key with two transactions, and answers that don't agree.
 */
public class NoIdempotencyStrategy extends PessimisticStrategy {

    public NoIdempotencyStrategy(Transactions transactions, JdbcClient jdbc, AccountRepository accounts,
                                 JournalRepository journal, OutboxRepository outbox, JsonMapper json) {
        super(transactions, jdbc, new NoKeys(jdbc), accounts, journal, outbox, json);
    }

    /** Claims nothing and stores nothing. */
    private static final class NoKeys extends IdempotencyRepository {

        NoKeys(JdbcClient jdbc) {
            super(jdbc);
        }

        @Override
        public boolean claim(UUID tenantId, String key, String endpoint, byte[] requestHash) {
            return true;
        }

        @Override
        public void finish(UUID tenantId, String key, int status, String body, String resourceId) {
        }
    }
}
