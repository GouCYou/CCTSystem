package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.cctstudio.cctsystem.platform.paper.StoreCatalogStore.StoreProduct;
import cn.cctstudio.cctsystem.platform.paper.StoreCatalogStore.StoreSection;
import cn.cctstudio.cctsystem.platform.paper.StoreCatalogStore.StoreSnapshot;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

final class StoreCatalogTest {
    @Test
    void parsesBundledStoreYamlWithUnifiedDescriptionsAndGiftHead() throws Exception {
        Path storeYml = Path.of("../cctsystem-distribution/src/main/resources/store.yml");
        YamlConfiguration cfg = new YamlConfiguration();
        try (var reader = new InputStreamReader(Files.newInputStream(storeYml), StandardCharsets.UTF_8)) {
            cfg.load(reader);
        }
        StoreSnapshot snap = StoreCatalogStore.fromYaml(cfg);
        assertEquals(3, snap.sections().size());

        StoreSection cosmetics = snap.section("cosmetics");
        assertNotNull(cosmetics);
        assertFalse(cosmetics.description().isEmpty());

        List<StoreProduct> prods = snap.productsOf("cosmetics", false);
        assertEquals(15, prods.size());

        StoreProduct gift1 = snap.product("cosmetics", "gift_1");
        assertNotNull(gift1);
        assertEquals(38, gift1.slot());
        assertEquals(80, gift1.price());
        assertTrue(gift1.allowTemporary());
        assertEquals(CommunityDb.POLICY_ALLOW_TEMPORARY, gift1.paymentPolicy());
        assertEquals("MYSTERY_GIFT", gift1.type());
        assertEquals("1", gift1.value());
        assertEquals(StoreIconHelper.GIFT_HEAD_ICON, gift1.icon());
        assertEquals(2, gift1.description().size());

        var webCatalog = CommunityWeb.catalog(snap, "v1");
        assertEquals(15, webCatalog.size());
        assertEquals(StoreIconHelper.GIFT_HEAD_ICON, webCatalog.get("cosmetics.gift_1").icon());
        assertEquals(2, webCatalog.get("cosmetics.gift_1").description().size());
    }

    @Test
    void buildsUnifiedProductLoreAndIconHelpers() {
        String hash = "d2ac1c51807e261c12c4f2adbad36b8b2c497c277f7223ec244cb4608c59c";
        String encoded = StoreIconHelper.encodeHeadTexture(hash);
        assertNotNull(encoded);
        String decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        assertTrue(decoded.contains("http://textures.minecraft.net/texture/" + hash));
        assertEquals(hash, StoreIconHelper.compactHeadValue(encoded));

        StoreProduct gift = new StoreProduct(
            "cosmetics", "gift_1", "神秘礼物 ×1",
            List.of("可在大厅神秘宝库的礼物仓库中赠送给好友", "每份含 5 个随机赠礼神秘箱"),
            StoreIconHelper.GIFT_HEAD_ICON, 38, 80, "default", true, CommunityDb.POLICY_ALLOW_TEMPORARY,
            "MYSTERY_GIFT", "1", null, null, 0, 1, true, 0
        );
        List<String> lore = CommunityMenus.buildProductLore("Steve", gift);
        assertTrue(lore.get(0).contains("可在大厅神秘宝库的礼物仓库中赠送给好友"));
        assertTrue(lore.stream().anyMatch(l -> l.contains("1 个神秘礼物")));
        assertTrue(lore.stream().anyMatch(l -> l.contains("购买后在大厅直接自动到账")));
        assertTrue(lore.stream().anyMatch(l -> l.contains("80 点券")));
        assertTrue(lore.stream().anyMatch(l -> l.contains("支持限时点券")));

        // 超出 20 个商品时自动排位不会越界 9..44
        int[] req = new int[28];
        java.util.Arrays.fill(req, -1);
        int[] slots = CommunityMenus.shopSlots(req);
        assertEquals(28, slots.length);
        for (int s : slots) {
            assertTrue(s >= 9 && s < 45, "slot out of range: " + s);
        }
    }
}
