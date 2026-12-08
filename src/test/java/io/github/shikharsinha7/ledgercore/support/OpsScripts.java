package io.github.shikharsinha7.ledgercore.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Runs the admin scripts in {@code ops/} exactly as they are written, the way psql would: each {@code :'name'}
 * replaced by the value as a quoted SQL string (psql's {@code -v name=value}). So the tests exercise the real
 * scripts, and a script that broke would fail a test.
 */
public final class OpsScripts {

    private OpsScripts() {
    }

    /** Runs the script's one statement as the owner and returns its rows. */
    public static List<Map<String, Object>> run(Db owner, String script, Map<String, String> variables) {
        String sql;
        try {
            sql = Files.readString(Path.of("ops", script));
        } catch (IOException e) {
            throw new IllegalStateException("can't read ops/" + script, e);
        }
        for (Map.Entry<String, String> variable : variables.entrySet()) {
            sql = sql.replace(":'" + variable.getKey() + "'", "'" + variable.getValue().replace("'", "''") + "'");
        }
        if (sql.contains(":'")) {
            throw new IllegalArgumentException("ops/" + script + " needs a variable that wasn't given");
        }
        return owner.jdbc().sql(sql).query().listOfRows();
    }
}
