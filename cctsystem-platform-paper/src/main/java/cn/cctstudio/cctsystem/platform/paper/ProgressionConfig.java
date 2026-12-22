package cn.cctstudio.cctsystem.platform.paper;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * 版本化 progression.yml 读取与哈希校验对象。
 */
final class ProgressionConfig {
    final String ruleVersion;
    final String configHash;
    final boolean shadowMode;
    final int lateEventMaxHours;

    final boolean personalEnabled;
    final boolean activityPointsEnabled;
    final int activityPointsDays;
    final int activityPointsWeek3;
    final int activityPointsWeek5;

    final int onlineFirstTierMinutes;
    final int onlineFirstTierXp;
    final int onlineSecondTierMinutes;
    final int onlineSecondTierXp;
    final int dailyOnlineCap;
    final int milestone15mXp;
    final int milestone30mXp;
    final int xpPerUnit;
    final int dailyUnitCap;
    final int dailyTotalCap;
    final int weeklyDay3BonusXp;
    final int weeklyDay5BonusXp;

    final boolean guildEnabled;
    final boolean legacyGuildTasksEnabled;
    final int weeklyJoinCooldownHours;
    final int projectSwitchWindowHours;
    final String weeklyThemeSku;
    final int weeklyThemeMinLevel;
    final int weeklyThemeCost;
    final int weeklyThemeDays;
    final int weeklyThemeRenewWindowHours;

    final boolean onlineSourceEnabled;
    final int sampleSeconds;
    final int activeActionWindowSeconds;
    final int movementWindowSeconds;
    final int minMovementSamples;
    final int minDistinctBlocks;

    final boolean survivalSourceEnabled;
    final boolean eliteKillsEnabled;
    final boolean eliteQuestsEnabled;
    final boolean eliteDungeonsEnabled;
    final double eliteMinDamageShare;
    final double eliteMaxDistance;
    final int eliteRecentCombatSeconds;
    final double dungeonMinPresenceRatio;
    final int dungeonMinActions;
    final int dungeonDailyTemplateCap;
    final Set<String> eliteQuestWhitelist;
    final boolean fishingEnabled;
    final boolean oreBranchEnabled;
    final boolean cropBranchEnabled;
    final boolean survivalBuildEnabled;
    final int dailyQuestUnitCap;
    final int dailyGatherUnitCap;

    final boolean parkourSourceEnabled;
    final double parkourPbMinImprovement;

    final boolean creativeSourceEnabled;
    final int buildRetentionDelayMinutes;
    final int buildCoordsPerUnit;
    final int buildEditSessionMinutes;
    final int buildEditMinDistinctMinutes;
    final int buildEditMinRetainedChanges;
    final int buildBulkEditMaxCredit;

    final boolean duelsSourceEnabled;
    final int duelMinDurationSeconds;
    final int duelMaxMatchesPerOpponentDaily;

    final boolean migrationEnabled;
    final String migrationFixedPrefix;

    final boolean storeDeliveryEnabled;
    final int gadgetsVerifyDelayTicks;
    final int gadgetsVerifyMaxAttempts;

    private ProgressionConfig(YamlConfiguration cfg, String hash) {
        this.configHash = hash;
        this.ruleVersion = cfg.getString("rule-version", "2026-12-v1");
        this.shadowMode = cfg.getBoolean("shadow-mode", false);
        this.lateEventMaxHours = Math.max(1, cfg.getInt("late-event-max-hours", 24));

        this.personalEnabled = cfg.getBoolean("personal.enabled", true);
        this.activityPointsEnabled = cfg.contains("personal.weekly-temporary-points-enabled")
            ? cfg.getBoolean("personal.weekly-temporary-points-enabled", false)
            : cfg.getBoolean("personal.activity-points-enabled", false);
        this.activityPointsDays = Math.max(1, cfg.contains("personal.weekly-temporary-points-days")
            ? cfg.getInt("personal.weekly-temporary-points-days", 28)
            : cfg.getInt("personal.activity-points-days", 28));
        this.activityPointsWeek3 = Math.max(0, cfg.contains("personal.weekly-temporary-points-week-3")
            ? cfg.getInt("personal.weekly-temporary-points-week-3", 10)
            : cfg.getInt("personal.activity-points-week-3", 10));
        this.activityPointsWeek5 = Math.max(0, cfg.contains("personal.weekly-temporary-points-week-5")
            ? cfg.getInt("personal.weekly-temporary-points-week-5", 15)
            : cfg.getInt("personal.activity-points-week-5", 15));

        this.onlineFirstTierMinutes = Math.max(0, cfg.getInt("personal.online.first-tier-minutes", 120));
        this.onlineFirstTierXp = Math.max(0, cfg.getInt("personal.online.first-tier-xp-per-minute", 40));
        this.onlineSecondTierMinutes = Math.max(0, cfg.getInt("personal.online.second-tier-minutes", 120));
        this.onlineSecondTierXp = Math.max(0, cfg.getInt("personal.online.second-tier-xp-per-minute", 10));
        this.dailyOnlineCap = Math.max(0, cfg.getInt("personal.online.daily-online-cap", 6000));
        this.milestone15mXp = Math.max(0, cfg.getInt("personal.online.milestone-15m-xp", 2000));
        this.milestone30mXp = Math.max(0, cfg.getInt("personal.online.milestone-30m-xp", 3000));

        this.xpPerUnit = Math.max(0, cfg.getInt("personal.units.xp-per-unit", 1000));
        this.dailyUnitCap = Math.max(0, cfg.getInt("personal.units.daily-unit-cap", 10));
        this.dailyTotalCap = Math.max(0, cfg.getInt("personal.units.daily-total-cap", 21000));
        this.weeklyDay3BonusXp = Math.max(0, cfg.getInt("personal.weekly.day-3-bonus-xp", 6000));
        this.weeklyDay5BonusXp = Math.max(0, cfg.getInt("personal.weekly.day-5-bonus-xp", 11000));

        this.guildEnabled = cfg.getBoolean("guild.enabled", true);
        this.legacyGuildTasksEnabled = cfg.getBoolean("guild.legacy-tasks-enabled", false);
        this.weeklyJoinCooldownHours = Math.max(0, cfg.getInt("guild.weekly-join-cooldown-hours", 24));
        this.projectSwitchWindowHours = Math.max(1, cfg.getInt("guild.project-switch-window-hours", 24));
        this.weeklyThemeSku = cfg.getString("guild.weekly-theme-sku", "weekly_theme");
        this.weeklyThemeMinLevel = Math.max(1, cfg.getInt("guild.weekly-theme-min-level", 5));
        this.weeklyThemeCost = Math.max(0, cfg.getInt("guild.weekly-theme-cost", 50));
        this.weeklyThemeDays = Math.max(1, cfg.getInt("guild.weekly-theme-days", 7));
        this.weeklyThemeRenewWindowHours = Math.max(1, cfg.getInt("guild.weekly-theme-renew-window-hours", 24));

        this.onlineSourceEnabled = cfg.getBoolean("sources.online.enabled", true);
        this.sampleSeconds = Math.max(5, cfg.getInt("sources.online.sample-seconds", 10));
        this.activeActionWindowSeconds = Math.max(10, cfg.getInt("sources.online.active-action-window-seconds", 90));
        this.movementWindowSeconds = Math.max(20, cfg.getInt("sources.online.movement-window-seconds", 60));
        this.minMovementSamples = Math.max(1, cfg.getInt("sources.online.min-movement-samples", 3));
        this.minDistinctBlocks = Math.max(1, cfg.getInt("sources.online.min-distinct-blocks", 3));

        this.survivalSourceEnabled = cfg.getBoolean("sources.survival.enabled", true);
        this.eliteKillsEnabled = cfg.getBoolean("sources.survival.elitemobs-kills", true);
        this.eliteQuestsEnabled = cfg.getBoolean("sources.survival.elitemobs-quests", true);
        this.eliteDungeonsEnabled = cfg.getBoolean("sources.survival.elitemobs-dungeons", true);
        this.eliteMinDamageShare = cfg.getDouble("sources.survival.elite-min-damage-share", 0.05);
        this.eliteMaxDistance = cfg.getDouble("sources.survival.elite-max-distance", 64.0);
        this.eliteRecentCombatSeconds = Math.max(5, cfg.getInt("sources.survival.elite-recent-combat-seconds", 60));
        this.dungeonMinPresenceRatio = cfg.getDouble("sources.survival.dungeon-min-presence-ratio", 0.60);
        this.dungeonMinActions = Math.max(1, cfg.getInt("sources.survival.dungeon-min-actions", 2));
        this.dungeonDailyTemplateCap = Math.max(1, cfg.getInt("sources.survival.dungeon-daily-template-cap", 2));
        this.eliteQuestWhitelist = cfg.getStringList("sources.survival.elite-quest-whitelist").stream()
            .map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        this.fishingEnabled = cfg.getBoolean("sources.survival.fishing", true);
        this.oreBranchEnabled = cfg.getBoolean("sources.survival.ore-branch", false);
        this.cropBranchEnabled = cfg.getBoolean("sources.survival.crop-branch", true);
        this.survivalBuildEnabled = cfg.getBoolean("sources.survival.manual-build", true);
        this.dailyQuestUnitCap = Math.max(1, cfg.getInt("sources.survival.daily-quest-unit-cap", 3));
        this.dailyGatherUnitCap = Math.max(1, cfg.getInt("sources.survival.daily-gather-unit-cap", 4));

        this.parkourSourceEnabled = cfg.getBoolean("sources.parkour.enabled", true);
        this.parkourPbMinImprovement = cfg.getDouble("sources.parkour.pb-min-improvement-ratio", 0.02);

        this.creativeSourceEnabled = cfg.getBoolean("sources.creative.enabled", true);
        this.buildRetentionDelayMinutes = Math.max(1, cfg.getInt("sources.creative.retention-delay-minutes", 10));
        this.buildCoordsPerUnit = Math.max(1, cfg.getInt("sources.creative.coords-per-unit", 60));
        this.buildEditSessionMinutes = Math.max(1, cfg.getInt("sources.creative.edit-session-minutes", 10));
        this.buildEditMinDistinctMinutes = Math.max(1, cfg.getInt("sources.creative.edit-session-min-distinct-minutes", 5));
        this.buildEditMinRetainedChanges = Math.max(1, cfg.getInt("sources.creative.edit-session-min-retained-changes", 15));
        this.buildBulkEditMaxCredit = Math.max(1, cfg.getInt("sources.creative.bulk-edit-max-credit", 15));

        this.duelsSourceEnabled = cfg.getBoolean("sources.duels.enabled", true);
        this.duelMinDurationSeconds = Math.max(1, cfg.getInt("sources.duels.min-duration-seconds", 45));
        this.duelMaxMatchesPerOpponentDaily = Math.max(1, cfg.getInt("sources.duels.max-matches-per-opponent-daily", 4));

        this.migrationEnabled = cfg.getBoolean("migration.enabled", true);
        this.migrationFixedPrefix = cfg.getString("migration.fixed-claim-prefix", "legacy-v1");

        this.storeDeliveryEnabled = cfg.getBoolean("store.delivery-enabled", true);
        this.gadgetsVerifyDelayTicks = Math.max(5, cfg.getInt("store.gadgets-verify-delay-ticks", 20));
        this.gadgetsVerifyMaxAttempts = Math.max(1, cfg.getInt("store.gadgets-verify-max-attempts", 5));
    }

    static ProgressionConfig load(File file) {
        YamlConfiguration cfg = new YamlConfiguration();
        String raw = "";
        if (file != null && file.exists()) {
            try {
                raw = Files.readString(file.toPath(), StandardCharsets.UTF_8);
                cfg.loadFromString(raw);
            } catch (Exception ex) {
                throw new IllegalArgumentException("无法读取 progression.yml: " + ex.getMessage(), ex);
            }
        }
        return new ProgressionConfig(cfg, sha256(raw));
    }

    static ProgressionConfig fromYaml(YamlConfiguration cfg) {
        return new ProgressionConfig(cfg, sha256(cfg.saveToString()));
    }

    static ProgressionConfig defaults() {
        return new ProgressionConfig(new YamlConfiguration(), sha256("defaults"));
    }

    static ProgressionConfig liveDefaults() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("shadow-mode", false);
        return fromYaml(cfg);
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
