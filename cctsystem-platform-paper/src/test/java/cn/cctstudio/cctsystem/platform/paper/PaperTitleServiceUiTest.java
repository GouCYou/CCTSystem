package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

final class PaperTitleServiceUiTest {
    private record Entry(String key, boolean locked) {}

    @Test
    void computesPaginationFor27SlotLibrary() {
        assertEquals(1, TitleMenuSupport.totalPages(0));
        assertEquals(1, TitleMenuSupport.totalPages(1));
        assertEquals(1, TitleMenuSupport.totalPages(27));
        assertEquals(2, TitleMenuSupport.totalPages(28));
        assertEquals(2, TitleMenuSupport.totalPages(54));
        assertEquals(3, TitleMenuSupport.totalPages(55));

        assertEquals(0, TitleMenuSupport.clampPage(-2, 3));
        assertEquals(1, TitleMenuSupport.clampPage(1, 3));
        assertEquals(2, TitleMenuSupport.clampPage(9, 3));
    }

    @Test
    void resolvesEffectiveSelectionKeyWithDefaultsAndLocks() {
        List<Entry> prefixChoices = List.of(
            new Entry("builtin:auto", false),
            new Entry("builtin:helper", false),
            new Entry("personal:1", false),
            new Entry("personal:locked", true)
        );

        assertEquals("builtin:auto", TitleMenuSupport.effectiveSelectionKey(
            false, null, false, "vip", prefixChoices, Entry::key, Entry::locked
        ));
        assertEquals("builtin:helper", TitleMenuSupport.effectiveSelectionKey(
            false, null, true, "helper", prefixChoices, Entry::key, Entry::locked
        ));
        assertEquals("personal:1", TitleMenuSupport.effectiveSelectionKey(
            false, "personal:1", false, "vip", prefixChoices, Entry::key, Entry::locked
        ));
        assertEquals("builtin:auto", TitleMenuSupport.effectiveSelectionKey(
            false, "personal:locked", false, "vip", prefixChoices, Entry::key, Entry::locked
        ));

        List<Entry> suffixChoices = List.of(
            new Entry("builtin:none", false),
            new Entry("personal:2", false)
        );
        assertEquals("builtin:none", TitleMenuSupport.effectiveSelectionKey(
            true, null, false, "default", suffixChoices, Entry::key, Entry::locked
        ));
        assertEquals("personal:2", TitleMenuSupport.effectiveSelectionKey(
            true, "personal:2", false, "default", suffixChoices, Entry::key, Entry::locked
        ));
    }

    @Test
    void formatsExpiryInBeijingTimeAndHandlesFallbackDisplay() {
        assertEquals("永久", TitleMenuSupport.formatExpiry(null, "永久"));
        assertEquals(
            "2026-12-21 18:30",
            TitleMenuSupport.formatExpiry(Instant.parse("2026-12-21T10:30:00Z"), "永久")
        );
        assertEquals("&7无前缀", TitleMenuSupport.displayOrFallback("&7", "&7无前缀"));
        assertEquals("&b[MVP]", TitleMenuSupport.displayOrFallback(" &b[MVP] ", "&7无前缀"));
    }
}
