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
 * Mutant: PESSIMISTIC that never writes the {@code transaction.posted} event. The money is right and every client
 * gets the right answer; what is lost is the event every downstream system would have heard about the transfer from.
 */
public class NoOutboxStrategy extends PessimisticStrategy {

    public NoOutboxStrategy(Transactions transactions, JdbcClient jdbc, IdempotencyRepository keys,
                            AccountRepository accounts, JournalRepository journal, JsonMapper json) {
        super(transactions, jdbc, keys, accounts, journal, new NoEvents(jdbc), json);
    }

    /** Writes nothing. */
    private static final class NoEvents extends OutboxRepository {

        NoEvents(JdbcClient jdbc) {
            super(jdbc);
        }

        @Override
        public void insert(UUID tenantId, String aggregateType, String aggregateId, String eventType,
                           String payloadJson) {
        }
    }
}
