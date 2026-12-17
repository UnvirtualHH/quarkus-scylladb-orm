package io.quarkiverse.quarkus.scylladb.orm.repository;

import static io.quarkiverse.quarkus.scylladb.orm.repository.PreparedStatementReuseTest.defaultAnswer;
import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.ColumnDefinitions;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;

import io.quarkiverse.quarkus.scylladb.orm.exception.ScyllaQueryException;
import io.quarkiverse.quarkus.scylladb.orm.repository.PreparedStatementReuseTest.BlockingSampleRepository;
import io.quarkiverse.quarkus.scylladb.orm.repository.PreparedStatementReuseTest.ReactiveSampleRepository;

/**
 * {@code queryApplied}, behind {@code ReturnType.APPLIED}: the {@code [applied]} column
 * of a lightweight transaction, read strictly. The round trip against a real ScyllaDB is
 * covered by {@code LightweightTransactionTest} in the integration tests; this covers
 * what that cannot observe: the idempotency flag, the PREPARE count, and the answers a
 * healthy server never gives.
 */
class QueryAppliedTest {

    private static final String LWT = "INSERT INTO sample (id, name) VALUES (?, ?) IF NOT EXISTS USING TTL ?";

    @Test
    @DisplayName("blocking: returns [applied] as it is")
    void blockingReturnsTheAppliedColumn() {
        LwtSession lwt = new LwtSession();
        BlockingSampleRepository repository = new BlockingSampleRepository(lwt.session());

        lwt.next.set(lwt.appliedRow(true));
        assertTrue(repository.queryApplied(LWT, UUID.randomUUID(), "a", 30));
        lwt.next.set(lwt.appliedRow(false));
        assertFalse(repository.queryApplied(LWT, UUID.randomUUID(), "a", 30));
    }

    @Test
    @DisplayName("reactive: returns [applied] as it is")
    void reactiveReturnsTheAppliedColumn() {
        LwtSession lwt = new LwtSession();
        ReactiveSampleRepository repository = new ReactiveSampleRepository(lwt.session());

        lwt.next.set(lwt.appliedRow(true));
        assertTrue(repository.queryApplied(LWT, UUID.randomUUID(), "a", 30).await().indefinitely());
        lwt.next.set(lwt.appliedRow(false));
        assertFalse(repository.queryApplied(LWT, UUID.randomUUID(), "a", 30).await().indefinitely());
    }

    @Test
    @DisplayName("no row is an error, not a granted lock")
    void aMissingRowIsAnError() {
        // The driver's wasApplied() answers true here. For a lock that would be the one
        // wrong answer that cannot be noticed.
        LwtSession lwt = new LwtSession();
        lwt.next.set(null);

        ScyllaQueryException blocking = assertThrows(ScyllaQueryException.class,
                () -> new BlockingSampleRepository(lwt.session()).queryApplied(LWT, UUID.randomUUID(), "a", 30));
        assertTrue(blocking.getMessage().contains("no row"), blocking.getMessage());

        ScyllaQueryException reactive = assertThrows(ScyllaQueryException.class,
                () -> new ReactiveSampleRepository(lwt.session()).queryApplied(LWT, UUID.randomUUID(), "a", 30)
                        .await().indefinitely());
        assertTrue(reactive.getMessage().contains("no row"), reactive.getMessage());
    }

    @Test
    @DisplayName("a row without [applied] is an error: the statement was not conditional")
    void aRowWithoutTheAppliedColumnIsAnError() {
        LwtSession lwt = new LwtSession();
        lwt.next.set(lwt.rowWithoutApplied());

        ScyllaQueryException blocking = assertThrows(ScyllaQueryException.class,
                () -> new BlockingSampleRepository(lwt.session()).queryApplied(LWT, UUID.randomUUID(), "a", 30));
        assertTrue(blocking.getMessage().contains("[applied]"), blocking.getMessage());

        assertThrows(ScyllaQueryException.class,
                () -> new ReactiveSampleRepository(lwt.session()).queryApplied(LWT, UUID.randomUUID(), "a", 30)
                        .await().indefinitely());
    }

    @Test
    @DisplayName("the statement is not marked idempotent, so the driver does not retry it")
    void theStatementIsNotIdempotent() {
        LwtSession lwt = new LwtSession();
        lwt.next.set(lwt.appliedRow(true));

        new BlockingSampleRepository(lwt.session()).queryApplied(LWT, UUID.randomUUID(), "a", 30);
        new ReactiveSampleRepository(lwt.session()).queryApplied(LWT, UUID.randomUUID(), "a", 30).await().indefinitely();

        assertEquals(List.of(false, false), lwt.idempotentFlags);
    }

    @Test
    @DisplayName("a retained LWT is prepared once per repository, across GCs")
    void theStatementIsPreparedOnce() {
        LwtSession lwt = new LwtSession();
        lwt.next.set(lwt.appliedRow(true));
        BlockingSampleRepository blocking = new BlockingSampleRepository(lwt.session());
        // What the generated constructor does for every @Query with fixed text.
        blocking.retainStatements(LWT);

        for (int round = 0; round < 3; round++) {
            blocking.queryApplied(LWT, UUID.randomUUID(), "a", 30);
            System.gc();
        }

        assertEquals(1, lwt.prepares.get(LWT).get());
    }

    /** A session that answers every execution with the row in {@link #next}. */
    static final class LwtSession {
        final AtomicReference<Row> next = new AtomicReference<>();
        final Map<String, AtomicInteger> prepares = new ConcurrentHashMap<>();
        final List<Object> idempotentFlags = new CopyOnWriteArrayList<>();
        /** What the prepared statements answer to isLWT(), as ScyllaDB's LWT metadata would. */
        volatile boolean preparedAsLwt;

        CqlSession session() {
            return (CqlSession) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { CqlSession.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "prepareAsync" -> prepare((String) args[0]);
                        case "execute" -> resultOf(ResultSet.class);
                        case "executeAsync" -> CompletableFuture.completedFuture(resultOf(AsyncResultSet.class));
                        default -> defaultAnswer(proxy, CqlSession.class, method, args);
                    });
        }

        private CompletableFuture<PreparedStatement> prepare(String cql) {
            prepares.computeIfAbsent(cql, k -> new AtomicInteger()).incrementAndGet();
            return CompletableFuture.completedFuture(preparedStatement());
        }

        private PreparedStatement preparedStatement() {
            return proxy(PreparedStatement.class, (proxy, method, args) -> switch (method.getName()) {
                case "bind" -> boundStatement();
                case "isLWT" -> preparedAsLwt;
                default -> defaultAnswer(proxy, PreparedStatement.class, method, args);
            });
        }

        private BoundStatement boundStatement() {
            return proxy(BoundStatement.class, (proxy, method, args) -> {
                if (method.getName().equals("setIdempotent")) {
                    idempotentFlags.add(args[0]);
                    return proxy;
                }
                return defaultAnswer(proxy, BoundStatement.class, method, args);
            });
        }

        private <T> T resultOf(Class<T> type) {
            Row row = next.get();
            return proxy(type, (proxy, method, args) -> method.getName().equals("one")
                    ? row
                    : defaultAnswer(proxy, type, method, args));
        }

        Row appliedRow(boolean applied) {
            return row(true, applied);
        }

        Row rowWithoutApplied() {
            return row(false, false);
        }

        private Row row(boolean hasApplied, boolean applied) {
            ColumnDefinitions columns = proxy(ColumnDefinitions.class, (proxy, method, args) -> {
                if (method.getName().equals("contains") && args.length == 1 && args[0] instanceof String) {
                    return hasApplied && args[0].equals("[applied]");
                }
                return defaultAnswer(proxy, ColumnDefinitions.class, method, args);
            });
            return proxy(Row.class, (proxy, method, args) -> switch (method.getName()) {
                case "getColumnDefinitions" -> columns;
                case "getBoolean" -> applied;
                default -> defaultAnswer(proxy, Row.class, method, args);
            });
        }

        @SuppressWarnings("unchecked")
        private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler handler) {
            return (T) Proxy.newProxyInstance(QueryAppliedTest.class.getClassLoader(), new Class<?>[] { type }, handler);
        }
    }
}
