package cn.cctstudio.cctsystem.platform.paper;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * 点券商店 MySQL 单一数据源仓储（全服 6 个 Paper 实例与官网共享目录）。
 * <p>通过 cct_store_meta.catalog_version 实现 5 秒轻量轮询同步，
 * 并在首次启动表为空时自动从 store.yml 无损导入现有专区与商品。
 */
final class StoreCatalogStore {
    static final Set<String> VALID_TYPES = Set.of(
        "MYSTERY_DUST", "MYSTERY_BOX", "MYSTERY_GIFT", "PREFIX", "SUFFIX", "SURVIVAL_COINS"
    );
    static final List<String> TYPE_ORDER = List.of(
        "MYSTERY_DUST", "MYSTERY_BOX", "MYSTERY_GIFT", "PREFIX", "SUFFIX", "SURVIVAL_COINS"
    );
    static final List<String> BOX_TYPES = List.of(
        "NORMAL_MYSTERY_BOX_5", "NORMAL_MYSTERY_BOX_4", "NORMAL_MYSTERY_BOX_3",
        "NORMAL_MYSTERY_BOX_2", "NORMAL_MYSTERY_BOX_1"
    );
    static final List<String> RANK_ORDER = List.of("default", "vip", "vip_plus", "mvp", "mvp_plus");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() { };

    record StoreSection(
        String id,
        String name,
        List<String> description,
        String icon,
        int slot,
        String action,
        boolean enabled,
        int sortOrder
    ) {
        StoreSection {
            id = id == null ? "" : id.strip();
            name = (name == null || name.isBlank()) ? id : name.strip();
            description = sanitizeLines(description);
            icon = StoreIconHelper.normalize(icon);
            slot = (slot >= 9 && slot <= 44) ? slot : -1;
            action = (action == null || action.isBlank()) ? null : action.strip();
        }
        boolean isMembership() {
            return "membership".equalsIgnoreCase(action);
        }
    }

    record StoreProduct(
        String sectionId,
        String productId,
        String name,
        List<String> description,
        String icon,
        int slot,
        int price,
        String requiredRank,
        boolean allowTemporary,
        String paymentPolicy,
        String type,
        String value,
        String boxType,
        String weeklyGroup,
        int weeklyLimit,
        int weeklyUnits,
        boolean enabled,
        int sortOrder
    ) {
        StoreProduct {
            sectionId = sectionId == null ? "" : sectionId.strip();
            productId = productId == null ? "" : productId.strip();
            name = (name == null || name.isBlank()) ? productId : name.strip();
            description = sanitizeLines(description);
            icon = StoreIconHelper.normalize(icon);
            slot = (slot >= 9 && slot <= 44) ? slot : -1;
            requiredRank = RankGate.normalize(requiredRank == null ? "default" : requiredRank);
            type = type == null ? "" : type.strip().toUpperCase(Locale.ROOT);
            value = value == null ? "" : value.strip();
            if (paymentPolicy == null || paymentPolicy.isBlank()) {
                paymentPolicy = allowTemporary ? CommunityDb.POLICY_ALLOW_TEMPORARY : CommunityDb.POLICY_STANDARD;
            } else {
                paymentPolicy = paymentPolicy.strip().toUpperCase(Locale.ROOT);
            }
            if (CommunityDb.POLICY_ACTIVITY_ONLY.equals(paymentPolicy)) allowTemporary = false;
            else if (allowTemporary) paymentPolicy = CommunityDb.POLICY_ALLOW_TEMPORARY;
            else paymentPolicy = CommunityDb.POLICY_STANDARD;
            boxType = (boxType == null || boxType.isBlank()) ? null : boxType.strip().toUpperCase(Locale.ROOT);
            if ("MYSTERY_BOX".equals(type) && boxType == null) boxType = GadgetsMenuBridge.DEFAULT_BOX_TYPE;
            if (!"MYSTERY_BOX".equals(type)) boxType = null;
            weeklyGroup = (weeklyGroup == null || weeklyGroup.isBlank()) ? null : weeklyGroup.strip();
            if (weeklyLimit <= 0 || weeklyGroup == null) {
                weeklyGroup = null;
                weeklyLimit = 0;
                weeklyUnits = 1;
            } else if (weeklyUnits <= 0) {
                weeklyUnits = 1;
            }
        }

        String sku() {
            return sectionId + "." + productId;
        }

        boolean validForSale() {
            if (price <= 0 || !sku().matches("[a-zA-Z0-9_-]{1,60}\\.[a-zA-Z0-9_-]{1,60}")) return false;
            if (!VALID_TYPES.contains(type) || value.isBlank()) return false;
            if (Set.of("PREFIX", "SUFFIX").contains(type)) return value.length() <= 255;
            return value.matches("[1-9][0-9]{0,6}");
        }
    }

    record StoreSnapshot(
        long version,
        List<StoreSection> sections,
        List<StoreProduct> products
    ) {
        static final StoreSnapshot EMPTY = new StoreSnapshot(0L, List.of(), List.of());

        StoreSnapshot {
            sections = List.copyOf(sections);
            products = List.copyOf(products);
        }

        StoreSection section(String id) {
            if (id == null) return null;
            for (StoreSection s : sections) {
                if (s.id().equals(id)) return s;
            }
            return null;
        }

        List<StoreProduct> productsOf(String sectionId, boolean includeDisabled) {
            List<StoreProduct> out = new ArrayList<>();
            for (StoreProduct p : products) {
                if (p.sectionId().equals(sectionId) && (includeDisabled || p.enabled())) {
                    out.add(p);
                }
            }
            return out;
        }

        StoreProduct product(String sectionId, String productId) {
            for (StoreProduct p : products) {
                if (p.sectionId().equals(sectionId) && p.productId().equals(productId)) return p;
            }
            return null;
        }

        List<StoreSection> visibleSections() {
            List<StoreSection> out = new ArrayList<>();
            for (StoreSection s : sections) {
                if (!s.enabled()) continue;
                if (s.isMembership() || !productsOf(s.id(), false).isEmpty()) {
                    out.add(s);
                }
            }
            return out;
        }

        Map<String, String> titleRequiredRanks() {
            Map<String, String> map = new LinkedHashMap<>();
            for (StoreProduct p : products) {
                map.put(p.sku(), p.requiredRank());
            }
            return Collections.unmodifiableMap(map);
        }
    }

    private StoreCatalogStore() { }

    static List<String> sanitizeLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            if (line == null) continue;
            String trimmed = line.stripTrailing();
            if (!trimmed.isBlank()) out.add(trimmed);
        }
        return List.copyOf(out);
    }

    static String encodeLines(List<String> lines) {
        try {
            return JSON.writeValueAsString(sanitizeLines(lines));
        } catch (Exception ex) {
            return "[]";
        }
    }

    static List<String> decodeLines(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        String trimmed = raw.strip();
        if (trimmed.startsWith("[")) {
            try {
                return sanitizeLines(JSON.readValue(trimmed, STRING_LIST));
            } catch (Exception ignored) {
                return List.of();
            }
        }
        return sanitizeLines(List.of(trimmed.split("\\r?\\n")));
    }

    static List<String> readDescription(ConfigurationSection cfg, String base) {
        if (cfg.isList(base + "description")) {
            return sanitizeLines(cfg.getStringList(base + "description"));
        }
        if (cfg.isList(base + "lore")) {
            return sanitizeLines(cfg.getStringList(base + "lore"));
        }
        String single = cfg.getString(base + "description", "");
        if (single == null || single.isBlank()) return List.of();
        return sanitizeLines(List.of(single.split("\\r?\\n")));
    }

    static StoreSnapshot fromYaml(YamlConfiguration cfg) {
        if (cfg == null) return StoreSnapshot.EMPTY;
        ConfigurationSection sectionsNode = cfg.getConfigurationSection("sections");
        if (sectionsNode == null) return StoreSnapshot.EMPTY;
        List<StoreSection> sections = new ArrayList<>();
        List<StoreProduct> products = new ArrayList<>();
        int secOrder = 0;
        for (String secId : sectionsNode.getKeys(false)) {
            if (!sectionsNode.isConfigurationSection(secId)) continue;
            String root = "sections." + secId + ".";
            String icon = cfg.getString(root + "icon", cfg.getString(root + "material", "NAME_TAG"));
            sections.add(new StoreSection(
                secId,
                cfg.getString(root + "name", secId),
                readDescription(cfg, root),
                icon,
                cfg.getInt(root + "slot", -1),
                cfg.getString(root + "action", null),
                cfg.getBoolean(root + "enabled", true),
                secOrder++
            ));
            ConfigurationSection prodNode = cfg.getConfigurationSection(root + "products");
            if (prodNode == null) continue;
            int prodOrder = 0;
            for (String prodId : prodNode.getKeys(false)) {
                String base = root + "products." + prodId + ".";
                boolean allowTemp = cfg.getBoolean(base + "allow-temporary", false);
                String policy = cfg.getString(base + "payment-policy",
                    allowTemp ? CommunityDb.POLICY_ALLOW_TEMPORARY : CommunityDb.POLICY_STANDARD);
                String prodIcon = cfg.getString(base + "icon", cfg.getString(base + "material", "NAME_TAG"));
                products.add(new StoreProduct(
                    secId,
                    prodId,
                    cfg.getString(base + "name", prodId),
                    readDescription(cfg, base),
                    prodIcon,
                    cfg.getInt(base + "slot", -1),
                    cfg.getInt(base + "price", 1),
                    cfg.getString(base + "required-rank", "default"),
                    allowTemp,
                    policy,
                    cfg.getString(base + "type", ""),
                    cfg.getString(base + "value", ""),
                    cfg.getString(base + "box-type", null),
                    cfg.getString(base + "weekly-group", null),
                    cfg.getInt(base + "weekly-limit", 0),
                    cfg.getInt(base + "weekly-units", 1),
                    cfg.getBoolean(base + "enabled", true),
                    prodOrder++
                ));
            }
        }
        return new StoreSnapshot(0L, sections, products);
    }

    static long readVersion(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT catalog_version FROM cct_store_meta WHERE id=1");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    static StoreSnapshot seedIfEmptyAndLoad(Connection c, YamlConfiguration seedYaml, String actor) throws SQLException {
        try (PreparedStatement ensure = c.prepareStatement(
            "INSERT IGNORE INTO cct_store_meta(id, catalog_version, updated_by) VALUES (1, 1, 'system')")) {
            ensure.executeUpdate();
        }
        String metaUpdatedBy = null;
        try (PreparedStatement lock = c.prepareStatement("SELECT catalog_version, updated_by FROM cct_store_meta WHERE id=1 FOR UPDATE");
             ResultSet rs = lock.executeQuery()) {
            if (rs.next()) metaUpdatedBy = rs.getString(2);
        }
        int existing;
        try (PreparedStatement count = c.prepareStatement("SELECT COUNT(*) FROM cct_store_sections");
             ResultSet rs = count.executeQuery()) {
            existing = rs.next() ? rs.getInt(1) : 0;
        }
        boolean neverEdited = metaUpdatedBy == null || "system".equals(metaUpdatedBy) || "seed".equals(metaUpdatedBy);
        if (existing == 0 && neverEdited && seedYaml != null) {
            StoreSnapshot seeded = fromYaml(seedYaml);
            for (StoreSection sec : seeded.sections()) {
                upsertSectionRow(c, sec, actor);
            }
            for (StoreProduct prod : seeded.products()) {
                upsertProductRow(c, prod, actor);
            }
            bumpVersion(c, actor);
        }
        return load(c);
    }

    static StoreSnapshot load(Connection c) throws SQLException {
        long version = readVersion(c);
        List<StoreSection> sections = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
            SELECT section_id, name, description_json, icon, slot, action, enabled, sort_order
            FROM cct_store_sections
            ORDER BY sort_order ASC, section_id ASC
            """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                sections.add(new StoreSection(
                    rs.getString(1),
                    rs.getString(2),
                    decodeLines(rs.getString(3)),
                    rs.getString(4),
                    rs.getInt(5),
                    rs.getString(6),
                    rs.getBoolean(7),
                    rs.getInt(8)
                ));
            }
        }
        List<StoreProduct> products = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("""
            SELECT section_id, product_id, name, description_json, icon, slot, price,
                   required_rank, allow_temporary, payment_policy, product_type, product_value,
                   box_type, weekly_group, weekly_limit, weekly_units, enabled, sort_order
            FROM cct_store_products
            ORDER BY section_id ASC, sort_order ASC, product_id ASC
            """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                products.add(new StoreProduct(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    decodeLines(rs.getString(4)),
                    rs.getString(5),
                    rs.getInt(6),
                    rs.getInt(7),
                    rs.getString(8),
                    rs.getBoolean(9),
                    rs.getString(10),
                    rs.getString(11),
                    rs.getString(12),
                    rs.getString(13),
                    rs.getString(14),
                    rs.getInt(15),
                    rs.getInt(16),
                    rs.getBoolean(17),
                    rs.getInt(18)
                ));
            }
        }
        return new StoreSnapshot(version, sections, products);
    }

    static StoreSnapshot saveSection(Connection c, StoreSection section, String actor) throws SQLException {
        CommunityDb.check(section.id().matches("[a-zA-Z0-9_-]{1,60}"), "专区编号仅限英文、数字、下划线或短横线（1-60字）");
        upsertSectionRow(c, section, actor);
        bumpVersion(c, actor);
        return load(c);
    }

    static StoreSnapshot moveSectionSlot(Connection c, String sectionId, int targetSlot, String actor) throws SQLException {
        int clamped = (targetSlot >= 9 && targetSlot <= 44) ? targetSlot : -1;
        int currentSlot = -1;
        try (PreparedStatement ps = c.prepareStatement("SELECT slot FROM cct_store_sections WHERE section_id=? FOR UPDATE")) {
            ps.setString(1, sectionId);
            try (ResultSet rs = ps.executeQuery()) {
                CommunityDb.check(rs.next(), "找不到该专区");
                currentSlot = rs.getInt(1);
            }
        }
        if (clamped >= 9) {
            try (PreparedStatement swap = c.prepareStatement(
                "UPDATE cct_store_sections SET slot=?, updated_by=? WHERE slot=? AND section_id<>?")) {
                swap.setInt(1, currentSlot);
                swap.setString(2, actor);
                swap.setInt(3, clamped);
                swap.setString(4, sectionId);
                swap.executeUpdate();
            }
        }
        try (PreparedStatement upd = c.prepareStatement(
            "UPDATE cct_store_sections SET slot=?, updated_by=? WHERE section_id=?")) {
            upd.setInt(1, clamped);
            upd.setString(2, actor);
            upd.setString(3, sectionId);
            upd.executeUpdate();
        }
        bumpVersion(c, actor);
        return load(c);
    }

    static StoreSnapshot deleteSection(Connection c, String sectionId, String actor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM cct_store_sections WHERE section_id=?")) {
            ps.setString(1, sectionId);
            ps.executeUpdate();
        }
        bumpVersion(c, actor);
        return load(c);
    }

    static StoreSnapshot saveProduct(Connection c, StoreProduct product, String actor) throws SQLException {
        CommunityDb.check(product.sectionId().matches("[a-zA-Z0-9_-]{1,60}"), "专区编号无效");
        CommunityDb.check(product.productId().matches("[a-zA-Z0-9_-]{1,60}"), "商品编号仅限英文、数字、下划线或短横线（1-60字）");
        CommunityDb.check(product.price() > 0, "商品价格必须大于 0");
        CommunityDb.check(VALID_TYPES.contains(product.type()), "商品类型无效");
        if (Set.of("PREFIX", "SUFFIX").contains(product.type())) {
            CommunityDb.check(!product.value().isBlank() && product.value().length() <= 255, "称号内容不能为空且不超过 255 字");
        } else {
            CommunityDb.check(product.value().matches("[1-9][0-9]{0,6}"), "商品数量必须为正整数");
        }
        upsertProductRow(c, product, actor);
        bumpVersion(c, actor);
        return load(c);
    }

    static StoreSnapshot moveProductSlot(Connection c, String sectionId, String productId, int targetSlot, String actor) throws SQLException {
        int clamped = (targetSlot >= 9 && targetSlot <= 44) ? targetSlot : -1;
        int currentSlot = -1;
        try (PreparedStatement ps = c.prepareStatement(
            "SELECT slot FROM cct_store_products WHERE section_id=? AND product_id=? FOR UPDATE")) {
            ps.setString(1, sectionId);
            ps.setString(2, productId);
            try (ResultSet rs = ps.executeQuery()) {
                CommunityDb.check(rs.next(), "找不到该商品");
                currentSlot = rs.getInt(1);
            }
        }
        if (clamped >= 9) {
            try (PreparedStatement swap = c.prepareStatement(
                "UPDATE cct_store_products SET slot=?, updated_by=? WHERE section_id=? AND slot=? AND product_id<>?")) {
                swap.setInt(1, currentSlot);
                swap.setString(2, actor);
                swap.setString(3, sectionId);
                swap.setInt(4, clamped);
                swap.setString(5, productId);
                swap.executeUpdate();
            }
        }
        try (PreparedStatement upd = c.prepareStatement(
            "UPDATE cct_store_products SET slot=?, updated_by=? WHERE section_id=? AND product_id=?")) {
            upd.setInt(1, clamped);
            upd.setString(2, actor);
            upd.setString(3, sectionId);
            upd.setString(4, productId);
            upd.executeUpdate();
        }
        bumpVersion(c, actor);
        return load(c);
    }

    static StoreSnapshot deleteProduct(Connection c, String sectionId, String productId, String actor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "DELETE FROM cct_store_products WHERE section_id=? AND product_id=?")) {
            ps.setString(1, sectionId);
            ps.setString(2, productId);
            ps.executeUpdate();
        }
        bumpVersion(c, actor);
        return load(c);
    }

    private static void upsertSectionRow(Connection c, StoreSection s, String actor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
            INSERT INTO cct_store_sections(section_id, name, description_json, icon, slot, action, enabled, sort_order, updated_by)
            VALUES (?,?,?,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE
                name=VALUES(name),
                description_json=VALUES(description_json),
                icon=VALUES(icon),
                slot=VALUES(slot),
                action=VALUES(action),
                enabled=VALUES(enabled),
                sort_order=VALUES(sort_order),
                updated_by=VALUES(updated_by)
            """)) {
            ps.setString(1, s.id());
            ps.setString(2, s.name());
            ps.setString(3, encodeLines(s.description()));
            ps.setString(4, s.icon());
            ps.setInt(5, s.slot());
            ps.setString(6, s.action());
            ps.setBoolean(7, s.enabled());
            ps.setInt(8, s.sortOrder());
            ps.setString(9, actor);
            ps.executeUpdate();
        }
    }

    private static void upsertProductRow(Connection c, StoreProduct p, String actor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("""
            INSERT INTO cct_store_products(
                section_id, product_id, name, description_json, icon, slot, price,
                required_rank, allow_temporary, payment_policy, product_type, product_value,
                box_type, weekly_group, weekly_limit, weekly_units, enabled, sort_order, updated_by
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON DUPLICATE KEY UPDATE
                name=VALUES(name),
                description_json=VALUES(description_json),
                icon=VALUES(icon),
                slot=VALUES(slot),
                price=VALUES(price),
                required_rank=VALUES(required_rank),
                allow_temporary=VALUES(allow_temporary),
                payment_policy=VALUES(payment_policy),
                product_type=VALUES(product_type),
                product_value=VALUES(product_value),
                box_type=VALUES(box_type),
                weekly_group=VALUES(weekly_group),
                weekly_limit=VALUES(weekly_limit),
                weekly_units=VALUES(weekly_units),
                enabled=VALUES(enabled),
                sort_order=VALUES(sort_order),
                updated_by=VALUES(updated_by)
            """)) {
            ps.setString(1, p.sectionId());
            ps.setString(2, p.productId());
            ps.setString(3, p.name());
            ps.setString(4, encodeLines(p.description()));
            ps.setString(5, p.icon());
            ps.setInt(6, p.slot());
            ps.setInt(7, p.price());
            ps.setString(8, p.requiredRank());
            ps.setBoolean(9, p.allowTemporary());
            ps.setString(10, p.paymentPolicy());
            ps.setString(11, p.type());
            ps.setString(12, p.value());
            ps.setString(13, p.boxType());
            ps.setString(14, p.weeklyGroup());
            ps.setInt(15, p.weeklyLimit());
            ps.setInt(16, p.weeklyUnits());
            ps.setBoolean(17, p.enabled());
            ps.setInt(18, p.sortOrder());
            ps.setString(19, actor);
            ps.executeUpdate();
        }
    }

    private static void bumpVersion(Connection c, String actor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
            "INSERT INTO cct_store_meta(id, catalog_version, updated_by) VALUES (1, 1, ?) "
                + "ON DUPLICATE KEY UPDATE catalog_version = catalog_version + 1, updated_by = VALUES(updated_by)")) {
            ps.setString(1, actor);
            ps.executeUpdate();
        }
    }

    static String typeLabel(String type) {
        if (type == null) return "未知";
        return switch (type.toUpperCase(Locale.ROOT)) {
            case "MYSTERY_DUST" -> "神秘之尘";
            case "MYSTERY_BOX" -> "神秘箱";
            case "MYSTERY_GIFT" -> "神秘礼物";
            case "PREFIX" -> "称号前缀";
            case "SUFFIX" -> "称号后缀";
            case "SURVIVAL_COINS" -> "生存金币";
            default -> type;
        };
    }

    static String boxTypeLabel(String boxType) {
        if (boxType == null) return "五星神秘箱";
        return switch (boxType.toUpperCase(Locale.ROOT)) {
            case "NORMAL_MYSTERY_BOX_1" -> "一星神秘箱";
            case "NORMAL_MYSTERY_BOX_2" -> "二星神秘箱";
            case "NORMAL_MYSTERY_BOX_3" -> "三星神秘箱";
            case "NORMAL_MYSTERY_BOX_4" -> "四星神秘箱";
            case "NORMAL_MYSTERY_BOX_5" -> "五星神秘箱";
            default -> boxType;
        };
    }

    static String nextInCycle(List<String> order, String current) {
        int idx = order.indexOf(current);
        return order.get((idx + 1) % order.size());
    }
}
