package io.quarkiverse.quarkus.scylladb.orm.it.lwt;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import jakarta.inject.Inject;

import org.junit.jupiter.api.Test;

import com.datastax.oss.driver.api.core.CqlSession;

import io.quarkiverse.quarkus.scylladb.orm.it.model.SchedulerLockBaseReactiveRepository;
import io.quarkiverse.quarkus.scylladb.orm.it.model.SchedulerLockBaseRepository;
import io.quarkiverse.quarkus.scylladb.orm.it.util.ScyllaDbTestResource;
import io.quarkiverse.quarkus.scylladb.orm.repository.Repository;
import io.quarkus.arc.ClientProxy;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;

/**
 * {@code ReturnType.APPLIED} against a real ScyllaDB: the generated methods return the
 * {@code [applied]} column of the lightweight transaction, so a caller can tell whether
 * it got the lock. Runs with the default serial consistency, {@code LOCAL_SERIAL}.
 * <p>
 * Every test uses its own lock name, so they do not depend on each other's order.
 */
@QuarkusTest
@QuarkusTestResource(ScyllaDbTestResource.class)
class LightweightTransactionTest {

    /** What {@code tryAcquire} is prepared as: every marker bound, {@code :ttl} included. */
    private static final String TRY_ACQUIRE_CQL = "INSERT INTO scheduler_lock (name, owner, acquired_at) "
            + "VALUES (?, ?, ?) IF NOT EXISTS USING TTL ?";

    private static final int LONG_TTL = 300;

    @Inject
    SchedulerLockBaseRepository locks;

    @Inject
    SchedulerLockBaseReactiveRepository reactiveLocks;

    @Inject
    CqlSession session;

    private static String lockName() {
        return "lock-" + UUID.randomUUID();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    @Test
    void insertIfNotExistsIsAppliedOnlyOnce() {
        String name = lockName();

        assertTrue(locks.tryAcquire(name, "node-a", now(), LONG_TTL), "the first caller gets the lock");
        assertFalse(locks.tryAcquire(name, "node-b", now(), LONG_TTL), "the second does not");
        assertEquals("node-a", locks.findById(name).getOwner(), "the losing insert changed nothing");
    }

    @Test
    void theReactiveRepositoryReportsTheSameOutcome() {
        String name = lockName();

        assertTrue(reactiveLocks.tryAcquire(name, "node-a", now(), LONG_TTL).await().atMost(Duration.ofSeconds(15)));
        assertFalse(reactiveLocks.tryAcquire(name, "node-b", now(), LONG_TTL).await().atMost(Duration.ofSeconds(15)));
        assertFalse(reactiveLocks.release(name, "node-b").await().atMost(Duration.ofSeconds(15)));
        assertTrue(reactiveLocks.release(name, "node-a").await().atMost(Duration.ofSeconds(15)));
        assertFalse(reactiveLocks.handOver("node-c", name).await().atMost(Duration.ofSeconds(15)));
    }

    @Test
    void theLockCanBeTakenAgainOnceItsTtlHasExpired() throws InterruptedException {
        String name = lockName();
        assertTrue(locks.tryAcquire(name, "node-a", now(), 2));
        assertFalse(locks.tryAcquire(name, "node-b", now(), 2), "still held");

        // The TTL is bound, not interpolated (USING TTL ? after IF NOT EXISTS). Expiry
        // has second granularity, so poll rather than sleep for a guessed duration.
        Instant deadline = Instant.now().plusSeconds(20);
        boolean acquired = false;
        while (!acquired && Instant.now().isBefore(deadline)) {
            Thread.sleep(250);
            acquired = locks.tryAcquire(name, "node-b", now(), LONG_TTL);
        }

        assertTrue(acquired, "the lock was still held 20s after its 2s TTL");
        assertEquals("node-b", locks.findById(name).getOwner());
    }

    @Test
    void deleteIfOwnerOnlyReleasesTheOwnersLock() {
        String name = lockName();
        assertTrue(locks.tryAcquire(name, "node-a", now(), LONG_TTL));

        assertFalse(locks.release(name, "node-b"), "someone else's release is not applied");
        assertNotNull(locks.findById(name), "and the row stays");

        assertTrue(locks.release(name, "node-a"), "the owner's release is applied");
        assertNull(locks.findById(name), "and the row is gone");
    }

    @Test
    void updateIfExistsOnAMissingRowIsNotApplied() {
        String name = lockName();

        assertFalse(locks.handOver("node-b", name));
        assertNull(locks.findById(name), "IF EXISTS did not create the row");

        assertTrue(locks.tryAcquire(name, "node-a", now(), LONG_TTL));
        assertTrue(locks.handOver("node-b", name), "once the row exists, the update is applied");
        assertEquals("node-b", locks.findById(name).getOwner());
    }

    @Test
    void theStatementIsPreparedOnceAndKept() throws ReflectiveOperationException {
        // Through the repository's own statement cache: the generated constructor
        // retains the constant CQL, so every call reuses one prepared statement and
        // varying TTLs do not make new ones.
        locks.tryAcquire(lockName(), "node-a", now(), LONG_TTL);
        Object first = retainedStatement(TRY_ACQUIRE_CQL);
        assertNotNull(first, "tryAcquire's CQL is not among the retained statements: " + retainedCql());

        for (int i = 0; i < 5; i++) {
            locks.tryAcquire(lockName(), "node-a", now(), LONG_TTL + i);
            System.gc();
        }

        assertSame(first, retainedStatement(TRY_ACQUIRE_CQL), "the statement was prepared again");
    }

    @Test
    void scyllaMarksConditionalStatementsAsLwt() {
        // The read paths stop marking a statement idempotent when isLWT() says so. That
        // only helps if the server actually sends the mark, so check it here.
        assertTrue(session.prepare("UPDATE book SET active = true WHERE id = ? IF EXISTS").isLWT());
        assertTrue(session.prepare(TRY_ACQUIRE_CQL).isLWT());
        assertFalse(session.prepare("SELECT id, title, active FROM book WHERE id = ?").isLWT());
    }

    private Object retainedStatement(String cql) throws ReflectiveOperationException {
        return retainedMap().get(cql);
    }

    private Object retainedCql() throws ReflectiveOperationException {
        return retainedMap().keySet();
    }

    /** The retained entries of the repository's {@code PreparedStatements}, CQL to prepare future. */
    private Map<?, ?> retainedMap() throws ReflectiveOperationException {
        Object repository = ClientProxy.unwrap(locks);
        Field preparedField = Repository.class.getDeclaredField("prepared");
        preparedField.setAccessible(true);
        Object prepared = preparedField.get(repository);
        Field retainedField = prepared.getClass().getDeclaredField("retained");
        retainedField.setAccessible(true);
        return (Map<?, ?>) retainedField.get(prepared);
    }
}
