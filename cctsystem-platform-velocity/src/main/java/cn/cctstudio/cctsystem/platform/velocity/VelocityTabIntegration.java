package cn.cctstudio.cctsystem.platform.velocity;

import cn.cctstudio.cctsystem.core.logging.CctLogger;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;

/** Optional Velocity TAB 6 adapter. Keeps anonymous profile, global tab list, and sorting in sync. */
final class VelocityTabIntegration {
    private final Object plugin;
    private final ProxyServer proxy;
    private final CctLogger logger;
    private final Object api;
    private final Object tabList;
    private final Object nameTags;
    private final Method getPlayer;
    private final Method isLoaded;
    private final Method setExpectedProfileName;
    private final Method getExpectedProfileName;
    private final Method tabSetPrefix;
    private final Method tabSetName;
    private final Method tabSetSuffix;
    private final Method tabOriginalPrefix;
    private final Method tabOriginalSuffix;
    private final Method tagSetPrefix;
    private final Method tagSetSuffix;
    private final Method tagOriginalPrefix;
    private final Method tagOriginalSuffix;
    private static final String SORT_NAME = "%cctsystem_public_sort_name%";
    private static final String SORT_RANK = "%cctsystem_public_sort_rank%";
    private static final List<String> RANKS = List.of("default", "vip", "vipp", "mvp", "mvpp",
        "helper", "mod", "admin", "owner");
    private final Map<UUID, Integer> weights = new ConcurrentHashMap<>();
    private final Map<UUID, String> publicNames = new ConcurrentHashMap<>();
    private final Method placeholderManager;
    private final Method registerPlayerPlaceholder;
    private final Method tabUuid;
    private final Method tabGroup;
    private Object registeredManager;
    private volatile boolean failureLogged;

    VelocityTabIntegration(Object plugin, ProxyServer proxy, CctLogger logger) {
        this.plugin = plugin;
        this.proxy = proxy;
        this.logger = logger;
        Object foundApi = null;
        Object foundTabList = null;
        Object foundNameTags = null;
        Method foundGetPlayer = null;
        Method foundIsLoaded = null;
        Method foundExpectedName = null;
        Method foundGetExpectedName = null;
        Method foundTabSetPrefix = null;
        Method foundTabSetName = null;
        Method foundTabSetSuffix = null;
        Method foundTabOriginalPrefix = null;
        Method foundTabOriginalSuffix = null;
        Method foundTagSetPrefix = null;
        Method foundTagSetSuffix = null;
        Method foundTagOriginalPrefix = null;
        Method foundTagOriginalSuffix = null;
        Method foundPlaceholderManager = null;
        Method foundRegisterPlayerPlaceholder = null;
        Method foundTabUuid = null;
        Method foundTabGroup = null;
        if (proxy.getPluginManager().isLoaded("tab")) {
            try {
                Class<?> apiType = Class.forName("me.neznamy.tab.api.TabAPI");
                Class<?> playerType = Class.forName("me.neznamy.tab.api.TabPlayer");
                Class<?> tabListType = Class.forName("me.neznamy.tab.api.tablist.TabListFormatManager");
                Class<?> nameTagType = Class.forName("me.neznamy.tab.api.nametag.NameTagManager");
                Class<?> placeholders = Class.forName("me.neznamy.tab.api.placeholder.PlaceholderManager");
                foundApi = apiType.getMethod("getInstance").invoke(null);
                foundGetPlayer = apiType.getMethod("getPlayer", UUID.class);
                foundTabList = apiType.getMethod("getTabListFormatManager").invoke(foundApi);
                foundNameTags = apiType.getMethod("getNameTagManager").invoke(foundApi);
                foundIsLoaded = playerType.getMethod("isLoaded");
                foundExpectedName = playerType.getMethod("setExpectedProfileName", String.class);
                foundGetExpectedName = playerType.getMethod("getExpectedProfileName");
                foundTabSetPrefix = tabListType.getMethod("setPrefix", playerType, String.class);
                foundTabSetName = tabListType.getMethod("setName", playerType, String.class);
                foundTabSetSuffix = tabListType.getMethod("setSuffix", playerType, String.class);
                foundTabOriginalPrefix = tabListType.getMethod("getOriginalRawPrefix", playerType);
                foundTabOriginalSuffix = tabListType.getMethod("getOriginalRawSuffix", playerType);
                foundTagSetPrefix = nameTagType.getMethod("setPrefix", playerType, String.class);
                foundTagSetSuffix = nameTagType.getMethod("setSuffix", playerType, String.class);
                foundTagOriginalPrefix = nameTagType.getMethod("getOriginalRawPrefix", playerType);
                foundTagOriginalSuffix = nameTagType.getMethod("getOriginalRawSuffix", playerType);
                foundPlaceholderManager = apiType.getMethod("getPlaceholderManager");
                foundRegisterPlayerPlaceholder = placeholders.getMethod(
                    "registerPlayerPlaceholder", String.class, int.class, Function.class
                );
                foundTabUuid = playerType.getMethod("getUniqueId");
                foundTabGroup = playerType.getMethod("getGroup");
            } catch (ReflectiveOperationException | LinkageError exception) {
                logger.warn("Velocity TAB was found but its API is incompatible", exception);
                foundApi = null;
            }
        }
        this.api = foundApi;
        this.tabList = foundTabList;
        this.nameTags = foundNameTags;
        this.getPlayer = foundGetPlayer;
        this.isLoaded = foundIsLoaded;
        this.setExpectedProfileName = foundExpectedName;
        this.getExpectedProfileName = foundGetExpectedName;
        this.tabSetPrefix = foundTabSetPrefix;
        this.tabSetName = foundTabSetName;
        this.tabSetSuffix = foundTabSetSuffix;
        this.tabOriginalPrefix = foundTabOriginalPrefix;
        this.tabOriginalSuffix = foundTabOriginalSuffix;
        this.tagSetPrefix = foundTagSetPrefix;
        this.tagSetSuffix = foundTagSetSuffix;
        this.tagOriginalPrefix = foundTagOriginalPrefix;
        this.tagOriginalSuffix = foundTagOriginalSuffix;
        this.placeholderManager = foundPlaceholderManager;
        this.registerPlayerPlaceholder = foundRegisterPlayerPlaceholder;
        this.tabUuid = foundTabUuid;
        this.tabGroup = foundTabGroup;
    }

    void apply(UUID playerUuid, String nickname, String rankPrefix, String rankSuffix) {
        publicNames.put(playerUuid, nickname);
        applyWithRetry(playerUuid, nickname, rankPrefix, rankSuffix, 0);
    }

    private void applyWithRetry(
        UUID playerUuid,
        String nickname,
        String rankPrefix,
        String rankSuffix,
        int attempt
    ) {
        if (api == null || !nickname.equals(publicNames.get(playerUuid))) return;
        try {
            Object tabPlayer = getPlayer.invoke(api, playerUuid);
            if (tabPlayer == null || !Boolean.TRUE.equals(isLoaded.invoke(tabPlayer))) {
                if (attempt < 10 && proxy.getPlayer(playerUuid).isPresent()) {
                    proxy.getScheduler()
                        .buildTask(plugin, () -> applyWithRetry(playerUuid, nickname, rankPrefix, rankSuffix, attempt + 1))
                        .delay(500, TimeUnit.MILLISECONDS)
                        .schedule();
                }
                return;
            }
            setExpectedProfileName.invoke(tabPlayer, nickname);
            if (tabList != null) {
                String tabPrefix = replaceAffix(value(tabOriginalPrefix.invoke(tabList, tabPlayer)), rankPrefix, true);
                String tabSuffix = replaceAffix(value(tabOriginalSuffix.invoke(tabList, tabPlayer)), rankSuffix, false);
                tabSetPrefix.invoke(tabList, tabPlayer, tabPrefix);
                tabSetName.invoke(tabList, tabPlayer, nickname);
                tabSetSuffix.invoke(tabList, tabPlayer, tabSuffix);
            }
            if (nameTags != null) {
                String tagPrefix = replaceAffix(value(tagOriginalPrefix.invoke(nameTags, tabPlayer)), rankPrefix, true);
                String tagSuffix = replaceAffix(value(tagOriginalSuffix.invoke(nameTags, tabPlayer)), rankSuffix, false);
                tagSetPrefix.invoke(nameTags, tabPlayer, tagPrefix);
                tagSetSuffix.invoke(nameTags, tabPlayer, tagSuffix);
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            logOnce("Unable to synchronize nickname with Velocity TAB", exception);
        }
    }

    void restore(Player player) {
        publicNames.put(player.getUniqueId(), player.getUsername());
        if (api == null) return;
        try {
            Object tabPlayer = getPlayer.invoke(api, player.getUniqueId());
            if (tabPlayer == null || !Boolean.TRUE.equals(isLoaded.invoke(tabPlayer))) return;
            setExpectedProfileName.invoke(tabPlayer, player.getUsername());
            if (tabList != null) {
                tabSetPrefix.invoke(tabList, tabPlayer, (Object) null);
                tabSetName.invoke(tabList, tabPlayer, (Object) null);
                tabSetSuffix.invoke(tabList, tabPlayer, (Object) null);
            }
            if (nameTags != null) {
                tagSetPrefix.invoke(nameTags, tabPlayer, (Object) null);
                tagSetSuffix.invoke(nameTags, tabPlayer, (Object) null);
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            logOnce("Unable to restore Velocity TAB identity", exception);
        }
    }

    synchronized void registerSorting() {
        if (api == null) return;
        try {
            Object manager = placeholderManager.invoke(api);
            if (manager == null || manager == registeredManager) return;
            Function<Object, String> name = player -> {
                try {
                    String nameOverride = publicNames.get((UUID) tabUuid.invoke(player));
                    return nameOverride == null ? value(getExpectedProfileName.invoke(player)) : nameOverride;
                } catch (ReflectiveOperationException exception) {
                    return "";
                }
            };
            Function<Object, String> rank = player -> {
                try {
                    Integer weight = weights.get((UUID) tabUuid.invoke(player));
                    return weight == null ? value(tabGroup.invoke(player)) : sortRank(weight);
                } catch (ReflectiveOperationException exception) {
                    return "default";
                }
            };
            registerPlayerPlaceholder.invoke(manager, SORT_NAME, 250, name);
            registerPlayerPlaceholder.invoke(manager, SORT_RANK, 250, rank);
            registeredManager = manager;
        } catch (java.lang.reflect.InvocationTargetException exception) {
            // TAB recreates its managers during reload; the next scheduled check retries.
            if (!(exception.getCause() instanceof IllegalStateException)) {
                logOnce("Unable to register TAB sorting placeholders", exception);
            }
        } catch (ReflectiveOperationException | RuntimeException exception) {
            logOnce("Unable to register TAB sorting placeholders", exception);
        }
    }

    void forceSort(UUID playerUuid, int titleWeight) {
        weights.put(playerUuid, titleWeight);
    }

    void forget(UUID playerUuid) {
        weights.remove(playerUuid);
        publicNames.remove(playerUuid);
    }

    static String sortRank(int titleWeight) {
        return RANKS.get(Math.max(0, Math.min(RANKS.size() - 1, titleWeight)));
    }

    static String replaceAffix(String template, String replacement, boolean prefix) {
        String value = template == null ? "" : template.replace("%cctsystem_tab_prefix%", "%cctsystem_prefix%");
        String affix = replacement == null ? "" : replacement.strip();
        String inserted = prefix || !hasVisibleText(affix) ? affix : " " + affix;
        String replaced = value
            .replace("%vault_prefix%", inserted)
            .replace("%vault-prefix%", inserted)
            .replace("%luckperms_prefix%", inserted)
            .replace("%cctsystem_prefix%", inserted)
            .replace("%vault_suffix%", inserted)
            .replace("%vault-suffix%", inserted)
            .replace("%luckperms_suffix%", inserted)
            .replace("%cctsystem_suffix%", inserted);
        if (replaced.equals(value)
            && !value.contains("%vault_prefix%")
            && !value.contains("%vault-prefix%")
            && !value.contains("%luckperms_prefix%")
            && !value.contains("%cctsystem_prefix%")
            && !value.contains("%vault_suffix%")
            && !value.contains("%vault-suffix%")
            && !value.contains("%luckperms_suffix%")
            && !value.contains("%cctsystem_suffix%")) {
            replaced = prefix ? affix : inserted + value;
        }
        String result = replaced.replaceAll("](?=(?:&[0-9A-FK-ORX])*\\[)", "] ")
            .replaceAll("[ \\t]{2,}", " ")
            .stripTrailing();
        return prefix && hasVisibleText(affix) ? result + " " : result;
    }

    private static boolean hasVisibleText(String value) {
        return !value.replaceAll("(?i)&[0-9A-FK-ORX]", "").isBlank();
    }

    private static String value(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private void logOnce(String message, Exception exception) {
        if (failureLogged) return;
        failureLogged = true;
        logger.warn(message, exception);
    }
}
