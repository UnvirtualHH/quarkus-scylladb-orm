package io.quarkiverse.quarkus.scylladb.orm.it.model;

import java.time.Instant;

import io.quarkiverse.quarkus.scylladb.orm.enums.ReturnType;
import io.quarkiverse.quarkus.scylladb.orm.mapping.*;

/**
 * A lease held through lightweight transactions: the pattern {@code ReturnType.APPLIED}
 * exists for. {@code LightweightTransactionTest} runs it against ScyllaDB.
 */
@Table("scheduler_lock")
@Queries({
        @Query(name = "tryAcquire", cql = "INSERT INTO scheduler_lock (name, owner, acquired_at) "
                + "VALUES (:name, :owner, :acquiredAt) IF NOT EXISTS USING TTL :ttl", returnType = ReturnType.APPLIED, paramTypes = @Query.Param(name = "ttl", type = int.class)),
        @Query(name = "release", cql = "DELETE FROM scheduler_lock WHERE name = :name IF owner = :owner", returnType = ReturnType.APPLIED),
        @Query(name = "handOver", cql = "UPDATE scheduler_lock SET owner = :owner WHERE name = :name IF EXISTS", returnType = ReturnType.APPLIED)
})
@GenerateRepository(GenerateRepository.RepositoryType.BOTH)
public class SchedulerLock {

    @PartitionKey
    private String name;

    private String owner;

    @Column("acquired_at")
    private Instant acquiredAt;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getOwner() {
        return owner;
    }

    public void setOwner(String owner) {
        this.owner = owner;
    }

    public Instant getAcquiredAt() {
        return acquiredAt;
    }

    public void setAcquiredAt(Instant acquiredAt) {
        this.acquiredAt = acquiredAt;
    }
}
