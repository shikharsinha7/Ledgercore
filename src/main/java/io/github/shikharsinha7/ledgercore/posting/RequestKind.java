package io.github.shikharsinha7.ledgercore.posting;

import java.util.Locale;

/**
 * The money-moving requests, each of which runs in a {@link RetryLoop}. Names a request in the log, and is the
 * {@code request} label of its metrics, so the label can only ever take these five values.
 */
public enum RequestKind {

    TRANSFER, HOLD_AUTHORIZE, HOLD_CAPTURE, HOLD_VOID, REVERSAL;

    /** The label value and log name: {@code transfer}, {@code hold_capture}, ... */
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }
}
