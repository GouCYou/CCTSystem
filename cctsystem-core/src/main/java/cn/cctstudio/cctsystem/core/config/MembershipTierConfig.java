package cn.cctstudio.cctsystem.core.config;

import java.util.List;
import java.util.Locale;

public record MembershipTierConfig(
    String key,
    String displayName,
    int priority,
    String luckPermsGroup,
    int durationDays,
    int pricePoints,
    int upgradeCreditRateBps,
    String displayMaterial,
    List<String> benefits,
    boolean enabled,
    Boolean bindingRequired,
    List<BindingOffer> bindingOffers,
    boolean allowTemporary
) {
    public record BindingOffer(boolean enabled, String provider, int offBps, String start, String end) {
        public BindingOffer {
            provider = provider == null ? "any" : provider;
            if (!List.of("qq","discord","any").contains(provider) || offBps < 1 || offBps > 10000
                || !instant(start,java.time.Instant.EPOCH).isBefore(instant(end,java.time.Instant.parse("9999-12-31T00:00:00Z"))))
                throw new IllegalArgumentException("Invalid binding offer");
        }
        private static java.time.Instant instant(String s, java.time.Instant fallback) {
            return s == null || s.isBlank() ? fallback : java.time.OffsetDateTime.parse(s).toInstant();
        }
        public java.time.Instant until(){return instant(end, java.time.Instant.parse("9999-12-31T00:00:00Z"));}
        public boolean applies(boolean qq, boolean discord, java.time.Instant now) {
            return enabled && (qq && !provider.equals("discord") || discord && !provider.equals("qq"))
                && !now.isBefore(instant(start,java.time.Instant.EPOCH)) && now.isBefore(until());
        }
    }
    public MembershipTierConfig(String key,String displayName,int priority,String group,int days,int price,int credit,
        String material,List<String> benefits,boolean enabled) {
        this(key,displayName,priority,group,days,price,credit,material,benefits,enabled,true,List.of(),false);
    }
    public MembershipTierConfig {
        key = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        displayName = displayName == null ? "" : displayName.trim();
        luckPermsGroup = luckPermsGroup == null ? "" : luckPermsGroup.trim().toLowerCase(Locale.ROOT);
        durationDays = durationDays <= 0 ? 30 : durationDays;
        upgradeCreditRateBps = upgradeCreditRateBps < 0 ? 0 : upgradeCreditRateBps;
        displayMaterial = displayMaterial == null || displayMaterial.isBlank()
            ? "GOLD_INGOT"
            : displayMaterial.trim().toUpperCase(Locale.ROOT);
        bindingRequired = bindingRequired == null || bindingRequired;
        bindingOffers = bindingOffers == null ? List.of() : List.copyOf(bindingOffers);
        benefits = benefits == null ? List.of() : List.copyOf(benefits);
    }
}
