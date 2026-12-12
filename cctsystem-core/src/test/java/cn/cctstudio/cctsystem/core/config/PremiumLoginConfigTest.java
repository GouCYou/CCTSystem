package cn.cctstudio.cctsystem.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PremiumLoginConfigTest {
    @Test
    void loadsLegacyYamlMissingRequireSocialBinding(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve(PremiumLoginConfig.FILE), """
            enabled: false
            signing-key: ""
            login-server: "login"
            reward-server: "lobby"
            title-server: "lobby"
            titles:
              enabled: true
              show-returning: true
              title: "&aOK"
              first-subtitle: "&6First"
              returning-subtitle: "&6Back"
              pending-subtitle: "&ePending"
              fade-in-ticks: 10
              stay-ticks: 65
              fade-out-ticks: 15
            rewards:
              membership-tier: "vip_plus"
              membership-days: 14
              points: 50
              commands: []
            """);

        PremiumLoginConfig loaded = PremiumLoginConfig.load(tempDir);
        assertFalse(loaded.enabled());
        assertFalse(loaded.requireSocialBinding());
        assertEquals("lobby", loaded.titleServer());
    }
}
