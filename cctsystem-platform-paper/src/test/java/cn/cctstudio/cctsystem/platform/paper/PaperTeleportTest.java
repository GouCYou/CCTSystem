package cn.cctstudio.cctsystem.platform.paper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PaperTeleportTest {
    @Test void directPullRequiresBothPermissionAndTphere() {
        for (boolean admin : new boolean[]{false, true}) {
            assertEquals(admin, PaperTeleport.directHere("tphere", admin));
            assertFalse(PaperTeleport.directHere("tpahere", admin));
            assertFalse(PaperTeleport.directHere("tpa", admin));
        }
    }

    @Test void hereReversesTravelButKeepsTheInvitationOwner() {
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        for (boolean here : new boolean[]{false, true}) {
            var request = new PaperTeleport.Request(UUID.randomUUID(), alice, bob,
                Component.text("Alice"), Component.text("Bob"), 1000L, here);
            assertEquals(alice, request.sender());
            assertEquals(bob, request.recipient());
            assertEquals(here ? bob : alice, request.mover());
            assertEquals(here ? alice : bob, request.destination());
            assertEquals(Component.text(here ? "Alice" : "Bob"), request.destinationName());
            assertFalse(request.silent());
            assertTrue(request.silenced().silent());
            assertEquals(request.id(), request.silenced().id());
            assertEquals(request.deadline(), request.silenced().deadline());
        }
    }

    @Test void blocksPersistModesAndPermanentEntries(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("teleport-blocks.yml");
        PaperTeleportBlocks store = new PaperTeleportBlocks(file);
        UUID owner = UUID.randomUUID();
        UUID denyTarget = UUID.randomUUID();
        UUID silentTarget = UUID.randomUUID();
        long now = System.currentTimeMillis();

        store.update(owner, denyTarget, new PaperTeleportBlocks.Block(
            "Alice", now + 60_000L, PaperTeleportBlocks.Mode.DENY));
        store.update(owner, silentTarget, new PaperTeleportBlocks.Block(
            "Bob", PaperTeleportBlocks.PERMANENT, PaperTeleportBlocks.Mode.SILENT));

        PaperTeleportBlocks reloaded = new PaperTeleportBlocks(file);
        var deny = reloaded.get(owner, denyTarget, now);
        assertNotNull(deny);
        assertEquals(PaperTeleportBlocks.Mode.DENY, deny.mode());
        assertFalse(deny.permanent());

        var silent = reloaded.get(owner, silentTarget, now + 10_000_000_000L);
        assertNotNull(silent);
        assertEquals(PaperTeleportBlocks.Mode.SILENT, silent.mode());
        assertTrue(silent.permanent());

        reloaded.update(owner, silentTarget, null);
        assertNull(reloaded.get(owner, silentTarget, now));
        assertNotNull(new PaperTeleportBlocks(file).get(owner, denyTarget, now));
        assertNull(new PaperTeleportBlocks(file).get(owner, silentTarget, now));
    }

    @Test void legacyBlocksWithoutModeDefaultToDeny(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("teleport-blocks.yml");
        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        long future = System.currentTimeMillis() + 300_000L;
        Files.writeString(file, """
            %s:
              %s:
                name: LegacyUser
                expires-at: %d
            """.formatted(owner, target, future));

        PaperTeleportBlocks loaded = new PaperTeleportBlocks(file);
        var block = loaded.get(owner, target, System.currentTimeMillis());
        assertNotNull(block);
        assertEquals("LegacyUser", block.name());
        assertEquals(PaperTeleportBlocks.Mode.DENY, block.mode());
        assertFalse(block.permanent());
    }

    @Test void settingsLoadSixBundledOptionsAndLegacyThreeOptions(@TempDir Path tempDir) throws Exception {
        Path bundled = Path.of("../cctsystem-distribution/src/main/resources/teleport.yml");
        YamlConfiguration defaults = new YamlConfiguration();
        defaults.load(bundled.toFile());

        PaperTeleportSettings current = PaperTeleportSettings.fromYaml(defaults, null, icon -> icon != Material.AIR);
        assertEquals(2, current.blockMenuRows);
        assertEquals(6, current.options.size());
        assertEquals(PaperTeleportBlocks.Mode.DENY, current.options.get(2).mode());
        assertEquals(30L, current.options.get(2).minutes());
        assertEquals(PaperTeleportBlocks.Mode.DENY, current.options.get(4).mode());
        assertEquals(1440L, current.options.get(4).minutes());
        assertEquals(PaperTeleportBlocks.Mode.DENY, current.options.get(6).mode());
        assertTrue(current.options.get(6).permanent());
        assertEquals(PaperTeleportBlocks.Mode.SILENT, current.options.get(11).mode());
        assertEquals(30L, current.options.get(11).minutes());
        assertEquals(PaperTeleportBlocks.Mode.SILENT, current.options.get(13).mode());
        assertEquals(1440L, current.options.get(13).minutes());
        assertEquals(PaperTeleportBlocks.Mode.SILENT, current.options.get(15).mode());
        assertTrue(current.options.get(15).permanent());

        Path legacyFile = tempDir.resolve("legacy-teleport.yml");
        Files.writeString(legacyFile, """
            block-menu:
              title: '&8屏蔽传送请求'
              options:
                short:
                  minutes: 30
                  slot: 2
                  icon: CLOCK
                  name: '&e屏蔽 30 分钟'
                  lore: ['&7暂时不接收该玩家的传送请求。']
            """);
        PaperTeleportSettings legacy = PaperTeleportSettings.fromYaml(defaults, legacyFile, icon -> icon != Material.AIR);
        assertEquals(1, legacy.blockMenuRows);
        assertEquals(1, legacy.options.size());
        assertEquals(PaperTeleportBlocks.Mode.DENY, legacy.options.get(2).mode());
    }

    @Test void formatMinutesHandlesMinutesAndHours() {
        assertEquals("30 分钟", PaperTeleport.formatMinutes(30));
        assertEquals("24 小时", PaperTeleport.formatMinutes(1440));
        assertEquals("1 小时 30 分钟", PaperTeleport.formatMinutes(90));
    }
}
