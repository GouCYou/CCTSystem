package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

/**
 * 跨服与离线神秘礼物赠送界面：
 * <ul>
 *   <li>在大厅无侵入接管原版仅限大厅在线玩家的送礼界面，自动展示好友（含离线）、全服各子服在线玩家及任意玩家搜索</li>
 *   <li>通过 GadgetsMenu 原生 API 扣减发送者礼物包，通过 CCTSystem 直发队列向接收者发放 5 个随机 1~5 星赠礼神秘箱</li>
 * </ul>
 */
final class PaperGiftMenu implements Listener {
    private static final int MENU_SIZE = 54;
    private static final int PAGE_SIZE = 18;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    enum Tab { FRIENDS, ONLINE }

    record Candidate(UUID uuid, String name, String rankedName, boolean friend, String serverId, String serverLabel) { }

    private static final class GiftHolder implements InventoryHolder {
        final Player player;
        final Inventory inv;
        final Map<Integer, Runnable> buttons = new HashMap<>();
        boolean used;

        GiftHolder(Player player, String title) {
            this.player = player;
            this.inv = Bukkit.createInventory(this, MENU_SIZE, CommunityMenus.text("&8" + title).decoration(TextDecoration.ITALIC, false));
        }

        void put(int slot, ItemStack item, Runnable action) {
            inv.setItem(slot, item);
            if (action != null) buttons.put(slot, action);
        }

        void put(int slot, Material mat, String name, Runnable action, String... lore) {
            put(slot, SocialNav.item(mat, name, lore), action);
        }

        void open() {
            player.openInventory(inv);
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    private final CommunityMenus menus;
    private final Set<UUID> sending = ConcurrentHashMap.newKeySet();

    PaperGiftMenu(CommunityMenus menus) {
        this.menus = menus;
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
    }

    /** 在大厅无侵入接管仅显示本服在线玩家的原版送礼界面。 */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onOpenVanillaSendGift(InventoryOpenEvent event) {
        if (!menus.lobby || menus.mailbox == null || !menus.mailbox.gadgets.isAvailable()) return;
        if (!(event.getPlayer() instanceof Player player)) return;
        Inventory top = event.getInventory();
        if (top.getHolder(false) != null || top.getSize() != MENU_SIZE) return;
        String vanillaTitle = menus.mailbox.gadgets.sendGiftGuiTitle();
        if (vanillaTitle == null || vanillaTitle.isBlank()) return;
        String openedPlain = stripColors(PLAIN.serialize(event.getView().title()));
        String targetPlain = stripColors(vanillaTitle);
        if (!openedPlain.equals(targetPlain)) return;
        event.setCancelled(true);
        Bukkit.getScheduler().runTask(menus.plugin, () -> {
            if (player.isOnline()) open(player, Tab.FRIENDS, 0);
        });
    }

    void command(Player player, String[] args) {
        if (args.length == 0) {
            open(player, Tab.FRIENDS, 0);
            return;
        }
        openByName(player, args[0]);
    }

    void open(Player player) {
        open(player, Tab.FRIENDS, 0);
    }

    void open(Player player, Tab tab, int page) {
        if (!menus.lobby) {
            player.sendMessage(CommunityMenus.text("&e请先返回大厅（/lobby）再赠送神秘礼物。"));
            return;
        }
        if (menus.mailbox == null || !menus.mailbox.gadgets.isAvailable()) {
            player.sendMessage(CommunityMenus.text("&c当前暂无法读取神秘礼物，请稍后再试。"));
            return;
        }
        Integer packCount = menus.mailbox.gadgets.readGiftPacksSync(player.getUniqueId());
        if (packCount == null) {
            player.sendMessage(CommunityMenus.text("&e神秘礼物数据正在加载，请稍后再试。"));
            return;
        }
        String selfUid = player.getUniqueId().toString();
        menus.async(player, menus.db.tx(c -> loadCandidates(c, selfUid, tab)), candidates -> {
            if (!player.isOnline()) return;
            renderList(player, tab, page, packCount, candidates);
        });
    }

    void openByName(Player player, String targetName) {
        if (!menus.lobby) {
            player.sendMessage(CommunityMenus.text("&e请先返回大厅（/lobby）再赠送神秘礼物。"));
            return;
        }
        if (menus.mailbox == null || !menus.mailbox.gadgets.isAvailable()) {
            player.sendMessage(CommunityMenus.text("&c当前暂无法读取神秘礼物，请稍后再试。"));
            return;
        }
        String query = targetName == null ? "" : targetName.strip();
        if (query.isEmpty()) {
            open(player, Tab.FRIENDS, 0);
            return;
        }
        Integer packCount = menus.mailbox.gadgets.readGiftPacksSync(player.getUniqueId());
        if (packCount == null) {
            player.sendMessage(CommunityMenus.text("&e神秘礼物数据正在加载，请稍后再试。"));
            return;
        }
        String selfUid = player.getUniqueId().toString();
        menus.async(player, menus.db.tx(c -> findCandidate(c, selfUid, query)), found -> {
            if (!player.isOnline()) return;
            if (found == null) {
                player.sendMessage(CommunityMenus.text("&c找不到玩家 " + query + "，请核对游戏名后再试。"));
                return;
            }
            if (found.uuid().equals(player.getUniqueId())) {
                player.sendMessage(CommunityMenus.text("&c神秘礼物不能赠送给自己，请选择其他玩家。"));
                return;
            }
            openConfirm(player, found, packCount, Tab.FRIENDS, 0);
        });
    }

    private void renderList(Player player, Tab tab, int requestedPage, int packCount, List<Candidate> candidates) {
        int totalPages = Math.max(1, (candidates.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.clamp(requestedPage, 0, totalPages - 1);
        GiftHolder h = new GiftHolder(player, "赠送神秘礼物");
        SocialNav.draw(h.inv, player, 0, (slot, cmd) -> h.buttons.put(slot, () -> player.performCommand("cct " + cmd)));
        menus.heads.load(player, h.inv, 2, player.getUniqueId(), player.getName());

        if (page > 0) {
            h.put(9, Material.ARROW, "上一页", () -> open(player, tab, page - 1),
                "第 " + page + " / " + totalPages + " 页");
        }
        if (page + 1 < totalPages) {
            h.put(17, Material.ARROW, "下一页", () -> open(player, tab, page + 1),
                "第 " + (page + 2) + " / " + totalPages + " 页");
        }

        List<String> myGiftLore = new ArrayList<>();
        myGiftLore.add("当前持有： &e" + packCount + " 份");
        myGiftLore.add("每份赠送后对方将获得 5 个随机 1~5 星赠礼神秘箱");
        myGiftLore.add("支持赠送给离线好友或任意子服的在线玩家");
        myGiftLore.add("");
        myGiftLore.add(packCount > 0 ? "&e点击下方玩家头像选择赠送对象" : "&c当前暂无神秘礼物，点击前往点券商店选购！");
        h.put(18, StoreIconHelper.createIconItem(StoreIconHelper.GIFT_HEAD_ICON, "&6我的神秘礼物", myGiftLore),
            packCount > 0 ? null : () -> menus.store(player, "cosmetics", 0));

        ItemStack friendsTab = SocialNav.item(Material.EMERALD,
            tab == Tab.FRIENDS ? "&a&l我的好友" : "&a我的好友",
            "显示你的全部好友（支持离线好友赠送）",
            "",
            tab == Tab.FRIENDS ? "&a当前正在查看" : "&e点击切换！");
        if (tab == Tab.FRIENDS) friendsTab.editMeta(m -> m.setEnchantmentGlintOverride(true));
        h.put(20, friendsTab, () -> open(player, Tab.FRIENDS, 0));

        ItemStack onlineTab = SocialNav.item(Material.COMPASS,
            tab == Tab.ONLINE ? "&b&l全服在线玩家" : "&b全服在线玩家",
            "显示当前全服各个子服的在线玩家",
            "",
            tab == Tab.ONLINE ? "&a当前正在查看" : "&e点击切换！");
        if (tab == Tab.ONLINE) onlineTab.editMeta(m -> m.setEnchantmentGlintOverride(true));
        h.put(21, onlineTab, () -> open(player, Tab.ONLINE, 0));

        h.put(26, Material.OAK_SIGN, "&e搜索玩家", () -> menus.input(player, "输入要赠送的玩家名", name -> openByName(player, name)),
            "输入任意玩家游戏名赠送礼物", "支持非好友及离线玩家", "", "&e点击输入！");

        if (candidates.isEmpty()) {
            String emptyTitle = tab == Tab.FRIENDS ? "暂无可赠送的好友" : "当前暂无其他在线玩家";
            h.put(31, Material.MAP, emptyTitle,
                () -> menus.input(player, "输入要赠送的玩家名", name -> openByName(player, name)),
                "可点击切换上方标签，或直接输入玩家名赠送", "", "&e点击搜索玩家！");
        } else {
            int start = page * PAGE_SIZE;
            int end = Math.min(candidates.size(), start + PAGE_SIZE);
            for (int i = start; i < end; i++) {
                Candidate c = candidates.get(i);
                int slot = 27 + (i - start);
                List<String> lore = new ArrayList<>();
                if (c.friend()) lore.add("关系： &a好友");
                if (c.serverLabel() != null) {
                    lore.add("状态： &a在线 (" + c.serverLabel() + ")");
                } else {
                    lore.add("状态： &7离线（上线回大厅后自动到账）");
                }
                lore.add("");
                lore.add(packCount > 0 ? "&e点击赠送 1 份神秘礼物！" : "&c当前没有神秘礼物，请先在点券商店购买");
                ItemStack head = SocialNav.item(Material.PLAYER_HEAD, c.rankedName(), lore.toArray(String[]::new));
                SocialNav.head(head, c.uuid(), c.name());
                h.put(slot, head, () -> {
                    if (packCount <= 0) {
                        player.sendMessage(CommunityMenus.text("&c你当前没有可赠送的神秘礼物，请先在点券商店购买。"));
                        menus.store(player, "cosmetics", 0);
                        return;
                    }
                    openConfirm(player, c, packCount, tab, page);
                });
                menus.heads.load(player, h.inv, slot, c.uuid(), c.name());
            }
        }

        h.put(48, Material.ARROW, "返回个人档案", () -> player.performCommand("cct me"), "返回个人档案界面");
        h.put(49, Material.BARRIER, "&c关闭", player::closeInventory);
        h.put(50, Material.CHEST, "&6购买更多礼物", () -> menus.store(player, "cosmetics", 0),
            "前往点券商店装扮专区选购神秘礼物", "", "&e点击打开！");
        h.open();
    }

    private void openConfirm(Player player, Candidate target, int packCount, Tab backTab, int backPage) {
        if (packCount <= 0) {
            player.sendMessage(CommunityMenus.text("&c你当前没有可赠送的神秘礼物，请先在点券商店购买。"));
            menus.store(player, "cosmetics", 0);
            return;
        }
        GiftHolder h = new GiftHolder(player, "确认赠送神秘礼物");
        SocialNav.draw(h.inv, player, 0, (slot, cmd) -> h.buttons.put(slot, () -> player.performCommand("cct " + cmd)));
        menus.heads.load(player, h.inv, 2, player.getUniqueId(), player.getName());

        String deliveryHint = "lobby".equalsIgnoreCase(target.serverId())
            ? "对方当前在大厅，送出后立即到账"
            : (target.serverLabel() != null
                ? "对方当前在 " + target.serverLabel() + "，送出后将立刻通知对方，返回大厅自动到账"
                : "对方当前离线，下次上线进入大厅时将自动到账");

        h.put(21, Material.LIME_CONCRETE, "&a确认赠送神秘礼物", () -> executeSend(player, target),
            "接收玩家： " + target.rankedName(),
            "消耗数量： &e1 份神秘礼物 &7(剩余 " + Math.max(0, packCount - 1) + " 份)",
            "对方获得： &65 个随机 1~5 星赠礼神秘箱",
            deliveryHint,
            "",
            "&e点击确认送出！");

        ItemStack targetHead = SocialNav.item(Material.PLAYER_HEAD, target.rankedName(),
            target.friend() ? "关系： &a好友" : "接收玩家",
            target.serverLabel() != null ? "当前位置： &a" + target.serverLabel() : "当前状态： &7离线");
        SocialNav.head(targetHead, target.uuid(), target.name());
        h.put(22, targetHead, null);
        menus.heads.load(player, h.inv, 22, target.uuid(), target.name());

        h.put(23, Material.RED_CONCRETE, "&c取消赠送", () -> open(player, backTab, backPage), "返回选择赠送对象");
        h.put(49, Material.ARROW, "返回赠送列表", () -> open(player, backTab, backPage));
        h.open();
    }

    private void executeSend(Player sender, Candidate target) {
        UUID senderUuid = sender.getUniqueId();
        if (!menus.lobby || menus.mailbox == null || !menus.mailbox.gadgets.isAvailable()) {
            sender.sendMessage(CommunityMenus.text("&e请先返回大厅再赠送神秘礼物。"));
            return;
        }
        if (target.uuid().equals(senderUuid)) {
            sender.sendMessage(CommunityMenus.text("&c神秘礼物不能赠送给自己。"));
            return;
        }
        if (!sending.add(senderUuid)) {
            sender.sendMessage(CommunityMenus.text("&e正在处理上一笔赠送，请稍候。"));
            return;
        }
        sender.closeInventory();
        String senderName = sender.getName();
        menus.mailbox.gadgets.consumeGiftPack(senderUuid).whenComplete((consumed, consumeErr) -> {
            if (consumeErr != null || consumed != GadgetsMenuBridge.ConsumeResult.OK) {
                sending.remove(senderUuid);
                Bukkit.getScheduler().runTask(menus.plugin, () -> {
                    if (!sender.isOnline()) return;
                    if (consumed == GadgetsMenuBridge.ConsumeResult.INSUFFICIENT) {
                        sender.sendMessage(CommunityMenus.text("&c你当前没有可赠送的神秘礼物，请先在点券商店购买。"));
                    } else if (consumed == GadgetsMenuBridge.ConsumeResult.NOT_READY) {
                        sender.sendMessage(CommunityMenus.text("&e神秘礼物数据正在加载，请稍后再试。"));
                    } else {
                        sender.sendMessage(CommunityMenus.text("&c赠送未完成，请稍后再试。"));
                    }
                });
                return;
            }
            UUID giftId = UUID.randomUUID();
            menus.db.tx(c -> {
                PlayerMailbox.deliverGiftedPack(c, giftId, target.uuid(), senderName);
                // 若对方此刻在线且不在大厅，写一条跨服即时提醒
                String activeNode = one(c,
                    "SELECT node FROM cct_presence WHERE uid=? AND updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND",
                    target.uuid().toString());
                if (activeNode != null && !activeNode.toLowerCase(Locale.ROOT).startsWith("lobby")) {
                    update(c, "INSERT INTO cct_social_inbox(uid, message) VALUES(?, ?)",
                        target.uuid().toString(), "@gift|" + senderName);
                }
                return activeNode;
            }).whenComplete((activeNode, dbErr) -> {
                sending.remove(senderUuid);
                if (dbErr != null) {
                    menus.plugin.getLogger().log(java.util.logging.Level.WARNING, "Failed to queue gifted mystery box pack; refunding sender", dbErr);
                    menus.mailbox.gadgets.refundGiftPack(senderUuid);
                    Bukkit.getScheduler().runTask(menus.plugin, () -> {
                        if (sender.isOnline()) {
                            sender.sendMessage(CommunityMenus.text("&c礼物赠送遇到异常，已自动退回你的神秘礼物。"));
                        }
                    });
                    return;
                }
                Bukkit.getScheduler().runTask(menus.plugin, () -> {
                    if (menus.mailbox != null) menus.mailbox.triggerPoll();
                    if (!sender.isOnline()) return;
                    String tail = activeNode != null && activeNode.toLowerCase(Locale.ROOT).startsWith("lobby")
                        ? "对方正在大厅，礼物将立即自动发放到账！"
                        : (activeNode != null
                            ? "已向对方发送跨服提醒，返回大厅后将自动到账！"
                            : "对方下次上线进入大厅时将自动到账！");
                    sender.sendMessage(CommunityMenus.text("&d&l礼物已送出  &f你已向 " + target.rankedName()
                        + " &f赠送 &61 份神秘礼物 &7(5 个赠礼神秘箱)&f，" + tail));
                });
            });
        });
    }

    private List<Candidate> loadCandidates(Connection c, String selfUid, Tab tab) throws SQLException {
        List<String[]> rawRows;
        if (tab == Tab.FRIENDS) {
            rawRows = rows(c, """
                SELECT BIN_TO_UUID(p.player_uuid), p.current_name,
                       (SELECT o.node FROM cct_presence o
                        WHERE o.uid=BIN_TO_UUID(p.player_uuid) AND o.public_name=p.current_name
                          AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                          AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=o.uid AND v.setting_id=3 AND v.setting_value=1)
                        LIMIT 1) AS node
                FROM cct_friends f
                JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(IF(f.a=?, f.b, f.a))
                WHERE (f.a=? OR f.b=?) AND f.state='friends'
                ORDER BY p.current_name ASC
                """, selfUid, selfUid, selfUid);
        } else {
            rawRows = rows(c, """
                SELECT o.uid, p.current_name, o.node
                FROM cct_presence o
                JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(o.uid)
                WHERE o.uid<>? AND o.public_name=p.current_name
                  AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                  AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=o.uid AND v.setting_id=3 AND v.setting_value=1)
                ORDER BY o.node ASC, p.current_name ASC
                """, selfUid);
        }
        Set<String> friendUids = new java.util.HashSet<>();
        if (tab == Tab.ONLINE) {
            for (var r : rows(c, "SELECT IF(a=?, b, a) FROM cct_friends WHERE (a=? OR b=?) AND state='friends'", selfUid, selfUid, selfUid)) {
                if (r[0] != null) friendUids.add(r[0]);
            }
        }
        List<String> names = rawRows.stream().map(r -> r[1]).toList();
        var directory = names.isEmpty() ? Map.<String, SocialDirectory.Profile>of() : SocialDirectory.read(c, names);
        List<Candidate> out = new ArrayList<>();
        for (String[] row : rawRows) {
            UUID uid = UUID.fromString(row[0]);
            String name = row[1];
            String node = row[2];
            var prof = directory.get(name);
            String ranked = prof == null ? "&7" + name : menus.ranked(name, prof.rank(), prof.exclusive());
            boolean isFriend = tab == Tab.FRIENDS || friendUids.contains(row[0]);
            String serverLabel = node == null ? null : menus.server(node);
            out.add(new Candidate(uid, name, ranked, isFriend, node, serverLabel));
        }
        out.sort(Comparator.comparing((Candidate x) -> x.serverLabel() == null)
            .thenComparing(x -> !x.friend())
            .thenComparing(x -> x.name().toLowerCase(Locale.ROOT)));
        return out;
    }

    private Candidate findCandidate(Connection c, String selfUid, String query) throws SQLException {
        var found = rows(c, """
            SELECT BIN_TO_UUID(p.player_uuid), p.current_name,
                   (SELECT o.node FROM cct_presence o
                    WHERE o.uid=BIN_TO_UUID(p.player_uuid) AND o.public_name=p.current_name
                      AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND
                      AND NOT EXISTS(SELECT 1 FROM cct_social_preferences v WHERE v.uid=o.uid AND v.setting_id=3 AND v.setting_value=1)
                    LIMIT 1) AS node
            FROM cct_players p
            WHERE LOWER(p.current_name)=LOWER(?)
            LIMIT 1
            """, query);
        if (found.isEmpty()) return null;
        String[] row = found.getFirst();
        UUID uid = UUID.fromString(row[0]);
        String name = row[1];
        String node = row[2];
        boolean isFriend = one(c,
            "SELECT 1 FROM cct_friends WHERE ((a=? AND b=?) OR (a=? AND b=?)) AND state='friends' LIMIT 1",
            selfUid, row[0], row[0], selfUid) != null;
        var prof = SocialDirectory.read(c, List.of(name)).get(name);
        String ranked = prof == null ? "&7" + name : menus.ranked(name, prof.rank(), prof.exclusive());
        String serverLabel = node == null ? null : menus.server(node);
        return new Candidate(uid, name, ranked, isFriend, node, serverLabel);
    }

    static String stripColors(String text) {
        if (text == null) return "";
        return text.replace('§', '&').replaceAll("(?i)&[0-9a-fk-orx]", "").strip();
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof GiftHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || holder.player != player) return;
        if (event.getClickedInventory() != event.getView().getTopInventory() || holder.used) return;
        Runnable action = holder.buttons.get(event.getRawSlot());
        if (action == null) return;
        holder.used = true;
        Bukkit.getScheduler().runTask(menus.plugin, () -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory() != holder.inv) return;
            action.run();
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof GiftHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        sending.remove(event.getPlayer().getUniqueId());
    }
}
