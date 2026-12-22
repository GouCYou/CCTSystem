package cn.cctstudio.cctsystem.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.cctstudio.cctsystem.contract.NodeRole;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ConfigLoaderTest {
    @TempDir
    Path temporaryDirectory;

    @Test void configuredUnlockCountsAlsoGenerateCatalogBenefits() throws Exception {
        Path path = temporaryDirectory.resolve("membership.yml");
        Files.writeString(path, """
            network-id: cct-main
            server-id: lobby
            node-id: lobby-1
            roles: [gameplay]
            membership:
              mention-color-unlocks: [1, 3, 3, 2]
              tiers:
                - {key: vip, display-name: VIP, priority: 100, luck-perms-group: vip, price-points: 100, enabled: true, benefits: [4 种艾特配色]}
                - {key: mvp_plus, display-name: MVP+, priority: 400, luck-perms-group: mvpp, price-points: 800, enabled: true}
            """);
        var config = new ConfigLoader().load(path).membership();
        assertEquals("vipp",config.mentionRank(2));
        assertEquals(java.util.List.of("累计解锁 1 种艾特配色"),config.tiers().getFirst().benefits());
        assertEquals(java.util.List.of("累计解锁 9 种艾特配色","可使用聊天颜色代码"),config.tiers().getLast().benefits());
    }

    @Test
    void proxyDefaultsOmitStoreAndKeepManagedGroups() throws IOException {
        var config = temporaryDirectory.resolve("proxy.yml");
        String defaults = """
            network-id: cct-main
            server-id: velocity
            node-id: velocity-1
            roles: [gameplay]
            membership:
              tiers: [{key: vip, benefits: [sample]}]
            database:
              enabled: false
              password: ${SAMPLE:-}
            """;
        var loader = new ConfigLoader(key -> "sensitive");
        loader.writeProxyDefaults(new java.io.ByteArrayInputStream(defaults.getBytes(java.nio.charset.StandardCharsets.UTF_8)), config);
        String written = Files.readString(config);
        org.junit.jupiter.api.Assertions.assertFalse(written.contains("membership") || written.contains("sensitive"));
        var loaded = loader.load(config);
        assertEquals(java.util.Set.of("vip", "vipp", "mvp", "mvpp"), loaded.membership().managedGroups());
        org.junit.jupiter.api.Assertions.assertTrue(loaded.roles().contains(NodeRole.PROXY));
    }

    @Test
    void resolvesSecretsWithoutPersistingThemInTheConfigModelSource() throws IOException {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            network-id: cct-main
            server-id: login
            node-id: login-1
            roles: [auth-authority]
            database:
              enabled: false
            bridge:
              enabled: true
              url: wss://api.cctstudio.cn/internal/minecraft/connect
              secret: ${BRIDGE_SECRET}
            """);

        Map<String, String> environment = Map.of(
            "BRIDGE_SECRET",
            "01234567890123456789012345678901"
        );
        CctConfig loaded = new ConfigLoader(environment::get).load(config);

        assertEquals("login", loaded.serverId());
        assertEquals(environment.get("BRIDGE_SECRET"), loaded.bridge().secret());
    }

    @Test
    void rejectsUnconfiguredNodeIdentity() throws IOException {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            network-id: cct-main
            server-id: change-me
            node-id: change-me
            roles: [gameplay]
            """);

        assertThrows(ConfigException.class, () -> new ConfigLoader(name -> null).load(config));
    }

    @Test
    void acceptsVanishInteractionOptionsAndIgnoresFutureFields() throws IOException {
        Path config = temporaryDirectory.resolve("config.yml");
        Files.writeString(config, """
            network-id: cct-main
            server-id: lobby
            node-id: lobby-1
            roles: [gameplay]
            vanish:
              block-break: true
              block-place: true
              container-interaction: true
              ender-chest-interaction: true
              workstation-interaction: true
              entity-interaction: false
              physical-interaction: false
              future-option: true
            """);

        VanishConfig vanish = new ConfigLoader(name -> null).load(config).vanish();

        assertEquals(true, vanish.blockBreak());
        assertEquals(true, vanish.blockPlace());
        assertEquals(true, vanish.containerInteraction());
        assertEquals(true, vanish.enderChestInteraction());
        assertEquals(true, vanish.workstationInteraction());
        assertEquals(false, vanish.entityInteraction());
        assertEquals(false, vanish.physicalInteraction());
    }
}
