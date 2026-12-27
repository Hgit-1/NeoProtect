package dev.neoprotect.event;

import com.mojang.brigadier.ParseResults;
import dev.neoprotect.NeoProtect;
import dev.neoprotect.audit.ActionType;
import dev.neoprotect.audit.AuditEntry;
import dev.neoprotect.command.NeoProtectCommands;
import dev.neoprotect.config.NeoProtectConfig;
import dev.neoprotect.service.AuditService;
import dev.neoprotect.util.BlockStateCodec;
import dev.neoprotect.util.InventoryCodec;
import dev.neoprotect.util.NbtCodec;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Map.Entry;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent.Post;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent.Pre;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent.Close;
import net.neoforged.neoforge.event.entity.player.PlayerContainerEvent.Open;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.LeftClickBlock;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.RightClickBlock;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.LeftClickBlock.Action;
import net.neoforged.neoforge.event.level.BlockEvent.BlockToolModificationEvent;
import net.neoforged.neoforge.event.level.BlockEvent.BreakEvent;
import net.neoforged.neoforge.event.level.BlockEvent.EntityMultiPlaceEvent;
import net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent;
import net.neoforged.neoforge.event.level.BlockEvent.FarmlandTrampleEvent;
import net.neoforged.neoforge.event.level.BlockEvent.FluidPlaceBlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent.Detonate;

public final class AuditEventHandler {
    private final Map<UUID, Map<AuditEventHandler.ContainerKey, AuditEventHandler.ContainerSnapshot>> openContainers = new HashMap<>();
    private final Map<UUID, byte[]> pendingPickups = new HashMap<>();

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onBlockBreak(BreakEvent event) {
        if (NeoProtectConfig.LOG_BLOCKS.get() && !event.isCanceled() && event.getLevel() instanceof ServerLevel level && !AuditService.get().isSuppressed()) {
            BlockPos pos = event.getPos();
            AuditEventHandler.Actor actor = actor(event.getPlayer());
            byte[] beforeData = capture(level.getBlockEntity(pos), level);
            BlockState after = event.getState().getFluidState().createLegacyBlock();
            log(
                level,
                pos,
                actor,
                ActionType.BLOCK_BREAK,
                blockId(event.getState()),
                BlockStateCodec.encode(event.getState()),
                BlockStateCodec.encode(after),
                beforeData,
                null,
                null
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onBlockPlace(EntityPlaceEvent event) {
        if (NeoProtectConfig.LOG_BLOCKS.get() && !event.isCanceled() && !AuditService.get().isSuppressed()) {
            AuditEventHandler.Actor actor = actor(event.getEntity());
            if (event instanceof EntityMultiPlaceEvent multiPlace) {
                for (BlockSnapshot snapshot : multiPlace.getReplacedBlockSnapshots()) {
                    this.logPlacement(snapshot, actor);
                }
            } else {
                this.logPlacement(event.getBlockSnapshot(), actor);
            }
        }
    }

    private void logPlacement(BlockSnapshot snapshot, AuditEventHandler.Actor actor) {
        if (snapshot.getLevel() instanceof ServerLevel level) {
            BlockPos var9 = snapshot.getPos();
            BlockState before = snapshot.getState();
            BlockState after = snapshot.getCurrentState();
            byte[] beforeData = capture(snapshot.getTag(), "block snapshot at " + var9);
            byte[] afterData = capture(level.getBlockEntity(var9), level);
            log(
                level,
                var9,
                actor,
                ActionType.BLOCK_PLACE,
                blockId(after),
                BlockStateCodec.encode(before),
                BlockStateCodec.encode(after),
                beforeData,
                afterData,
                null
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onToolModify(BlockToolModificationEvent event) {
        if (NeoProtectConfig.LOG_BLOCKS.get()
            && !event.isCanceled()
            && !event.isSimulated()
            && event.getLevel() instanceof ServerLevel level
            && !event.getFinalState().equals(event.getState())
            && !AuditService.get().isSuppressed()) {
            log(
                level,
                event.getPos(),
                actor(event.getPlayer()),
                ActionType.BLOCK_CHANGE,
                blockId(event.getFinalState()),
                BlockStateCodec.encode(event.getState()),
                BlockStateCodec.encode(event.getFinalState()),
                capture(level.getBlockEntity(event.getPos()), level),
                null,
                event.getItemAbility().name()
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onFluidPlace(FluidPlaceBlockEvent event) {
        if (NeoProtectConfig.LOG_BLOCKS.get() && !event.isCanceled() && event.getLevel() instanceof ServerLevel level && !AuditService.get().isSuppressed()) {
            log(
                level,
                event.getPos(),
                AuditEventHandler.Actor.ENVIRONMENT,
                ActionType.BLOCK_CHANGE,
                blockId(event.getNewState()),
                BlockStateCodec.encode(event.getOriginalState()),
                BlockStateCodec.encode(event.getNewState()),
                capture(level.getBlockEntity(event.getPos()), level),
                null,
                "fluid"
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onFarmlandTrample(FarmlandTrampleEvent event) {
        if (NeoProtectConfig.LOG_BLOCKS.get() && !event.isCanceled() && event.getLevel() instanceof ServerLevel level && !AuditService.get().isSuppressed()) {
            log(
                level,
                event.getPos(),
                actor(event.getEntity()),
                ActionType.BLOCK_CHANGE,
                blockId(Blocks.DIRT.defaultBlockState()),
                BlockStateCodec.encode(event.getState()),
                BlockStateCodec.encode(Blocks.DIRT.defaultBlockState()),
                null,
                null,
                "trample"
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onExplosion(Detonate event) {
        if (NeoProtectConfig.LOG_BLOCKS.get() && event.getLevel() instanceof ServerLevel level && !AuditService.get().isSuppressed()) {
            AuditEventHandler.Actor actor = actor(event.getExplosion().getIndirectSourceEntity());
            if (actor == AuditEventHandler.Actor.ENVIRONMENT) {
                actor = AuditEventHandler.Actor.EXPLOSION;
            }

            for (BlockPos pos : event.getAffectedBlocks()) {
                BlockState before = level.getBlockState(pos);
                if (!before.isAir()) {
                    log(
                        level,
                        pos,
                        actor,
                        ActionType.BLOCK_BREAK,
                        blockId(before),
                        BlockStateCodec.encode(before),
                        BlockStateCodec.encode(before.getFluidState().createLegacyBlock()),
                        capture(level.getBlockEntity(pos), level),
                        null,
                        "explosion"
                    );
                }
            }
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onEntityDeath(LivingDeathEvent event) {
        if (entityLifecycleEnabled()
            && !event.isCanceled()
            && event.getEntity().level() instanceof ServerLevel level
            && !(event.getEntity() instanceof Player)
            && !AuditService.get().isSuppressed()) {
            Entity entity = event.getEntity();
            AuditEventHandler.Actor actor = actor(event.getSource().getEntity());
            log(level, entity.blockPosition(), actor, ActionType.ENTITY_KILL, entityId(entity), null, null, capture(entity), null, event.getSource().getMsgId());
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onEntityJoin(EntityJoinLevelEvent event) {
        if (entityLifecycleEnabled()
            && !event.isCanceled()
            && !event.loadedFromDisk()
            && event.getLevel() instanceof ServerLevel level
            && !(event.getEntity() instanceof Player)
            && !(event.getEntity() instanceof ItemEntity)
            && !AuditService.get().isSuppressed()) {
            Entity entity = event.getEntity();
            log(
                level,
                entity.blockPosition(),
                AuditEventHandler.Actor.ENVIRONMENT,
                ActionType.ENTITY_SPAWN,
                entityId(entity),
                null,
                null,
                null,
                capture(entity),
                null
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onItemToss(ItemTossEvent event) {
        if (itemLoggingEnabled() && !event.isCanceled() && event.getEntity().level() instanceof ServerLevel level && !AuditService.get().isSuppressed()) {
            ItemEntity item = event.getEntity();
            log(
                level,
                item.blockPosition(),
                actor(event.getPlayer()),
                ActionType.ITEM_DROP,
                BuiltInRegistries.ITEM.getKey(item.getItem().getItem()).toString(),
                null,
                null,
                null,
                capture(item),
                "count=" + item.getItem().getCount()
            );
        }
    }

    @SubscribeEvent(
        priority = EventPriority.HIGHEST
    )
    public void onItemPickupPre(Pre event) {
        if (itemLoggingEnabled() && event.getItemEntity().level() instanceof ServerLevel && !AuditService.get().isSuppressed()) {
            this.pendingPickups.put(event.getItemEntity().getUUID(), capture(event.getItemEntity()));
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onItemPickupPost(Post event) {
        byte[] before = this.pendingPickups.remove(event.getItemEntity().getUUID());
        if (itemLoggingEnabled() && event.getItemEntity().level() instanceof ServerLevel level && !AuditService.get().isSuppressed()) {
            log(
                level,
                event.getItemEntity().blockPosition(),
                actor(event.getPlayer()),
                ActionType.ITEM_PICKUP,
                BuiltInRegistries.ITEM.getKey(event.getOriginalStack().getItem()).toString(),
                null,
                null,
                before,
                null,
                "count=" + (event.getOriginalStack().getCount() - event.getCurrentStack().getCount())
            );
        }
    }

    @SubscribeEvent
    public void onContainerOpen(Open event) {
        if (NeoProtectConfig.LOG_CONTAINERS.get() && event.getEntity() instanceof ServerPlayer player && !AuditService.get().isSuppressed()) {
            this.openContainers.put(player.getUUID(), this.snapshotMenuContainers(player, event.getContainer()));
        }
    }

    @SubscribeEvent
    public void onContainerClose(Close event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            Map<ContainerKey, ContainerSnapshot> snapshots = this.openContainers.remove(player.getUUID());
            if (NeoProtectConfig.LOG_CONTAINERS.get() && snapshots != null && !AuditService.get().isSuppressed()) {
                for (Entry<ContainerKey, ContainerSnapshot> entry : snapshots.entrySet()) {
                    ServerLevel level = player.server.getLevel(entry.getKey().world());
                    if (level != null) {
                        BlockEntity blockEntity = level.getBlockEntity(entry.getKey().pos());
                        if (blockEntity instanceof Container) {
                            Container container = (Container)blockEntity;
                            byte[] after = capture(container, level);
                            if (after != null && !Arrays.equals(entry.getValue().data(), after)) {
                                AuditEventHandler.ContainerSnapshot snapshot = entry.getValue();
                                log(
                                    level,
                                    entry.getKey().pos(),
                                    actor(player),
                                    ActionType.CONTAINER,
                                    snapshot.subject(),
                                    snapshot.state(),
                                    snapshot.state(),
                                    snapshot.data(),
                                    after,
                                    null
                                );
                            }
                        }
                    }
                }
            }
        }
    }

    private Map<AuditEventHandler.ContainerKey, AuditEventHandler.ContainerSnapshot> snapshotMenuContainers(ServerPlayer player, AbstractContainerMenu menu) {
        Map<AuditEventHandler.ContainerKey, AuditEventHandler.ContainerSnapshot> snapshots = new LinkedHashMap<>();
        ServerLevel level = player.serverLevel();
        Set<Container> menuContainers = Collections.newSetFromMap(new IdentityHashMap<>());

        for (Slot slot : menu.slots) {
            if (!(slot.container instanceof Inventory)) {
                menuContainers.add(slot.container);
            }
        }

        Set<BlockEntity> targets = new LinkedHashSet<>();

        for (Container container : menuContainers) {
            if (container instanceof BlockEntity blockEntity) {
                targets.add(blockEntity);
            }
        }

        if (menuContainers.stream().anyMatch(CompoundContainer.class::isInstance)) {
            int centerChunkX = player.getBlockX() >> 4;
            int centerChunkZ = player.getBlockZ() >> 4;

            for (int chunkX = centerChunkX - 1; chunkX <= centerChunkX + 1; chunkX++) {
                for (int chunkZ = centerChunkZ - 1; chunkZ <= centerChunkZ + 1; chunkZ++) {
                    LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
                    if (chunk != null) {
                        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
                            if (blockEntity instanceof Container) {
                                Container physical = (Container)blockEntity;
                                if (menuContainers.stream()
                                    .filter(CompoundContainer.class::isInstance)
                                    .map(CompoundContainer.class::cast)
                                    .anyMatch(compound -> compound.contains(physical))) {
                                    targets.add(blockEntity);
                                }
                            }
                        }
                    }
                }
            }
        }

        for (BlockEntity blockEntityx : targets) {
            if (blockEntityx instanceof Container) {
                Container containerx = (Container)blockEntityx;
                if (!blockEntityx.isRemoved()) {
                    BlockPos pos = blockEntityx.getBlockPos().immutable();
                    BlockState state = level.getBlockState(pos);
                    byte[] data = capture(containerx, level);
                    if (data != null) {
                        snapshots.put(
                            new AuditEventHandler.ContainerKey(level.dimension(), pos),
                            new AuditEventHandler.ContainerSnapshot(blockId(state), BlockStateCodec.encode(state), data)
                        );
                    }
                }
            }
        }

        return snapshots;
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onChat(ServerChatEvent event) {
        if (NeoProtectConfig.LOG_CHAT.get() && !event.isCanceled()) {
            ServerPlayer player = event.getPlayer();
            log(player.serverLevel(), player.blockPosition(), actor(player), ActionType.CHAT, "chat", null, null, null, null, event.getRawText());
        }
    }

    @SubscribeEvent(
        priority = EventPriority.LOWEST
    )
    public void onCommand(CommandEvent event) {
        if (NeoProtectConfig.LOG_COMMANDS.get() && !event.isCanceled()) {
            ParseResults<CommandSourceStack> parse = event.getParseResults();
            String command = parse.getReader().getString();
            String root = command.stripLeading().split("\\s+", 2)[0].toLowerCase();
            String plainRoot = root.contains(":") ? root.substring(root.indexOf(58) + 1) : root;
            if (!plainRoot.equals("co") && !plainRoot.equals("coreprotect") && !plainRoot.equals("neoprotect")) {
                CommandSourceStack source = parse.getContext().getSource();
                BlockPos pos = BlockPos.containing(source.getPosition());
                Entity entity = source.getEntity();
                AuditEventHandler.Actor actor = entity == null ? new AuditEventHandler.Actor(null, "#console") : actor(entity);
                boolean sensitive = NeoProtectConfig.SENSITIVE_COMMANDS.get().stream().anyMatch(value -> value.equalsIgnoreCase(plainRoot));
                String recorded = sensitive ? root + " <redacted>" : (NeoProtectConfig.LOG_COMMAND_ARGUMENTS.get() ? command : root);
                log(source.getLevel(), pos, actor, ActionType.COMMAND, "command", null, null, null, null, recorded);
            }
        }
    }

    @SubscribeEvent
    public void onLogin(PlayerLoggedInEvent event) {
        if (NeoProtectConfig.LOG_SESSIONS.get() && event.getEntity() instanceof ServerPlayer player) {
            log(player.serverLevel(), player.blockPosition(), actor(player), ActionType.LOGIN, "session", null, null, null, null, null);
        }
    }

    @SubscribeEvent
    public void onLogout(PlayerLoggedOutEvent event) {
        this.openContainers.remove(event.getEntity().getUUID());
        if (NeoProtectConfig.LOG_SESSIONS.get() && event.getEntity() instanceof ServerPlayer player) {
            log(player.serverLevel(), player.blockPosition(), actor(player), ActionType.LOGOUT, "session", null, null, null, null, null);
        }
    }

    public void clearRuntimeState() {
        this.openContainers.clear();
        this.pendingPickups.clear();
    }

    @SubscribeEvent(
        priority = EventPriority.HIGHEST
    )
    public void onInspectLeftClick(LeftClickBlock event) {
        if (event.getEntity() instanceof ServerPlayer player && event.getAction() == Action.START && NeoProtectCommands.inspect(player, event.getPos())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent(
        priority = EventPriority.HIGHEST
    )
    public void onInspectRightClick(RightClickBlock event) {
        if (event.getHand() == InteractionHand.MAIN_HAND
            && event.getEntity() instanceof ServerPlayer player
            && NeoProtectCommands.inspect(player, event.getPos())) {
            event.setCanceled(true);
        }
    }

    private static void log(
        ServerLevel level,
        BlockPos pos,
        AuditEventHandler.Actor actor,
        ActionType action,
        String subject,
        String beforeState,
        String afterState,
        byte[] beforeData,
        byte[] afterData,
        String metadata
    ) {
        AuditService.get()
            .log(
                AuditEntry.create(
                    level.dimension().location().toString(),
                    pos.getX(),
                    pos.getY(),
                    pos.getZ(),
                    actor.uuid(),
                    actor.name(),
                    action,
                    subject,
                    beforeState,
                    afterState,
                    beforeData,
                    afterData,
                    metadata
                )
            );
    }

    private static boolean entityLifecycleEnabled() {
        return NeoProtectConfig.LOG_ENTITIES.get() && NeoProtectConfig.LOG_ENTITY_LIFECYCLE.get();
    }

    private static boolean itemLoggingEnabled() {
        return NeoProtectConfig.LOG_ENTITIES.get() && NeoProtectConfig.LOG_ITEMS.get();
    }

    private static byte[] capture(BlockEntity blockEntity, ServerLevel level) {
        try {
            return limitPayload(
                NbtCodec.capture(blockEntity, level.registryAccess()), blockEntity == null ? "block entity" : "block entity at " + blockEntity.getBlockPos()
            );
        } catch (RuntimeException var3) {
            NeoProtect.LOGGER.warn("Could not capture block entity NBT at {}", blockEntity == null ? "<none>" : blockEntity.getBlockPos(), var3);
            return null;
        }
    }

    private static byte[] capture(Entity entity) {
        try {
            return limitPayload(NbtCodec.capture(entity), "entity " + entity.getType());
        } catch (RuntimeException var2) {
            NeoProtect.LOGGER.warn("Could not capture entity NBT for {}", entity.getType(), var2);
            return null;
        }
    }

    private static byte[] capture(Container container, ServerLevel level) {
        try {
            return limitPayload(InventoryCodec.capture(container, level.registryAccess()), "container " + container.getClass().getName());
        } catch (RuntimeException var3) {
            NeoProtect.LOGGER.warn("Could not capture container inventory for {}", container.getClass().getName(), var3);
            return null;
        }
    }

    private static byte[] capture(CompoundTag tag, String description) {
        try {
            return tag == null ? null : limitPayload(NbtCodec.encode(tag), description);
        } catch (RuntimeException var3) {
            NeoProtect.LOGGER.warn("Could not capture NBT for {}", description, var3);
            return null;
        }
    }

    private static byte[] limitPayload(byte[] data, String description) {
        if (data != null && data.length > NeoProtectConfig.MAX_DATA_BYTES.get()) {
            NeoProtect.LOGGER
                .warn(
                    "Skipping oversized NeoProtect NBT snapshot for {}: {} bytes exceeds {} bytes",
                    new Object[]{description, data.length, NeoProtectConfig.MAX_DATA_BYTES.get()}
                );
            return null;
        } else {
            return data;
        }
    }

    private static AuditEventHandler.Actor actor(Entity entity) {
        if (entity == null) {
            return AuditEventHandler.Actor.ENVIRONMENT;
        } else {
            return entity instanceof Player player
                ? new AuditEventHandler.Actor(player.getUUID().toString(), player.getGameProfile().getName())
                : new AuditEventHandler.Actor(entity.getUUID().toString(), "#" + entityId(entity));
        }
    }

    private static String blockId(BlockState state) {
        return BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
    }

    private static String entityId(Entity entity) {
        return BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
    }

    private static record Actor(String uuid, String name) {
        private static final AuditEventHandler.Actor ENVIRONMENT = new AuditEventHandler.Actor(null, "#environment");
        private static final AuditEventHandler.Actor EXPLOSION = new AuditEventHandler.Actor(null, "#explosion");
    }

    private static record ContainerKey(ResourceKey<Level> world, BlockPos pos) {
    }

    private static record ContainerSnapshot(String subject, String state, byte[] data) {
    }
}
