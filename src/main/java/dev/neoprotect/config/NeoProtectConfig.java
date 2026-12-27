package dev.neoprotect.config;

import java.util.List;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.common.ModConfigSpec.BooleanValue;
import net.neoforged.neoforge.common.ModConfigSpec.Builder;
import net.neoforged.neoforge.common.ModConfigSpec.ConfigValue;
import net.neoforged.neoforge.common.ModConfigSpec.IntValue;
import net.neoforged.neoforge.common.ModConfigSpec.LongValue;

public final class NeoProtectConfig {
    public static final ModConfigSpec SPEC;
    public static final BooleanValue LOG_BLOCKS;
    public static final BooleanValue LOG_CONTAINERS;
    public static final BooleanValue LOG_ENTITIES;
    public static final BooleanValue LOG_ENTITY_LIFECYCLE;
    public static final BooleanValue LOG_ITEMS;
    public static final BooleanValue LOG_CHAT;
    public static final BooleanValue LOG_COMMANDS;
    public static final BooleanValue LOG_COMMAND_ARGUMENTS;
    public static final ConfigValue<List<? extends String>> SENSITIVE_COMMANDS;
    public static final BooleanValue LOG_SESSIONS;
    public static final IntValue QUERY_LIMIT;
    public static final IntValue ROLLBACK_LIMIT;
    public static final IntValue ROLLBACK_PER_TICK;
    public static final IntValue ROLLBACK_MILLIS_PER_TICK;
    public static final IntValue OP_PERMISSION_LEVEL;
    public static final IntValue QUEUE_CAPACITY;
    public static final LongValue QUEUE_BYTES;
    public static final IntValue MAX_DATA_BYTES;
    public static final IntValue RETENTION_DAYS;

    private NeoProtectConfig() {
    }

    static {
        Builder builder = new Builder();
        builder.push("logging");
        LOG_BLOCKS = builder.comment("Record block placement, breakage, and environmental changes.").define("blocks", true);
        LOG_CONTAINERS = builder.comment("Record container contents when a player opens and closes a menu.").define("containers", true);
        LOG_ENTITIES = builder.comment("Master switch for entity and ground-item auditing.").define("entities", true);
        LOG_ENTITY_LIFECYCLE = builder.comment("Record non-player entity spawns and deaths. Disabled by default because natural spawning is high-volume.")
            .define("entityLifecycle", false);
        LOG_ITEMS = builder.comment("Record ground-item drops and pickups for lookup only. Item rollback is intentionally disabled for safety.")
            .define("items", false);
        LOG_CHAT = builder.define("chat", true);
        LOG_COMMANDS = builder.define("commands", true);
        LOG_COMMAND_ARGUMENTS = builder.comment("Store full command arguments. Keep false to avoid recording passwords, tokens, and private data.")
            .define("commandArguments", false);
        SENSITIVE_COMMANDS = builder.comment("Command roots whose arguments are always replaced with <redacted>, even when commandArguments is enabled.")
            .defineListAllowEmpty(
                "sensitiveCommands", List.of("login", "register", "l", "reg", "changepassword", "password", "unregister"), () -> "command", value -> {
                    if (value instanceof String string && !string.isBlank()) {
                        return true;
                    }

                    return false;
                }
            );
        LOG_SESSIONS = builder.define("sessions", true);
        builder.pop();
        builder.push("limits");
        QUERY_LIMIT = builder.defineInRange("queryResults", 50, 1, 500);
        ROLLBACK_LIMIT = builder.defineInRange("rollbackChanges", 100000, 1, 1000000);
        ROLLBACK_PER_TICK = builder.defineInRange("rollbackChangesPerTick", 200, 1, 10000);
        ROLLBACK_MILLIS_PER_TICK = builder.comment("Maximum main-thread time budget for rollback work per server tick.")
            .defineInRange("rollbackMillisPerTick", 10, 1, 40);
        QUEUE_CAPACITY = builder.defineInRange("databaseQueue", 50000, 100, 1000000);
        QUEUE_BYTES = builder.comment("Maximum estimated memory retained by pending database writes.")
            .defineInRange("databaseQueueBytes", 268435456L, 16777216L, 4294967296L);
        MAX_DATA_BYTES = builder.comment("Maximum compressed NBT payload stored for one before/after snapshot. Oversized snapshots are skipped safely.")
            .defineInRange("maxPayloadBytes", 8388608, 65536, 67108864);
        RETENTION_DAYS = builder.comment("Initial retention age for worlds without saved autopurge settings. Zero disables the age limit.")
            .defineInRange("retentionDays", 0, 0, 3650);
        builder.pop();
        OP_PERMISSION_LEVEL = builder.comment("Vanilla operator level required for NeoProtect commands.").defineInRange("operatorPermissionLevel", 2, 0, 4);
        SPEC = builder.build();
    }
}
