package io.quarkiverse.quarkus.scylladb.orm.enums;

public enum ReturnType {

    SINGLE,
    LIST,
    VOID,
    SCALAR,

    /**
     * The outcome of a lightweight transaction: the {@code [applied]} column of an
     * {@code INSERT … IF NOT EXISTS}, an {@code UPDATE … IF EXISTS} / {@code IF col = …}
     * or a {@code DELETE … IF …}. The generated method returns {@code boolean} in the
     * blocking repository and {@code Uni<Boolean>} in the reactive one: {@code true} if
     * the condition held and the write was applied, {@code false} if it did not.
     * <p>
     * Only valid on a conditional statement. Anything else is a build error, since it
     * has no {@code [applied]} column to return. The statement is not marked idempotent,
     * so the driver does not retry it: a retried LWT whose first attempt was applied
     * would report {@code false}.
     *
     * @since 2.2.0
     */
    APPLIED
}
