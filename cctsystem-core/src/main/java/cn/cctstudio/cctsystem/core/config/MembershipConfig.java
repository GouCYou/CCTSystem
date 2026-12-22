package cn.cctstudio.cctsystem.core.config;

import java.util.List;
import java.util.Locale;
import java.util.Set;

public record MembershipConfig(
    int quoteTtlSeconds,
    int maxPurchaseDays,
    Set<String> purchaseBlockedGroups,
    List<MembershipTierConfig> tiers,
    List<Integer> mentionColorUnlocks
) {
    public MembershipConfig {
        quoteTtlSeconds = quoteTtlSeconds <= 0 ? 60 : quoteTtlSeconds;
        maxPurchaseDays = maxPurchaseDays <= 0 ? 365 : maxPurchaseDays;
        purchaseBlockedGroups = purchaseBlockedGroups == null
            ? Set.of("helper", "mod", "admin", "owner")
            : purchaseBlockedGroups.stream()
                .filter(group -> group != null && !group.isBlank())
                .map(group -> group.trim().toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        mentionColorUnlocks = mentionColorUnlocks == null ? List.of(2, 2, 2, 3) : List.copyOf(mentionColorUnlocks);
        if (mentionColorUnlocks.size() != 4 || mentionColorUnlocks.stream().anyMatch(n -> n < 0 || n > 9)
            || mentionColorUnlocks.stream().mapToInt(Integer::intValue).sum() != 9) {
            throw new IllegalArgumentException("membership.mention-color-unlocks requires four nonnegative counts totaling 9");
        }
        var counts = mentionColorUnlocks;
        tiers = tiers == null ? List.of() : tiers.stream().map(tier -> {
            int index = List.of("vip", "vipp", "mvp", "mvpp").indexOf(tier.luckPermsGroup());
            if (index < 0) return tier;
            int total = counts.stream().limit(index + 1).mapToInt(Integer::intValue).sum();
            var lines = new java.util.ArrayList<>(tier.benefits());
            lines.removeIf(line -> line.matches("(累计解锁 )?[0-9]+ 种艾特配色") || line.equals("{mention-colors}"));
            lines.add(Math.min(index == 0 ? 2 : 1, lines.size()), "累计解锁 " + total + " 种艾特配色");
            if (index == 3 && !lines.contains("可使用聊天颜色代码")) lines.add(Math.min(2, lines.size()), "可使用聊天颜色代码");
            return new MembershipTierConfig(tier.key(), tier.displayName(), tier.priority(), tier.luckPermsGroup(),
                tier.durationDays(), tier.pricePoints(), tier.upgradeCreditRateBps(), tier.displayMaterial(), lines,
                tier.enabled(), tier.bindingRequired(), tier.bindingOffers(), tier.allowTemporary());
        }).toList();
    }

    public MembershipConfig(int ttl, int days, Set<String> blocked, List<MembershipTierConfig> tiers) {
        this(ttl, days, blocked, tiers, null);
    }

    public String mentionRank(int presetIndex) {
        if (presetIndex == 0) return "default";
        int limit = 0;
        for (int i = 0; i < mentionColorUnlocks.size(); i++) {
            limit += mentionColorUnlocks.get(i);
            if (presetIndex <= limit) return List.of("vip", "vipp", "mvp", "mvpp").get(i);
        }
        throw new IllegalArgumentException("Invalid mention palette index " + presetIndex);
    }

    public Set<String> managedGroups() {
        return tiers.stream().map(MembershipTierConfig::luckPermsGroup)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public static MembershipConfig defaults() {
        return new MembershipConfig(60, 365, Set.of("helper", "mod", "admin", "owner"), List.of(
            tier("vip", "VIP", 100, "vip", 100, "GOLD_INGOT"),
            tier("vip_plus", "VIP+", 200, "vipp", 200, "DIAMOND"),
            tier("mvp", "MVP", 300, "mvp", 400, "EMERALD"),
            tier("mvp_plus", "MVP+", 400, "mvpp", 800, "NETHER_STAR")
        ));
    }

    private static MembershipTierConfig tier(
        String key,
        String name,
        int priority,
        String group,
        int price,
        String material
    ) {
        return new MembershipTierConfig(
            key, name, priority, group, 30, price, 10_000, material, List.of(), true
        );
    }
}
