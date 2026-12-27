package dev.neoprotect.test;

import dev.neoprotect.audit.ActionType;
import dev.neoprotect.audit.AuditEntry;
import dev.neoprotect.audit.AuditQuery;
import dev.neoprotect.service.AuditService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.StructureUtils;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

@GameTestHolder("minecraft")
@PrefixGameTestTemplate(false)
public final class NeoProtectGameTests {
    private NeoProtectGameTests() {
    }

    @GameTest(
        template = "neoprotect/empty",
        timeoutTicks = 100
    )
    public static void databaseStartsAndAcceptsWrites(GameTestHelper helper) {
        if (!AuditService.get().isRunning()) {
            helper.fail("NeoProtect audit database is not running");
        } else {
            long now = System.currentTimeMillis();
            String actor = "#gametest-" + UUID.randomUUID();
            AuditEntry entry = new AuditEntry(
                0L,
                now,
                helper.getLevel().dimension().location().toString(),
                0,
                64,
                0,
                null,
                actor,
                ActionType.BLOCK_CHANGE,
                "minecraft:stone",
                "minecraft:air",
                "minecraft:stone",
                null,
                null,
                "server-integration",
                null
            );
            AuditQuery query = AuditQuery.builder().since(now - 1000L).users(Set.of(actor)).limit(10).build();
            AuditService.get()
                .database()
                .insert(entry)
                .thenCompose(unused -> AuditService.get().database().lookup(query))
                .whenComplete((result, throwable) -> helper.getLevel().getServer().execute(() -> {
                        if (throwable != null) {
                            helper.fail("Could not write and query NeoProtect audit data: " + throwable.getMessage());
                        } else if (result.total() == 1L && result.entries().size() == 1) {
                            helper.succeed();
                        } else {
                            helper.fail("NeoProtect audit lookup did not return the inserted event");
                        }
                    }));
        }
    }

    static {
        Path projectStructures = Path.of(System.getProperty("user.dir"), "..", "gameteststructures").toAbsolutePath().normalize();
        if (Files.isDirectory(projectStructures)) {
            StructureUtils.testStructuresDir = projectStructures.toString();
        }
    }
}
