package dev.neoprotect.service;

import dev.neoprotect.NeoProtect;
import dev.neoprotect.audit.ActionType;
import dev.neoprotect.audit.AuditEntry;
import dev.neoprotect.config.NeoProtectConfig;
import dev.neoprotect.storage.AuditDatabase;
import dev.neoprotect.util.BlockStateCodec;
import dev.neoprotect.util.InventoryCodec;
import dev.neoprotect.util.NbtCodec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

public final class RollbackService {
    private static final RollbackService INSTANCE = new RollbackService();
    private static final int MAX_JOBS = 8;
    private final Deque<RollbackService.Job> jobs = new ArrayDeque<>();
    private MinecraftServer activeServer;
    private int claimingJobs;

    private RollbackService() {
    }

    public static RollbackService get() {
        return INSTANCE;
    }

    public synchronized void start(MinecraftServer server) {
        this.activeServer = server;
        this.jobs.clear();
        this.claimingJobs = 0;
        AuditService.get().database().loadPendingRollbackJobs().whenComplete((pendingJobs, throwable) -> server.execute(() -> {
                if (this.activeServer == server) {
                    if (throwable != null) {
                        NeoProtect.LOGGER.error("Could not load unfinished rollback jobs", throwable);
                    } else {
                        synchronized (this) {
                            for (AuditDatabase.PendingRollbackJob pending : pendingJobs) {
                                this.jobs.addLast(RollbackService.Job.resumed(pending));
                            }
                        }

                        if (!pendingJobs.isEmpty()) {
                            NeoProtect.LOGGER.warn("Resuming {} unfinished NeoProtect rollback job(s)", pendingJobs.size());
                        }
                    }
                }
            }));
    }

    public synchronized void stop() {
        this.activeServer = null;
        this.jobs.clear();
        this.claimingJobs = 0;
    }

    public CompletableFuture<RollbackService.EnqueueResult> enqueue(
        List<AuditEntry> entries, boolean restore, String actor, String queryText, Consumer<RollbackService.Result> completion
    ) {
        MinecraftServer server;
        synchronized (this) {
            server = this.activeServer;
            if (server == null) {
                return CompletableFuture.completedFuture(new RollbackService.EnqueueResult(false, 0, null, "服务器正在停止，无法创建回滚任务。"));
            }

            if (entries.isEmpty() || this.jobs.size() + this.claimingJobs >= 8) {
                return CompletableFuture.completedFuture(new RollbackService.EnqueueResult(false, 0, null, entries.isEmpty() ? "没有可处理的变化。" : "回滚任务队列已满。"));
            }

            this.claimingJobs++;
        }

        String jobId = UUID.randomUUID().toString();
        return AuditService.get().database().claimRollbackJob(entries, jobId, actor, restore, queryText).handle((claimed, throwable) -> {
            synchronized (this) {
                this.claimingJobs = Math.max(0, this.claimingJobs - 1);
            }

            if (throwable != null) {
                throw new CompletionException(throwable);
            } else if (claimed.isEmpty()) {
                return new RollbackService.EnqueueResult(false, 0, null, "这些记录已被其他任务锁定或处理。");
            } else {
                synchronized (this) {
                    if (this.activeServer == server) {
                        this.jobs.addLast(RollbackService.Job.created(jobId, (List<AuditEntry>)claimed, restore, actor, queryText, completion));
                    }
                }

                return new RollbackService.EnqueueResult(true, claimed.size(), jobId, null);
            }
        });
    }

    public synchronized int queuedJobs() {
        return this.jobs.size() + this.claimingJobs;
    }

    public void tick(MinecraftServer server) {
        RollbackService.Job job;
        synchronized (this) {
            if (this.activeServer != server) {
                return;
            }

            job = this.jobs.peekFirst();
        }

        if (job != null && !job.persistencePending && !job.finishing && System.currentTimeMillis() >= job.retryAfter) {
            if (job.entries.isEmpty()) {
                this.finishJob(server, job);
            } else {
                int maximum = NeoProtectConfig.ROLLBACK_PER_TICK.get();
                long deadline = System.nanoTime() + (long)NeoProtectConfig.ROLLBACK_MILLIS_PER_TICK.get().intValue() * 1000000L;
                List<AuditEntry> processedEntries = new ArrayList<>();
                List<Long> appliedIds = new ArrayList<>();
                List<Long> skippedIds = new ArrayList<>();
                Map<RollbackService.SkipReason, Integer> skippedReasons = new EnumMap<>(RollbackService.SkipReason.class);
                AuditService.get()
                    .suppressed(
                        () -> {
                            while (processedEntries.size() < maximum && !job.entries.isEmpty() && (processedEntries.isEmpty() || System.nanoTime() < deadline)) {
                                AuditEntry entry = job.entries.removeFirst();
                                processedEntries.add(entry);

                                try {
                                    RollbackService.ApplyOutcome outcome = this.apply(server, entry, job.restore);
                                    if (outcome.applied()) {
                                        appliedIds.add(entry.id());
                                    } else {
                                        skippedIds.add(entry.id());
                                        skippedReasons.merge(outcome.skipReason(), 1, Integer::sum);
                                        NeoProtect.LOGGER
                                            .debug(
                                                "Skipped audit event {} during {}: {} at {} [{}, {}, {}]",
                                                new Object[]{
                                                    entry.id(),
                                                    job.restore ? "restore" : "rollback",
                                                    outcome.skipReason(),
                                                    entry.world(),
                                                    entry.x(),
                                                    entry.y(),
                                                    entry.z()
                                                }
                                            );
                                    }
                                } catch (RuntimeException var12) {
                                    skippedIds.add(entry.id());
                                    skippedReasons.merge(RollbackService.SkipReason.ERROR, 1, Integer::sum);
                                    NeoProtect.LOGGER
                                        .warn("Failed to apply audit event {} during {}", new Object[]{entry.id(), job.restore ? "restore" : "rollback", var12});
                                }
                            }
                        }
                    );
                job.persistencePending = true;
                AuditService.get()
                    .database()
                    .persistRollbackProgress(job.jobId, job.restore, appliedIds, skippedIds)
                    .whenComplete((unused, throwable) -> server.execute(() -> {
                            if (this.activeServer == server) {
                                job.persistencePending = false;
                                if (throwable == null) {
                                    job.applied = job.applied + appliedIds.size();
                                    job.skipped = job.skipped + skippedIds.size();
                                    skippedReasons.forEach((reason, count) -> job.skipReasons.merge(reason, count, Integer::sum));
                                } else {
                                    for (int index = processedEntries.size() - 1; index >= 0; index--) {
                                        job.entries.addFirst(processedEntries.get(index));
                                    }

                                    job.retryAfter = System.currentTimeMillis() + 1000L;
                                    NeoProtect.LOGGER.error("Could not persist rollback progress for {}; retrying safely", job.jobId, throwable);
                                }
                            }
                        }));
            }
        }
    }

    private void finishJob(MinecraftServer server, RollbackService.Job job) {
        job.finishing = true;
        AuditService.get()
            .database()
            .finishRollbackJob(job.jobId)
            .whenComplete(
                (completion, throwable) -> server.execute(
                        () -> {
                            if (this.activeServer == server) {
                                if (throwable != null) {
                                    job.finishing = false;
                                    job.retryAfter = System.currentTimeMillis() + 1000L;
                                    NeoProtect.LOGGER.error("Could not complete rollback job {}; retrying", job.jobId, throwable);
                                } else {
                                    synchronized (this) {
                                        this.jobs.removeFirstOccurrence(job);
                                    }

                                    RollbackService.Result result = new RollbackService.Result(
                                        completion.applied(), completion.skipped(), job.jobId, null, job.originalEntries, Map.copyOf(job.skipReasons)
                                    );
                                    if (job.completion != null) {
                                        job.completion.accept(result);
                                    } else {
                                        NeoProtect.LOGGER
                                            .info(
                                                "Resumed rollback job {} completed: {} applied, {} skipped",
                                                new Object[]{job.jobId, completion.applied(), completion.skipped()}
                                            );
                                    }
                                }
                            }
                        }
                    )
            );
    }

    private RollbackService.ApplyOutcome apply(MinecraftServer server, AuditEntry entry, boolean restore) {
        if (entry.action() != ActionType.BLOCK_BREAK
            && entry.action() != ActionType.BLOCK_PLACE
            && entry.action() != ActionType.BLOCK_CHANGE
            && entry.action() != ActionType.CONTAINER) {
            return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.UNSUPPORTED_ACTION);
        } else {
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(entry.world()));
            ServerLevel level = server.getLevel(key);
            if (level == null) {
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.WORLD_UNAVAILABLE);
            } else {
                return entry.action() == ActionType.CONTAINER ? this.applyContainer(level, entry, restore) : this.applyBlock(level, entry, restore);
            }
        }
    }

    private RollbackService.ApplyOutcome applyBlock(ServerLevel level, AuditEntry entry, boolean restore) {
        BlockPos pos = new BlockPos(entry.x(), entry.y(), entry.z());
        BlockState target = BlockStateCodec.decode(restore ? entry.afterState() : entry.beforeState());
        BlockState expected = BlockStateCodec.decode(restore ? entry.beforeState() : entry.afterState());
        byte[] targetData = restore ? entry.afterData() : entry.beforeData();
        byte[] expectedData = restore ? entry.beforeData() : entry.afterData();
        CompoundTag targetTag = NbtCodec.decode(targetData);
        BlockState current = level.getBlockState(pos);
        if (current.equals(target)) {
            BlockEntity currentBlockEntity = level.getBlockEntity(pos);
            if (nbtMatches(currentBlockEntity, targetTag, level)) {
                return RollbackService.ApplyOutcome.APPLIED;
            } else if (current.equals(expected) && targetTag != null && nbtMatches(currentBlockEntity, NbtCodec.decode(expectedData), level)) {
                return this.restoreBlockEntityData(level, pos, target, targetTag)
                    ? RollbackService.ApplyOutcome.APPLIED
                    : RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.BLOCK_ENTITY_RESTORE_FAILED);
            } else {
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.BLOCK_ENTITY_CONFLICT);
            }
        } else {
            CompoundTag expectedTag = NbtCodec.decode(expectedData);
            if (!current.equals(expected)) {
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.BLOCK_STATE_CONFLICT);
            } else if (!nbtMatches(level.getBlockEntity(pos), expectedTag, level)) {
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.BLOCK_ENTITY_CONFLICT);
            } else if (targetTag == null && stateCreatesBlockEntity(target, pos)) {
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.MISSING_BLOCK_ENTITY_SNAPSHOT);
            } else {
                try {
                    if (!level.setBlock(pos, target, 3)) {
                        return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.BLOCK_WRITE_REJECTED);
                    }

                    if (targetTag == null || this.restoreBlockEntityData(level, pos, target, targetTag)) {
                        return RollbackService.ApplyOutcome.APPLIED;
                    }
                } catch (RuntimeException var13) {
                    this.compensateBlockChange(level, pos, expected, expectedTag);
                    throw var13;
                }

                this.compensateBlockChange(level, pos, expected, expectedTag);
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.BLOCK_ENTITY_RESTORE_FAILED);
            }
        }
    }

    static boolean stateCreatesBlockEntity(BlockState state, BlockPos pos) {
        if (state.getBlock() instanceof EntityBlock entityBlock && entityBlock.newBlockEntity(pos, state) != null) {
            return true;
        }

        return false;
    }

    private void compensateBlockChange(ServerLevel level, BlockPos pos, BlockState expected, CompoundTag expectedTag) {
        try {
            if (!level.setBlock(pos, expected, 3) || expectedTag != null && !this.restoreBlockEntityData(level, pos, expected, expectedTag)) {
                NeoProtect.LOGGER.error("Could not compensate a partial rollback at {} in {}", pos, level.dimension().location());
            }
        } catch (RuntimeException var6) {
            NeoProtect.LOGGER.error("Could not compensate a partial rollback at {} in {}", new Object[]{pos, level.dimension().location(), var6});
        }
    }

    private boolean restoreBlockEntityData(ServerLevel level, BlockPos pos, BlockState state, CompoundTag savedTag) {
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity == null) {
            return false;
        } else {
            CompoundTag tag = savedTag.copy();
            tag.putInt("x", pos.getX());
            tag.putInt("y", pos.getY());
            tag.putInt("z", pos.getZ());
            blockEntity.loadWithComponents(tag, level.registryAccess());
            blockEntity.setChanged();
            level.sendBlockUpdated(pos, state, state, 3);
            return true;
        }
    }

    private RollbackService.ApplyOutcome applyContainer(ServerLevel level, AuditEntry entry, boolean restore) {
        BlockEntity blockEntity = level.getBlockEntity(new BlockPos(entry.x(), entry.y(), entry.z()));
        if (blockEntity instanceof Container container) {
            byte[] target = restore ? entry.afterData() : entry.beforeData();
            byte[] expected = restore ? entry.beforeData() : entry.afterData();
            byte[] current = InventoryCodec.capture(container, level.registryAccess());
            if (nbtEquals(current, target)) {
                return RollbackService.ApplyOutcome.APPLIED;
            } else if (!nbtEquals(current, expected)) {
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.CONTAINER_CONFLICT);
            } else {
                try {
                    InventoryCodec.restore(container, target, level.registryAccess());
                    if (nbtEquals(InventoryCodec.capture(container, level.registryAccess()), target)) {
                        return RollbackService.ApplyOutcome.APPLIED;
                    }
                } catch (RuntimeException var11) {
                    RuntimeException compensationFailure = this.compensateContainer(level, blockEntity, container, current);
                    if (compensationFailure != null) {
                        var11.addSuppressed(compensationFailure);
                    }

                    throw var11;
                }

                this.compensateContainer(level, blockEntity, container, current);
                return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.CONTAINER_RESTORE_FAILED);
            }
        } else {
            return RollbackService.ApplyOutcome.skipped(RollbackService.SkipReason.CONTAINER_UNAVAILABLE);
        }
    }

    private RuntimeException compensateContainer(ServerLevel level, BlockEntity blockEntity, Container container, byte[] previous) {
        try {
            InventoryCodec.restore(container, previous, level.registryAccess());
            return null;
        } catch (RuntimeException var6) {
            NeoProtect.LOGGER
                .error(
                    "Could not compensate a partial container rollback at {} in {}",
                    new Object[]{blockEntity.getBlockPos(), level.dimension().location(), var6}
                );
            return var6;
        }
    }

    private static boolean nbtMatches(BlockEntity blockEntity, CompoundTag expected, ServerLevel level) {
        return expected == null
            ? blockEntity == null
            : blockEntity != null && Objects.equals(blockEntity.saveWithFullMetadata(level.registryAccess()), expected);
    }

    private static boolean nbtEquals(byte[] left, byte[] right) {
        return left != null && right != null ? Objects.equals(NbtCodec.decode(left), NbtCodec.decode(right)) : left == right;
    }

    private static record ApplyOutcome(boolean applied, RollbackService.SkipReason skipReason) {
        private static final RollbackService.ApplyOutcome APPLIED = new RollbackService.ApplyOutcome(true, null);

        private static RollbackService.ApplyOutcome skipped(RollbackService.SkipReason reason) {
            return new RollbackService.ApplyOutcome(false, Objects.requireNonNull(reason));
        }
    }

    public static record EnqueueResult(boolean accepted, int claimed, String jobId, String message) {
    }

    private static final class Job {
        private final String jobId;
        private final Deque<AuditEntry> entries;
        private final List<AuditEntry> originalEntries;
        private final boolean restore;
        private final Consumer<RollbackService.Result> completion;
        private int applied;
        private int skipped;
        private final Map<RollbackService.SkipReason, Integer> skipReasons = new EnumMap<>(RollbackService.SkipReason.class);
        private boolean persistencePending;
        private boolean finishing;
        private long retryAfter;

        private Job(String jobId, List<AuditEntry> entries, boolean restore, Consumer<RollbackService.Result> completion, int applied, int skipped) {
            this.jobId = jobId;
            this.entries = new ArrayDeque<>(entries);
            this.originalEntries = List.copyOf(entries);
            this.restore = restore;
            this.completion = completion;
            this.applied = applied;
            this.skipped = skipped;
        }

        private static RollbackService.Job created(
            String jobId, List<AuditEntry> entries, boolean restore, String actor, String queryText, Consumer<RollbackService.Result> completion
        ) {
            return new RollbackService.Job(jobId, entries, restore, completion, 0, 0);
        }

        private static RollbackService.Job resumed(AuditDatabase.PendingRollbackJob pending) {
            return new RollbackService.Job(pending.jobId(), pending.entries(), pending.restore(), null, pending.appliedCount(), pending.skippedCount());
        }
    }

    public static record Result(
        int applied, int skipped, String batchId, Throwable persistenceError, List<AuditEntry> entries, Map<RollbackService.SkipReason, Integer> skipReasons
    ) {
    }

    public static enum SkipReason {
        UNSUPPORTED_ACTION("记录类型不支持回滚"),
        WORLD_UNAVAILABLE("目标世界不可用"),
        BLOCK_STATE_CONFLICT("当前位置方块已变化"),
        BLOCK_ENTITY_CONFLICT("方块实体数据已变化"),
        MISSING_BLOCK_ENTITY_SNAPSHOT("记录缺少方块实体快照"),
        BLOCK_WRITE_REJECTED("目标方块拒绝写入"),
        BLOCK_ENTITY_RESTORE_FAILED("方块实体数据恢复失败"),
        CONTAINER_UNAVAILABLE("目标容器不存在"),
        CONTAINER_CONFLICT("容器内容已变化"),
        CONTAINER_RESTORE_FAILED("容器内容恢复失败"),
        ERROR("执行时发生异常");

        private final String description;

        private SkipReason(String description) {
            this.description = description;
        }

        public String description() {
            return this.description;
        }
    }
}
