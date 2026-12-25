package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.platform.paper.StoreCatalogStore.StoreProduct;
import cn.cctstudio.cctsystem.platform.paper.StoreCatalogStore.StoreSection;
import cn.cctstudio.cctsystem.platform.paper.StoreCatalogStore.StoreSnapshot;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

/** 管理员游戏内点券商店编辑器。 */
final class StoreAdminEditor implements Listener {
    private static final int MENU_SIZE = 54;
    private static final int PAGE_SIZE = 36;
    private static final long CHAT_INPUT_TIMEOUT_MS = 60_000L;
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private final CommunityMenus menus;
    private final Map<UUID, ChatPrompt> chatPrompts = new ConcurrentHashMap<>();

    private record ChatPrompt(String title, long expiresAt, Consumer<String> onSubmit, Runnable onCancel) { }

    private static final class EditorHolder implements InventoryHolder {
        final Player player;
        final Inventory inv;
        final Map<Integer, Consumer<ClickType>> handlers = new HashMap<>();
        boolean busy;

        EditorHolder(Player player, String title) {
            this.player = player;
            this.inv = Bukkit.createInventory(this, MENU_SIZE, CommunityMenus.text("&8" + title).decoration(TextDecoration.ITALIC, false));
        }

        void frame() {
            for (int i = 0; i < 9; i++) {
                inv.setItem(i, SocialNav.item(i == 3 || i == 5 ? Material.YELLOW_STAINED_GLASS_PANE : Material.BLACK_STAINED_GLASS_PANE, " "));
                inv.setItem(45 + i, SocialNav.item(Material.BLACK_STAINED_GLASS_PANE, " "));
            }
        }

        void put(int slot, ItemStack item, Consumer<ClickType> handler) {
            inv.setItem(slot, item);
            if (handler != null) handlers.put(slot, handler);
        }

        void put(int slot, Material mat, String name, Runnable action, String... lore) {
            put(slot, SocialNav.item(mat, name, lore), action == null ? null : ignored -> action.run());
        }

        void info(int slot, Material mat, String name, String... lore) {
            put(slot, SocialNav.item(mat, name, lore), null);
        }

        void putClick(int slot, Material mat, String name, Consumer<ClickType> handler, String... lore) {
            put(slot, SocialNav.item(mat, name, lore), handler);
        }

        void open() {
            player.openInventory(inv);
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    StoreAdminEditor(CommunityMenus menus) {
        this.menus = menus;
        Bukkit.getPluginManager().registerEvents(this, menus.plugin);
    }

    void openHome(Player player) {
        if (!checkAdmin(player)) return;
        StoreSnapshot snap = menus.storeSnapshot;
        EditorHolder h = new EditorHolder(player, "点券商店管理");
        h.frame();
        h.info(4, Material.BOOK, "&6商店总览",
            "专区数量： &f" + snap.sections().size() + " 个",
            "商品总数： &f" + snap.products().size() + " 件",
            "",
            "&7点击空白槽位可新增专区");

        List<StoreSection> sections = snap.sections();
        int[] requested = new int[sections.size()];
        for (int i = 0; i < sections.size(); i++) requested[i] = sections.get(i).slot();
        int[] slots = CommunityMenus.shopSlots(requested);
        Map<Integer, StoreSection> occupied = new HashMap<>();
        for (int i = 0; i < sections.size(); i++) {
            if (slots[i] >= 9 && slots[i] < 45) occupied.put(slots[i], sections.get(i));
        }

        for (int slot = 9; slot < 45; slot++) {
            int finalSlot = slot;
            StoreSection sec = occupied.get(slot);
            if (sec == null) {
                h.put(slot, Material.LIGHT_GRAY_STAINED_GLASS_PANE, "&7空位 (槽位 #" + slot + ")",
                    () -> promptCreateSection(player, finalSlot),
                    "点击在此位置新建专区");
            } else {
                List<StoreProduct> prods = snap.productsOf(sec.id(), true);
                List<String> lore = new ArrayList<>();
                lore.add("&7编号： &f" + sec.id());
                lore.add("&7状态： " + (sec.enabled() ? "&a已启用" : "&c已隐藏"));
                if (sec.isMembership()) {
                    lore.add("&7类型： &e会员专区入口");
                } else {
                    lore.add("&7商品数量： &f" + prods.size() + " 件");
                }
                lore.add("&7槽位： &e" + (sec.slot() >= 9 ? "#" + sec.slot() : "自动居中 (当前 #" + slot + ")"));
                lore.add("&7图标： &f" + StoreIconHelper.describeIcon(sec.icon()));
                if (!sec.description().isEmpty()) {
                    lore.add("");
                    for (String line : sec.description()) lore.add("&7" + line);
                }
                lore.add("");
                if (sec.isMembership()) {
                    lore.add("&e左键编辑专区属性");
                } else {
                    lore.add("&e左键管理专区商品");
                    lore.add("&e右键编辑专区属性");
                }
                lore.add("&bShift+左键调整槽位");
                ItemStack icon = StoreIconHelper.createIconItem(sec.icon(), (sec.enabled() ? "&6" : "&7") + sec.name(), lore);
                h.put(slot, icon, click -> {
                    if (click.isShiftClick()) {
                        openSectionSlotPicker(player, sec.id());
                    } else if (click.isRightClick() || sec.isMembership()) {
                        openSectionEditor(player, sec.id());
                    } else {
                        openSectionProducts(player, sec.id(), 0);
                    }
                });
            }
        }

        h.put(46, Material.LIME_DYE, "&a新建专区", () -> promptCreateSection(player, -1),
            "创建新的商店专区", "", "&e点击创建！");
        h.put(48, Material.ENDER_EYE, "&b预览商店", () -> menus.store(player, "", 0),
            "以玩家视角查看当前点券商店", "", "&e点击预览！");
        h.put(49, Material.CLOCK, "&e刷新商店", () -> {
            menus.syncStoreFromDb(false, true, () -> {
                if (player.isOnline()) {
                    player.sendMessage(CommunityMenus.text("&a已刷新最新商店配置。"));
                    openHome(player);
                }
            });
        }, "重新加载最新商店配置", "", "&e点击刷新！");
        h.put(52, Material.BARRIER, "&c关闭", player::closeInventory);
        h.open();
    }

    void openSectionProducts(Player player, String sectionId, int page) {
        if (!checkAdmin(player)) return;
        StoreSnapshot snap = menus.storeSnapshot;
        StoreSection sec = snap.section(sectionId);
        if (sec == null) {
            player.sendMessage(CommunityMenus.text("&c未找到该专区，已返回总览。"));
            openHome(player);
            return;
        }
        List<StoreProduct> all = snap.productsOf(sectionId, true);
        int totalPages = Math.max(1, (all.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int safePage = Math.clamp(page, 0, totalPages - 1);
        int start = safePage * PAGE_SIZE;
        int end = Math.min(all.size(), start + PAGE_SIZE);
        List<StoreProduct> slice = all.subList(start, end);

        EditorHolder h = new EditorHolder(player, "管理专区 - " + sec.name());
        h.frame();
        h.put(4, StoreIconHelper.createIconItem(sec.icon(), "&6" + sec.name(), List.of(
            "&7专区编号： &f" + sec.id(),
            "&7商品数量： &f" + all.size() + " 件",
            "&7当前页码： &f第 " + (safePage + 1) + " / " + totalPages + " 页",
            "",
            "&7点击空白槽位可新增商品"
        )), null);

        int[] requested = new int[slice.size()];
        for (int i = 0; i < slice.size(); i++) requested[i] = slice.get(i).slot();
        int[] slots = CommunityMenus.shopSlots(requested);
        Map<Integer, StoreProduct> occupied = new HashMap<>();
        for (int i = 0; i < slice.size(); i++) {
            if (slots[i] >= 9 && slots[i] < 45) occupied.put(slots[i], slice.get(i));
        }

        for (int slot = 9; slot < 45; slot++) {
            int finalSlot = slot;
            StoreProduct prod = occupied.get(slot);
            if (prod == null) {
                h.put(slot, Material.LIGHT_GRAY_STAINED_GLASS_PANE, "&7空位 (槽位 #" + slot + ")",
                    () -> promptCreateProduct(player, sectionId, finalSlot),
                    "点击在此位置新建商品");
            } else {
                List<String> lore = new ArrayList<>();
                lore.add("&7编号： &f" + prod.productId());
                lore.add("&7状态： " + (prod.enabled() ? "&a上架中" : "&c已下架"));
                lore.add("&7类型： &b" + StoreCatalogStore.typeLabel(prod.type()));
                lore.add("&7内容： &f" + prod.value());
                lore.add("&7槽位： &e" + (prod.slot() >= 9 ? "#" + prod.slot() : "自动 (当前 #" + slot + ")"));
                lore.add("&7价格： &6" + prod.price() + " 点券 &7(" + (prod.allowTemporary() ? "&a支持限时" : "&7仅普通") + "&7)");
                if (!prod.description().isEmpty()) {
                    lore.add("");
                    for (String line : prod.description()) lore.add("&7" + line);
                }
                lore.add("");
                lore.add("&e左键编辑商品");
                lore.add("&e右键快速上下架");
                lore.add("&bShift+左键调整槽位");
                ItemStack icon = StoreIconHelper.createIconItem(
                    prod.icon(), (prod.enabled() ? "&a" : "&7[下架] ") + prod.name(), lore
                );
                h.put(slot, icon, click -> {
                    if (click.isShiftClick()) {
                        openProductSlotPicker(player, sectionId, prod.productId());
                    } else if (click.isRightClick()) {
                        StoreProduct toggled = withProductEnabled(prod, !prod.enabled());
                        mutate(player, c -> StoreCatalogStore.saveProduct(c, toggled, player.getName()),
                            () -> openSectionProducts(player, sectionId, safePage));
                    } else {
                        openProductEditor(player, sectionId, prod.productId());
                    }
                });
            }
        }

        if (safePage > 0) {
            h.put(45, Material.ARROW, "上一页", () -> openSectionProducts(player, sectionId, safePage - 1));
        }
        h.put(46, Material.ARROW, "返回专区总览", () -> openHome(player));
        h.put(48, Material.LIME_DYE, "&a新建商品", () -> promptCreateProduct(player, sectionId, -1),
            "在当前专区添加新商品", "", "&e点击创建！");
        h.put(49, Material.ENDER_EYE, "&b预览本专区", () -> menus.store(player, sectionId, 0),
            "以玩家视角查看当前专区", "", "&e点击预览！");
        h.put(50, Material.WRITABLE_BOOK, "&e编辑专区属性", () -> openSectionEditor(player, sectionId),
            "修改专区名称、描述、图标与槽位", "", "&e点击编辑！");
        h.put(52, Material.BARRIER, "&c关闭", player::closeInventory);
        if (safePage + 1 < totalPages) {
            h.put(53, Material.ARROW, "下一页", () -> openSectionProducts(player, sectionId, safePage + 1));
        }
        h.open();
    }

    void openSectionEditor(Player player, String sectionId) {
        if (!checkAdmin(player)) return;
        StoreSection sec = menus.storeSnapshot.section(sectionId);
        if (sec == null) {
            openHome(player);
            return;
        }
        EditorHolder h = new EditorHolder(player, "编辑专区 - " + sec.id());
        h.frame();

        List<String> previewLore = new ArrayList<>();
        if (sec.description().isEmpty()) {
            previewLore.add(sec.isMembership() ? "&7查看会员权益、开通或续费" : "&7点击浏览专区商品");
        } else {
            for (String line : sec.description()) previewLore.add("&7" + line);
        }
        previewLore.add("");
        previewLore.add("&e点击进入！");
        h.put(4, StoreIconHelper.createIconItem(sec.icon(), "&6" + sec.name(), previewLore), null);

        h.put(19, Material.NAME_TAG, "&e修改专区名称", () -> askChat(
            player, "请输入新的专区名称（支持 & 颜色代码，输入 取消 放弃）：",
            text -> {
                if (text.length() > 120) {
                    player.sendMessage(CommunityMenus.text("&c专区名称不能超过 120 个字符。"));
                    openSectionEditor(player, sectionId);
                    return;
                }
                StoreSection updated = new StoreSection(sec.id(), text, sec.description(), sec.icon(), sec.slot(), sec.action(), sec.enabled(), sec.sortOrder());
                mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
            }, () -> openSectionEditor(player, sectionId)
        ), "当前名称： &f" + sec.name(), "", "&e点击修改！");

        List<String> descBtnLore = new ArrayList<>();
        descBtnLore.add("&7当前描述（共 " + sec.description().size() + " 行）：");
        if (sec.description().isEmpty()) descBtnLore.add("&8（暂无自定义描述）");
        else for (int i = 0; i < sec.description().size(); i++) descBtnLore.add("&8" + (i + 1) + ". &7" + sec.description().get(i));
        descBtnLore.add("");
        descBtnLore.add("&e左键追加描述（可用 | 分隔多行）");
        descBtnLore.add("&c右键删除最后一行");
        descBtnLore.add("&cShift+右键清空全部描述");
        h.putClick(20, Material.WRITABLE_BOOK, "&e编辑专区描述", click -> {
            if (click.isRightClick()) {
                List<String> next = click.isShiftClick() ? List.of() : removeLast(sec.description());
                StoreSection updated = new StoreSection(sec.id(), sec.name(), next, sec.icon(), sec.slot(), sec.action(), sec.enabled(), sec.sortOrder());
                mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
            } else {
                askChat(player, "请输入要追加的专区描述（可用 | 分隔多行，支持 & 颜色代码，输入 取消 放弃）：", text -> {
                    List<String> next = new ArrayList<>(sec.description());
                    for (String part : text.split("\\|")) {
                        if (!part.isBlank()) next.add(part.strip());
                    }
                    StoreSection updated = new StoreSection(sec.id(), sec.name(), next, sec.icon(), sec.slot(), sec.action(), sec.enabled(), sec.sortOrder());
                    mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
                }, () -> openSectionEditor(player, sectionId));
            }
        }, descBtnLore.toArray(String[]::new));

        h.putClick(21, Material.ITEM_FRAME, "&e修改专区图标", click -> {
            if (click.isShiftClick() && click.isRightClick()) {
                StoreSection updated = new StoreSection(sec.id(), sec.name(), sec.description(), StoreIconHelper.GIFT_HEAD_ICON, sec.slot(), sec.action(), sec.enabled(), sec.sortOrder());
                mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
            } else if (click.isLeftClick()) {
                String extracted = StoreIconHelper.extractFromHand(player.getInventory().getItemInMainHand());
                if (extracted == null) {
                    player.sendMessage(CommunityMenus.text("&c请先在主手拿着要作为图标的物品或头颅，或右键手动输入材质名。"));
                    return;
                }
                StoreSection updated = new StoreSection(sec.id(), sec.name(), sec.description(), extracted, sec.slot(), sec.action(), sec.enabled(), sec.sortOrder());
                mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
            } else {
                askChat(player, "请输入材质名（如 ENDER_CHEST）或自定义头颅（head:<贴图hash>），输入 取消 放弃：", text -> {
                    String icon = StoreIconHelper.normalize(text);
                    StoreSection updated = new StoreSection(sec.id(), sec.name(), sec.description(), icon, sec.slot(), sec.action(), sec.enabled(), sec.sortOrder());
                    mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
                }, () -> openSectionEditor(player, sectionId));
            }
        }, "当前图标： &f" + StoreIconHelper.describeIcon(sec.icon()),
            "", "&e左键套用主手物品或头颅", "&e右键手动输入材质或 head:<hash>", "&bShift+右键设为礼物头颅");

        h.put(22, Material.COMPASS, "&e修改专区槽位", () -> openSectionSlotPicker(player, sectionId),
            "当前槽位： &e" + (sec.slot() >= 9 ? "#" + sec.slot() : "自动居中"),
            "可选 9 至 44 号槽位，目标已有专区时自动互换", "", "&e点击选择位置！");

        h.put(23, sec.enabled() ? Material.LIME_DYE : Material.GRAY_DYE,
            sec.enabled() ? "&a当前状态：已启用" : "&c当前状态：已隐藏", () -> {
                StoreSection updated = new StoreSection(sec.id(), sec.name(), sec.description(), sec.icon(), sec.slot(), sec.action(), !sec.enabled(), sec.sortOrder());
                mutate(player, c -> StoreCatalogStore.saveSection(c, updated, player.getName()), () -> openSectionEditor(player, sectionId));
            }, "点击切换是否在商店中显示该专区");

        if (!sec.isMembership()) {
            h.put(24, Material.CHEST, "&b管理本专区商品", () -> openSectionProducts(player, sectionId, 0),
                "当前包含 &f" + menus.storeSnapshot.productsOf(sectionId, true).size() + " &7件商品", "", "&e点击进入商品列表！");
        }

        h.put(25, Material.RED_CONCRETE, "&c删除此专区", () -> openDeleteConfirm(
            player, "删除专区 - " + sec.name(),
            "将删除专区「" + sec.name() + "」及其下全部商品",
            () -> mutate(player, c -> StoreCatalogStore.deleteSection(c, sectionId, player.getName()), () -> openHome(player)),
            () -> openSectionEditor(player, sectionId)
        ), "将同时删除该专区下的全部商品", "", "&c点击确认删除");

        h.put(46, Material.ARROW, "返回专区总览", () -> openHome(player));
        h.put(52, Material.BARRIER, "&c关闭", player::closeInventory);
        h.open();
    }

    void openProductEditor(Player player, String sectionId, String productId) {
        if (!checkAdmin(player)) return;
        StoreProduct prod = menus.storeSnapshot.product(sectionId, productId);
        if (prod == null) {
            player.sendMessage(CommunityMenus.text("&c未找到该商品，已返回专区。"));
            openSectionProducts(player, sectionId, 0);
            return;
        }
        EditorHolder h = new EditorHolder(player, "编辑商品 - " + prod.productId());
        h.frame();

        List<String> previewLore = CommunityMenus.buildProductLore(player.getName(), prod);
        h.put(4, StoreIconHelper.createIconItem(prod.icon(), prod.name(), previewLore), null);

        h.put(19, Material.NAME_TAG, "&e修改商品名称", () -> askChat(
            player, "请输入新的商品名称（支持 & 颜色代码，输入 取消 放弃）：",
            text -> {
                if (text.length() > 120) {
                    player.sendMessage(CommunityMenus.text("&c商品名称不能超过 120 个字符。"));
                    openProductEditor(player, sectionId, productId);
                    return;
                }
                saveProd(player, new StoreProduct(
                    prod.sectionId(), prod.productId(), text, prod.description(), prod.icon(), prod.slot(), prod.price(),
                    prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), prod.type(), prod.value(),
                    prod.boxType(), prod.weeklyGroup(), prod.weeklyLimit(), prod.weeklyUnits(), prod.enabled(), prod.sortOrder()
                ));
            }, () -> openProductEditor(player, sectionId, productId)
        ), "当前名称： &f" + prod.name(), "", "&e点击修改！");

        List<String> descLore = new ArrayList<>();
        descLore.add("&7当前描述（共 " + prod.description().size() + " 行）：");
        if (prod.description().isEmpty()) descLore.add("&8（暂无自定义描述）");
        else for (int i = 0; i < prod.description().size(); i++) descLore.add("&8" + (i + 1) + ". &7" + prod.description().get(i));
        descLore.add("");
        descLore.add("&e左键追加描述（可用 | 分隔多行）");
        descLore.add("&c右键删除最后一行");
        descLore.add("&cShift+右键清空全部描述");
        h.putClick(20, Material.WRITABLE_BOOK, "&e编辑商品描述", click -> {
            if (click.isRightClick()) {
                List<String> next = click.isShiftClick() ? List.of() : removeLast(prod.description());
                saveProd(player, withProductDescription(prod, next));
            } else {
                askChat(player, "请输入要追加的商品描述（可用 | 分隔多行，支持 & 颜色代码，输入 取消 放弃）：", text -> {
                    List<String> next = new ArrayList<>(prod.description());
                    for (String part : text.split("\\|")) {
                        if (!part.isBlank()) next.add(part.strip());
                    }
                    saveProd(player, withProductDescription(prod, next));
                }, () -> openProductEditor(player, sectionId, productId));
            }
        }, descLore.toArray(String[]::new));

        h.putClick(21, Material.ITEM_FRAME, "&e修改商品图标", click -> {
            if (click.isShiftClick() && click.isRightClick()) {
                saveProd(player, withProductIcon(prod, StoreIconHelper.GIFT_HEAD_ICON));
            } else if (click.isLeftClick()) {
                String extracted = StoreIconHelper.extractFromHand(player.getInventory().getItemInMainHand());
                if (extracted == null) {
                    player.sendMessage(CommunityMenus.text("&c请先在主手拿着要作为图标的物品或头颅，或右键手动输入材质名。"));
                    return;
                }
                saveProd(player, withProductIcon(prod, extracted));
            } else {
                askChat(player, "请输入材质名（如 ENDER_CHEST）或自定义头颅（head:<贴图hash>），输入 取消 放弃：", text ->
                    saveProd(player, withProductIcon(prod, StoreIconHelper.normalize(text))),
                    () -> openProductEditor(player, sectionId, productId));
            }
        }, "当前图标： &f" + StoreIconHelper.describeIcon(prod.icon()),
            "", "&e左键套用主手物品或头颅", "&e右键手动输入材质或 head:<hash>", "&bShift+右键设为礼物头颅");

        h.put(22, Material.COMPASS, "&e修改商品槽位", () -> openProductSlotPicker(player, sectionId, productId),
            "当前槽位： &e" + (prod.slot() >= 9 ? "#" + prod.slot() : "自动居中"),
            "可选 9 至 44 号槽位，目标已有商品时自动互换", "", "&e点击选择位置！");

        h.put(23, Material.GOLD_INGOT, "&e修改价格（点券）", () -> askChat(
            player, "请输入新的点券价格（正整数，输入 取消 放弃）：",
            text -> {
                try {
                    int price = Integer.parseInt(text.strip());
                    if (price <= 0) throw new NumberFormatException();
                    saveProd(player, withProductPrice(prod, price));
                } catch (NumberFormatException ex) {
                    player.sendMessage(CommunityMenus.text("&c价格必须为大于 0 的整数。"));
                    openProductEditor(player, sectionId, productId);
                }
            }, () -> openProductEditor(player, sectionId, productId)
        ), "当前价格： &6" + prod.price() + " 点券", "", "&e点击修改！");

        h.put(24, Material.CLOCK, prod.allowTemporary() ? "&a支持限时点券" : "&7仅限普通点券", () -> {
            boolean nextTemp = !prod.allowTemporary();
            String nextPolicy = nextTemp ? CommunityDb.POLICY_ALLOW_TEMPORARY : CommunityDb.POLICY_STANDARD;
            saveProd(player, new StoreProduct(
                prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                prod.requiredRank(), nextTemp, nextPolicy, prod.type(), prod.value(),
                prod.boxType(), prod.weeklyGroup(), prod.weeklyLimit(), prod.weeklyUnits(), prod.enabled(), prod.sortOrder()
            ));
        }, "当前策略： " + (prod.allowTemporary() ? "&a优先消耗限时点券，不足补普通点券" : "&7仅允许普通点券购买"),
            "", "&e点击切换支付方式！");

        h.put(25, Material.DIAMOND, "&e最低会员等级", () -> {
            String nextRank = StoreCatalogStore.nextInCycle(StoreCatalogStore.RANK_ORDER, prod.requiredRank());
            saveProd(player, new StoreProduct(
                prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                nextRank, prod.allowTemporary(), prod.paymentPolicy(), prod.type(), prod.value(),
                prod.boxType(), prod.weeklyGroup(), prod.weeklyLimit(), prod.weeklyUnits(), prod.enabled(), prod.sortOrder()
            ));
        }, "当前要求： " + ("default".equals(prod.requiredRank()) ? "&f无限制" : RankGate.label(prod.requiredRank())),
            "", "&e点击切换等级要求！");

        h.put(28, Material.HOPPER, "&e切换商品类型", () -> {
            String nextType = StoreCatalogStore.nextInCycle(StoreCatalogStore.TYPE_ORDER, prod.type());
            String nextValue = prod.value();
            if (nextType.equals("PREFIX") || nextType.equals("SUFFIX")) {
                if (nextValue.matches("[0-9]+")) nextValue = "&b[" + prod.name() + "]";
            } else if (!nextValue.matches("[1-9][0-9]{0,6}")) {
                nextValue = "1";
            }
            String nextBox = "MYSTERY_BOX".equals(nextType) ? GadgetsMenuBridge.DEFAULT_BOX_TYPE : null;
            String nextIcon = "MYSTERY_GIFT".equals(nextType) ? StoreIconHelper.GIFT_HEAD_ICON : prod.icon();
            saveProd(player, new StoreProduct(
                prod.sectionId(), prod.productId(), prod.name(), prod.description(), nextIcon, prod.slot(), prod.price(),
                prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), nextType, nextValue,
                nextBox, prod.weeklyGroup(), prod.weeklyLimit(), prod.weeklyUnits(), prod.enabled(), prod.sortOrder()
            ));
        }, "当前类型： &b" + StoreCatalogStore.typeLabel(prod.type()),
            "可选：神秘之尘 / 神秘箱 / 神秘礼物 / 称号前缀 / 称号后缀 / 生存金币", "", "&e点击切换类型！");

        boolean isTitle = "PREFIX".equals(prod.type()) || "SUFFIX".equals(prod.type());
        h.put(29, Material.PAPER, isTitle ? "&e修改称号显示文本" : "&e修改发放数量", () -> askChat(
            player, isTitle ? "请输入称号内容（支持 & 颜色代码，如 &b[星海旅人]，输入 取消 放弃）："
                : "请输入发放数量（正整数，输入 取消 放弃）：",
            text -> {
                if (!isTitle && !text.strip().matches("[1-9][0-9]{0,6}")) {
                    player.sendMessage(CommunityMenus.text("&c数量必须为正整数。"));
                    openProductEditor(player, sectionId, productId);
                    return;
                }
                saveProd(player, new StoreProduct(
                    prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                    prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), prod.type(), text.strip(),
                    prod.boxType(), prod.weeklyGroup(), prod.weeklyLimit(), prod.weeklyUnits(), prod.enabled(), prod.sortOrder()
                ));
            }, () -> openProductEditor(player, sectionId, productId)
        ), (isTitle ? "当前称号： " : "当前数量： &e") + prod.value(), "", "&e点击修改！");

        if ("MYSTERY_BOX".equals(prod.type())) {
            h.put(30, Material.ENDER_CHEST, "&e神秘箱星级", () -> {
                String nextBox = StoreCatalogStore.nextInCycle(StoreCatalogStore.BOX_TYPES,
                    prod.boxType() == null ? GadgetsMenuBridge.DEFAULT_BOX_TYPE : prod.boxType());
                saveProd(player, new StoreProduct(
                    prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                    prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), prod.type(), prod.value(),
                    nextBox, prod.weeklyGroup(), prod.weeklyLimit(), prod.weeklyUnits(), prod.enabled(), prod.sortOrder()
                ));
            }, "当前星级： &e" + StoreCatalogStore.boxTypeLabel(prod.boxType()), "", "&e点击切换 1~5 星！");
        }

        h.putClick(31, Material.BOOK, "&e每周限购设置", click -> {
            if (click.isRightClick()) {
                saveProd(player, new StoreProduct(
                    prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                    prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), prod.type(), prod.value(),
                    prod.boxType(), null, 0, 1, prod.enabled(), prod.sortOrder()
                ));
            } else {
                askChat(player, "请输入限购规则，格式：限购组名:每周上限:本次占额（如 gift_week:10:1），输入 0 关闭限购，输入 取消 放弃：", text -> {
                    String s = text.strip();
                    if ("0".equals(s)) {
                        saveProd(player, new StoreProduct(
                            prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                            prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), prod.type(), prod.value(),
                            prod.boxType(), null, 0, 1, prod.enabled(), prod.sortOrder()
                        ));
                        return;
                    }
                    String[] parts = s.split(":");
                    if (parts.length < 2 || parts.length > 3 || !parts[0].matches("[a-zA-Z0-9_-]{1,60}")) {
                        player.sendMessage(CommunityMenus.text("&c格式无效，示例：gift_week:10:1 或输入 0 关闭。"));
                        openProductEditor(player, sectionId, productId);
                        return;
                    }
                    try {
                        int limit = Integer.parseInt(parts[1]);
                        int units = parts.length == 3 ? Integer.parseInt(parts[2]) : 1;
                        if (limit <= 0 || units <= 0) throw new NumberFormatException();
                        saveProd(player, new StoreProduct(
                            prod.sectionId(), prod.productId(), prod.name(), prod.description(), prod.icon(), prod.slot(), prod.price(),
                            prod.requiredRank(), prod.allowTemporary(), prod.paymentPolicy(), prod.type(), prod.value(),
                            prod.boxType(), parts[0], limit, units, prod.enabled(), prod.sortOrder()
                        ));
                    } catch (NumberFormatException ex) {
                        player.sendMessage(CommunityMenus.text("&c限购上限和占额必须为正整数。"));
                        openProductEditor(player, sectionId, productId);
                    }
                }, () -> openProductEditor(player, sectionId, productId));
            }
        }, prod.weeklyLimit() > 0
            ? "当前限购： &e" + prod.weeklyGroup() + " &7(" + prod.weeklyLimit() + "/周，本次占 " + prod.weeklyUnits() + ")"
            : "当前状态： &f不限购",
            "", "&e左键设置每周限购", "&c右键关闭限购");

        h.put(32, prod.enabled() ? Material.LIME_DYE : Material.GRAY_DYE,
            prod.enabled() ? "&a当前状态：上架中" : "&c当前状态：已下架",
            () -> saveProd(player, withProductEnabled(prod, !prod.enabled())),
            "点击切换商品上架或下架状态");

        h.put(34, Material.RED_CONCRETE, "&c删除此商品", () -> openDeleteConfirm(
            player, "删除商品 - " + prod.name(),
            "将从专区中永久删除商品「" + prod.name() + "」",
            () -> mutate(player, c -> StoreCatalogStore.deleteProduct(c, sectionId, productId, player.getName()),
                () -> openSectionProducts(player, sectionId, 0)),
            () -> openProductEditor(player, sectionId, productId)
        ), "删除后不会影响历史订单记录", "", "&c点击确认删除");

        h.put(46, Material.ARROW, "返回商品列表", () -> openSectionProducts(player, sectionId, 0));
        h.put(49, Material.ENDER_EYE, "&b预览本专区", () -> menus.store(player, sectionId, 0));
        h.put(52, Material.BARRIER, "&c关闭", player::closeInventory);
        h.open();
    }

    private void openSectionSlotPicker(Player player, String sectionId) {
        if (!checkAdmin(player)) return;
        StoreSnapshot snap = menus.storeSnapshot;
        StoreSection target = snap.section(sectionId);
        if (target == null) {
            openHome(player);
            return;
        }
        EditorHolder h = new EditorHolder(player, "选择专区槽位 - " + target.name());
        h.frame();
        h.info(4, Material.COMPASS, "&e点击下方槽位移动专区",
            "正在移动： &6" + target.name(),
            "目标槽位已有其他专区时将自动互换");

        Map<Integer, StoreSection> occupied = new HashMap<>();
        List<StoreSection> list = snap.sections();
        int[] req = new int[list.size()];
        for (int i = 0; i < list.size(); i++) req[i] = list.get(i).slot();
        int[] resolved = CommunityMenus.shopSlots(req);
        int selfResolved = -1;
        for (int i = 0; i < list.size(); i++) {
            occupied.put(resolved[i], list.get(i));
            if (list.get(i).id().equals(sectionId)) selfResolved = resolved[i];
        }

        for (int slot = 9; slot < 45; slot++) {
            int dest = slot;
            StoreSection other = occupied.get(slot);
            if (slot == selfResolved) {
                h.put(slot, Material.LIME_STAINED_GLASS_PANE, "&a当前位置 (槽位 #" + slot + ")",
                    () -> openSectionEditor(player, sectionId), "当前专区所在位置");
            } else if (other != null) {
                h.put(slot, StoreIconHelper.createIconItem(other.icon(), "&e槽位 #" + slot + " " + other.name(), List.of(
                    "&7该槽位已有其他专区", "", "&e点击与之互换槽位！"
                )), click -> mutate(player, c -> StoreCatalogStore.moveSectionSlot(c, sectionId, dest, player.getName()),
                    () -> openHome(player)));
            } else {
                h.put(slot, Material.LIGHT_GRAY_STAINED_GLASS_PANE, "&f槽位 #" + slot,
                    () -> mutate(player, c -> StoreCatalogStore.moveSectionSlot(c, sectionId, dest, player.getName()),
                        () -> openHome(player)), "点击移动到此槽位");
            }
        }
        h.put(46, Material.ARROW, "取消返回", () -> openSectionEditor(player, sectionId));
        h.put(49, Material.FEATHER, "&b改为自动居中排版",
            () -> mutate(player, c -> StoreCatalogStore.moveSectionSlot(c, sectionId, -1, player.getName()),
                () -> openHome(player)), "取消固定槽位，由系统自动居中排列");
        h.put(52, Material.BARRIER, "&c关闭", player::closeInventory);
        h.open();
    }

    private void openProductSlotPicker(Player player, String sectionId, String productId) {
        if (!checkAdmin(player)) return;
        StoreSnapshot snap = menus.storeSnapshot;
        StoreProduct target = snap.product(sectionId, productId);
        if (target == null) {
            openSectionProducts(player, sectionId, 0);
            return;
        }
        EditorHolder h = new EditorHolder(player, "选择商品槽位 - " + target.name());
        h.frame();
        h.info(4, Material.COMPASS, "&e点击下方槽位移动商品",
            "正在移动： &a" + target.name(),
            "目标槽位已有其他商品时将自动互换");

        List<StoreProduct> list = snap.productsOf(sectionId, true);
        int[] req = new int[list.size()];
        for (int i = 0; i < list.size(); i++) req[i] = list.get(i).slot();
        int[] resolved = CommunityMenus.shopSlots(req);
        Map<Integer, StoreProduct> occupied = new HashMap<>();
        int selfResolved = -1;
        for (int i = 0; i < list.size(); i++) {
            if (resolved[i] >= 9 && resolved[i] < 45) {
                occupied.put(resolved[i], list.get(i));
                if (list.get(i).productId().equals(productId)) selfResolved = resolved[i];
            }
        }

        for (int slot = 9; slot < 45; slot++) {
            int dest = slot;
            StoreProduct other = occupied.get(slot);
            if (slot == selfResolved) {
                h.put(slot, Material.LIME_STAINED_GLASS_PANE, "&a当前位置 (槽位 #" + slot + ")",
                    () -> openProductEditor(player, sectionId, productId), "当前商品所在位置");
            } else if (other != null) {
                h.put(slot, StoreIconHelper.createIconItem(other.icon(), "&e槽位 #" + slot + " " + other.name(), List.of(
                    "&7该槽位已有其他商品", "", "&e点击与之互换槽位！"
                )), click -> mutate(player, c -> StoreCatalogStore.moveProductSlot(c, sectionId, productId, dest, player.getName()),
                    () -> openSectionProducts(player, sectionId, 0)));
            } else {
                h.put(slot, Material.LIGHT_GRAY_STAINED_GLASS_PANE, "&f槽位 #" + slot,
                    () -> mutate(player, c -> StoreCatalogStore.moveProductSlot(c, sectionId, productId, dest, player.getName()),
                        () -> openSectionProducts(player, sectionId, 0)), "点击移动到此槽位");
            }
        }
        h.put(46, Material.ARROW, "取消返回", () -> openProductEditor(player, sectionId, productId));
        h.put(49, Material.FEATHER, "&b改为自动居中排版",
            () -> mutate(player, c -> StoreCatalogStore.moveProductSlot(c, sectionId, productId, -1, player.getName()),
                () -> openSectionProducts(player, sectionId, 0)), "取消固定槽位，由系统自动居中排列");
        h.put(52, Material.BARRIER, "&c关闭", player::closeInventory);
        h.open();
    }

    private void openDeleteConfirm(Player player, String title, String detail, Runnable confirm, Runnable cancel) {
        EditorHolder h = new EditorHolder(player, title);
        h.frame();
        h.put(21, Material.LIME_CONCRETE, "&c确认删除", confirm, detail, "", "&c点击立即删除！");
        h.put(23, Material.RED_CONCRETE, "&a取消返回", cancel, "取消操作并返回上一页");
        h.open();
    }

    private void promptCreateSection(Player player, int targetSlot) {
        askChat(player, "请输入新专区的英文编号（如 special，仅限字母、数字、下划线或短横线，输入 取消 放弃）：", raw -> {
            String id = raw.strip().toLowerCase(Locale.ROOT);
            if (!id.matches("[a-z0-9_-]{1,60}")) {
                player.sendMessage(CommunityMenus.text("&c专区编号格式无效，仅限英文、数字、下划线或短横线。"));
                openHome(player);
                return;
            }
            if (menus.storeSnapshot.section(id) != null) {
                player.sendMessage(CommunityMenus.text("&c专区编号 " + id + " 已存在，请更换。"));
                openHome(player);
                return;
            }
            int nextOrder = menus.storeSnapshot.sections().size();
            StoreSection created = new StoreSection(
                id, "新专区", List.of(), "CHEST", targetSlot, null, true, nextOrder
            );
            mutate(player, c -> StoreCatalogStore.saveSection(c, created, player.getName()),
                () -> openSectionEditor(player, id));
        }, () -> openHome(player));
    }

    private void promptCreateProduct(Player player, String sectionId, int targetSlot) {
        askChat(player, "请输入新商品的英文编号（如 gift_6，仅限字母、数字、下划线或短横线，输入 取消 放弃）：", raw -> {
            String id = raw.strip().toLowerCase(Locale.ROOT);
            if (!id.matches("[a-z0-9_-]{1,60}")) {
                player.sendMessage(CommunityMenus.text("&c商品编号格式无效，仅限英文、数字、下划线或短横线。"));
                openSectionProducts(player, sectionId, 0);
                return;
            }
            if (menus.storeSnapshot.product(sectionId, id) != null) {
                player.sendMessage(CommunityMenus.text("&c商品编号 " + id + " 已存在，请更换。"));
                openSectionProducts(player, sectionId, 0);
                return;
            }
            int nextOrder = menus.storeSnapshot.productsOf(sectionId, true).size();
            StoreProduct created = new StoreProduct(
                sectionId, id, "新商品", List.of(), "CHEST", targetSlot,
                50, "default", true, CommunityDb.POLICY_ALLOW_TEMPORARY,
                "MYSTERY_DUST", "100", null, null, 0, 1, false, nextOrder
            );
            mutate(player, c -> StoreCatalogStore.saveProduct(c, created, player.getName()),
                () -> openProductEditor(player, sectionId, id));
        }, () -> openSectionProducts(player, sectionId, 0));
    }

    private void saveProd(Player player, StoreProduct updated) {
        mutate(player, c -> StoreCatalogStore.saveProduct(c, updated, player.getName()),
            () -> openProductEditor(player, updated.sectionId(), updated.productId()));
    }

    private void mutate(Player player, CommunityDb.Work<StoreSnapshot> work, Runnable after) {
        menus.async(player, menus.db.tx(work), snapshot -> {
            menus.applyStoreSnapshot(snapshot, true);
            player.sendMessage(CommunityMenus.text("&a商店配置已保存并生效。"));
            if (after != null) after.run();
        });
    }

    private void askChat(Player player, String promptText, Consumer<String> onSubmit, Runnable onCancel) {
        player.closeInventory();
        chatPrompts.put(player.getUniqueId(), new ChatPrompt(
            promptText, System.currentTimeMillis() + CHAT_INPUT_TIMEOUT_MS, onSubmit, onCancel
        ));
        player.sendMessage(CommunityMenus.text("&6商店管理 &8| &e" + promptText));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent event) {
        UUID uid = event.getPlayer().getUniqueId();
        ChatPrompt prompt = chatPrompts.get(uid);
        if (prompt == null) return;
        event.setCancelled(true);
        chatPrompts.remove(uid, prompt);
        String text = PLAIN.serialize(event.message()).strip();
        Bukkit.getScheduler().runTask(menus.plugin, () -> {
            Player p = event.getPlayer();
            if (!p.isOnline()) return;
            if (System.currentTimeMillis() > prompt.expiresAt()) {
                p.sendMessage(CommunityMenus.text("&c输入已超时，操作已取消。"));
                return;
            }
            if (text.isEmpty() || text.equalsIgnoreCase("cancel") || text.equals("取消")) {
                p.sendMessage(CommunityMenus.text("&7已取消本次输入。"));
                if (prompt.onCancel() != null) prompt.onCancel().run();
                return;
            }
            prompt.onSubmit().accept(text);
        });
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof EditorHolder holder)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || holder.player != player) return;
        if (event.getClickedInventory() != event.getView().getTopInventory() || holder.busy) return;
        if (!checkAdmin(player)) {
            player.closeInventory();
            return;
        }
        Consumer<ClickType> handler = holder.handlers.get(event.getRawSlot());
        if (handler == null) return;
        holder.busy = true;
        ClickType click = event.getClick();
        Bukkit.getScheduler().runTask(menus.plugin, () -> {
            if (!player.isOnline() || player.getOpenInventory().getTopInventory() != holder.inv) return;
            holder.busy = false;
            handler.accept(click);
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof EditorHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        chatPrompts.remove(event.getPlayer().getUniqueId());
    }

    private boolean checkAdmin(Player player) {
        if (player.hasPermission("cctsystem.admin")) return true;
        player.sendMessage(menus.messages.chat("commands.no-permission"));
        return false;
    }

    private static List<String> removeLast(List<String> list) {
        if (list.isEmpty()) return List.of();
        return List.copyOf(list.subList(0, list.size() - 1));
    }

    private static StoreProduct withProductEnabled(StoreProduct p, boolean enabled) {
        return new StoreProduct(
            p.sectionId(), p.productId(), p.name(), p.description(), p.icon(), p.slot(), p.price(),
            p.requiredRank(), p.allowTemporary(), p.paymentPolicy(), p.type(), p.value(),
            p.boxType(), p.weeklyGroup(), p.weeklyLimit(), p.weeklyUnits(), enabled, p.sortOrder()
        );
    }

    private static StoreProduct withProductDescription(StoreProduct p, List<String> desc) {
        return new StoreProduct(
            p.sectionId(), p.productId(), p.name(), desc, p.icon(), p.slot(), p.price(),
            p.requiredRank(), p.allowTemporary(), p.paymentPolicy(), p.type(), p.value(),
            p.boxType(), p.weeklyGroup(), p.weeklyLimit(), p.weeklyUnits(), p.enabled(), p.sortOrder()
        );
    }

    private static StoreProduct withProductIcon(StoreProduct p, String icon) {
        return new StoreProduct(
            p.sectionId(), p.productId(), p.name(), p.description(), icon, p.slot(), p.price(),
            p.requiredRank(), p.allowTemporary(), p.paymentPolicy(), p.type(), p.value(),
            p.boxType(), p.weeklyGroup(), p.weeklyLimit(), p.weeklyUnits(), p.enabled(), p.sortOrder()
        );
    }

    private static StoreProduct withProductPrice(StoreProduct p, int price) {
        return new StoreProduct(
            p.sectionId(), p.productId(), p.name(), p.description(), p.icon(), p.slot(), price,
            p.requiredRank(), p.allowTemporary(), p.paymentPolicy(), p.type(), p.value(),
            p.boxType(), p.weeklyGroup(), p.weeklyLimit(), p.weeklyUnits(), p.enabled(), p.sortOrder()
        );
    }
}
