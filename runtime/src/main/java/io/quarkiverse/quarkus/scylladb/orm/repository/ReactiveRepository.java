package io.quarkiverse.quarkus.scylladb.orm.repository;

import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.StreamSupport;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.*;

import io.quarkiverse.quarkus.scylladb.orm.exception.ScyllaMappingException;
import io.quarkiverse.quarkus.scylladb.orm.exception.ScyllaQueryException;
import io.quarkiverse.quarkus.scylladb.orm.exception.ScyllaWriteException;
import io.quarkiverse.quarkus.scylladb.orm.mapping.EntityMapper;
import io.quarkiverse.quarkus.scylladb.orm.mapping.KeyComponent;
import io.quarkiverse.quarkus.scylladb.orm.repository.util.Pageable;
import io.quarkiverse.quarkus.scylladb.orm.repository.util.Paged;
import io.quarkiverse.quarkus.scylladb.orm.repository.util.Sortable;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;

/**
 * Reactive base repository for Scylla DB using Mutiny.
 */
public abstract class ReactiveRepository<T, ID> {

    protected final CqlSession session;
    protected final String tableName;
    protected final EntityMapper<T> mapper;
    protected final ReactiveRepositoryRegistry registry;

    /** Constant per-entity CQL, derived once from the mapper. */
    private final EntityStatements statements;

    /** The prepared statements this repository holds on to; see {@link PreparedStatements}. */
    private final PreparedStatements prepared;

    /**
     * Required so CDI can subclass this for its client proxy. Leaves every field null,
     * so an instance built through it is unusable — protected to keep it out of reach of
     * application code.
     */
    protected ReactiveRepository() {
        this.session = null;
        this.tableName = null;
        this.mapper = null;
        this.registry = null;
        this.statements = null;
        this.prepared = null;
    }

    public ReactiveRepository(
            CqlSession session,
            String tableName,
            EntityMapper<T> mapper,
            ReactiveRepositoryRegistry registry) {
        this.session = session;
        this.tableName = tableName;
        this.mapper = mapper;
        this.registry = registry;
        this.statements = mapper != null ? EntityStatements.of(tableName, mapper) : null;
        this.prepared = new PreparedStatements(session);
        if (statements != null) {
            prepared.retain(statements.all());
        }
    }

    /**
     * Declares CQL that this repository runs for its whole lifetime, so its prepared
     * statements are kept instead of being re-prepared after a GC. Generated repositories
     * call this from their constructor for every {@code @Query} whose text is fixed; a
     * hand-written subclass can do the same for its own constant statements.
     * <p>
     * Only pass constant text. Anything else goes through the bounded ad-hoc cache on
     * its own.
     */
    protected void retainStatements(String... cql) {
        prepared.retain(cql);
    }

    protected abstract Class<T> getEntityType();

    // ----------------------------------------------------------
    // Helpers
    // ----------------------------------------------------------

    private Object[] buildKeyParams(T entity) {
        List<KeyComponent<?>> pk = mapper.getPartitionKeyComponents(entity);
        List<KeyComponent<?>> ck = mapper.getClusteringKeyComponents(entity);

        Object[] params = new Object[pk.size() + ck.size()];
        int i = 0;
        for (KeyComponent<?> kc : pk)
            params[i++] = kc.value();
        for (KeyComponent<?> kc : ck)
            params[i++] = kc.value();
        return params;
    }

    // ----------------------------------------------------------
    // Repository API
    // ----------------------------------------------------------

    public Uni<T> findById(ID id) {
        String[] pkNames = mapper.getPartitionKeyNames();
        if (pkNames.length != 1) {
            return Uni.createFrom().failure(new IllegalStateException("findById requires exactly one partition key."));
        }
        return executeQueryForOne(statements.findByIdCql, id);
    }

    /**
     * Streams <strong>all</strong> rows of the table. This is an unbounded, cluster-wide
     * scan that will overload coordinators / time out on large tables under load. Prefer
     * {@link #findAll(Pageable, Sortable)} or a partition-scoped {@code @Query} in production.
     */
    public Multi<T> findAll() {
        return executeQueryForList(statements.findAllCql);
    }

    /**
     * The rows of one page of an unordered full-table scan.
     * <p>
     * {@code sortable} must be {@code null}: this statement does not restrict the
     * partition key, and CQL only allows {@code ORDER BY} when it is — rows are ordered
     * within a partition, not across the table. The parameter is kept so the signature
     * stays source-compatible, and a non-null value is now rejected here instead of by
     * the server. Sort with {@code queryPaged(...)} over a partition-scoped statement.
     *
     * @throws IllegalArgumentException if {@code sortable} names a column
     */
    public Multi<T> findAll(Pageable pageable, Sortable sortable) {
        EntityStatements.rejectSortOnUnrestrictedScan(sortable, "findAll(Pageable, Sortable)");
        String cql = statements.findAllLimitedCql;

        return Uni.createFrom().completionStage(() -> prepareAndExecutePaged(cql, pageable, pageable.size()))
                .onItem().transformToMulti(
                        rs -> Multi.createFrom().iterable(() -> rs.currentPage().iterator()))
                .map(mapper::map);
    }

    public Uni<Paged<T>> findAllPaged(Pageable pageable, Sortable sortable) {
        EntityStatements.rejectSortOnUnrestrictedScan(sortable, "findAllPaged(Pageable, Sortable)");
        String cql = statements.findAllCql;

        return Uni.createFrom().completionStage(() -> prepareAndExecutePaged(cql, pageable))
                .map(this::toPage);
    }

    /**
     * Counts <strong>all</strong> rows via {@code SELECT COUNT(*)}. This is a full,
     * cluster-wide scan that is slow and often times out on large tables — avoid on hot
     * paths in production. Consider maintaining a counter table instead.
     */
    public Uni<Long> count() {
        return runScalarQuery(statements.countCql, row -> row.getLong("count"));
    }

    /**
     * Check existence by single partition key.
     * Uses LIMIT 1 instead of COUNT for optimal ScyllaDB performance.
     */
    public Uni<Boolean> existsById(ID id) {
        String[] pkNames = mapper.getPartitionKeyNames();
        if (pkNames.length != 1) {
            return Uni.createFrom().failure(new IllegalStateException("existsById requires exactly one partition key."));
        }
        return runScalarQuery(statements.existsByIdCql, row -> Boolean.TRUE, id)
                .map(result -> result != null);
    }

    /**
     * Check existence by full primary key (partition + clustering).
     * Uses LIMIT 1 instead of COUNT for optimal ScyllaDB performance.
     */
    public Uni<Boolean> exists(T entity) {
        statements.requireWhereFullKey(tableName);
        statements.requireFirstPartitionKey(tableName);
        return runScalarQuery(statements.existsCql, row -> Boolean.TRUE, buildKeyParams(entity))
                .map(result -> result != null);
    }

    public Uni<T> save(T entity) {
        Map<String, Object> properties = mapper.toProperties(entity);
        return executeColumnWrite(statements.insertCql, statements.allColumns, properties)
                .replaceWith(entity);
    }

    public Uni<T> update(T entity) {
        if (statements.updateCql == null) {
            return Uni.createFrom().item(entity); // entity is all key columns — nothing to SET
        }

        Map<String, Object> properties = mapper.toProperties(entity);
        for (String k : mapper.getPartitionKeyNames())
            properties.remove(k);
        for (String k : mapper.getClusteringKeyNames())
            properties.remove(k);

        if (properties.isEmpty()) {
            return Uni.createFrom().item(entity); // every non-key column is null
        }

        return executeColumnWrite(statements.updateCql, statements.nonKeyColumns, properties,
                buildKeyParams(entity)).replaceWith(entity);
    }

    public Uni<T> merge(T entity) {
        return save(entity);
    }

    public Uni<Void> deleteById(ID id) {
        String[] pkNames = mapper.getPartitionKeyNames();
        if (pkNames.length != 1) {
            return Uni.createFrom().failure(new IllegalStateException("deleteById requires exactly one partition key."));
        }
        return executeUpdate(statements.deleteByIdCql, id);
    }

    public Uni<Void> delete(T entity) {
        statements.requireWhereFullKey(tableName);
        return executeUpdate(statements.deleteCql, buildKeyParams(entity));
    }

    public Uni<Void> deleteByKeys(Object... keys) {
        String[] pkNames = mapper.getPartitionKeyNames();
        String[] ckNames = mapper.getClusteringKeyNames();
        statements.requireWhereFullKey(tableName);

        int expected = pkNames.length + ckNames.length;
        if (keys.length != expected) {
            return Uni.createFrom().failure(
                    new IllegalArgumentException("Expected " + expected + " key parts, got " + keys.length));
        }

        return executeUpdate(statements.deleteCql, keys);
    }

    public Uni<T> findByKeys(Object... keys) {
        String[] pkNames = mapper.getPartitionKeyNames();
        String[] ckNames = mapper.getClusteringKeyNames();
        statements.requireWhereFullKey(tableName);

        int expected = pkNames.length + ckNames.length;
        if (keys.length != expected) {
            return Uni.createFrom().failure(new IllegalArgumentException(
                    "Expected " + expected + " key parts, got " + keys.length));
        }

        return executeQueryForOne(statements.findByKeysCql, keys);
    }

    // ----------------------------------------------------------
    // Query Methods
    // ----------------------------------------------------------

    public Multi<T> query(String cql, Object... params) {
        return executeQueryForList(cql, params);
    }

    public Uni<T> querySingle(String cql, Object... params) {
        return executeQueryForOne(cql, params);
    }

    public Uni<Void> execute(String cql, Object... params) {
        return executeUpdate(cql, params);
    }

    public <R> Uni<R> queryScalar(String cql, Function<Row, R> mapperFn, Object... params) {
        return runScalarQuery(cql, mapperFn, params);
    }

    /**
     * Execute a scalar query and return the first column of the first row as Long.
     * Used by generated @Query methods with ReturnType.SCALAR.
     */
    public Uni<Long> queryScalar(String cql, Object... params) {
        return runScalarQuery(cql, row -> row.getLong(0), params);
    }

    /**
     * {@link #querySingle(String, Object...)} for a lightweight transaction: the same
     * row mapping, but the statement is not marked idempotent, so the driver neither
     * retries it nor runs it speculatively. Used by generated @Query methods whose CQL
     * is conditional ({@code IF …}) and whose return type is SINGLE or LIST.
     *
     * @since 2.2.0
     */
    public Uni<T> queryConditional(String cql, Object... params) {
        return Uni.createFrom().completionStage(() -> prepareAndExecute(false, cql, params))
                .map(rs -> {
                    Row row = rs.one();
                    return row != null ? mapper.map(row) : null;
                })
                .onFailure().transform(err -> new ScyllaQueryException(tableName, cql, params, err));
    }

    /**
     * Executes a lightweight transaction ({@code INSERT … IF NOT EXISTS}, {@code UPDATE …
     * IF …}, {@code DELETE … IF …}) and returns its {@code [applied]} column: {@code true}
     * if the condition held and the write was applied. Used by generated @Query methods
     * with ReturnType.APPLIED.
     * <p>
     * The statement is not marked idempotent, so the driver does not retry it. No row or
     * no {@code [applied]} column fails with a {@link ScyllaQueryException}: it means
     * the statement was not conditional, and must not read as a granted lock.
     *
     * @since 2.2.0
     */
    public Uni<Boolean> queryApplied(String cql, Object... params) {
        return Uni.createFrom().completionStage(() -> prepareAndExecute(false, cql, params))
                .map(rs -> AppliedColumn.read(rs.one()))
                .onFailure().transform(err -> new ScyllaQueryException(tableName, cql, params, err));
    }

    // ----------------------------------------------------------
    // Projection Query Methods
    // ----------------------------------------------------------

    public <R> Uni<R> queryProjection(String cql, Function<Row, R> mapperFn, Object... params) {
        return runScalarQuery(cql, mapperFn, params);
    }

    public <R> Multi<R> queryProjectionList(String cql, Function<Row, R> mapperFn, Object... params) {
        return projectionMulti(cql, mapperFn, params);
    }

    public Uni<Paged<T>> queryPaged(String baseCql, Map<String, Object> params, Pageable pageable, Sortable sortable) {
        String sortClause = (sortable != null) ? sortable.toCql() : "";
        String pagedCql = baseCql + " " + sortClause;

        return Uni.createFrom()
                .completionStage(() -> prepareAndExecutePaged(pagedCql, pageable, params != null ? params : Map.of()))
                .map(this::toPage);
    }

    /** Maps exactly the rows of the current page and carries the state for the next one. */
    private Paged<T> toPage(AsyncResultSet rs) {
        List<T> content = StreamSupport.stream(rs.currentPage().spliterator(), false)
                .map(mapper::map)
                .toList();

        var pagingState = rs.getExecutionInfo().getSafePagingState();
        return new Paged<>(content, pagingState != null ? pagingState.toString() : null);
    }

    // ----------------------------------------------------------
    // Internals
    // ----------------------------------------------------------

    protected Uni<T> executeQueryForOne(String cql, Object... params) {
        return Uni.createFrom().completionStage(() -> prepareAndExecute(true, cql, params))
                .map(rs -> {
                    Row row = rs.one();
                    return row != null ? mapper.map(row) : null;
                })
                .onFailure().transform(err -> new ScyllaQueryException(tableName, cql, params, err));
    }

    protected Multi<T> executeQueryForList(String cql, Object... params) {
        return rows(cql, params, mapper::map, "Failed to map row");
    }

    protected <R> Uni<R> runScalarQuery(String cql, Function<Row, R> mapperFn, Object... params) {
        return Uni.createFrom().completionStage(() -> prepareAndExecute(true, cql, params))
                .map(rs -> {
                    Row row = rs.one();
                    return row != null ? mapperFn.apply(row) : null;
                })
                .onFailure().transform(err -> new ScyllaQueryException(tableName, cql, params, err));
    }

    protected <R> Multi<R> projectionMulti(String cql, Function<Row, R> mapperFn, Object... params) {
        return rows(cql, params, mapperFn, "Failed to map projection row");
    }

    /**
     * Streams the rows of a query, one page at a time, <strong>driven by demand</strong>.
     * <p>
     * The previous implementation pushed into a {@code Multi.createFrom().emitter(...)}:
     * every row of every page was emitted as fast as the driver could deliver them, with
     * only {@code isCancelled()} consulted and never {@code requested()}. That emitter
     * defaults to {@code BackPressureStrategy.BUFFER} with an unbounded queue, so a
     * subscriber that stayed subscribed but consumed slowly did not slow the fetching
     * down — it just accumulated the whole result set in memory, silently and without
     * ever overflowing. Returning a {@code Multi} instead of a {@code Uni<List<T>>} is a
     * promise that it can be consumed incrementally in bounded memory; this keeps it.
     * <p>
     * Failures keep their previous meaning: anything from executing the query or
     * fetching a page is a {@link ScyllaQueryException}, anything from turning a row
     * into an object is a {@link ScyllaMappingException}. The transform sits above the
     * row stage so that a mapping failure is not re-labelled as a query failure.
     */
    private <R> Multi<R> rows(String cql, Object[] params, Function<Row, R> rowMapper, String mappingError) {
        Multi<AsyncResultSet> pages = pagesFrom(() -> prepareAndExecute(true, cql, params))
                .onFailure().transform(err -> new ScyllaQueryException(tableName, cql, params, err));
        return rowsOf(pages, row -> {
            try {
                return rowMapper.apply(row);
            } catch (Exception e) {
                throw new ScyllaMappingException(tableName, mappingError, e);
            }
        });
    }

    /**
     * Flattens pages into rows without widening the demand.
     * <p>
     * {@code concatenate} subscribes to one inner stream at a time and passes the
     * downstream demand through, so asking for n rows pulls at most the pages those n
     * rows live on. A merging or prefetching flatten here would put the unbounded
     * fetching straight back, one level down from where it used to be.
     */
    static <R> Multi<R> rowsOf(Multi<AsyncResultSet> pages, Function<Row, R> rowMapper) {
        return pages
                .onItem().transformToMultiAndConcatenate(page -> Multi.createFrom().iterable(page.currentPage()))
                .onItem().transform(rowMapper);
    }

    /**
     * A page at a time, the next one fetched only once the stream is asked for it.
     * <p>
     * {@code repeating().uni(...)} subscribes to the produced {@link Uni} — and so runs
     * the fetch — only when there is downstream demand, and {@code whilst} keeps
     * repeating as long as the page just emitted reports more pages.
     * <p>
     * Wrapped in {@code deferred} so that each subscription gets its own cursor: the
     * state-carrying {@code uni(Supplier, Function)} overload holds one shared state for
     * the lifetime of the {@code Uni}, which would make a second subscription resume
     * from where the first one stopped.
     */
    static Multi<AsyncResultSet> pagesFrom(Supplier<CompletionStage<AsyncResultSet>> firstPage) {
        return Multi.createFrom().deferred(() -> {
            AtomicReference<AsyncResultSet> cursor = new AtomicReference<>();
            return Multi.createBy().repeating()
                    .uni(() -> Uni.createFrom()
                            .completionStage(() -> {
                                AsyncResultSet previous = cursor.get();
                                return previous == null ? firstPage.get() : previous.fetchNextPage();
                            })
                            .invoke(cursor::set))
                    .whilst(AsyncResultSet::hasMorePages);
        });
    }

    /**
     * Executes a write whose statement text is fixed: columns absent from {@code values}
     * are left unset instead of being bound to null, so the CQL — and therefore the
     * prepared statement — stays the same regardless of which fields are populated.
     */
    protected Uni<Void> executeColumnWrite(String cql, String[] columns, Map<String, Object> values,
            Object... keyParams) {
        return Uni.createFrom()
                .completionStage(() -> prepared.prepareAsync(cql)
                        .thenCompose(ps -> session
                                .executeAsync(StatementBinder.bindColumns(session, ps, columns, values, keyParams))
                                .toCompletableFuture()))
                .replaceWithVoid()
                .onFailure()
                .transform(err -> new ScyllaWriteException(tableName, cql, values.values().toArray(), err));
    }

    protected Uni<Void> executeUpdate(String cql, Object... params) {
        return Uni.createFrom().completionStage(() -> prepareAndExecute(false, cql, params))
                .replaceWithVoid()
                .onFailure().transform(err -> new ScyllaWriteException(tableName, cql, params, err));
    }

    private CompletionStage<AsyncResultSet> prepareAndExecute(boolean idempotent, String cql, Object... params) {
        return prepared.prepareAsync(cql).thenCompose(ps -> {
            // A read is idempotent, unless the server marks the statement as a lightweight
            // transaction: retrying one that was applied would report it as not applied.
            BoundStatement bound = StatementBinder.bind(session, ps, params)
                    .setIdempotent(idempotent && !ps.isLWT());
            return session.executeAsync(bound).toCompletableFuture();
        });
    }

    private CompletionStage<AsyncResultSet> prepareAndExecutePaged(String cql, Pageable pageable, Object... params) {
        return prepared.prepareAsync(cql).thenCompose(ps -> {
            // Paged fetches are reads → idempotent, unless it is an LWT (see above).
            BoundStatement bound = StatementBinder.bind(session, ps, params)
                    .setIdempotent(!ps.isLWT())
                    .setPageSize(pageable.size());
            if (pageable.pagingState() != null) {
                bound = bound.setPagingState(PagingState.fromString(pageable.pagingState()));
            }
            return session.executeAsync(bound).toCompletableFuture();
        });
    }

    public EntityMapper<T> getEntityMapper() {
        return mapper;
    }

}
