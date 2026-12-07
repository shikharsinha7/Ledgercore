package io.github.shikharsinha7.ledgercore.invariants;

import io.github.shikharsinha7.ledgercore.invariants.InvariantSuite.Outcome;
import io.github.shikharsinha7.ledgercore.invariants.Workload.Operation;
import io.github.shikharsinha7.ledgercore.posting.PostingResult;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.KeyReused;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Posted;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Rejected;
import io.github.shikharsinha7.ledgercore.posting.PostingResult.Replayed;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks what every request of a run got back, key by key: the part of L-INV-5 and L-INV-6 that only the answers can
 * show.
 *
 * <p>For each key, at most one request may be answered as new (posted, or refused by a business rule). That one is
 * the key's original, whichever request it was: a copy or a mismatch can arrive first and win. Then every replay must
 * be for the same request and carry the original's status and body; every "key reused" must be for a different
 * request; and the key has exactly one transaction if its original posted, none otherwise. Requests that got
 * {@code TRY_AGAIN} or {@code REQUEST_IN_PROGRESS} were promised nothing, so nothing is asked of them, except that
 * they moved no money, which the transaction count covers.
 */
final class Answers {

    private Answers() {
    }

    static List<String> check(List<Operation> operations, List<Outcome> outcomes, Map<String, Long> transactionsByKey,
                              JsonMapper json) {
        Map<String, List<Integer>> requestsByKey = new LinkedHashMap<>();
        for (Operation operation : operations) {
            requestsByKey.computeIfAbsent(operation.command().idempotencyKey(), key -> new ArrayList<>())
                    .add(operation.index());
        }

        List<String> problems = new ArrayList<>();
        requestsByKey.forEach((key, requests) -> {
            List<Integer> answeredAsNew = requests.stream().filter(i -> isNewAnswer(outcomes.get(i).result())).toList();
            if (answeredAsNew.size() > 1) {
                problems.add("L-INV-5: key " + key + " was answered as new " + answeredAsNew.size() + " times: "
                        + names(answeredAsNew, outcomes));
            }
            Integer original = answeredAsNew.isEmpty() ? null : answeredAsNew.getFirst();

            for (int i : requests) {
                PostingResult result = outcomes.get(i).result();
                if (result instanceof Replayed replayed) {
                    if (original == null) {
                        problems.add("L-INV-5: key " + key + " replayed an answer that no request got as new");
                    } else if (!sameRequest(operations, i, original)) {
                        problems.add("L-INV-6: key " + key + " replayed its answer to a different request");
                    } else if (replayed.status() != status(outcomes.get(original).result())
                            || !json.readTree(replayed.body()).equals(json.readTree(body(outcomes.get(original).result())))) {
                        problems.add("L-INV-5: key " + key + " replayed " + replayed.status() + " " + replayed.body()
                                + ", but its original got " + status(outcomes.get(original).result()) + " "
                                + body(outcomes.get(original).result()));
                    }
                } else if (result instanceof KeyReused) {
                    if (original == null) {
                        problems.add("L-INV-6: key " + key + " was refused as reused, but no request got it as new");
                    } else if (sameRequest(operations, i, original)) {
                        problems.add("L-INV-6: key " + key + " refused a copy of its own request as reused");
                    }
                }
            }

            long expected = original != null && outcomes.get(original).result() instanceof Posted ? 1 : 0;
            long actual = transactionsByKey.getOrDefault(key, 0L);
            if (actual != expected) {
                problems.add("L-INV-5: key " + key + " has " + actual + " transactions, expected " + expected
                        + "; its requests got " + names(requests, outcomes));
            }
        });
        return problems;
    }

    private static boolean isNewAnswer(PostingResult result) {
        return result instanceof Posted || result instanceof Rejected;
    }

    private static boolean sameRequest(List<Operation> operations, int a, int b) {
        return Arrays.equals(operations.get(a).command().requestHash(), operations.get(b).command().requestHash());
    }

    private static int status(PostingResult result) {
        return switch (result) {
            case Posted posted -> 201;
            case Rejected rejected -> rejected.code().httpStatus();
            default -> throw new IllegalArgumentException("not a new answer: " + result);
        };
    }

    private static String body(PostingResult result) {
        return switch (result) {
            case Posted posted -> posted.body();
            case Rejected rejected -> rejected.body();
            default -> throw new IllegalArgumentException("not a new answer: " + result);
        };
    }

    private static String names(List<Integer> requests, List<Outcome> outcomes) {
        return requests.stream().map(i -> outcomes.get(i).name()).toList().toString();
    }
}
