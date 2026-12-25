package cn.cctstudio.cctsystem.platform.paper;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CommunityNetworkFormattingTest {
    @Test
    void parsesLuckPermsPrefixesAndFormatsTitledNames() {
        assertEquals(110, CommunityNetwork.parseLpPrefixPriority("prefix.110.&4[服主] "));
        assertEquals("&4[服主] ", CommunityNetwork.parseLpPrefixPermission("prefix.110.&4[服主] "));
        assertEquals("[服主]", CommunityNetwork.plainTitle(CommunityNetwork.parseLpPrefixPermission("prefix.110.&4[服主] ")));
        assertEquals("[MVP+]", CommunityNetwork.plainTitle(CommunityNetwork.parseLpPrefixPermission("prefix.90.&6[MVP&e+&6] ")));
        assertEquals("", CommunityNetwork.plainTitle(CommunityNetwork.parseLpPrefixPermission("prefix.50.&7")));

        assertEquals("[服主]", CommunityNetwork.builtinTitle("owner"));
        assertEquals("[管理员]", CommunityNetwork.builtinTitle("admin"));
        assertEquals("[客服]", CommunityNetwork.builtinTitle("mod"));
        assertEquals("[志愿者]", CommunityNetwork.builtinTitle("helper"));
        assertEquals("[MVP+]", CommunityNetwork.builtinTitle("mvp_plus"));
        assertEquals("[VIP+]", CommunityNetwork.builtinTitle("vip+"));
        assertEquals("", CommunityNetwork.builtinTitle("default"));

        assertEquals("[MVP+] XiaoLin", CommunityNetwork.formatTitledName("[MVP+]", "XiaoLin"));
        assertEquals("www_YZY", CommunityNetwork.formatTitledName("", "www_YZY"));
        assertEquals("www_YZY", CommunityNetwork.formatTitledName(null, "www_YZY"));

        assertEquals(20.0, CommunityNetwork.clampTps(20.05));
        assertEquals(19.8, CommunityNetwork.clampTps(19.8));
        assertEquals(0.0, CommunityNetwork.clampTps(-1.0));
        assertEquals(0.0, CommunityNetwork.clampTps(Double.NaN));
        assertEquals(0.0, CommunityNetwork.clampMspt(-5.0));
        assertEquals(18.6, CommunityNetwork.clampMspt(18.6));
        assertEquals("20.0", CommunityNetwork.formatDecimal(20.0));
        assertEquals("4.2", CommunityNetwork.formatDecimal(4.24));
    }
}
