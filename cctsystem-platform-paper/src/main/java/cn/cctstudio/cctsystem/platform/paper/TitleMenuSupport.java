package cn.cctstudio.cctsystem.platform.paper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/** Pure UI helpers for the title hub and prefix/suffix library menus. */
final class TitleMenuSupport {
    static final int LIBRARY_PAGE_SIZE = 27;
    private static final DateTimeFormatter EXPIRY_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        .withZone(ZoneId.of("Asia/Shanghai"));

    private TitleMenuSupport() { }

    static int totalPages(int count) {
        return Math.max(1, (Math.max(0, count) + LIBRARY_PAGE_SIZE - 1) / LIBRARY_PAGE_SIZE);
    }

    static int clampPage(int requestedPage, int totalPages) {
        return Math.clamp(requestedPage, 0, Math.max(0, totalPages - 1));
    }

    static String formatExpiry(Instant expiresAt, String permanentLabel) {
        return expiresAt == null ? permanentLabel : EXPIRY_FORMAT.format(expiresAt);
    }

    static String displayOrFallback(String legacy, String fallback) {
        String plain = legacy == null ? "" : legacy.replaceAll("(?i)&[0-9A-FK-ORX]", "")
            .replace("[", "").replace("]", "").strip();
        return plain.isBlank() ? fallback : legacy.strip();
    }

    static <T> String effectiveSelectionKey(
        boolean suffix,
        String savedSelection,
        boolean staff,
        String normalizedPrimaryGroup,
        List<T> choices,
        Function<T, String> keyOf,
        Predicate<T> lockedCheck
    ) {
        if (savedSelection != null && !savedSelection.isBlank()) {
            for (T choice : choices) {
                String key = keyOf.apply(choice);
                if (savedSelection.equals(key) && !lockedCheck.test(choice)) {
                    return key;
                }
            }
        }
        if (suffix) {
            return "builtin:none";
        }
        return staff ? "builtin:" + normalizedPrimaryGroup : "builtin:auto";
    }
}
