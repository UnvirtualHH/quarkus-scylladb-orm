package io.quarkiverse.quarkus.scylladb.orm.repository;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.AsyncResultSet;
import com.datastax.oss.driver.api.core.cql.ExecutionInfo;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.ResultSet;
import com.datastax.oss.driver.api.core.cql.Row;

import io.quarkiverse.quarkus.scylladb.orm.mapping.EntityMapper;
import io.quarkiverse.quarkus.scylladb.orm.mapping.KeyComponent;
import io.quarkiverse.quarkus.scylladb.orm.repository.util.Pageable;

/**
 * The repositories hold their prepared statements instead of calling
 * {@code session.prepare(cql)} per execution.
 * <p>
 * The driver's own cache keeps its entries only weakly, so every young GC evicted them
 * and the next call paid a full PREPARE round trip, to every node. Measured against a
 * real ScyllaDB: exactly one re-prepare per young GC per statement. These tests count
 * PREPAREs on a fake session, with a {@code System.gc()} between rounds.
 */
class PreparedStatementReuseTest {

    private static final String CUSTOM_CQL = "SELECT id, name FROM sample WHERE name = ?";

    // ------------------------------------------------------------------
    // Repositories
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the blocking repository prepares each fixed statement once, across GCs")
    void blockingRepositoryPreparesOnce() {
        CountingSession counting = new CountingSession();
        BlockingSampleRepository repository = new BlockingSampleRepository(counting.session());
        Sample entity = new Sample(UUID.randomUUID());

        for (int round = 0; round < 3; round++) {
            repository.findById(entity.id);
            repository.findByKeys(entity.id);
            repository.findAll();
            repository.findAll(Pageable.ofSize(10), null);
            repository.findAllPaged(Pageable.ofSize(10), null);
            repository.count();
            repository.existsById(entity.id);
            repository.exists(entity);
            repository.deleteById(entity.id);
            repository.delete(entity);
            repository.deleteByKeys(entity.id);
            repository.query(CUSTOM_CQL, "a");
            System.gc();
        }

        // 7 distinct texts: findById and findByKeys share one for a single-column key, as
        // do findAll and findAllPaged, existsById and exists, and the three deletes.
        // save/update are left out: their binder needs a real BoundStatementBuilder.
        counting.assertEachPreparedOnce(7);
        assertEquals(0, counting.blockingPrepares.get(), "the blocking prepare bypasses the repository's cache");
    }

    @Test
    @DisplayName("the reactive repository prepares each fixed statement once, across GCs")
    void reactiveRepositoryPreparesOnce() {
        CountingSession counting = new CountingSession();
        ReactiveSampleRepository repository = new ReactiveSampleRepository(counting.session());
        Sample entity = new Sample(UUID.randomUUID());

        for (int round = 0; round < 3; round++) {
            repository.findById(entity.id).await().indefinitely();
            repository.findByKeys(entity.id).await().indefinitely();
            repository.findAll().collect().asList().await().indefinitely();
            repository.findAll(Pageable.ofSize(10), null).collect().asList().await().indefinitely();
            repository.findAllPaged(Pageable.ofSize(10), null).await().indefinitely();
            repository.count().await().indefinitely();
            repository.existsById(entity.id).await().indefinitely();
            repository.exists(entity).await().indefinitely();
            repository.deleteById(entity.id).await().indefinitely();
            repository.delete(entity).await().indefinitely();
            repository.deleteByKeys(entity.id).await().indefinitely();
            repository.query(CUSTOM_CQL, "a").collect().asList().await().indefinitely();
            System.gc();
        }

        // 7 distinct texts: findById and findByKeys share one for a single-column key, as
        // do findAll and findAllPaged, existsById and exists, and the three deletes.
        // save/update are left out: their binder needs a real BoundStatementBuilder.
        counting.assertEachPreparedOnce(7);
        assertEquals(0, counting.blockingPrepares.get());
    }

    // ------------------------------------------------------------------
    // The cache itself
    // ------------------------------------------------------------------

    @Test
    @DisplayName("ad-hoc CQL cannot grow the cache without bound")
    void adHocStatementsAreBounded() {
        CountingSession counting = new CountingSession();
        PreparedStatements prepared = new PreparedStatements(counting.session(), 4);

        for (int i = 0; i < 1_000; i++) {
            prepared.prepare("SELECT * FROM t WHERE id = " + i);
            assertTrue(prepared.size() <= 4, "size " + prepared.size() + " after " + (i + 1) + " statements");
        }
    }

    @Test
    @DisplayName("ad-hoc churn never evicts a retained statement")
    void retainedStatementsSurviveAdHocChurn() {
        CountingSession counting = new CountingSession();
        PreparedStatements prepared = new PreparedStatements(counting.session(), 4);
        prepared.retain(CUSTOM_CQL);

        PreparedStatement first = prepared.prepare(CUSTOM_CQL);
        for (int i = 0; i < 100; i++) {
            prepared.prepare("SELECT * FROM t WHERE id = " + i);
        }

        assertSame(first, prepared.prepare(CUSTOM_CQL));
        assertEquals(1, counting.preparesOf(CUSTOM_CQL));
    }

    @Test
    @DisplayName("an ad-hoc statement that is reused is prepared once while it fits")
    void reusedAdHocStatementsArePreparedOnce() {
        CountingSession counting = new CountingSession();
        PreparedStatements prepared = new PreparedStatements(counting.session());

        for (int i = 0; i < 5; i++) {
            prepared.prepare("SELECT * FROM t");
            System.gc();
        }

        assertEquals(1, counting.preparesOf("SELECT * FROM t"));
    }

    @Test
    @DisplayName("concurrent first calls share one in-flight PREPARE")
    void concurrentFirstCallsShareOnePrepare() {
        CompletableFuture<PreparedStatement> pending = new CompletableFuture<>();
        CountingSession counting = new CountingSession(cql -> pending);
        PreparedStatements prepared = new PreparedStatements(counting.session());

        CompletableFuture<PreparedStatement> a = prepared.prepareAsync(CUSTOM_CQL);
        CompletableFuture<PreparedStatement> b = prepared.prepareAsync(CUSTOM_CQL);
        assertFalse(a.isDone());

        PreparedStatement ps = fake(PreparedStatement.class);
        pending.complete(ps);

        assertSame(ps, a.join());
        assertSame(ps, b.join());
        assertEquals(1, counting.preparesOf(CUSTOM_CQL));
    }

    @Test
    @DisplayName("a failed PREPARE is not cached, and its own exception reaches the caller")
    void aFailedPrepareIsRetried() {
        AtomicInteger calls = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("unconfigured table");
        CountingSession counting = new CountingSession(cql -> calls.incrementAndGet() == 1
                ? CompletableFuture.failedFuture(failure)
                : CompletableFuture.completedFuture(fake(PreparedStatement.class)));
        PreparedStatements prepared = new PreparedStatements(counting.session());
        prepared.retain(CUSTOM_CQL);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> prepared.prepare(CUSTOM_CQL)));
        assertNotNull(prepared.prepare(CUSTOM_CQL));
        assertEquals(2, counting.preparesOf(CUSTOM_CQL));
    }

    @Test
    @DisplayName("a PREPARE that throws synchronously does not poison the cache")
    void aSynchronousFailureIsNotCached() {
        AtomicInteger calls = new AtomicInteger();
        CountingSession counting = new CountingSession(cql -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("session closed");
            }
            return CompletableFuture.completedFuture(fake(PreparedStatement.class));
        });
        PreparedStatements prepared = new PreparedStatements(counting.session());

        assertThrows(IllegalStateException.class, () -> prepared.prepare(CUSTOM_CQL));
        assertNotNull(prepared.prepare(CUSTOM_CQL));
    }

    @Test
    void entityStatementsListOnlyTheStatementsTheEntityHas() {
        EntityMapper<Sample> compositeOnly = new SampleMapper() {
            @Override
            public String[] getPartitionKeyNames() {
                return new String[] { "tenant", "id" };
            }

            @Override
            public String[] getColumnNames() {
                return new String[] { "tenant", "id" };
            }
        };

        EntityStatements statements = EntityStatements.of("sample", compositeOnly);

        assertNull(statements.findByIdCql, "no single partition key");
        assertNull(statements.updateCql, "nothing to SET");
        List<String> all = Arrays.asList(statements.all());
        assertFalse(all.contains(null));
        assertTrue(all.contains("DELETE FROM sample WHERE tenant = ? AND id = ?"), all.toString());
        assertTrue(all.contains("SELECT tenant FROM sample WHERE tenant = ? AND id = ? LIMIT 1"), all.toString());
    }

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    static final class Sample {
        final UUID id;

        Sample(UUID id) {
            this.id = id;
        }
    }

    static class SampleMapper implements EntityMapper<Sample> {
        @Override
        public Sample map(Row row) {
            return new Sample(UUID.randomUUID());
        }

        @Override
        public Map<String, Object> toProperties(Sample entity) {
            return new HashMap<>();
        }

        @Override
        public Class<Sample> getEntityType() {
            return Sample.class;
        }

        @Override
        public String[] getColumnNames() {
            return new String[] { "id", "name" };
        }

        @Override
        public String[] getPartitionKeyNames() {
            return new String[] { "id" };
        }

        @Override
        public String[] getClusteringKeyNames() {
            return new String[0];
        }

        @Override
        public List<KeyComponent<?>> getPartitionKeyComponents(Sample entity) {
            return List.of(KeyComponent.of("id", entity.id, 0));
        }

        @Override
        public List<KeyComponent<?>> getClusteringKeyComponents(Sample entity) {
            return List.of();
        }
    }

    static final class BlockingSampleRepository extends Repository<Sample, UUID> {
        BlockingSampleRepository(CqlSession session) {
            super(session, "sample", new SampleMapper(), new RepositoryRegistry());
            retainStatements(CUSTOM_CQL);
        }

        @Override
        protected Class<Sample> getEntityType() {
            return Sample.class;
        }
    }

    static final class ReactiveSampleRepository extends ReactiveRepository<Sample, UUID> {
        ReactiveSampleRepository(CqlSession session) {
            super(session, "sample", new SampleMapper(), new ReactiveRepositoryRegistry());
            retainStatements(CUSTOM_CQL);
        }

        @Override
        protected Class<Sample> getEntityType() {
            return Sample.class;
        }
    }

    /** A session that counts PREPAREs per CQL string and answers everything else with fakes. */
    static final class CountingSession {
        final Map<String, AtomicInteger> asyncPrepares = new ConcurrentHashMap<>();
        final AtomicInteger blockingPrepares = new AtomicInteger();
        private final Function<String, CompletionStage<PreparedStatement>> prepare;

        CountingSession() {
            // A new instance per PREPARE, like the driver after its weak entry was collected.
            this(cql -> CompletableFuture.completedFuture(fake(PreparedStatement.class)));
        }

        CountingSession(Function<String, CompletionStage<PreparedStatement>> prepare) {
            this.prepare = prepare;
        }

        CqlSession session() {
            return (CqlSession) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { CqlSession.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "prepareAsync" -> prepareAsync((String) args[0]);
                        case "prepare" -> prepareBlocking();
                        case "execute" -> fake(ResultSet.class);
                        case "executeAsync" -> CompletableFuture.completedFuture(fake(AsyncResultSet.class));
                        default -> defaultAnswer(proxy, CqlSession.class, method, args);
                    });
        }

        private CompletionStage<PreparedStatement> prepareAsync(String cql) {
            asyncPrepares.computeIfAbsent(cql, k -> new AtomicInteger()).incrementAndGet();
            return prepare.apply(cql);
        }

        private PreparedStatement prepareBlocking() {
            blockingPrepares.incrementAndGet();
            return fake(PreparedStatement.class);
        }

        int preparesOf(String cql) {
            AtomicInteger count = asyncPrepares.get(cql);
            return count == null ? 0 : count.get();
        }

        void assertEachPreparedOnce(int expectedStatements) {
            assertEquals(expectedStatements, asyncPrepares.size(), "distinct statements: " + asyncPrepares.keySet());
            asyncPrepares.forEach((cql, count) -> assertEquals(1, count.get(), "PREPAREs of " + cql));
        }
    }

    /**
     * An interface instance that returns itself for fluent calls, another fake for any
     * other interface, and the zero value otherwise. Default methods run as written, so
     * {@code Iterable.spliterator()} goes through the fake {@code iterator()}.
     */
    @SuppressWarnings("unchecked")
    static <T> T fake(Class<T> type) {
        return (T) Proxy.newProxyInstance(PreparedStatementReuseTest.class.getClassLoader(), new Class<?>[] { type },
                (proxy, method, args) -> defaultAnswer(proxy, type, method, args));
    }

    private static Object defaultAnswer(Object proxy, Class<?> type, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> type.getSimpleName() + "@fake";
            };
        }
        if (method.getName().equals("getExecutionInfo")) {
            // A default method on PagingIterable that reads the last entry of a list.
            return fake(ExecutionInfo.class);
        }
        if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
        }
        Class<?> returns = method.getReturnType();
        if (returns.isAssignableFrom(type)) {
            return proxy;
        }
        if (returns == boolean.class) {
            return false;
        }
        if (returns == int.class) {
            return 0;
        }
        if (returns == long.class) {
            return 0L;
        }
        if (returns.isInterface() && returns != CompletionStage.class) {
            return fake(returns);
        }
        return null;
    }
}
