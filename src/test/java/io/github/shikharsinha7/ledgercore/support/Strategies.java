package io.github.shikharsinha7.ledgercore.support;

import io.github.shikharsinha7.ledgercore.posting.PostingStrategy;
import io.github.shikharsinha7.ledgercore.posting.Strategy;
import java.util.List;

/**
 * Picks one strategy bean by kind. Tests that run once per strategy ({@code @ParameterizedClass} over
 * {@link Strategy}) inject every strategy and build their own {@code TransferService} on the one being tested.
 */
public final class Strategies {

    private Strategies() {
    }

    public static PostingStrategy find(List<PostingStrategy> all, Strategy kind) {
        return all.stream().filter(strategy -> strategy.kind() == kind).findFirst()
                .orElseThrow(() -> new IllegalStateException("no strategy bean for " + kind));
    }
}
