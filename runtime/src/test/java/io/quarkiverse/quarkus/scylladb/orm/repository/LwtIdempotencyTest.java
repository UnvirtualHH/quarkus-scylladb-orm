package io.quarkiverse.quarkus.scylladb.orm.repository;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.quarkiverse.quarkus.scylladb.orm.repository.PreparedStatementReuseTest.BlockingSampleRepository;
import io.quarkiverse.quarkus.scylladb.orm.repository.PreparedStatementReuseTest.ReactiveSampleRepository;
import io.quarkiverse.quarkus.scylladb.orm.repository.QueryAppliedTest.LwtSession;

/**
 * A lightweight transaction must never be marked idempotent: the driver retries and
 * speculatively executes idempotent statements, and a retried LWT whose first attempt
 * was applied answers "not applied".
 * <p>
 * Conditional {@code @Query} methods with SINGLE/LIST used to go through
 * {@code querySingle}, which marks every statement idempotent. They now call
 * {@code queryConditional}. The read paths also stop marking a statement idempotent when
 * ScyllaDB's LWT metadata says it is one, which covers ad-hoc CQL and projections.
 */
class LwtIdempotencyTest {

    private static final String LWT = "UPDATE sample SET name = ? WHERE id = ? IF EXISTS";
    private static final String READ = "SELECT id, name FROM sample WHERE id = ?";

    @Test
    @DisplayName("queryConditional is never idempotent and maps the row")
    void queryConditionalIsNotIdempotent() {
        LwtSession lwt = new LwtSession();
        lwt.next.set(lwt.appliedRow(true));

        assertNotNull(new BlockingSampleRepository(lwt.session()).queryConditional(LWT, "a", UUID.randomUUID()));
        assertNotNull(new ReactiveSampleRepository(lwt.session()).queryConditional(LWT, "a", UUID.randomUUID())
                .await().indefinitely());

        assertEquals(List.of(false, false), lwt.idempotentFlags);
    }

    @Test
    @DisplayName("queryConditional returns null when there is no row")
    void queryConditionalWithoutARowIsNull() {
        LwtSession lwt = new LwtSession();
        lwt.next.set(null);

        assertNull(new BlockingSampleRepository(lwt.session()).queryConditional(LWT, "a", UUID.randomUUID()));
        assertNull(new ReactiveSampleRepository(lwt.session()).queryConditional(LWT, "a", UUID.randomUUID())
                .await().indefinitely());
    }

    @Test
    @DisplayName("a read stays idempotent")
    void aPlainReadIsStillIdempotent() {
        LwtSession lwt = new LwtSession();
        lwt.next.set(lwt.appliedRow(true));

        new BlockingSampleRepository(lwt.session()).querySingle(READ, UUID.randomUUID());
        new ReactiveSampleRepository(lwt.session()).querySingle(READ, UUID.randomUUID()).await().indefinitely();

        assertEquals(List.of(true, true), lwt.idempotentFlags);
    }

    @Test
    @DisplayName("a statement the server marks as LWT is not idempotent on the read paths")
    void theServersLwtMarkWinsOnTheReadPaths() {
        // querySingle / queryScalar / queryProjection with conditional CQL, hand-written
        // or generated before 2.2.0: retried like a read until now.
        LwtSession lwt = new LwtSession();
        lwt.preparedAsLwt = true;
        lwt.next.set(lwt.appliedRow(true));
        BlockingSampleRepository blocking = new BlockingSampleRepository(lwt.session());
        ReactiveSampleRepository reactive = new ReactiveSampleRepository(lwt.session());

        blocking.querySingle(LWT, "a", UUID.randomUUID());
        blocking.queryProjection(LWT, row -> row, "a", UUID.randomUUID());
        reactive.querySingle(LWT, "a", UUID.randomUUID()).await().indefinitely();
        reactive.queryProjection(LWT, row -> row, "a", UUID.randomUUID()).await().indefinitely();

        assertEquals(List.of(false, false, false, false), lwt.idempotentFlags);
    }
}
