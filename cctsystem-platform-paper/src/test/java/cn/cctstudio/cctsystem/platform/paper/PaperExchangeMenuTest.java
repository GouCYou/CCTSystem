package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.cctstudio.cctsystem.core.config.ExchangeSourceConfig;
import java.math.BigDecimal;
import java.util.List;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

final class PaperExchangeMenuTest {

    private static final ExchangeSourceConfig SURVIVAL = new ExchangeSourceConfig(
        "survival_coins", "survival", "生存金币", new BigDecimal("100.00"), "global_currency_exchange", true
    );
    private static final ExchangeSourceConfig PARKOUR = new ExchangeSourceConfig(
        "parkour_points", "parkour", "跑酷积分", new BigDecimal("100.00"), "global_currency_exchange", true
    );

    @Test
    void prefersCurrentServerElseFallsBackToSurvival() {
        List<ExchangeSourceConfig> sources = List.of(SURVIVAL, PARKOUR);
        assertEquals("parkour_points", PaperExchangeMenu.resolveDefaultSource(sources, "parkour").sourceId());
        assertEquals("survival_coins", PaperExchangeMenu.resolveDefaultSource(sources, "survival").sourceId());
        assertEquals("survival_coins", PaperExchangeMenu.resolveDefaultSource(sources, "lobby").sourceId());
        assertEquals("survival_coins", PaperExchangeMenu.resolveDefaultSource(sources, "creative").sourceId());
        assertEquals("survival_coins", PaperExchangeMenu.resolveDefaultSource(sources, "duels").sourceId());
        assertEquals("survival_coins", PaperExchangeMenu.resolveDefaultSource(List.of(PARKOUR, SURVIVAL), "lobby").sourceId());
        assertEquals("parkour_points", PaperExchangeMenu.resolveDefaultSource(List.of(PARKOUR), "lobby").sourceId());
        assertNull(PaperExchangeMenu.resolveDefaultSource(List.of(), "lobby"));
    }

    @Test
    void centersSwitcherButtonsOnFourthRow() {
        assertArrayEquals(new int[0], PaperExchangeMenu.switcherSlots(0));
        assertArrayEquals(new int[]{40}, PaperExchangeMenu.switcherSlots(1));
        assertArrayEquals(new int[]{39, 41}, PaperExchangeMenu.switcherSlots(2));
        assertArrayEquals(new int[]{38, 40, 42}, PaperExchangeMenu.switcherSlots(3));
        assertArrayEquals(new int[]{37, 39, 41, 43}, PaperExchangeMenu.switcherSlots(4));
        assertArrayEquals(new int[]{38, 39, 40, 41, 42}, PaperExchangeMenu.switcherSlots(5));
    }

    @Test
    void definesFiveOrderedServerSwitcherEntries() {
        List<ExchangeSourceConfig> sources = List.of(SURVIVAL, PARKOUR);
        assertEquals(5, PaperExchangeMenu.SWITCHER_ENTRIES.size());
        assertEquals(
            List.of(38, 39, 40, 41, 42),
            PaperExchangeMenu.SWITCHER_ENTRIES.stream().map(PaperExchangeMenu.SwitcherEntry::slot).toList()
        );
        assertEquals(
            List.of("生存服", "创造服", "跑酷服", "决斗服", "守望荣耀"),
            PaperExchangeMenu.SWITCHER_ENTRIES.stream().map(PaperExchangeMenu.SwitcherEntry::displayName).toList()
        );
        assertEquals(
            List.of(Material.GRASS_BLOCK, Material.QUARTZ_BLOCK, Material.IRON_BOOTS, Material.FISHING_ROD, Material.NETHER_STAR),
            PaperExchangeMenu.SWITCHER_ENTRIES.stream().map(PaperExchangeMenu.SwitcherEntry::icon).toList()
        );
        assertEquals(
            List.of(true, false, true, false, false),
            PaperExchangeMenu.SWITCHER_ENTRIES.stream()
                .map(entry -> PaperExchangeMenu.isOpenSource(sources, entry.serverId()))
                .toList()
        );
    }
}
