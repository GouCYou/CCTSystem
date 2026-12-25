package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.core.concurrent.PlatformTaskExecutor;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Lobby2 专属 GadgetsMenu 5.34.2 原生 API 适配器（反射隔离、逐玩家串行、发放前后快照核验）。
 * <p>不在大厅以外调用，不拼接命令字符串，不直接写 gadgetsmenu_* 表。
 * 任何超时、掉线、部分到账或并发异常均返回 REVIEW，禁止自动重发。
 */
final class GadgetsMenuBridge {
    static final String STORE_DETAILS = "装扮商店";
    static final String DEFAULT_BOX_TYPE = "NORMAL_MYSTERY_BOX_5";

    interface Operations {
        boolean isPluginReady();
        boolean isPlayerReady(UUID playerUuid);
        Integer getMysteryDust(UUID playerUuid);
        boolean addMysteryDust(UUID playerUuid, int amount);
        Integer getGiftPacks(UUID playerUuid);
        boolean addGiftPacks(UUID playerUuid, int amount);
        default boolean removeGiftPacks(UUID playerUuid, int amount) { return false; }
        default boolean addGiftSent(UUID playerUuid, int amount) { return false; }
        default boolean addGiftReceived(UUID playerUuid, int amount) { return false; }
        default String sendGiftGuiTitle() { return null; }
        List<BoxSnapshot> getMysteryBoxes(UUID playerUuid);
        boolean giveMysteryBoxes(UUID playerUuid, String boxType, Long expiryDate, boolean requirePerm, String details, int amount);
    }

    enum ConsumeResult { OK, NOT_READY, INSUFFICIENT, FAILED }

    record BoxSnapshot(String id, String type, Long expiryDate, int lootCount) {}

    private final PaperBootstrap plugin;
    private final PlatformTaskExecutor tasks;
    private final Operations ops;
    private final Map<UUID, CompletableFuture<Void>> serialQueues = new ConcurrentHashMap<>();
    volatile int verifyDelayTicks = 20;
    volatile int verifyMaxAttempts = 5;

    GadgetsMenuBridge(PaperBootstrap plugin, PlatformTaskExecutor tasks) {
        this(plugin, tasks, new ReflectiveOperations(plugin));
    }

    GadgetsMenuBridge(PaperBootstrap plugin, PlatformTaskExecutor tasks, Operations ops) {
        this.plugin = plugin;
        this.tasks = tasks;
        this.ops = ops;
    }

    boolean isAvailable() {
        return ops.isPluginReady();
    }

    /**
     * 与 PaperRewardsMenu 等入口共享的逐玩家串行锁，避免同时加尘/发箱干扰前后快照核验。
     */
    <T> CompletionStage<T> runSerially(UUID playerUuid, java.util.function.Supplier<CompletionStage<T>> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        serialQueues.compute(playerUuid, (id, tail) -> {
            CompletableFuture<Void> prev = tail == null ? CompletableFuture.completedFuture(null) : tail;
            return prev.thenCompose(ignored -> {
                try {
                    return work.get().whenComplete((val, err) -> {
                        if (err != null) result.completeExceptionally(err);
                        else result.complete(val);
                    }).thenAccept(ignored2 -> {});
                } catch (Throwable ex) {
                    result.completeExceptionally(ex);
                    return CompletableFuture.<Void>completedFuture(null);
                }
            }).exceptionally(ignored -> null);
        });
        return result;
    }

    CompletionStage<PlayerMailbox.Status> deliver(UUID playerUuid, PlayerMailbox.Reward reward) {
        return runSerially(playerUuid, () -> switch (reward.type()) {
            case MYSTERY_DUST -> deliverDust(playerUuid, reward.amount());
            case MYSTERY_BOX -> deliverBoxes(playerUuid, reward.amount(), reward.meta());
            case MYSTERY_GIFT -> deliverGifts(playerUuid, reward.amount());
            case GIFTED_BOX_PACK -> deliverGiftedPack(playerUuid, reward.amount(), reward.meta());
            default -> CompletableFuture.completedFuture(PlayerMailbox.Status.REVIEW);
        });
    }

    String sendGiftGuiTitle() {
        return ops.sendGiftGuiTitle();
    }

    Integer readGiftPacksSync(UUID playerUuid) {
        if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) return null;
        return ops.getGiftPacks(playerUuid);
    }

    CompletionStage<ConsumeResult> consumeGiftPack(UUID senderUuid) {
        return runSerially(senderUuid, () -> tasks.callMain(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(senderUuid)) return ConsumeResult.NOT_READY;
            Integer before = ops.getGiftPacks(senderUuid);
            if (before == null) return ConsumeResult.NOT_READY;
            if (before < 1) return ConsumeResult.INSUFFICIENT;
            if (!ops.removeGiftPacks(senderUuid, 1)) return ConsumeResult.FAILED;
            Integer after = ops.getGiftPacks(senderUuid);
            if (after == null || before - after != 1) return ConsumeResult.FAILED;
            ops.addGiftSent(senderUuid, 1);
            return ConsumeResult.OK;
        }));
    }

    CompletionStage<Boolean> refundGiftPack(UUID senderUuid) {
        return runSerially(senderUuid, () -> tasks.callMain(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(senderUuid)) return false;
            return ops.addGiftPacks(senderUuid, 1);
        }));
    }

    private CompletionStage<PlayerMailbox.Status> deliverDust(UUID playerUuid, int amount) {
        return tasks.callMain(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) return null;
            Integer before = ops.getMysteryDust(playerUuid);
            if (before == null) return null;
            boolean ok = ops.addMysteryDust(playerUuid, amount);
            return ok ? new DustCheck(before, amount) : new DustCheck(-1, amount);
        }).thenCompose(check -> {
            if (check == null) return CompletableFuture.completedFuture(PlayerMailbox.Status.PENDING);
            if (check.before() < 0) return CompletableFuture.completedFuture(PlayerMailbox.Status.REVIEW);
            return verifyDust(playerUuid, check.before(), check.amount(), 1);
        });
    }

    private record DustCheck(int before, int amount) {}

    private CompletionStage<PlayerMailbox.Status> verifyDust(UUID playerUuid, int before, int amount, int attempt) {
        CompletableFuture<PlayerMailbox.Status> future = new CompletableFuture<>();
        scheduleCheck(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) {
                // 发放调用后玩家掉线或数据不可读，必须转 REVIEW 人工核对，禁止退回 PENDING 重发
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            Integer current = ops.getMysteryDust(playerUuid);
            if (current != null && current - before == amount) {
                future.complete(PlayerMailbox.Status.DELIVERED);
                return;
            }
            if (attempt >= verifyMaxAttempts) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            verifyDust(playerUuid, before, amount, attempt + 1).whenComplete((st, err) -> {
                if (err != null) future.complete(PlayerMailbox.Status.REVIEW);
                else future.complete(st);
            });
        });
        return future;
    }

    private CompletionStage<PlayerMailbox.Status> deliverGifts(UUID playerUuid, int amount) {
        return tasks.callMain(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) return null;
            Integer before = ops.getGiftPacks(playerUuid);
            if (before == null) return null;
            boolean ok = ops.addGiftPacks(playerUuid, amount);
            return ok ? new GiftCheck(before, amount) : new GiftCheck(-1, amount);
        }).thenCompose(check -> {
            if (check == null) return CompletableFuture.completedFuture(PlayerMailbox.Status.PENDING);
            if (check.before() < 0) return CompletableFuture.completedFuture(PlayerMailbox.Status.REVIEW);
            return verifyGifts(playerUuid, check.before(), check.amount(), 1);
        });
    }

    private record GiftCheck(int before, int amount) {}

    private CompletionStage<PlayerMailbox.Status> verifyGifts(UUID playerUuid, int before, int amount, int attempt) {
        CompletableFuture<PlayerMailbox.Status> future = new CompletableFuture<>();
        scheduleCheck(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            Integer current = ops.getGiftPacks(playerUuid);
            if (current != null && current - before == amount) {
                future.complete(PlayerMailbox.Status.DELIVERED);
                return;
            }
            if (attempt >= verifyMaxAttempts) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            verifyGifts(playerUuid, before, amount, attempt + 1).whenComplete((st, err) -> {
                if (err != null) future.complete(PlayerMailbox.Status.REVIEW);
                else future.complete(st);
            });
        });
        return future;
    }

    private CompletionStage<PlayerMailbox.Status> deliverGiftedPack(UUID playerUuid, int packs, String senderName) {
        int totalBoxes = packs * 5;
        String safeSender = (senderName == null || senderName.isBlank()) ? "好友" : senderName.strip();
        String details = "来自 " + safeSender + " 的礼物";
        return tasks.callMain(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) return null;
            List<BoxSnapshot> before = ops.getMysteryBoxes(playerUuid);
            if (before == null) return null;
            boolean ok = true;
            for (int i = 0; i < totalBoxes; i++) {
                int star = ThreadLocalRandom.current().nextInt(1, 6);
                String boxType = "GIFTED_MYSTERY_BOX_" + star;
                if (!ops.giveMysteryBoxes(playerUuid, boxType, null, false, details, 1)) {
                    ok = false;
                    break;
                }
            }
            if (ok) ops.addGiftReceived(playerUuid, packs);
            return ok ? new GiftedPackCheck(before, totalBoxes) : new GiftedPackCheck(null, totalBoxes);
        }).thenCompose(check -> {
            if (check == null) return CompletableFuture.completedFuture(PlayerMailbox.Status.PENDING);
            if (check.before() == null) return CompletableFuture.completedFuture(PlayerMailbox.Status.REVIEW);
            return verifyGiftedPack(playerUuid, check.before(), check.expectedBoxes(), 1);
        });
    }

    private record GiftedPackCheck(List<BoxSnapshot> before, int expectedBoxes) {}

    private CompletionStage<PlayerMailbox.Status> verifyGiftedPack(
        UUID playerUuid, List<BoxSnapshot> before, int expectedBoxes, int attempt
    ) {
        CompletableFuture<PlayerMailbox.Status> future = new CompletableFuture<>();
        scheduleCheck(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            List<BoxSnapshot> after = ops.getMysteryBoxes(playerUuid);
            if (after != null && matchesNewGiftedBoxes(before, after, expectedBoxes)) {
                future.complete(PlayerMailbox.Status.DELIVERED);
                return;
            }
            if (attempt >= verifyMaxAttempts) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            verifyGiftedPack(playerUuid, before, expectedBoxes, attempt + 1).whenComplete((st, err) -> {
                if (err != null) future.complete(PlayerMailbox.Status.REVIEW);
                else future.complete(st);
            });
        });
        return future;
    }

    static boolean matchesNewGiftedBoxes(List<BoxSnapshot> before, List<BoxSnapshot> after, int expectedAmount) {
        if (after.size() < before.size() + expectedAmount) return false;
        Map<String, Integer> beforeCounts = new HashMap<>();
        for (BoxSnapshot b : before) beforeCounts.merge(b.id(), 1, Integer::sum);

        List<BoxSnapshot> added = new ArrayList<>();
        for (BoxSnapshot a : after) {
            int left = beforeCounts.getOrDefault(a.id(), 0);
            if (left > 0) beforeCounts.put(a.id(), left - 1);
            else added.add(a);
        }
        if (added.size() != expectedAmount) return false;
        for (BoxSnapshot box : added) {
            if (box.type() == null || !box.type().toUpperCase(Locale.ROOT).startsWith("GIFTED_MYSTERY_BOX_")) return false;
            if (box.lootCount() <= 0) return false;
        }
        return true;
    }

    private CompletionStage<PlayerMailbox.Status> deliverBoxes(UUID playerUuid, int amount, String meta) {
        String boxType = (meta == null || meta.isBlank()) ? DEFAULT_BOX_TYPE : meta.toUpperCase(Locale.ROOT);
        return tasks.callMain(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) return null;
            List<BoxSnapshot> before = ops.getMysteryBoxes(playerUuid);
            if (before == null) return null;
            // 商店售出的五星神秘箱免会员权限直接可开；details 使用面向玩家的「装扮商店」；expiryDate 为 null 表示无到期
            boolean ok = ops.giveMysteryBoxes(playerUuid, boxType, null, false, STORE_DETAILS, amount);
            return ok ? new BoxCheck(before, boxType, amount) : new BoxCheck(null, boxType, amount);
        }).thenCompose(check -> {
            if (check == null) return CompletableFuture.completedFuture(PlayerMailbox.Status.PENDING);
            if (check.before() == null) return CompletableFuture.completedFuture(PlayerMailbox.Status.REVIEW);
            return verifyBoxes(playerUuid, check.before(), check.boxType(), check.amount(), 1);
        });
    }

    private record BoxCheck(List<BoxSnapshot> before, String boxType, int amount) {}

    private CompletionStage<PlayerMailbox.Status> verifyBoxes(
        UUID playerUuid, List<BoxSnapshot> before, String boxType, int amount, int attempt
    ) {
        CompletableFuture<PlayerMailbox.Status> future = new CompletableFuture<>();
        scheduleCheck(() -> {
            if (!ops.isPluginReady() || !ops.isPlayerReady(playerUuid)) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            List<BoxSnapshot> after = ops.getMysteryBoxes(playerUuid);
            if (after != null && matchesNewBoxes(before, after, boxType, amount)) {
                future.complete(PlayerMailbox.Status.DELIVERED);
                return;
            }
            if (attempt >= verifyMaxAttempts) {
                future.complete(PlayerMailbox.Status.REVIEW);
                return;
            }
            verifyBoxes(playerUuid, before, boxType, amount, attempt + 1).whenComplete((st, err) -> {
                if (err != null) future.complete(PlayerMailbox.Status.REVIEW);
                else future.complete(st);
            });
        });
        return future;
    }

    static boolean matchesNewBoxes(List<BoxSnapshot> before, List<BoxSnapshot> after, String expectedType, int expectedAmount) {
        if (after.size() < before.size() + expectedAmount) return false;
        Map<String, Integer> beforeCounts = new HashMap<>();
        for (BoxSnapshot b : before) beforeCounts.merge(b.id(), 1, Integer::sum);

        List<BoxSnapshot> added = new ArrayList<>();
        for (BoxSnapshot a : after) {
            int left = beforeCounts.getOrDefault(a.id(), 0);
            if (left > 0) beforeCounts.put(a.id(), left - 1);
            else added.add(a);
        }
        if (added.size() != expectedAmount) return false;
        for (BoxSnapshot box : added) {
            if (box.type() == null || !box.type().equalsIgnoreCase(expectedType)) return false;
            if (box.lootCount() <= 0) return false;
        }
        return true;
    }

    private void scheduleCheck(Runnable action) {
        if (plugin != null && plugin.isEnabled() && Bukkit.getServer() != null) {
            Bukkit.getScheduler().runTaskLater(plugin, action, verifyDelayTicks);
        } else {
            tasks.callMain(() -> { action.run(); return null; });
        }
    }

    /**
     * 生产环境反射适配器：通过 GadgetsMenu 5.34.2 插件类加载器安全调用原生 API。
     */
    private static final class ReflectiveOperations implements Operations {
        private final PaperBootstrap plugin;

        ReflectiveOperations(PaperBootstrap plugin) {
            this.plugin = plugin;
        }

        private Plugin gm() {
            Plugin p = Bukkit.getPluginManager().getPlugin("GadgetsMenu");
            return (p != null && p.isEnabled()) ? p : null;
        }

        @Override
        public boolean isPluginReady() {
            return gm() != null;
        }

        private Object playerManager(UUID uid) throws ReflectiveOperationException {
            Plugin gm = gm();
            if (gm == null) return null;
            Player player = Bukkit.getPlayer(uid);
            if (player == null || !player.isOnline()) return null;
            Class<?> api = gm.getClass().getClassLoader().loadClass("com.yapzhenyie.GadgetsMenu.api.GadgetsMenuAPI");
            Method getPm = api.getMethod("getPlayerManager", Player.class);
            return getPm.invoke(null, player);
        }

        @Override
        public boolean isPlayerReady(UUID uid) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return false;
                // GadgetsMenu 5.34.2: 必须等待数据库加载完成且未处于开箱动画中
                Object loaded = invokeOptional(pm, "isLoaded", Boolean.TRUE);
                if (!Boolean.TRUE.equals(loaded)) return false;
                Object opening = invokeOptional(pm, "isOpeningMysteryBox", Boolean.FALSE);
                if (Boolean.TRUE.equals(opening)) return false;
                return true;
            } catch (Throwable ex) {
                return false;
            }
        }

        @Override
        public Integer getMysteryDust(UUID uid) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return null;
                Object val = pm.getClass().getMethod("getMysteryDust").invoke(pm);
                return val instanceof Number n ? n.intValue() : null;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to read GadgetsMenu mystery dust", ex);
                return null;
            }
        }

        @Override
        public boolean addMysteryDust(UUID uid, int amount) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return false;
                Object res = pm.getClass().getMethod("addMysteryDust", int.class).invoke(pm, amount);
                return !(res instanceof Boolean b) || b;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to add GadgetsMenu mystery dust", ex);
                return false;
            }
        }

        @Override
        public Integer getGiftPacks(UUID uid) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return null;
                Object val = pm.getClass().getMethod("getGiftPacks").invoke(pm);
                return val instanceof Number n ? n.intValue() : null;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to read GadgetsMenu gift packs", ex);
                return null;
            }
        }

        @Override
        public boolean addGiftPacks(UUID uid, int amount) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return false;
                pm.getClass().getMethod("addGiftPacks", int.class).invoke(pm, amount);
                return true;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to add GadgetsMenu gift packs", ex);
                return false;
            }
        }

        @Override
        public boolean removeGiftPacks(UUID uid, int amount) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return false;
                pm.getClass().getMethod("removeGiftPacks", int.class).invoke(pm, amount);
                return true;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to remove GadgetsMenu gift packs", ex);
                return false;
            }
        }

        @Override
        public boolean addGiftSent(UUID uid, int amount) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return false;
                pm.getClass().getMethod("addGiftSent", int.class).invoke(pm, amount);
                return true;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to increment GadgetsMenu gift sent count", ex);
                return false;
            }
        }

        @Override
        public boolean addGiftReceived(UUID uid, int amount) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return false;
                pm.getClass().getMethod("addGiftReceived", int.class).invoke(pm, amount);
                return true;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to increment GadgetsMenu gift received count", ex);
                return false;
            }
        }

        @Override
        public String sendGiftGuiTitle() {
            try {
                Plugin gm = gm();
                if (gm == null) return null;
                Class<?> mainCls = gm.getClass().getClassLoader().loadClass("com.yapzhenyie.GadgetsMenu.GadgetsMenu");
                Object data = mainCls.getMethod("getGadgetsMenuData").invoke(null);
                if (data == null) return null;
                Object title = data.getClass().getMethod("getSendGiftGUIName").invoke(data);
                return title == null ? null : title.toString();
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Override
        public List<BoxSnapshot> getMysteryBoxes(UUID uid) {
            try {
                Object pm = playerManager(uid);
                if (pm == null) return null;
                // GadgetsMenu 5.34.2: mysteryBoxes() 返回 ArrayList<MysteryBoxes>（getMysteryBoxes() 返回的是 int 数量）
                Object raw = pm.getClass().getMethod("mysteryBoxes").invoke(pm);
                if (!(raw instanceof Collection<?> col)) return null;
                List<BoxSnapshot> out = new ArrayList<>();
                int idx = 0;
                for (Object box : col) {
                    if (box == null) continue;
                    String encoded = String.valueOf(invokeOptional(box, "toEncodedString", "box-" + System.identityHashCode(box) + "-" + (idx++)));
                    Object typeObj = invokeOptional(box, "getMysteryBoxType", null);
                    String typeName = typeObj == null ? "" : typeObj.toString();
                    Object expObj = invokeOptional(box, "getExpiryDate", null);
                    Long exp = expObj instanceof Number n ? n.longValue() : null;
                    Object lootsObj = invokeOptional(box, "getLoots", null);
                    int loots = lootsObj instanceof Collection<?> c ? c.size() : 0;
                    out.add(new BoxSnapshot(encoded, typeName, exp, loots));
                }
                return out;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to read GadgetsMenu mystery boxes", ex);
                return null;
            }
        }

        @Override
        public boolean giveMysteryBoxes(UUID uid, String boxType, Long expiryDate, boolean requirePerm, String details, int amount) {
            try {
                Plugin gm = gm();
                Object pm = playerManager(uid);
                if (gm == null || pm == null) return false;
                ClassLoader loader = gm.getClass().getClassLoader();
                Class<?> typeEnum = loader.loadClass("com.yapzhenyie.GadgetsMenu.utils.mysteryboxes.MysteryBoxType");
                Object resolved = null;
                try {
                    resolved = typeEnum.getMethod("valueOf", String.class).invoke(null, boxType);
                } catch (ReflectiveOperationException ex) {
                    resolved = typeEnum.getMethod("valueOf", String.class).invoke(null, DEFAULT_BOX_TYPE);
                }
                Method give = pm.getClass().getMethod("giveMysteryBoxes", typeEnum, Long.class, boolean.class, String.class, int.class);
                give.invoke(pm, resolved, expiryDate, requirePerm, details, amount);
                return true;
            } catch (Throwable ex) {
                plugin.getLogger().log(Level.WARNING, "Unable to give GadgetsMenu mystery boxes", ex);
                return false;
            }
        }

        private static Object invokeOptional(Object target, String method, Object fallback) {
            try {
                return target.getClass().getMethod(method).invoke(target);
            } catch (ReflectiveOperationException ignored) {
                return fallback;
            }
        }
    }
}
