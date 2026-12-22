package cn.cctstudio.cctsystem.platform.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

final class VelocityTabIntegrationTest {
    @Test
    void replacesSuffixKeepingServerTagWhenPlayerHasNoCustomSuffix() {
        assertEquals(
            " %server%",
            VelocityTabIntegration.replaceAffix("%cctsystem_suffix% %server%", "", false)
        );
    }

    @Test
    void replacesSuffixKeepingCustomTitleHealthAndServerTag() {
        assertEquals(
            " &d[群主] &f[&c%math_1_{player_health}%❤&f] %server%",
            VelocityTabIntegration.replaceAffix(
                "%cctsystem_suffix% &f[&c%math_1_{player_health}%❤&f] %server%",
                "&d[群主]",
                false
            )
        );
    }

    @Test
    void replacesPrefixKeepingSurvivalWorldTag() {
        assertEquals(
            "&f[&a%cctstudio_world_display%&f] &6[VIP] ",
            VelocityTabIntegration.replaceAffix(
                "&f[&a%cctstudio_world_display%&f] %cctsystem_tab_prefix%",
                "&6[VIP]",
                true
            )
        );
    }

    @Test
    void mapsTitleWeightsToTheNetworkRankOrder() {
        assertEquals("owner", VelocityTabIntegration.sortRank(8));
        assertEquals("mvp", VelocityTabIntegration.sortRank(3));
        assertEquals("vipp", VelocityTabIntegration.sortRank(2));
        assertEquals("default", VelocityTabIntegration.sortRank(0));
    }

    @Test
    void onlyRecoverMissingCrossServerListWithoutVanish() {
        assertEquals(true, TabRecovery.needsList(true, false, false));
        assertEquals(false, TabRecovery.needsList(true, true, false));
        assertEquals(false, TabRecovery.needsList(false, false, false));
        assertEquals(false, TabRecovery.needsList(true, false, true));
    }
}
