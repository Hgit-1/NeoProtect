package dev.neoprotect;

import com.mojang.logging.LogUtils;
import dev.neoprotect.command.NeoProtectCommands;
import dev.neoprotect.config.NeoProtectConfig;
import dev.neoprotect.event.AuditEventHandler;
import dev.neoprotect.service.AuditService;
import dev.neoprotect.service.RollbackService;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig.Type;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent.Post;
import net.neoforged.neoforge.server.permission.events.PermissionGatherEvent.Nodes;
import org.slf4j.Logger;

@Mod("neoprotect")
public final class NeoProtect {
    public static final String MOD_ID = "neoprotect";
    public static final Logger LOGGER = LogUtils.getLogger();
    private final AuditEventHandler auditEventHandler;

    public NeoProtect(IEventBus modBus, ModContainer modContainer) {
        modContainer.registerConfig(Type.COMMON, NeoProtectConfig.SPEC);
        this.auditEventHandler = new AuditEventHandler();
        NeoForge.EVENT_BUS.register(this);
        NeoForge.EVENT_BUS.register(this.auditEventHandler);
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        try {
            AuditService.get().start(event.getServer());
            RollbackService.get().start(event.getServer());
        } catch (RuntimeException var3) {
            LOGGER.error("NeoProtect could not start its audit database", var3);
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        RollbackService.get().stop();
        NeoProtectCommands.clearRuntimeState();
        this.auditEventHandler.clearRuntimeState();
        AuditService.get().stop();
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        NeoProtectCommands.register(event.getDispatcher());
    }

    @SubscribeEvent
    public void onPermissionNodes(Nodes event) {
        event.addNodes(NeoProtectCommands.permissionNodes());
    }

    @SubscribeEvent
    public void onServerTick(Post event) {
        RollbackService.get().tick(event.getServer());
        AuditService.get().tickMaintenance(event.getServer());
    }
}
