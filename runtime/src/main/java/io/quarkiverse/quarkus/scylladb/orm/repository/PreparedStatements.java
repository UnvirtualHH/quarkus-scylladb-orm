package io.quarkiverse.quarkus.scylladb.orm.repository;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;

/**
 * The prepared statements of one repository, held for as long as the repository lives.
 * <p>
 * Calling {@code session.prepare(cql)} on every execution and relying on the driver's
 * cache is not enough: the driver keeps its entries only weakly, so every young GC
 * evicts them and the next call pays a full PREPARE round trip, to every node with the
 * default {@code prepare-on-all-nodes}. Holding the {@link PreparedStatement} here keeps
 * it reachable. There is nothing to invalidate: when a node no longer knows a statement
 * it answers {@code UNPREPARED} and the driver re-prepares it transparently.
 * <p>
 * Two kinds of CQL are kept apart:
 * <ul>
 * <li><strong>retained</strong> statements, whose text is fixed for the life of the
 * repository (the entity statements and the generated {@code @Query} methods). They are
 * prepared once and never evicted; their number is bounded by the code.</li>
 * <li><strong>ad-hoc</strong> statements, anything else passed to {@code query(String, …)}
 * or {@code execute(String, …)}. Their text is built by the caller, so they go to a
 * cache of at most {@link #AD_HOC_CAPACITY} entries that is emptied when it fills up.
 * Callers with a small set of statements get the same benefit; a caller building a new
 * string per call cannot grow the repository without bound.</li>
 * </ul>
 * Concurrent first calls for the same CQL share one in-flight PREPARE. A failed PREPARE
 * is not cached, so the next call tries again.
 */
final class PreparedStatements {

    /** Upper bound of the ad-hoc cache, per repository. */
    static final int AD_HOC_CAPACITY = 256;

    private final CqlSession session;
    private final int adHocCapacity;

    private final Set<String> retainable = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, CompletableFuture<PreparedStatement>> retained = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CompletableFuture<PreparedStatement>> adHoc = new ConcurrentHashMap<>();

    PreparedStatements(CqlSession session) {
        this(session, AD_HOC_CAPACITY);
    }

    PreparedStatements(CqlSession session, int adHocCapacity) {
        if (adHocCapacity < 1) {
            throw new IllegalArgumentException("adHocCapacity must be at least 1, got " + adHocCapacity);
        }
        this.session = session;
        this.adHocCapacity = adHocCapacity;
    }

    /**
     * Marks statements whose text is fixed for the life of the repository. They are
     * prepared on first use and kept from then on. {@code null} entries are ignored, so
     * a statement an entity cannot have (an UPDATE for an all-key entity) can be passed
     * as is.
     */
    void retain(String... cql) {
        for (String statement : cql) {
            if (statement != null) {
                retainable.add(statement);
            }
        }
    }

    /** The prepared statement for {@code cql}, preparing it if it is not held yet. */
    CompletableFuture<PreparedStatement> prepareAsync(String cql) {
        CompletableFuture<PreparedStatement> held = retained.get(cql);
        if (held != null) {
            return held;
        }
        if (retainable.contains(cql)) {
            return lookup(retained, cql);
        }
        held = adHoc.get(cql);
        if (held != null) {
            return held;
        }
        if (adHoc.size() >= adHocCapacity) {
            // Emptying rather than evicting one entry keeps this lock-free. It only
            // happens to callers that cycle through more distinct statements than fit,
            // and for those a re-prepare now and then is the expected cost.
            adHoc.clear();
        }
        return lookup(adHoc, cql);
    }

    /**
     * The blocking form of {@link #prepareAsync(String)}. Rethrows the driver's own
     * exception rather than a {@link CompletionException} wrapping it.
     */
    PreparedStatement prepare(String cql) {
        CompletableFuture<PreparedStatement> future = prepareAsync(cql);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return future.get();
                } catch (InterruptedException e) {
                    // Same contract as the driver's own blocking prepare: finish the
                    // call, then restore the flag for the caller.
                    interrupted = true;
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    while (cause instanceof CompletionException && cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    if (cause instanceof RuntimeException re) {
                        throw re;
                    }
                    if (cause instanceof Error err) {
                        throw err;
                    }
                    throw new CompletionException(cause);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Number of statements held, retained and ad-hoc. For tests. */
    int size() {
        return retained.size() + adHoc.size();
    }

    /**
     * Returns the held future for {@code cql}, or starts exactly one PREPARE for it.
     * <p>
     * Not {@code computeIfAbsent}: a PREPARE that fails synchronously would remove its
     * own entry from inside the mapping function, which the map rejects as a recursive
     * update. The placeholder is published first and completed afterwards instead.
     */
    private CompletableFuture<PreparedStatement> lookup(
            ConcurrentMap<String, CompletableFuture<PreparedStatement>> map, String cql) {
        CompletableFuture<PreparedStatement> existing = map.get(cql);
        if (existing != null) {
            return existing;
        }
        CompletableFuture<PreparedStatement> fresh = new CompletableFuture<>();
        existing = map.putIfAbsent(cql, fresh);
        if (existing != null) {
            return existing;
        }
        try {
            session.prepareAsync(cql).whenComplete((ps, err) -> {
                if (err != null) {
                    map.remove(cql, fresh);
                    fresh.completeExceptionally(err);
                } else {
                    fresh.complete(ps);
                }
            });
        } catch (RuntimeException e) {
            map.remove(cql, fresh);
            fresh.completeExceptionally(e);
        }
        return fresh;
    }
}
