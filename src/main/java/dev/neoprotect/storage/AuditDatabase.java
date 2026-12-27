package dev.neoprotect.storage;

import dev.neoprotect.NeoProtect;
import dev.neoprotect.audit.ActionType;
import dev.neoprotect.audit.AuditEntry;
import dev.neoprotect.audit.AuditQuery;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ThreadPoolExecutor.AbortPolicy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class AuditDatabase implements AutoCloseable {
    private static final int SCHEMA_VERSION = 3;
    private static final int PURGE_BATCH_SIZE = 50000;
    private static final int INSERT_BATCH_SIZE = 512;
    private final ThreadPoolExecutor executor;
    private final int queueCapacity;
    private final long queueByteCapacity;
    private final ConcurrentLinkedQueue<AuditDatabase.PendingInsert> pendingInserts = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingInsertCount = new AtomicInteger();
    private final AtomicLong pendingInsertBytes = new AtomicLong();
    private final AtomicBoolean insertFlushScheduled = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong droppedWrites = new AtomicLong();
    private volatile Thread databaseThread;
    private volatile Connection connection;
    private volatile Path databasePath;
    private volatile boolean acceptingWrites = true;

    public AuditDatabase(int queueCapacity) {
        this(queueCapacity, 268435456L);
    }

    public AuditDatabase(int queueCapacity, long queueByteCapacity) {
        this.queueCapacity = queueCapacity;
        this.queueByteCapacity = queueByteCapacity;
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queueCapacity), runnable -> {
            Thread thread = new Thread(runnable, "NeoProtect-Database");
            thread.setDaemon(true);
            this.databaseThread = thread;
            return thread;
        }, new AbortPolicy());
    }

    public void start(Path path) {
        this.databasePath = path;
        this.acceptingWrites = true;

        try {
            this.submit(() -> {
                Files.createDirectories(path.getParent());
                Class.forName("org.sqlite.JDBC");
                this.connection = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());

                try (Statement statement = this.connection.createStatement()) {
                    statement.execute("PRAGMA journal_mode=WAL");
                    statement.execute("PRAGMA synchronous=NORMAL");
                    statement.execute("PRAGMA foreign_keys=ON");
                    statement.execute("PRAGMA busy_timeout=5000");
                }

                this.migrate();
                return null;
            }).join();
        } catch (RuntimeException var3) {
            this.close();
            throw var3;
        }
    }

    private void migrate() throws SQLException {
        long existingVersion = this.pragmaLong("user_version");
        if (existingVersion > 3L) {
            throw new SQLException("NeoProtect database schema " + existingVersion + " is newer than supported schema 3");
        } else {
            try (Statement statement = this.connection.createStatement()) {
                statement.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS audit_event (\n    id INTEGER PRIMARY KEY AUTOINCREMENT,\n    time INTEGER NOT NULL,\n    world TEXT NOT NULL,\n    x INTEGER NOT NULL,\n    y INTEGER NOT NULL,\n    z INTEGER NOT NULL,\n    actor_uuid TEXT,\n    actor_name TEXT NOT NULL,\n    action TEXT NOT NULL,\n    subject TEXT NOT NULL,\n    before_state TEXT,\n    after_state TEXT,\n    before_data BLOB,\n    after_data BLOB,\n    metadata TEXT,\n    rollback_id TEXT\n)\n"
                );
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_time ON audit_event(time DESC)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_actor_time ON audit_event(actor_name, time DESC)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_position_time ON audit_event(world, x, z, y, time DESC)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_rollback ON audit_event(rollback_id) WHERE rollback_id IS NOT NULL");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_actor_lower_time ON audit_event(LOWER(actor_name), time DESC)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_action_time ON audit_event(action, time DESC)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_subject_time ON audit_event(subject, time DESC)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_audit_world_time ON audit_event(world, time DESC)");
                statement.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS rollback_batch (\n    id TEXT PRIMARY KEY,\n    time INTEGER NOT NULL,\n    actor_name TEXT NOT NULL,\n    mode TEXT NOT NULL,\n    query_text TEXT NOT NULL,\n    changed_count INTEGER NOT NULL\n)\n"
                );
                statement.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS maintenance_setting (\n    id INTEGER PRIMARY KEY CHECK(id = 1),\n    retention_days INTEGER NOT NULL,\n    max_bytes INTEGER NOT NULL\n)\n"
                );
                statement.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS rollback_job (\n    id TEXT PRIMARY KEY,\n    created_at INTEGER NOT NULL,\n    actor_name TEXT NOT NULL,\n    restore INTEGER NOT NULL,\n    query_text TEXT NOT NULL,\n    state TEXT NOT NULL,\n    applied_count INTEGER NOT NULL DEFAULT 0,\n    skipped_count INTEGER NOT NULL DEFAULT 0\n)\n"
                );
                statement.executeUpdate(
                    "CREATE TABLE IF NOT EXISTS rollback_job_entry (\n    job_id TEXT NOT NULL,\n    event_id INTEGER NOT NULL,\n    sequence_no INTEGER NOT NULL,\n    previous_rollback_id TEXT,\n    PRIMARY KEY(job_id, event_id),\n    FOREIGN KEY(job_id) REFERENCES rollback_job(id) ON DELETE CASCADE,\n    FOREIGN KEY(event_id) REFERENCES audit_event(id) ON DELETE RESTRICT\n)\n"
                );
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_rollback_job_state ON rollback_job(state, created_at)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_rollback_job_entry_event ON rollback_job_entry(event_id)");
                statement.execute("PRAGMA user_version=3");
            }
        }
    }

    public CompletableFuture<Void> insert(AuditEntry entry) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        long estimatedBytes = estimatedBytes(entry);
        synchronized (this) {
            if (!this.acceptingWrites) {
                this.droppedWrites.incrementAndGet();
                future.completeExceptionally(new RejectedExecutionException("NeoProtect database is closing"));
                return future;
            }

            if (this.pendingInsertCount.get() >= this.queueCapacity || estimatedBytes > this.queueByteCapacity - this.pendingInsertBytes.get()) {
                this.droppedWrites.incrementAndGet();
                future.completeExceptionally(new RejectedExecutionException("NeoProtect database write queue is full"));
                return future;
            }

            this.pendingInsertCount.incrementAndGet();
            this.pendingInsertBytes.addAndGet(estimatedBytes);
            this.pendingInserts.add(new AuditDatabase.PendingInsert(entry, estimatedBytes, future));
        }

        this.scheduleInsertFlush();
        return future;
    }

    private void scheduleInsertFlush() {
        if (this.insertFlushScheduled.compareAndSet(false, true)) {
            try {
                this.executor.execute(this::flushInsertBatch);
            } catch (RejectedExecutionException var2) {
                this.insertFlushScheduled.set(false);
                this.failPendingInserts(var2);
            }
        }
    }

    private void flushInsertBatch() {
        try {
            this.writePendingInserts(512);
        } finally {
            this.insertFlushScheduled.set(false);
            if (!this.pendingInserts.isEmpty()) {
                this.scheduleInsertFlush();
            }
        }
    }

    private void writePendingInserts(int maximum) {
        List<AuditDatabase.PendingInsert> batch = new ArrayList<>(Math.min(maximum, 512));

        while (batch.size() < maximum) {
            AuditDatabase.PendingInsert pending = this.pendingInserts.poll();
            if (pending == null) {
                break;
            }

            this.pendingInsertCount.decrementAndGet();
            this.pendingInsertBytes.addAndGet(-pending.estimatedBytes());
            batch.add(pending);
        }

        if (!batch.isEmpty()) {
            try {
                this.connection.setAutoCommit(false);

                try (PreparedStatement statement = this.connection
                        .prepareStatement(
                            "INSERT INTO audit_event(time, world, x, y, z, actor_uuid, actor_name, action, subject,\n                        before_state, after_state, before_data, after_data, metadata, rollback_id)\nVALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)\n"
                        )) {
                    for (AuditDatabase.PendingInsert pending : batch) {
                        bindEntry(statement, pending.entry());
                        statement.addBatch();
                    }

                    statement.executeBatch();
                    this.connection.commit();
                    batch.forEach(pendingx -> pendingx.future().complete(null));
                } catch (Throwable var14) {
                    this.connection.rollback();
                    this.failBatch(batch, var14);
                } finally {
                    this.connection.setAutoCommit(true);
                }
            } catch (Throwable var16) {
                this.failBatch(batch, var16);
            }
        }
    }

    private void failBatch(List<AuditDatabase.PendingInsert> batch, Throwable throwable) {
        for (AuditDatabase.PendingInsert pending : batch) {
            if (pending.future().completeExceptionally(throwable)) {
                this.droppedWrites.incrementAndGet();
            }
        }
    }

    private void flushPendingSnapshot() {
        int snapshot = this.pendingInsertCount.get();

        for (int flushed = 0; flushed < snapshot; flushed += 512) {
            this.writePendingInserts(Math.min(512, snapshot - flushed));
        }
    }

    private static void bindEntry(PreparedStatement statement, AuditEntry entry) throws SQLException {
        statement.setLong(1, entry.time());
        statement.setString(2, entry.world());
        statement.setInt(3, entry.x());
        statement.setInt(4, entry.y());
        statement.setInt(5, entry.z());
        statement.setString(6, entry.actorUuid());
        statement.setString(7, entry.actorName());
        statement.setString(8, entry.action().name());
        statement.setString(9, entry.subject());
        statement.setString(10, entry.beforeState());
        statement.setString(11, entry.afterState());
        statement.setBytes(12, entry.beforeData());
        statement.setBytes(13, entry.afterData());
        statement.setString(14, entry.metadata());
        statement.setString(15, entry.rollbackId());
    }

    private static long estimatedBytes(AuditEntry entry) {
        long bytes = 256L;
        bytes = saturatedAdd(bytes, stringBytes(entry.world()));
        bytes = saturatedAdd(bytes, stringBytes(entry.actorUuid()));
        bytes = saturatedAdd(bytes, stringBytes(entry.actorName()));
        bytes = saturatedAdd(bytes, stringBytes(entry.subject()));
        bytes = saturatedAdd(bytes, stringBytes(entry.beforeState()));
        bytes = saturatedAdd(bytes, stringBytes(entry.afterState()));
        bytes = saturatedAdd(bytes, stringBytes(entry.metadata()));
        bytes = saturatedAdd(bytes, entry.beforeData() == null ? 0L : (long)entry.beforeData().length);
        return saturatedAdd(bytes, entry.afterData() == null ? 0L : (long)entry.afterData().length);
    }

    private static long stringBytes(String value) {
        return value == null ? 0L : (long)value.length() * 2L;
    }

    private static long saturatedAdd(long left, long right) {
        return right > Long.MAX_VALUE - left ? Long.MAX_VALUE : left + right;
    }

    private void failPendingInserts(Throwable throwable) {
        AuditDatabase.PendingInsert pending;
        while ((pending = this.pendingInserts.poll()) != null) {
            this.pendingInsertCount.decrementAndGet();
            this.pendingInsertBytes.addAndGet(-pending.estimatedBytes());
            if (pending.future().completeExceptionally(throwable)) {
                this.droppedWrites.incrementAndGet();
            }
        }
    }

    public CompletableFuture<List<AuditEntry>> find(AuditQuery query) {
        return this.submit(() -> {
            this.flushPendingSnapshot();
            return this.findNow(query);
        });
    }

    public CompletableFuture<Long> count(AuditQuery query) {
        return this.submit(() -> {
            this.flushPendingSnapshot();
            return this.countNow(query);
        });
    }

    public CompletableFuture<AuditDatabase.LookupResult> lookup(AuditQuery query) {
        return this.submit(() -> {
            this.flushPendingSnapshot();
            return new AuditDatabase.LookupResult(this.findNow(query), this.countNow(query));
        });
    }

    private List<AuditEntry> findNow(AuditQuery query) throws SQLException {
        List<Object> parameters = new ArrayList<>();
        String where = this.buildWhere(query, parameters);
        String order = query.ascending() ? "ASC" : "DESC";
        String sql = "SELECT * FROM audit_event " + where + " ORDER BY time " + order + ", id " + order + " LIMIT ? OFFSET ?";
        parameters.add(query.limit());
        parameters.add((long)(query.page() - 1) * (long)query.limit());

        try (PreparedStatement statement = this.connection.prepareStatement(sql)) {
            bind(statement, parameters);

            try (ResultSet result = statement.executeQuery()) {
                List<AuditEntry> entries = new ArrayList<>();

                while (result.next()) {
                    entries.add(readEntry(result));
                }

                return entries;
            }
        }
    }

    private long countNow(AuditQuery query) throws SQLException {
        List<Object> parameters = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM audit_event " + this.buildWhere(query, parameters);

        long var6;
        try (PreparedStatement statement = this.connection.prepareStatement(sql)) {
            bind(statement, parameters);

            try (ResultSet result = statement.executeQuery()) {
                var6 = result.next() ? result.getLong(1) : 0L;
            }
        }

        return var6;
    }

    private String buildWhere(AuditQuery query, List<Object> parameters) {
        StringBuilder sql = new StringBuilder("WHERE time >= ? AND time <= ?");
        parameters.add(query.since());
        parameters.add(query.until());
        if (query.world() != null) {
            sql.append(" AND world = ?");
            parameters.add(query.world());
        }

        if (query.x() != null && query.y() != null && query.z() != null && query.radius() != null) {
            int radius = query.radius();
            sql.append(" AND x BETWEEN ? AND ? AND y BETWEEN ? AND ? AND z BETWEEN ? AND ?");
            parameters.add((long)query.x().intValue() - (long)radius);
            parameters.add((long)query.x().intValue() + (long)radius);
            parameters.add((long)query.y().intValue() - (long)radius);
            parameters.add((long)query.y().intValue() + (long)radius);
            parameters.add((long)query.z().intValue() - (long)radius);
            parameters.add((long)query.z().intValue() + (long)radius);
        }

        appendIn(sql, parameters, "LOWER(actor_name)", query.users(), false);
        if (!query.actions().isEmpty()) {
            List<String> actions = query.actions().stream().map(Enum::name).toList();
            appendIn(sql, parameters, "action", actions, false);
        }

        appendIn(sql, parameters, "subject", query.include(), false);
        appendIn(sql, parameters, "subject", query.exclude(), true);
        if (query.rollbackState() == AuditQuery.RollbackState.ACTIVE) {
            sql.append(" AND rollback_id IS NULL");
        } else if (query.rollbackState() == AuditQuery.RollbackState.ROLLED_BACK) {
            sql.append(" AND rollback_id IS NOT NULL AND rollback_id NOT LIKE 'pending:%'");
        }

        return sql.toString();
    }

    private static void appendIn(StringBuilder sql, List<Object> parameters, String column, Iterable<String> values, boolean negate) {
        List<String> list = new ArrayList<>();
        values.forEach(list::add);
        if (!list.isEmpty()) {
            sql.append(" AND ").append(column).append(negate ? " NOT IN (" : " IN (");
            sql.append("?,".repeat(list.size()));
            sql.setLength(sql.length() - 1);
            sql.append(')');
            parameters.addAll(list);
        }
    }

    public CompletableFuture<Void> markRolledBack(List<Long> ids, String batchId, String actor, String mode, String queryText) {
        return this.submit(
            () -> {
                this.connection.setAutoCommit(false);

                try (
                    PreparedStatement update = this.connection.prepareStatement("UPDATE audit_event SET rollback_id=? WHERE id=? AND rollback_id IS NULL");
                    PreparedStatement batch = this.connection
                        .prepareStatement(
                            "INSERT OR REPLACE INTO rollback_batch(id, time, actor_name, mode, query_text, changed_count)\nVALUES(?, ?, ?, ?, ?, ?)\n"
                        );
                ) {
                    for (Long id : ids) {
                        update.setString(1, batchId);
                        update.setLong(2, id);
                        update.addBatch();
                    }

                    update.executeBatch();
                    batch.setString(1, batchId);
                    batch.setLong(2, System.currentTimeMillis());
                    batch.setString(3, actor);
                    batch.setString(4, mode);
                    batch.setString(5, queryText);
                    batch.setInt(6, ids.size());
                    batch.executeUpdate();
                    this.connection.commit();
                } catch (Exception var21) {
                    this.connection.rollback();
                    throw var21;
                } finally {
                    this.connection.setAutoCommit(true);
                }

                return null;
            }
        );
    }

    public CompletableFuture<Void> markRestored(List<Long> ids, String batchId, String actor, String queryText) {
        return this.submit(
            () -> {
                this.connection.setAutoCommit(false);

                try (
                    PreparedStatement update = this.connection
                        .prepareStatement("UPDATE audit_event SET rollback_id=NULL WHERE id=? AND rollback_id IS NOT NULL");
                    PreparedStatement batch = this.connection
                        .prepareStatement(
                            "INSERT OR REPLACE INTO rollback_batch(id, time, actor_name, mode, query_text, changed_count)\nVALUES(?, ?, ?, 'restore', ?, ?)\n"
                        );
                ) {
                    for (Long id : ids) {
                        update.setLong(1, id);
                        update.addBatch();
                    }

                    update.executeBatch();
                    batch.setString(1, batchId);
                    batch.setLong(2, System.currentTimeMillis());
                    batch.setString(3, actor);
                    batch.setString(4, queryText);
                    batch.setInt(5, ids.size());
                    batch.executeUpdate();
                    this.connection.commit();
                } catch (Exception var20) {
                    this.connection.rollback();
                    throw var20;
                } finally {
                    this.connection.setAutoCommit(true);
                }

                return null;
            }
        );
    }

    public CompletableFuture<List<AuditEntry>> claimRollbackJob(List<AuditEntry> entries, String jobId, String actor, boolean restore, String queryText) {
        return this.submit(
            () -> {
                this.flushPendingSnapshot();
                List<AuditEntry> claimed = new ArrayList<>();
                String pendingId = "pending:" + jobId;
                this.connection.setAutoCommit(false);

                try (
                    PreparedStatement job = this.connection
                        .prepareStatement(
                            "INSERT INTO rollback_job(id, created_at, actor_name, restore, query_text, state)\nVALUES(?, ?, ?, ?, ?, 'RUNNING')\n"
                        );
                    PreparedStatement current = this.connection.prepareStatement("SELECT rollback_id FROM audit_event WHERE id=?");
                    PreparedStatement claim = this.connection.prepareStatement("UPDATE audit_event SET rollback_id=? WHERE id=? AND rollback_id IS ?");
                    PreparedStatement jobEntry = this.connection
                        .prepareStatement("INSERT INTO rollback_job_entry(job_id, event_id, sequence_no, previous_rollback_id)\nVALUES(?, ?, ?, ?)\n");
                ) {
                    job.setString(1, jobId);
                    job.setLong(2, System.currentTimeMillis());
                    job.setString(3, actor);
                    job.setInt(4, restore ? 1 : 0);
                    job.setString(5, queryText);
                    job.executeUpdate();
                    int sequence = 0;

                    for (AuditEntry entry : entries) {
                        current.setLong(1, entry.id());

                        String previous;
                        try (ResultSet result = current.executeQuery()) {
                            if (!result.next()) {
                                continue;
                            }

                            previous = result.getString(1);
                        }

                        if ((previous == null || !previous.startsWith("pending:")) && (!restore || previous != null) && (restore || previous == null)) {
                            claim.setString(1, pendingId);
                            claim.setLong(2, entry.id());
                            claim.setObject(3, previous);
                            if (claim.executeUpdate() == 1) {
                                jobEntry.setString(1, jobId);
                                jobEntry.setLong(2, entry.id());
                                jobEntry.setInt(3, sequence++);
                                jobEntry.setString(4, previous);
                                jobEntry.executeUpdate();
                                claimed.add(entry);
                            }
                        }
                    }

                    if (claimed.isEmpty()) {
                        try (PreparedStatement delete = this.connection.prepareStatement("DELETE FROM rollback_job WHERE id=?")) {
                            delete.setString(1, jobId);
                            delete.executeUpdate();
                        }
                    }

                    this.connection.commit();
                    return List.copyOf(claimed);
                } catch (Exception var46) {
                    this.connection.rollback();
                    throw var46;
                } finally {
                    this.connection.setAutoCommit(true);
                }
            }
        );
    }

    public CompletableFuture<Void> persistRollbackProgress(String jobId, boolean restore, List<Long> appliedIds, List<Long> skippedIds) {
        return this.submit(
            () -> {
                String pendingId = "pending:" + jobId;
                this.connection.setAutoCommit(false);

                try (
                    PreparedStatement previous = this.connection
                        .prepareStatement("SELECT previous_rollback_id FROM rollback_job_entry WHERE job_id=? AND event_id=?\n");
                    PreparedStatement update = this.connection.prepareStatement("UPDATE audit_event SET rollback_id=? WHERE id=? AND rollback_id=?\n");
                    PreparedStatement delete = this.connection.prepareStatement("DELETE FROM rollback_job_entry WHERE job_id=? AND event_id=?\n");
                    PreparedStatement counts = this.connection
                        .prepareStatement(
                            "UPDATE rollback_job\nSET applied_count=applied_count+?, skipped_count=skipped_count+?\nWHERE id=? AND state='RUNNING'\n"
                        );
                ) {
                    for (Long id : appliedIds) {
                        update.setString(1, restore ? null : jobId);
                        update.setLong(2, id);
                        update.setString(3, pendingId);
                        if (update.executeUpdate() != 1) {
                            throw new SQLException("Rollback job lost its claim for audit event " + id);
                        }

                        deleteJobEntry(delete, jobId, id);
                    }

                    for (Long id : skippedIds) {
                        previous.setString(1, jobId);
                        previous.setLong(2, id);

                        String previousRollbackId;
                        try (ResultSet result = previous.executeQuery()) {
                            if (!result.next()) {
                                throw new SQLException("Missing rollback job entry for audit event " + id);
                            }

                            previousRollbackId = result.getString(1);
                        }

                        update.setString(1, previousRollbackId);
                        update.setLong(2, id);
                        update.setString(3, pendingId);
                        if (update.executeUpdate() != 1) {
                            throw new SQLException("Rollback job lost its claim for audit event " + id);
                        }

                        deleteJobEntry(delete, jobId, id);
                    }

                    counts.setInt(1, appliedIds.size());
                    counts.setInt(2, skippedIds.size());
                    counts.setString(3, jobId);
                    if (counts.executeUpdate() != 1) {
                        throw new SQLException("Rollback job is no longer running: " + jobId);
                    }

                    this.connection.commit();
                } catch (Exception var39) {
                    this.connection.rollback();
                    throw var39;
                } finally {
                    this.connection.setAutoCommit(true);
                }

                return null;
            }
        );
    }

    private static void deleteJobEntry(PreparedStatement statement, String jobId, long eventId) throws SQLException {
        statement.setString(1, jobId);
        statement.setLong(2, eventId);
        if (statement.executeUpdate() != 1) {
            throw new SQLException("Could not finish rollback job entry " + eventId);
        }
    }

    public CompletableFuture<AuditDatabase.JobCompletion> finishRollbackJob(String jobId) {
        return this.submit(
            () -> {
                this.connection.setAutoCommit(false);

                AuditDatabase.JobCompletion var45;
                try (
                    PreparedStatement remaining = this.connection.prepareStatement("SELECT COUNT(*) FROM rollback_job_entry WHERE job_id=?");
                    PreparedStatement read = this.connection
                        .prepareStatement("SELECT actor_name, restore, query_text, state, applied_count, skipped_count\nFROM rollback_job WHERE id=?\n");
                    PreparedStatement complete = this.connection.prepareStatement("UPDATE rollback_job SET state='COMPLETE' WHERE id=? AND state='RUNNING'");
                    PreparedStatement batch = this.connection
                        .prepareStatement(
                            "INSERT OR REPLACE INTO rollback_batch(id, time, actor_name, mode, query_text, changed_count)\nVALUES(?, ?, ?, ?, ?, ?)\n"
                        );
                ) {
                    remaining.setString(1, jobId);

                    try (ResultSet result = remaining.executeQuery()) {
                        if (!result.next() || result.getLong(1) != 0L) {
                            throw new SQLException("Rollback job still has pending entries: " + jobId);
                        }
                    }

                    read.setString(1, jobId);

                    boolean restore;
                    String queryText;
                    String state;
                    int applied;
                    int skipped;
                    String actor;
                    try (ResultSet resultx = read.executeQuery()) {
                        if (!resultx.next()) {
                            throw new SQLException("Rollback job does not exist: " + jobId);
                        }

                        actor = resultx.getString(1);
                        restore = resultx.getInt(2) != 0;
                        queryText = resultx.getString(3);
                        state = resultx.getString(4);
                        applied = resultx.getInt(5);
                        skipped = resultx.getInt(6);
                    }

                    if (!state.equals("COMPLETE")) {
                        complete.setString(1, jobId);
                        if (complete.executeUpdate() != 1) {
                            throw new SQLException("Could not complete rollback job: " + jobId);
                        }

                        batch.setString(1, jobId);
                        batch.setLong(2, System.currentTimeMillis());
                        batch.setString(3, actor);
                        batch.setString(4, restore ? "restore" : "rollback");
                        batch.setString(5, queryText);
                        batch.setInt(6, applied);
                        batch.executeUpdate();
                    }

                    this.connection.commit();
                    var45 = new AuditDatabase.JobCompletion(applied, skipped);
                } catch (Exception var42) {
                    this.connection.rollback();
                    throw var42;
                } finally {
                    this.connection.setAutoCommit(true);
                }

                return var45;
            }
        );
    }

    public CompletableFuture<List<AuditDatabase.PendingRollbackJob>> loadPendingRollbackJobs() {
        return this.submit(
            () -> {
                this.flushPendingSnapshot();
                List<AuditDatabase.PendingJobMetadata> metadata = new ArrayList<>();

                try (
                    PreparedStatement jobStatement = this.connection
                        .prepareStatement(
                            "SELECT id, actor_name, restore, query_text, applied_count, skipped_count\nFROM rollback_job WHERE state='RUNNING' ORDER BY created_at, id\n"
                        );
                    ResultSet result = jobStatement.executeQuery();
                ) {
                    while (result.next()) {
                        metadata.add(
                            new AuditDatabase.PendingJobMetadata(
                                result.getString(1), result.getString(2), result.getInt(3) != 0, result.getString(4), result.getInt(5), result.getInt(6)
                            )
                        );
                    }
                }

                List<AuditDatabase.PendingRollbackJob> jobs = new ArrayList<>(metadata.size());

                try (PreparedStatement entryStatement = this.connection
                        .prepareStatement(
                            "SELECT audit_event.*\nFROM rollback_job_entry\nJOIN audit_event ON audit_event.id=rollback_job_entry.event_id\nWHERE rollback_job_entry.job_id=?\nORDER BY rollback_job_entry.sequence_no\n"
                        )) {
                    for (AuditDatabase.PendingJobMetadata job : metadata) {
                        entryStatement.setString(1, job.jobId());
                        List<AuditEntry> entries = new ArrayList<>();

                        try (ResultSet entryResult = entryStatement.executeQuery()) {
                            while (entryResult.next()) {
                                entries.add(readEntry(entryResult));
                            }
                        }

                        jobs.add(
                            new AuditDatabase.PendingRollbackJob(
                                job.jobId(), job.actor(), job.restore(), job.queryText(), job.appliedCount(), job.skippedCount(), List.copyOf(entries)
                            )
                        );
                    }
                }

                return List.copyOf(jobs);
            }
        );
    }

    public CompletableFuture<Integer> purgeBefore(long cutoff) {
        return this.submit(
            () -> {
                this.flushPendingSnapshot();
                int total = 0;

                int deleted;
                do {
                    try (PreparedStatement statement = this.connection
                            .prepareStatement(
                                "DELETE FROM audit_event\nWHERE id IN (\n    SELECT id FROM audit_event\n    WHERE time < ? AND id NOT IN (SELECT event_id FROM rollback_job_entry)\n    ORDER BY time, id\n    LIMIT ?\n)\n"
                            )) {
                        statement.setLong(1, cutoff);
                        statement.setInt(2, 50000);
                        deleted = statement.executeUpdate();
                    }

                    total = Math.addExact(total, deleted);
                    this.flushPendingSnapshot();
                } while (deleted == 50000 && !this.closed.get());

                if (total > 0) {
                    this.cleanupRollbackHistory();
                    this.checkpointWal();
                }

                return total;
            }
        );
    }

    public CompletableFuture<AuditDatabase.MaintenanceSettings> loadMaintenanceSettings(int defaultRetentionDays, long defaultMaxBytes) {
        return this.submit(
            () -> {
                try (PreparedStatement insert = this.connection
                        .prepareStatement("INSERT OR IGNORE INTO maintenance_setting(id, retention_days, max_bytes)\nVALUES(1, ?, ?)\n")) {
                    insert.setInt(1, Math.max(0, defaultRetentionDays));
                    insert.setLong(2, Math.max(0L, defaultMaxBytes));
                    insert.executeUpdate();
                }

                return this.readMaintenanceSettings();
            }
        );
    }

    public CompletableFuture<AuditDatabase.MaintenanceSettings> saveMaintenanceSettings(AuditDatabase.MaintenanceSettings settings) {
        return this.submit(
            () -> {
                try (PreparedStatement statement = this.connection
                        .prepareStatement(
                            "INSERT INTO maintenance_setting(id, retention_days, max_bytes)\nVALUES(1, ?, ?)\nON CONFLICT(id) DO UPDATE SET\n    retention_days=excluded.retention_days,\n    max_bytes=excluded.max_bytes\n"
                        )) {
                    statement.setInt(1, settings.retentionDays());
                    statement.setLong(2, settings.maxBytes());
                    statement.executeUpdate();
                }

                return settings;
            }
        );
    }

    public CompletableFuture<AuditDatabase.MaintenanceResult> maintain(AuditDatabase.MaintenanceSettings settings, long now) {
        return this.submit(
            () -> {
                this.flushPendingSnapshot();
                long logicalBytesBefore = this.logicalBytes();
                long deletedByAge = 0L;
                long deletedBySize = 0L;
                if (settings.retentionDays() > 0) {
                    long retentionMillis = TimeUnit.DAYS.toMillis((long)settings.retentionDays());
                    long cutoff = now - retentionMillis;

                    int deleted;
                    do {
                        try (PreparedStatement statement = this.connection
                                .prepareStatement(
                                    "DELETE FROM audit_event\nWHERE id IN (\n    SELECT id FROM audit_event\n    WHERE time < ? AND id NOT IN (SELECT event_id FROM rollback_job_entry)\n    ORDER BY time, id\n    LIMIT ?\n)\n"
                                )) {
                            statement.setLong(1, cutoff);
                            statement.setInt(2, 50000);
                            deleted = statement.executeUpdate();
                        }

                        deletedByAge += (long)deleted;
                        this.flushPendingSnapshot();
                    } while (deleted == 50000 && !this.closed.get());
                }

                for (long logicalBytes = this.logicalBytes();
                    !this.closed.get() && settings.maxBytes() > 0L && logicalBytes > settings.maxBytes();
                    logicalBytes = this.logicalBytes()
                ) {
                    long rows = this.rowCount();
                    if (rows == 0L) {
                        break;
                    }

                    int batchSize = (int)Math.min(50000L, Math.max(1L, rows / 20L));

                    int deleted;
                    try (PreparedStatement statement = this.connection
                            .prepareStatement(
                                "DELETE FROM audit_event\nWHERE id IN (\n    SELECT id FROM audit_event\n    WHERE id NOT IN (SELECT event_id FROM rollback_job_entry)\n    ORDER BY time, id\n    LIMIT ?\n)\n"
                            )) {
                        statement.setInt(1, batchSize);
                        deleted = statement.executeUpdate();
                    }

                    if (deleted == 0) {
                        break;
                    }

                    deletedBySize += (long)deleted;
                    this.flushPendingSnapshot();
                }

                if (deletedByAge > 0L || deletedBySize > 0L) {
                    this.cleanupRollbackHistory();
                    this.checkpointWal();
                }

                return new AuditDatabase.MaintenanceResult(deletedByAge, deletedBySize, logicalBytesBefore, this.logicalBytes());
            }
        );
    }

    private AuditDatabase.MaintenanceSettings readMaintenanceSettings() throws SQLException {
        AuditDatabase.MaintenanceSettings var9;
        try (
            Statement statement = this.connection.createStatement();
            ResultSet result = statement.executeQuery("SELECT retention_days, max_bytes FROM maintenance_setting WHERE id=1");
        ) {
            if (!result.next()) {
                return new AuditDatabase.MaintenanceSettings(0, 0L);
            }

            var9 = new AuditDatabase.MaintenanceSettings(result.getInt(1), result.getLong(2));
        }

        return var9;
    }

    private long rowCount() throws SQLException {
        long var3;
        try (
            Statement statement = this.connection.createStatement();
            ResultSet result = statement.executeQuery("SELECT COUNT(*) FROM audit_event");
        ) {
            var3 = result.next() ? result.getLong(1) : 0L;
        }

        return var3;
    }

    private long logicalBytes() throws SQLException {
        long pageCount = this.pragmaLong("page_count");
        long freePages = this.pragmaLong("freelist_count");
        long pageSize = this.pragmaLong("page_size");
        long usedPages = Math.max(0L, pageCount - freePages);
        return usedPages > Long.MAX_VALUE / Math.max(1L, pageSize) ? Long.MAX_VALUE : usedPages * pageSize;
    }

    private long pragmaLong(String name) throws SQLException {
        long var4;
        try (
            Statement statement = this.connection.createStatement();
            ResultSet result = statement.executeQuery("PRAGMA " + name);
        ) {
            var4 = result.next() ? result.getLong(1) : 0L;
        }

        return var4;
    }

    private void cleanupRollbackHistory() throws SQLException {
        try (Statement statement = this.connection.createStatement()) {
            statement.executeUpdate("DELETE FROM rollback_batch\nWHERE id NOT IN (\n    SELECT rollback_id FROM audit_event WHERE rollback_id IS NOT NULL\n)\n");
            statement.executeUpdate("DELETE FROM rollback_job\nWHERE state='COMPLETE' AND id NOT IN (SELECT id FROM rollback_batch)\n");
        }
    }

    private void checkpointWal() throws SQLException {
        try (Statement statement = this.connection.createStatement()) {
            statement.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
    }

    public CompletableFuture<AuditDatabase.DatabaseStatus> status() {
        return this.submit(
            () -> {
                this.flushPendingSnapshot();

                AuditDatabase.DatabaseStatus var12;
                try (
                    Statement statement = this.connection.createStatement();
                    ResultSet result = statement.executeQuery("SELECT COUNT(*), MIN(time), MAX(time) FROM audit_event");
                ) {
                    long size = this.physicalBytes();
                    long logicalBytes = this.logicalBytes();
                    if (!result.next()) {
                        return new AuditDatabase.DatabaseStatus(
                            0L,
                            0L,
                            0L,
                            size,
                            logicalBytes,
                            this.pendingInsertCount.get() + this.executor.getQueue().size(),
                            this.pendingInsertBytes.get(),
                            this.droppedWrites.get()
                        );
                    }

                    var12 = new AuditDatabase.DatabaseStatus(
                        result.getLong(1),
                        result.getLong(2),
                        result.getLong(3),
                        size,
                        logicalBytes,
                        this.pendingInsertCount.get() + this.executor.getQueue().size(),
                        this.pendingInsertBytes.get(),
                        this.droppedWrites.get()
                    );
                }

                return var12;
            }
        );
    }

    private long physicalBytes() throws IOException {
        if (this.databasePath == null) {
            return 0L;
        } else {
            long total = 0L;
            String fileName = this.databasePath.getFileName().toString();

            for (Path path : List.of(
                this.databasePath, this.databasePath.resolveSibling(fileName + "-wal"), this.databasePath.resolveSibling(fileName + "-shm")
            )) {
                if (Files.exists(path)) {
                    total = Math.addExact(total, Files.size(path));
                }
            }

            return total;
        }
    }

    private static AuditEntry readEntry(ResultSet result) throws SQLException {
        return new AuditEntry(
            result.getLong("id"),
            result.getLong("time"),
            result.getString("world"),
            result.getInt("x"),
            result.getInt("y"),
            result.getInt("z"),
            result.getString("actor_uuid"),
            result.getString("actor_name"),
            ActionType.valueOf(result.getString("action").toUpperCase(Locale.ROOT)),
            result.getString("subject"),
            result.getString("before_state"),
            result.getString("after_state"),
            result.getBytes("before_data"),
            result.getBytes("after_data"),
            result.getString("metadata"),
            result.getString("rollback_id")
        );
    }

    private static void bind(PreparedStatement statement, List<Object> parameters) throws SQLException {
        for (int index = 0; index < parameters.size(); index++) {
            statement.setObject(index + 1, parameters.get(index));
        }
    }

    private <T> CompletableFuture<T> submit(AuditDatabase.SqlCallable<T> task) {
        CompletableFuture<T> future = new CompletableFuture<>();

        try {
            this.executor.execute(() -> {
                try {
                    future.complete(task.call());
                } catch (Throwable var3) {
                    future.completeExceptionally(var3);
                }
            });
        } catch (RejectedExecutionException var4) {
            future.completeExceptionally(var4);
        }

        return future;
    }

    public long droppedWrites() {
        return this.droppedWrites.get();
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true)) {
            synchronized (this) {
                this.acceptingWrites = false;
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60L);

            try {
                CompletableFuture<Void> closeFuture = new CompletableFuture<>();
                Runnable closeTask = () -> {
                    try {
                        this.closeConnection();
                        closeFuture.complete(null);
                    } catch (Throwable var3x) {
                        closeFuture.completeExceptionally(var3x);
                    }
                };
                if (Thread.currentThread() == this.databaseThread) {
                    closeTask.run();
                } else {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0L || !this.executor.getQueue().offer(closeTask, remaining, TimeUnit.NANOSECONDS)) {
                        throw new RejectedExecutionException("Timed out while queueing the database close task");
                    }

                    this.executor.prestartCoreThread();
                }

                long remaining = deadline - System.nanoTime();
                if (remaining <= 0L) {
                    throw new TimeoutException("Timed out while closing the database");
                }

                closeFuture.get(remaining, TimeUnit.NANOSECONDS);
            } catch (Exception var17) {
                NeoProtect.LOGGER.error("Could not drain and close the NeoProtect database cleanly", var17);
                this.failPendingInserts(var17);
            } finally {
                this.executor.shutdown();
                if (Thread.currentThread() != this.databaseThread) {
                    try {
                        if (!this.executor.awaitTermination(10L, TimeUnit.SECONDS)) {
                            NeoProtect.LOGGER.error("NeoProtect database executor did not terminate cleanly");
                            this.executor.shutdownNow();
                        }
                    } catch (InterruptedException var15) {
                        Thread.currentThread().interrupt();
                        this.executor.shutdownNow();
                    }
                }
            }
        }
    }

    private void closeConnection() throws SQLException {
        while (!this.pendingInserts.isEmpty()) {
            this.writePendingInserts(512);
        }

        if (this.connection != null) {
            try {
                this.checkpointWal();
            } finally {
                this.connection.close();
                this.connection = null;
            }
        }
    }

    public static record DatabaseStatus(long rows, long oldest, long newest, long fileBytes, long logicalBytes, int queued, long queuedBytes, long dropped) {
    }

    public static record JobCompletion(int applied, int skipped) {
    }

    public static record LookupResult(List<AuditEntry> entries, long total) {
        public LookupResult(List<AuditEntry> entries, long total) {
            entries = List.copyOf(entries);
            this.entries = entries;
            this.total = total;
        }
    }

    public static record MaintenanceResult(long deletedByAge, long deletedBySize, long logicalBytesBefore, long logicalBytesAfter) {
        public long deletedTotal() {
            return this.deletedByAge + this.deletedBySize;
        }
    }

    public static record MaintenanceSettings(int retentionDays, long maxBytes) {
        public MaintenanceSettings(int retentionDays, long maxBytes) {
            if (retentionDays < 0) {
                throw new IllegalArgumentException("retentionDays cannot be negative");
            } else if (maxBytes < 0L) {
                throw new IllegalArgumentException("maxBytes cannot be negative");
            } else {
                this.retentionDays = retentionDays;
                this.maxBytes = maxBytes;
            }
        }

        public boolean enabled() {
            return this.retentionDays > 0 || this.maxBytes > 0L;
        }
    }

    private static record PendingInsert(AuditEntry entry, long estimatedBytes, CompletableFuture<Void> future) {
    }

    private static record PendingJobMetadata(String jobId, String actor, boolean restore, String queryText, int appliedCount, int skippedCount) {
    }

    public static record PendingRollbackJob(
        String jobId, String actor, boolean restore, String queryText, int appliedCount, int skippedCount, List<AuditEntry> entries
    ) {
    }

    @FunctionalInterface
    private interface SqlCallable<T> {
        T call() throws Exception;
    }
}
