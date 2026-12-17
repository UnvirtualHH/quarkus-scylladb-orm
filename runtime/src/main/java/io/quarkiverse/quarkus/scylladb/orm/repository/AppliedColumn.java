package io.quarkiverse.quarkus.scylladb.orm.repository;

import com.datastax.oss.driver.api.core.cql.Row;

/**
 * Reads the outcome of a lightweight transaction from its result row.
 * <p>
 * Not the driver's {@code wasApplied()}: that answers {@code true} when there is no row
 * or no {@code [applied]} column, which is right for a statement that was never
 * conditional but would turn a lost lock into a granted one here. A conditional
 * statement always answers with one row that carries the column, so anything else is an
 * error, not a success.
 */
final class AppliedColumn {

    /** The column ScyllaDB and Cassandra put the outcome of a conditional statement in. */
    static final String NAME = "[applied]";

    private AppliedColumn() {
    }

    static boolean read(Row row) {
        if (row == null) {
            throw new IllegalStateException(
                    "The conditional statement returned no row; a lightweight transaction always returns one with "
                            + NAME + ".");
        }
        if (!row.getColumnDefinitions().contains(NAME)) {
            throw new IllegalStateException(
                    "The result has no " + NAME + " column, so the statement was not a lightweight transaction. "
                            + "queryApplied needs an IF / IF NOT EXISTS / IF EXISTS clause.");
        }
        return row.getBoolean(NAME);
    }
}
