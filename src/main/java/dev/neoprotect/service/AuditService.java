package dev.neoprotect.service;

import dev.neoprotect.NeoProtect;
import dev.neoprotect.audit.AuditEntry;
import dev.neoprotect.config.NeoProtectConfig;
import dev.neoprotect.storage.AuditDatabase;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

public final class AuditService {
    private static final AuditService INSTANCE = new AuditService();
    private static final long MAINTENANCE_INTERVAL_MILLIS = 3600000L;
    private final ThreadLocal<Boolean> suppressed = ThreadLocal.withInitial(() -> false);
    private final AtomicBoolean failureReported = new AtomicBoolean();
    private final AtomicBoolean maintenanceRunning = new AtomicBoolean();
    private volatile AuditDatabase database;
    private volatile MinecraftServer server;
    private volatile AuditDatabase.MaintenanceSettings maintenanceSettings = new AuditDatabase.MaintenanceSettings(0, 0L);
    private volatile long nextMaintenanceAt;

    private AuditService() {
    }

    public static AuditService get() {
        return INSTANCE;
    }

    public synchronized void start(MinecraftServer minecraftServer) {
        if (this.database == null) {
            Path path = minecraftServer.getWorldPath(LevelResource.ROOT).resolve("neoprotect").resolve("audit.db");
            AuditDatabase opened = new AuditDatabase(NeoProtectConfig.QUEUE_CAPACITY.get(), NeoProtectConfig.QUEUE_BYTES.get());

            try {
                opened.start(path);
                this.maintenanceSettings = opened.loadMaintenanceSettings(NeoProtectConfig.RETENTION_DAYS.get(), 0L).join();
            } catch (RuntimeException var5) {
                opened.close();
                this.database = null;
                this.server = null;
                throw var5;
            }

            this.database = opened;
            this.server = minecraftServer;
            this.nextMaintenanceAt = System.currentTimeMillis() + 3600000L;
            this.failureReported.set(false);
            NeoProtect.LOGGER.info("NeoProtect audit database opened at {}", path.toAbsolutePath());
            NeoProtect.LOGGER
                .info(
                    "Automatic maintenance: retention={} days, maximum logical size={} bytes",
                    this.maintenanceSettings.retentionDays(),
                    this.maintenanceSettings.maxBytes()
                );
            if (this.maintenanceSettings.enabled()) {
                this.runMaintenance();
            }
        }
    }

    public synchronized void stop() {
        AuditDatabase current = this.database;
        this.database = null;
        if (current != null) {
            current.close();
        }

        this.server = null;
        this.maintenanceRunning.set(false);
    }

    public void log(AuditEntry entry) {
        AuditDatabase current = this.database;
        if (current != null && !this.isSuppressed()) {
            current.insert(entry).exceptionally(throwable -> {
                if (this.failureReported.compareAndSet(false, true)) {
                    NeoProtect.LOGGER.error("Audit write failed; further errors will be counted", throwable);
                }

                return null;
            });
        }
    }

    public AuditDatabase database() {
        AuditDatabase current = this.database;
        if (current == null) {
            throw new IllegalStateException("NeoProtect database is not running");
        } else {
            return current;
        }
    }

    public AuditDatabase databaseOrNull() {
        return this.database;
    }

    public boolean isRunning() {
        return this.database != null;
    }

    public MinecraftServer server() {
        return this.server;
    }

    public AuditDatabase.MaintenanceSettings maintenanceSettings() {
        return this.maintenanceSettings;
    }

    public long nextMaintenanceAt() {
        return this.nextMaintenanceAt;
    }

    public CompletableFuture<AuditDatabase.MaintenanceSettings> configureMaintenance(int retentionDays, long maxBytes) {
        AuditDatabase current = this.database;
        if (current == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("NeoProtect database is not running"));
        } else {
            AuditDatabase.MaintenanceSettings requested = new AuditDatabase.MaintenanceSettings(retentionDays, maxBytes);
            return current.saveMaintenanceSettings(requested).thenApply(saved -> {
                this.maintenanceSettings = saved;
                this.nextMaintenanceAt = System.currentTimeMillis() + 3600000L;
                return (AuditDatabase.MaintenanceSettings)saved;
            });
        }
    }

    public CompletableFuture<AuditDatabase.MaintenanceResult> runMaintenance() {
        AuditDatabase current = this.database;
        if (current == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("NeoProtect database is not running"));
        } else if (!this.maintenanceRunning.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new IllegalStateException("自动维护正在运行"));
        } else {
            CompletableFuture<AuditDatabase.MaintenanceResult> future;
            try {
                future = current.maintain(this.maintenanceSettings, System.currentTimeMillis());
            } catch (RuntimeException var4) {
                this.maintenanceRunning.set(false);
                return CompletableFuture.failedFuture(var4);
            }

            return future.whenComplete((result, throwable) -> {
                this.maintenanceRunning.set(false);
                if (throwable != null) {
                    NeoProtect.LOGGER.error("NeoProtect automatic maintenance failed", throwable);
                } else if (result.deletedTotal() > 0L) {
                    NeoProtect.LOGGER.info("Automatic maintenance deleted {} old rows by age and {} by size", result.deletedByAge(), result.deletedBySize());
                }
            });
        }
    }

    public void tickMaintenance(MinecraftServer minecraftServer) {
        if (this.database != null && this.server == minecraftServer) {
            long now = System.currentTimeMillis();
            if (now >= this.nextMaintenanceAt) {
                this.nextMaintenanceAt = now + 3600000L;
                this.runMaintenance().exceptionally(throwable -> null);
            }
        }
    }

    public boolean isSuppressed() {
        return this.suppressed.get();
    }

    public void suppressed(Runnable operation) {
        boolean previous = this.suppressed.get();
        this.suppressed.set(true);

        try {
            operation.run();
        } finally {
            this.suppressed.set(previous);
        }
    }

    public <T> T suppressed(Supplier<T> operation) {
        boolean previous = this.suppressed.get();
        this.suppressed.set(true);

        try {
            return operation.get();
        } finally {
            this.suppressed.set(previous);
        }
    }
}
