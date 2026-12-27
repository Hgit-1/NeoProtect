package dev.neoprotect.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.neoprotect.audit.ActionType;
import dev.neoprotect.audit.AuditEntry;
import dev.neoprotect.audit.AuditQuery;
import dev.neoprotect.audit.QueryParser;
import dev.neoprotect.audit.TimeParser;
import dev.neoprotect.config.NeoProtectConfig;
import dev.neoprotect.service.AuditService;
import dev.neoprotect.service.RollbackService;
import dev.neoprotect.storage.AuditDatabase;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.ClickEvent.Action;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.rcon.RconConsoleSource;
import net.neoforged.neoforge.server.permission.PermissionAPI;
import net.neoforged.neoforge.server.permission.nodes.PermissionNode;
import net.neoforged.neoforge.server.permission.nodes.PermissionTypes;

public final class NeoProtectCommands {
    private static final PermissionNode<Boolean> INSPECT = node("inspect");
    private static final PermissionNode<Boolean> LOOKUP = node("lookup");
    private static final PermissionNode<Boolean> ROLLBACK = node("rollback");
    private static final PermissionNode<Boolean> RESTORE = node("restore");
    private static final PermissionNode<Boolean> PURGE = node("purge");
    private static final PermissionNode<Boolean> STATUS = node("status");
    private static final List<PermissionNode<Boolean>> NODES = List.of(INSPECT, LOOKUP, ROLLBACK, RESTORE, PURGE, STATUS);
    private static final Set<UUID> INSPECTING = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Long> INSPECT_COOLDOWN = new ConcurrentHashMap<>();
    private static final Map<String, NeoProtectCommands.LastOperation> LAST_OPERATIONS = new ConcurrentHashMap<>();
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final Pattern SIZE_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)(B|KB|MB|GB|TB)?$", 2);

    private NeoProtectCommands() {
    }

    private static PermissionNode<Boolean> node(String name) {
        return new PermissionNode<>(
            "neoprotect",
            name,
            PermissionTypes.BOOLEAN,
            (player, uuid, context) -> player != null && player.createCommandSourceStack().hasPermission(NeoProtectConfig.OP_PERMISSION_LEVEL.get())
        );
    }

    public static Iterable<PermissionNode<?>> permissionNodes() {
        return new ArrayList<>(NODES);
    }

    public static void clearRuntimeState() {
        INSPECTING.clear();
        INSPECT_COOLDOWN.clear();
        LAST_OPERATIONS.clear();
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("co")
            .executes(NeoProtectCommands::help)
            .then(helpCommand())
            .then(simple("version", STATUS, NeoProtectCommands::version))
            .then(simple("inspect", INSPECT, NeoProtectCommands::toggleInspect))
            .then(simple("i", INSPECT, NeoProtectCommands::toggleInspect))
            .then(query("lookup", LOOKUP, NeoProtectCommands::lookup))
            .then(query("l", LOOKUP, NeoProtectCommands::lookup))
            .then(query("near", LOOKUP, NeoProtectCommands::near))
            .then(query("rollback", ROLLBACK, context -> rollback(context, false)))
            .then(query("rb", ROLLBACK, context -> rollback(context, false)))
            .then(query("restore", RESTORE, context -> rollback(context, true)))
            .then(query("rs", RESTORE, context -> rollback(context, true)))
            .then(query("purge", PURGE, NeoProtectCommands::purge))
            .then(query("autopurge", PURGE, NeoProtectCommands::autoPurge))
            .then(simple("status", STATUS, NeoProtectCommands::status))
            .then(simple("undo", ROLLBACK, NeoProtectCommands::undo))
            .then(simple("redo", RESTORE, NeoProtectCommands::undo));
        LiteralCommandNode<CommandSourceStack> rootNode = dispatcher.register(root);
        dispatcher.register(Commands.literal("coreprotect").redirect(rootNode));
        dispatcher.register(Commands.literal("neoprotect").redirect(rootNode));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> simple(String name, PermissionNode<Boolean> permission, Command<CommandSourceStack> command) {
        return Commands.literal(name).requires(source -> allowed(source, permission)).executes(command);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> query(String name, PermissionNode<Boolean> permission, Command<CommandSourceStack> command) {
        return Commands.literal(name)
            .requires(source -> allowed(source, permission))
            .executes(command)
            .then(Commands.argument("parameters", StringArgumentType.greedyString()).executes(command));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> helpCommand() {
        return Commands.literal("help")
            .executes(NeoProtectCommands::help)
            .then(Commands.argument("topic", StringArgumentType.word()).executes(NeoProtectCommands::help));
    }

    private static boolean allowed(CommandSourceStack source, PermissionNode<Boolean> permission) {
        if (source.getEntity() instanceof ServerPlayer player) {
            try {
                return PermissionAPI.getPermission(player, permission);
            } catch (RuntimeException var4) {
                return source.hasPermission(NeoProtectConfig.OP_PERMISSION_LEVEL.get());
            }
        } else {
            return source.source instanceof MinecraftServer || source.source instanceof RconConsoleSource;
        }
    }

    private static int help(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        String topic = optionalArgument(context, "topic").toLowerCase();

        return switch (topic) {
            case "", "1", "main", "overview" -> helpOverview(source);
            case "2", "filter", "filters" -> helpFilters(source);
            case "3", "action", "actions" -> helpActions(source);
            case "lookup", "l" -> helpLookup(source);
            case "near" -> helpNear(source);
            case "inspect", "i" -> helpInspect(source);
            case "rollback", "rb" -> helpRollback(source, false);
            case "restore", "rs" -> helpRollback(source, true);
            case "purge" -> helpPurge(source);
            case "autopurge" -> helpAutoPurge(source);
            case "status" -> helpStatus(source);
            case "undo", "redo" -> helpUndo(source);
            case "permission", "permissions" -> helpPermissions(source);
            default -> {
                source.sendFailure(prefix("未知帮助主题：" + topic));
                source.sendSuccess(() -> commandHint("/co help 1", "查看命令总览"), false);
                yield 0;
            }
        };
    }

    private static int helpOverview(CommandSourceStack source) {
        helpTitle(source, "命令总览", "1/3");
        source.sendSuccess(() -> commandHint("/co i", "开启/关闭点击检查模式"), false);
        source.sendSuccess(() -> commandHint("/co near", "快速查看附近 5 格、最近 1 小时的记录"), false);
        source.sendSuccess(() -> commandHint("/co lookup", "按玩家、时间、范围、动作和对象查询"), false);
        source.sendSuccess(() -> commandHint("/co rb t:1h r:20", "将区域恢复到变化发生前"), false);
        source.sendSuccess(() -> commandHint("/co rs t:1h r:20", "重新应用已经回滚的变化"), false);
        source.sendSuccess(() -> commandHint("/co undo", "撤销本次运行中最近一次回滚/恢复"), false);
        source.sendSuccess(() -> commandHint("/co autopurge d=90 sz=30GB", "按天数或数据库占用自动清理"), false);
        source.sendSuccess(() -> commandHint("/co status", "查看数据库和任务队列健康状态"), false);
        helpNavigation(source, 1);
        return 1;
    }

    private static int helpFilters(CommandSourceStack source) {
        helpTitle(source, "查询过滤器", "2/3");
        source.sendSuccess(() -> helpText("u:玩家", "执行者；多个值用逗号连接，例如 u:Steve,Alex"), false);
        source.sendSuccess(() -> helpText("t:时间", "距今时长，例如 t:30m、t:1w,2d；回滚必须填写"), false);
        source.sendSuccess(() -> helpText("r:半径", "当前位置周围的立方体范围；r:#global 表示全局"), false);
        source.sendSuccess(() -> helpText("a:动作", "block、+block、-block、container、entity、item 等"), false);
        source.sendSuccess(() -> helpText("i:/e:", "包含/排除对象，例如 i:stone e:dirt"), false);
        source.sendSuccess(() -> helpText("w:/p:", "维度与页码，例如 w:the_nether p:2"), false);
        helpNavigation(source, 2);
        return 1;
    }

    private static int helpActions(CommandSourceStack source) {
        helpTitle(source, "动作与示例", "3/3");
        source.sendSuccess(() -> helpText("block / +block / -block", "全部方块 / 仅放置 / 仅破坏"), false);
        source.sendSuccess(() -> helpText("container", "容器内容变化"), false);
        source.sendSuccess(() -> helpText("entity / item", "仅查询实体生成死亡 / 物品丢弃拾取，不参与回滚"), false);
        source.sendSuccess(() -> helpText("chat / command / session", "聊天 / 命令 / 登录退出"), false);
        source.sendSuccess(() -> commandHint("/co l u:Steve t:2d r:30 a:block", "组合查询示例"), false);
        source.sendSuccess(() -> commandHint("/co l r:#global w:the_nether t:1h", "指定维度全局查询"), false);
        helpNavigation(source, 3);
        return 1;
    }

    private static int helpLookup(CommandSourceStack source) {
        helpTitle(source, "lookup 详细帮助", "主题");
        source.sendSuccess(() -> helpText("默认条件", "当前位置 10 格内、最近 24 小时、第 1 页"), false);
        source.sendSuccess(() -> commandHint("/co l u:Steve t:2d r:30", "查询玩家在区域内的变化"), false);
        source.sendSuccess(() -> commandHint("/co l t:1h a:block i:stone", "查询石头的方块变化"), false);
        source.sendSuccess(() -> commandHint("/co help 2", "查看全部过滤器"), false);
        return 1;
    }

    private static int helpNear(CommandSourceStack source) {
        helpTitle(source, "near 详细帮助", "主题");
        source.sendSuccess(() -> helpText("默认条件", "当前位置 5 格内、最近 1 小时"), false);
        source.sendSuccess(() -> commandHint("/co near", "立即查看附近记录"), false);
        source.sendSuccess(() -> commandHint("/co near t:6h r:15 a:container", "扩大时间和范围"), false);
        return 1;
    }

    private static int helpInspect(CommandSourceStack source) {
        helpTitle(source, "inspect 详细帮助", "主题");
        source.sendSuccess(() -> commandHint("/co i", "切换检查模式"), false);
        source.sendSuccess(() -> helpText("左键/右键方块", "取消本次交互并显示该坐标最近 10 条记录"), false);
        source.sendSuccess(() -> helpText("查询期限", "检查模式读取最近 90 天记录"), false);
        return 1;
    }

    private static int helpRollback(CommandSourceStack source, boolean restore) {
        String name = restore ? "restore / rs" : "rollback / rb";
        helpTitle(source, name + " 详细帮助", "主题");
        source.sendSuccess(() -> helpText("用途", restore ? "重新应用已经回滚的变化" : "将匹配区域恢复到变化发生前"), false);
        source.sendSuccess(() -> helpText("安全限制", "必须显式填写 t:时间；默认半径为当前位置 10 格"), false);
        source.sendSuccess(() -> helpText("可处理动作", "仅 block 与 container；实体和地面物品只允许查询"), false);
        source.sendSuccess(() -> helpText("冲突保护", "若当前位置或容器在记录后又被修改，该条会跳过而不覆盖"), false);
        source.sendSuccess(() -> helpText("异常恢复", "任务先写入数据库；服务器异常退出后会在下次启动继续"), false);
        String command = restore ? "/co rs u:Steve t:2h r:50" : "/co rb u:Steve t:2h r:50";
        source.sendSuccess(() -> commandHint(command, restore ? "恢复示例" : "回滚示例"), false);
        source.sendSuccess(() -> commandHint("/co undo", "撤销最近一次回滚或恢复"), false);
        return 1;
    }

    private static int helpPurge(CommandSourceStack source) {
        helpTitle(source, "purge 详细帮助", "主题");
        source.sendSuccess(() -> helpText("用途", "永久删除早于指定时间的审计记录，不修改世界"), false);
        source.sendSuccess(() -> commandHint("/co purge t:90d", "删除 90 天以前的记录"), false);
        source.sendSuccess(() -> Component.literal("此操作不可撤销，请先备份世界目录中的 neoprotect/audit.db。").withStyle(ChatFormatting.RED), false);
        return 1;
    }

    private static int helpAutoPurge(CommandSourceStack source) {
        helpTitle(source, "autopurge 详细帮助", "主题");
        source.sendSuccess(() -> helpText("用途", "每小时检查；超过保留天数或逻辑占用上限时，从最旧记录开始删除"), false);
        source.sendSuccess(() -> commandHint("/co autopurge d=90 sz=30GB", "保留 90 天且最多占用 30 GiB"), false);
        source.sendSuccess(() -> commandHint("/co autopurge run", "立即按当前设置检查并清理"), false);
        source.sendSuccess(() -> commandHint("/co autopurge off", "关闭两个自动清理条件"), false);
        source.sendSuccess(() -> helpText("单独关闭", "d=0 关闭天数限制；sz=0 关闭容量限制；未填写的一项保持不变"), false);
        source.sendSuccess(() -> Component.literal("删除会释放 SQLite 页供后续写入复用；audit.db 文件不保证立即缩小。").withStyle(ChatFormatting.GRAY), false);
        return 1;
    }

    private static int helpStatus(CommandSourceStack source) {
        helpTitle(source, "status 详细帮助", "主题");
        source.sendSuccess(() -> commandHint("/co status", "查看记录数、数据库大小、写入队列和回滚任务"), false);
        source.sendSuccess(() -> helpText("丢弃", "如果该值大于 0，说明数据库队列曾经满载，应调高 databaseQueue 或检查磁盘"), false);
        return 1;
    }

    private static int helpUndo(CommandSourceStack source) {
        helpTitle(source, "undo / redo 详细帮助", "主题");
        source.sendSuccess(() -> commandHint("/co undo", "反转本次运行中最近完成的回滚或恢复"), false);
        source.sendSuccess(() -> commandHint("/co redo", "与 undo 相同，再次反转最近操作"), false);
        source.sendSuccess(() -> helpText("注意", "只保存本次服务器运行期间由同一执行者完成的最近操作"), false);
        return 1;
    }

    private static int helpPermissions(CommandSourceStack source) {
        helpTitle(source, "权限节点", "主题");
        source.sendSuccess(() -> Component.literal("neoprotect.inspect / lookup / rollback / restore / purge / status").withStyle(ChatFormatting.GRAY), false);
        source.sendSuccess(() -> helpText("默认权限", "未安装权限处理器时使用配置中的 OP 等级，默认 OP 2"), false);
        return 1;
    }

    private static void helpTitle(CommandSourceStack source, String title, String page) {
        source.sendSuccess(
            () -> Component.literal("──────── ")
                    .withStyle(ChatFormatting.DARK_AQUA)
                    .append(prefix(title + " [" + page + "]"))
                    .append(Component.literal(" ────────").withStyle(ChatFormatting.DARK_AQUA)),
            false
        );
    }

    private static void helpNavigation(CommandSourceStack source, int page) {
        MutableComponent navigation = Component.literal("页面：").withStyle(ChatFormatting.GRAY);

        for (int value = 1; value <= 3; value++) {
            if (value > 1) {
                navigation.append(Component.literal("  "));
            }

            navigation.append(pageLink(value, value == page));
        }

        navigation.append(Component.literal("  |  "));
        navigation.append(commandLink("/co help lookup", "[主题帮助]", "查看指定命令的详细帮助"));
        source.sendSuccess(() -> navigation, false);
    }

    private static int version(CommandContext<CommandSourceStack> context) {
        context.getSource().sendSuccess(() -> prefix("NeoProtect 1.0.0｜Minecraft 1.21.1｜NeoForge 21.1.219"), false);
        return 1;
    }

    private static int toggleInspect(CommandContext<CommandSourceStack> context) {
        ServerPlayer player;
        try {
            player = context.getSource().getPlayerOrException();
        } catch (Exception var4) {
            context.getSource().sendFailure(prefix("检查模式只能由游戏内玩家使用。"));
            return 0;
        }

        if (runningDatabase(context.getSource()) == null) {
            return 0;
        } else {
            boolean enabled;
            if (INSPECTING.remove(player.getUUID())) {
                enabled = false;
            } else {
                INSPECTING.add(player.getUUID());
                enabled = true;
            }

            boolean finalEnabled = enabled;
            context.getSource().sendSuccess(() -> prefix("方块检查模式已" + (finalEnabled ? "开启。左键或右键方块即可查看历史。" : "关闭。")), false);
            return 1;
        }
    }

    public static boolean inspect(ServerPlayer player, BlockPos pos) {
        if (!INSPECTING.contains(player.getUUID())) {
            return false;
        } else {
            long now = System.currentTimeMillis();
            Long previous = INSPECT_COOLDOWN.put(player.getUUID(), now);
            if (previous != null && now - previous < 250L) {
                return true;
            } else {
                AuditQuery query = AuditQuery.builder()
                    .since(now - Duration.ofDays(90L).toMillis())
                    .world(player.level().dimension().location().toString())
                    .position(pos.getX(), pos.getY(), pos.getZ())
                    .radius(0)
                    .page(1)
                    .limit(10)
                    .build();
                AuditDatabase database = AuditService.get().databaseOrNull();
                if (database == null) {
                    player.sendSystemMessage(prefix("审计数据库未启动，请检查服务端日志。").withStyle(ChatFormatting.RED));
                    return true;
                } else {
                    database.find(query).whenComplete((entries, throwable) -> player.server.execute(() -> {
                            if (throwable != null) {
                                player.sendSystemMessage(prefix("检查失败：" + rootMessage(throwable)).withStyle(ChatFormatting.RED));
                            } else {
                                player.sendSystemMessage(prefix("坐标 " + pos.toShortString() + " 的最近记录："));
                                if (entries.isEmpty()) {
                                    player.sendSystemMessage(Component.literal("没有找到最近 90 天的记录。").withStyle(ChatFormatting.GRAY));
                                } else {
                                    entries.forEach(entry -> player.sendSystemMessage(formatEntry(entry)));
                                }
                            }
                        }));
                    return true;
                }
            }
        }
    }

    private static int lookup(CommandContext<CommandSourceStack> context) {
        String parameters = parameters(context);

        try {
            AuditQuery query = parse(context.getSource(), parameters, Duration.ofDays(1L), 10, NeoProtectConfig.QUERY_LIMIT.get()).query();
            executeLookup(context.getSource(), query, "查询结果", "/co lookup", parameters);
            return 1;
        } catch (IllegalArgumentException var3) {
            return parameterError(context.getSource(), var3);
        }
    }

    private static int near(CommandContext<CommandSourceStack> context) {
        String parameters = parameters(context);

        try {
            AuditQuery query = parse(context.getSource(), parameters, Duration.ofHours(1L), 5, NeoProtectConfig.QUERY_LIMIT.get()).query();
            executeLookup(context.getSource(), query, "附近记录", "/co near", parameters);
            return 1;
        } catch (IllegalArgumentException var3) {
            return parameterError(context.getSource(), var3);
        }
    }

    private static void executeLookup(CommandSourceStack source, AuditQuery query, String title, String command, String parameters) {
        MinecraftServer server = source.getServer();
        AuditDatabase database = runningDatabase(source);
        if (database != null) {
            source.sendSuccess(() -> prefix("正在查询，请稍候……"), false);
            database.lookup(query).whenComplete((result, throwable) -> server.execute(() -> {
                    if (throwable != null) {
                        source.sendFailure(prefix("查询失败：" + rootMessage(throwable)));
                    } else {
                        int totalPages = Math.max(1, (int)Math.ceil((double)result.total() / (double)query.limit()));
                        source.sendSuccess(() -> prefix(title + "：共 " + result.total() + " 条，第 " + query.page() + "/" + totalPages + " 页"), false);
                        source.sendSuccess(() -> Component.literal("条件：" + describeQuery(query)).withStyle(ChatFormatting.DARK_GRAY), false);
                        if (result.entries().isEmpty()) {
                            source.sendSuccess(() -> Component.literal("没有找到匹配记录。可尝试扩大 r:、延长 t: 或减少过滤条件。").withStyle(ChatFormatting.YELLOW), false);
                        } else {
                            result.entries().forEach(entry -> source.sendSuccess(() -> formatEntry(entry), false));
                        }

                        if (result.total() > 0L) {
                            sendLookupNavigation(source, command, parameters, query.page(), totalPages);
                        }
                    }
                }));
        }
    }

    private static int rollback(CommandContext<CommandSourceStack> context, boolean restore) {
        String parameters = parameters(context);
        CommandSourceStack source = context.getSource();

        try {
            QueryParser.Parsed parsed = parse(source, parameters, Duration.ofHours(1L), 10, NeoProtectConfig.ROLLBACK_LIMIT.get());
            if (!parsed.explicitTime()) {
                throw new IllegalArgumentException("回滚和恢复必须填写 t:时间，例如 t:2h。");
            } else {
                AuditQuery query = reversibleQuery(parsed.query(), restore);
                AuditDatabase database = runningDatabase(source);
                if (database == null) {
                    return 0;
                } else {
                    source.sendSuccess(() -> prefix("正在检索" + (restore ? "可恢复" : "可回滚") + "的变化……"), false);
                    source.sendSuccess(() -> Component.literal("条件：" + describeQuery(query)).withStyle(ChatFormatting.DARK_GRAY), false);
                    database.find(query)
                        .whenComplete(
                            (entries, throwable) -> source.getServer()
                                    .execute(
                                        () -> {
                                            if (throwable != null) {
                                                source.sendFailure(prefix("检索失败：" + rootMessage(throwable)));
                                            } else if (entries.isEmpty()) {
                                                source.sendFailure(prefix(restore ? "没有找到已回滚且符合条件的变化。" : "没有找到可回滚且符合条件的变化。"));
                                            } else {
                                                if (entries.size() >= NeoProtectConfig.ROLLBACK_LIMIT.get()) {
                                                    source.sendSuccess(
                                                        () -> Component.literal("警告：结果达到 rollbackChanges 上限，本次只处理前 " + entries.size() + " 条。")
                                                                .withStyle(ChatFormatting.YELLOW),
                                                        false
                                                    );
                                                }

                                                enqueueOperation(source, entries, restore, parameters);
                                            }
                                        }
                                    )
                        );
                    return 1;
                }
            }
        } catch (IllegalArgumentException var7) {
            return parameterError(source, var7);
        }
    }

    private static AuditQuery reversibleQuery(AuditQuery source, boolean restore) {
        Set<ActionType> reversible = EnumSet.of(ActionType.BLOCK_BREAK, ActionType.BLOCK_PLACE, ActionType.BLOCK_CHANGE, ActionType.CONTAINER);
        if (!source.actions().isEmpty()) {
            reversible.retainAll(source.actions());
            if (reversible.isEmpty()) {
                throw new IllegalArgumentException("实体与地面物品回滚为避免复制/丢失已禁用；请使用 block 或 container。");
            }
        }

        return source.toBuilder()
            .actions(reversible)
            .rollbackState(restore ? AuditQuery.RollbackState.ROLLED_BACK : AuditQuery.RollbackState.ACTIVE)
            .ascending(restore)
            .page(1)
            .limit(NeoProtectConfig.ROLLBACK_LIMIT.get())
            .build();
    }

    private static void enqueueOperation(CommandSourceStack source, List<AuditEntry> entries, boolean restore, String parameters) {
        String actor = source.getTextName();
        List<AuditEntry> immutableEntries = List.copyOf(entries);
        source.sendSuccess(() -> prefix("正在锁定审计记录并创建可恢复任务……"), false);
        RollbackService.get()
            .enqueue(
                immutableEntries,
                restore,
                actor,
                parameters,
                result -> {
                    if (result.persistenceError() != null) {
                        source.sendFailure(prefix("世界已修改，但无法保存数据库状态：" + rootMessage(result.persistenceError())));
                    } else {
                        source.sendSuccess(
                            () -> prefix((restore ? "恢复" : "回滚") + "完成：成功 " + result.applied() + " 条，跳过 " + result.skipped() + " 条，批次 " + result.batchId()),
                            true
                        );
                        if (!result.skipReasons().isEmpty()) {
                            String reasons = result.skipReasons()
                                .entrySet()
                                .stream()
                                .map(entry -> entry.getKey().description() + " " + entry.getValue() + " 条")
                                .collect(Collectors.joining("；"));
                            source.sendSuccess(() -> Component.literal("跳过原因：" + reasons).withStyle(ChatFormatting.YELLOW), false);
                        }

                        List<AuditEntry> resultingEntries = result.entries()
                            .stream()
                            .map(entry -> withRollbackId(entry, restore ? null : result.batchId()))
                            .toList();
                        LAST_OPERATIONS.put(actor, new NeoProtectCommands.LastOperation(resultingEntries, restore, parameters));
                    }
                }
            )
            .whenComplete(
                (enqueue, throwable) -> source.getServer()
                        .execute(
                            () -> {
                                if (throwable != null) {
                                    source.sendFailure(prefix("无法创建回滚任务：" + rootMessage(throwable)));
                                } else if (!enqueue.accepted()) {
                                    source.sendFailure(prefix(enqueue.message()));
                                } else {
                                    source.sendSuccess(
                                        () -> prefix("已锁定 " + enqueue.claimed() + " 条变化并加入" + (restore ? "恢复" : "回滚") + "队列，任务 " + enqueue.jobId() + "。"),
                                        false
                                    );
                                    source.sendSuccess(() -> Component.literal("任务进度已持久化；异常退出后会在下次启动自动继续。").withStyle(ChatFormatting.GRAY), false);
                                }
                            }
                        )
            );
    }

    private static AuditEntry withRollbackId(AuditEntry entry, String rollbackId) {
        return new AuditEntry(
            entry.id(),
            entry.time(),
            entry.world(),
            entry.x(),
            entry.y(),
            entry.z(),
            entry.actorUuid(),
            entry.actorName(),
            entry.action(),
            entry.subject(),
            entry.beforeState(),
            entry.afterState(),
            entry.beforeData(),
            entry.afterData(),
            entry.metadata(),
            rollbackId
        );
    }

    private static int undo(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        NeoProtectCommands.LastOperation previous = LAST_OPERATIONS.get(source.getTextName());
        if (previous == null) {
            source.sendFailure(prefix("本次服务器运行期间没有可撤销的回滚或恢复。"));
            return 0;
        } else {
            enqueueOperation(source, previous.entries(), !previous.restore(), "undo " + previous.parameters());
            return 1;
        }
    }

    private static int purge(CommandContext<CommandSourceStack> context) {
        String parameters = parameters(context);
        CommandSourceStack source = context.getSource();

        try {
            if (!parameters.startsWith("t:") && !parameters.startsWith("time:")) {
                throw new IllegalArgumentException("清理必须填写 t:时间，例如 /co purge t:90d。");
            } else {
                String time = parameters.substring(parameters.indexOf(58) + 1).trim().split("\\s+", 2)[0];
                long cutoff = TimeParser.parseSince(time, System.currentTimeMillis());
                AuditDatabase database = runningDatabase(source);
                if (database == null) {
                    return 0;
                } else {
                    database.purgeBefore(cutoff).whenComplete((count, throwable) -> source.getServer().execute(() -> {
                            if (throwable != null) {
                                source.sendFailure(prefix("清理失败：" + rootMessage(throwable)));
                            } else {
                                source.sendSuccess(() -> prefix("清理完成：永久删除了 " + count + " 条审计记录。"), true);
                            }
                        }));
                    return 1;
                }
            }
        } catch (IllegalArgumentException var7) {
            return parameterError(source, var7);
        }
    }

    private static int autoPurge(CommandContext<CommandSourceStack> context) {
        String parameters = parameters(context).trim();
        CommandSourceStack source = context.getSource();
        AuditService service = AuditService.get();
        if (!service.isRunning()) {
            source.sendFailure(prefix("审计数据库未启动，请检查服务端日志。"));
            return 0;
        } else if (parameters.isEmpty()) {
            sendMaintenanceSettings(source, service.maintenanceSettings(), service.nextMaintenanceAt());
            return 1;
        } else if (parameters.equalsIgnoreCase("run")) {
            source.sendSuccess(() -> prefix("正在按当前自动清理设置检查数据库……"), false);
            runMaintenance(source, service);
            return 1;
        } else {
            try {
                if (parameters.equalsIgnoreCase("off")) {
                    configureMaintenance(source, service, 0, 0L);
                    return 1;
                } else {
                    AuditDatabase.MaintenanceSettings current = service.maintenanceSettings();
                    Integer retentionDays = null;
                    Long maxBytes = null;

                    for (String token : parameters.split("\\s+")) {
                        if (token.regionMatches(true, 0, "d=", 0, 2)) {
                            if (retentionDays != null) {
                                throw new IllegalArgumentException("d= 只能填写一次。");
                            }

                            String value = token.substring(2);
                            if (!value.matches("[0-9]+")) {
                                throw new IllegalArgumentException("d= 后应为非负整数天数，例如 d=90。");
                            }

                            try {
                                retentionDays = Integer.parseInt(value);
                            } catch (NumberFormatException var13) {
                                throw new IllegalArgumentException("d= 天数过大，请填写 32 位整数范围内的天数。", var13);
                            }
                        } else {
                            if (!token.regionMatches(true, 0, "sz=", 0, 3)) {
                                throw new IllegalArgumentException("无法识别参数“" + token + "”；可使用 d=90、sz=30GB、run 或 off。");
                            }

                            if (maxBytes != null) {
                                throw new IllegalArgumentException("sz= 只能填写一次。");
                            }

                            maxBytes = parseSize(token.substring(3));
                        }
                    }

                    if (retentionDays == null && maxBytes == null) {
                        throw new IllegalArgumentException("请至少填写 d=天数 或 sz=容量。");
                    } else {
                        configureMaintenance(
                            source, service, retentionDays == null ? current.retentionDays() : retentionDays, maxBytes == null ? current.maxBytes() : maxBytes
                        );
                        return 1;
                    }
                }
            } catch (IllegalArgumentException var14) {
                return parameterError(source, var14);
            }
        }
    }

    private static void configureMaintenance(CommandSourceStack source, AuditService service, int retentionDays, long maxBytes) {
        service.configureMaintenance(retentionDays, maxBytes).whenComplete((settings, throwable) -> source.getServer().execute(() -> {
                if (throwable != null) {
                    source.sendFailure(prefix("保存自动清理设置失败：" + rootMessage(throwable)));
                } else {
                    source.sendSuccess(() -> prefix("自动清理设置已保存：" + maintenanceDescription(settings)), true);
                    source.sendSuccess(() -> Component.literal("正在立即执行一次检查；以后每小时自动检查。").withStyle(ChatFormatting.GRAY), false);
                    runMaintenance(source, service);
                }
            }));
    }

    private static void runMaintenance(CommandSourceStack source, AuditService service) {
        service.runMaintenance()
            .whenComplete(
                (result, throwable) -> source.getServer()
                        .execute(
                            () -> {
                                if (throwable != null) {
                                    source.sendFailure(prefix("自动清理检查失败：" + rootMessage(throwable)));
                                } else {
                                    source.sendSuccess(
                                        () -> prefix("自动清理完成：按天数删除 " + result.deletedByAge() + " 条，按容量删除 " + result.deletedBySize() + " 条。"), true
                                    );
                                    source.sendSuccess(
                                        () -> Component.literal(
                                                    "逻辑占用 "
                                                        + humanBytes(result.logicalBytesBefore())
                                                        + " → "
                                                        + humanBytes(result.logicalBytesAfter())
                                                        + "；释放空间可供后续记录复用。"
                                                )
                                                .withStyle(ChatFormatting.GRAY),
                                        false
                                    );
                                    AuditDatabase.MaintenanceSettings settings = service.maintenanceSettings();
                                    if (settings.maxBytes() > 0L && result.logicalBytesAfter() > settings.maxBytes()) {
                                        source.sendFailure(prefix("审计记录已全部清理，但 SQLite 基础结构占用仍高于所设上限。"));
                                    }
                                }
                            }
                        )
            );
    }

    private static void sendMaintenanceSettings(CommandSourceStack source, AuditDatabase.MaintenanceSettings settings, long nextMaintenanceAt) {
        source.sendSuccess(() -> prefix("自动清理：" + maintenanceDescription(settings)), false);
        if (settings.enabled()) {
            String next = DATE_FORMAT.format(Instant.ofEpochMilli(nextMaintenanceAt));
            source.sendSuccess(() -> Component.literal("两个条件按“或”执行｜每小时检查｜下次约 " + next).withStyle(ChatFormatting.GRAY), false);
        } else {
            source.sendSuccess(() -> Component.literal("当前不会自动删除记录；设置按本世界持久保存。").withStyle(ChatFormatting.GRAY), false);
        }
    }

    private static String maintenanceDescription(AuditDatabase.MaintenanceSettings settings) {
        if (!settings.enabled()) {
            return "已关闭";
        } else {
            List<String> limits = new ArrayList<>(2);
            if (settings.retentionDays() > 0) {
                limits.add("删除超过 " + settings.retentionDays() + " 天的记录");
            }

            if (settings.maxBytes() > 0L) {
                limits.add("逻辑占用超过 " + humanBytes(settings.maxBytes()) + " 时删除最旧记录");
            }

            return String.join("；或", limits);
        }
    }

    private static long parseSize(String value) {
        Matcher matcher = SIZE_PATTERN.matcher(value.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("sz= 容量格式无效，例如 sz=30GB；支持 B、KB、MB、GB、TB。");
        } else {
            BigDecimal number = new BigDecimal(matcher.group(1));
            String unit = matcher.group(2) == null ? "B" : matcher.group(2).toUpperCase(Locale.ROOT);

            long multiplier = switch (unit) {
                case "B" -> 1L;
                case "KB" -> 1024L;
                case "MB" -> 1048576L;
                case "GB" -> 1073741824L;
                case "TB" -> 1099511627776L;
                default -> throw new IllegalArgumentException("不支持的容量单位：" + unit);
            };

            try {
                long bytes = number.multiply(BigDecimal.valueOf(multiplier)).setScale(0, RoundingMode.FLOOR).longValueExact();
                if (number.signum() > 0 && bytes == 0L) {
                    throw new IllegalArgumentException("容量至少应为 1B，或使用 sz=0 关闭容量限制。");
                } else {
                    return bytes;
                }
            } catch (ArithmeticException var8) {
                throw new IllegalArgumentException("容量过大，无法保存。", var8);
            }
        }
    }

    private static int status(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        AuditDatabase database = runningDatabase(source);
        if (database == null) {
            return 0;
        } else {
            database.status()
                .whenComplete(
                    (status, throwable) -> source.getServer()
                            .execute(
                                () -> {
                                    if (throwable != null) {
                                        source.sendFailure(prefix("读取状态失败：" + rootMessage(throwable)));
                                    } else {
                                        String oldest = status.oldest() == 0L ? "无" : DATE_FORMAT.format(Instant.ofEpochMilli(status.oldest()));
                                        source.sendSuccess(() -> prefix("数据库状态"), false);
                                        source.sendSuccess(
                                            () -> Component.literal(
                                                        "记录 "
                                                            + status.rows()
                                                            + " 条｜逻辑占用 "
                                                            + humanBytes(status.logicalBytes())
                                                            + "｜磁盘文件合计 "
                                                            + humanBytes(status.fileBytes())
                                                            + "｜最早 "
                                                            + oldest
                                                    )
                                                    .withStyle(ChatFormatting.GRAY),
                                            false
                                        );
                                        source.sendSuccess(
                                            () -> Component.literal(
                                                        "写入队列 "
                                                            + status.queued()
                                                            + " / "
                                                            + humanBytes(status.queuedBytes())
                                                            + "｜丢弃 "
                                                            + status.dropped()
                                                            + "｜回滚任务 "
                                                            + RollbackService.get().queuedJobs()
                                                    )
                                                    .withStyle(status.dropped() > 0L ? ChatFormatting.YELLOW : ChatFormatting.GRAY),
                                            false
                                        );
                                    }
                                }
                            )
                );
            return 1;
        }
    }

    private static AuditDatabase runningDatabase(CommandSourceStack source) {
        AuditDatabase database = AuditService.get().databaseOrNull();
        if (database == null) {
            source.sendFailure(prefix("审计数据库未启动，请检查服务端日志。"));
        }

        return database;
    }

    private static QueryParser.Parsed parse(CommandSourceStack source, String parameters, Duration defaultTime, int defaultRadius, int limit) {
        BlockPos pos = BlockPos.containing(source.getPosition());
        long now = System.currentTimeMillis();
        QueryParser.Defaults defaults = new QueryParser.Defaults(
            now, now - defaultTime.toMillis(), source.getLevel().dimension().location().toString(), pos.getX(), pos.getY(), pos.getZ(), defaultRadius, limit
        );
        return QueryParser.parse(parameters, defaults);
    }

    private static String parameters(CommandContext<CommandSourceStack> context) {
        return optionalArgument(context, "parameters");
    }

    private static String optionalArgument(CommandContext<CommandSourceStack> context, String name) {
        try {
            return StringArgumentType.getString(context, name);
        } catch (IllegalArgumentException var3) {
            return "";
        }
    }

    private static int parameterError(CommandSourceStack source, IllegalArgumentException exception) {
        source.sendFailure(prefix("参数错误：" + exception.getMessage()));
        return 0;
    }

    private static String describeQuery(AuditQuery query) {
        StringJoiner description = new StringJoiner("｜");
        description.add("时间 " + (query.since() <= 0L ? "全部" : friendlyDuration(System.currentTimeMillis() - query.since()) + "内"));
        description.add(query.world() == null ? "世界 全部" : "世界 " + query.world());
        if (query.radius() == null) {
            description.add("范围 全局");
        } else {
            description.add("范围 " + query.radius() + " 格 @ " + query.x() + "," + query.y() + "," + query.z());
        }

        if (!query.users().isEmpty()) {
            description.add("玩家 " + String.join(",", query.users()));
        }

        if (!query.actions().isEmpty()) {
            description.add("动作 " + String.join(",", query.actions().stream().map(action -> action.name().toLowerCase(Locale.ROOT)).toList()));
        }

        if (!query.include().isEmpty()) {
            description.add("包含 " + String.join(",", query.include()));
        }

        if (!query.exclude().isEmpty()) {
            description.add("排除 " + String.join(",", query.exclude()));
        }

        return description.toString();
    }

    private static String friendlyDuration(long milliseconds) {
        long seconds = Math.max(0L, milliseconds / 1000L);
        if (seconds < 60L) {
            return seconds + " 秒";
        } else if (seconds < 3600L) {
            return seconds / 60L + " 分钟";
        } else {
            return seconds < 86400L ? seconds / 3600L + " 小时" : seconds / 86400L + " 天";
        }
    }

    private static void sendLookupNavigation(CommandSourceStack source, String command, String parameters, int page, int totalPages) {
        MutableComponent navigation = Component.literal("翻页：").withStyle(ChatFormatting.GRAY);
        if (page > 1) {
            navigation.append(runCommandLink(withPage(command, parameters, page - 1), "‹ 上一页", "查看第 " + (page - 1) + " 页"));
        } else {
            navigation.append(Component.literal("‹ 上一页").withStyle(ChatFormatting.DARK_GRAY));
        }

        navigation.append(Component.literal("  [" + page + "/" + totalPages + "]  ").withStyle(ChatFormatting.GRAY));
        if (page < totalPages) {
            navigation.append(runCommandLink(withPage(command, parameters, page + 1), "下一页 ›", "查看第 " + (page + 1) + " 页"));
        } else {
            navigation.append(Component.literal("下一页 ›").withStyle(ChatFormatting.DARK_GRAY));
        }

        source.sendSuccess(() -> navigation, false);
    }

    private static String withPage(String command, String parameters, int page) {
        String cleaned = parameters.replaceAll("(?i)(^|\\s)p:\\d+", " ").trim().replaceAll("\\s+", " ");
        return command + (cleaned.isBlank() ? "" : " " + cleaned) + " p:" + page;
    }

    private static MutableComponent commandHint(String command, String description) {
        return Component.literal("• ")
            .withStyle(ChatFormatting.DARK_GRAY)
            .append(commandLink(command, command, "点击填入聊天框"))
            .append(Component.literal(" — " + description).withStyle(ChatFormatting.GRAY));
    }

    private static MutableComponent helpText(String key, String description) {
        return Component.literal("• ")
            .withStyle(ChatFormatting.DARK_GRAY)
            .append(Component.literal(key).withStyle(ChatFormatting.AQUA))
            .append(Component.literal(" — " + description).withStyle(ChatFormatting.GRAY));
    }

    private static MutableComponent pageLink(int page, boolean selected) {
        return selected
            ? Component.literal("[" + page + "]").withStyle(ChatFormatting.GOLD)
            : runCommandLink("/co help " + page, "[" + page + "]", "打开帮助第 " + page + " 页");
    }

    private static MutableComponent commandLink(String command, String label, String hover) {
        return Component.literal(label)
            .withStyle(
                style -> style.withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(Action.SUGGEST_COMMAND, command))
                        .withHoverEvent(new HoverEvent(net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT, Component.literal(hover)))
            );
    }

    private static MutableComponent runCommandLink(String command, String label, String hover) {
        return Component.literal(label)
            .withStyle(
                style -> style.withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(Action.RUN_COMMAND, command))
                        .withHoverEvent(new HoverEvent(net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT, Component.literal(hover)))
            );
    }

    private static Component formatEntry(AuditEntry entry) {
        long ageSeconds = Math.max(0L, (System.currentTimeMillis() - entry.time()) / 1000L);

        String marker = switch (entry.action()) {
            case BLOCK_PLACE, ENTITY_SPAWN, ITEM_DROP, LOGIN -> "+";
            case BLOCK_BREAK, ENTITY_KILL, ITEM_PICKUP, LOGOUT -> "-";
            default -> "~";
        };
        ChatFormatting color = marker.equals("+") ? ChatFormatting.GREEN : (marker.equals("-") ? ChatFormatting.RED : ChatFormatting.GOLD);
        MutableComponent line = Component.literal("[" + shortAge(ageSeconds) + "] ")
            .withStyle(ChatFormatting.GRAY)
            .append(Component.literal(entry.actorName() + " " + marker + " " + entry.subject()).withStyle(color))
            .append(Component.literal(" @ " + entry.x() + "," + entry.y() + "," + entry.z() + " " + entry.world()).withStyle(ChatFormatting.DARK_GRAY));
        if ((entry.action() == ActionType.CHAT || entry.action() == ActionType.COMMAND) && entry.metadata() != null) {
            String detail = entry.metadata().length() > 120 ? entry.metadata().substring(0, 117) + "..." : entry.metadata();
            line.append(Component.literal(" | " + detail).withStyle(ChatFormatting.WHITE));
        }

        return line;
    }

    private static String shortAge(long seconds) {
        if (seconds < 60L) {
            return seconds + "秒前";
        } else if (seconds < 3600L) {
            return seconds / 60L + "分钟前";
        } else {
            return seconds < 86400L ? seconds / 3600L + "小时前" : seconds / 86400L + "天前";
        }
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        } else if (bytes < 1048576L) {
            return String.format(Locale.ROOT, "%.1f KiB", (double)bytes / 1024.0);
        } else if (bytes < 1073741824L) {
            return String.format(Locale.ROOT, "%.1f MiB", (double)bytes / 1048576.0);
        } else {
            return bytes < 1099511627776L
                ? String.format(Locale.ROOT, "%.1f GiB", (double)bytes / 1.0737418E9F)
                : String.format(Locale.ROOT, "%.1f TiB", (double)bytes / 1.0995116E12F);
        }
    }

    private static MutableComponent prefix(String message) {
        return Component.literal("[NeoProtect] ").withStyle(ChatFormatting.AQUA).append(Component.literal(message).withStyle(ChatFormatting.WHITE));
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;

        while (current.getCause() != null) {
            current = current.getCause();
        }

        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static record LastOperation(List<AuditEntry> entries, boolean restore, String parameters) {
    }
}
