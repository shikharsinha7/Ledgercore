package io.github.shikharsinha7.ledgercore.posting;

import org.springframework.stereotype.Service;

/** The entry point for moving money. The API and the tests call this, never a strategy directly. */
@Service
public class TransferService {

    private final PostingStrategy strategy;

    public TransferService(PostingStrategy strategy) {
        this.strategy = strategy;
    }

    public PostingResult transfer(TransferCommand command) {
        return strategy.postOnce(command);
    }
}
