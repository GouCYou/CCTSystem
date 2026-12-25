package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.*;
import static cn.cctstudio.cctsystem.platform.paper.GuildProgressionService.*;
import org.junit.jupiter.api.Test;

class GuildTaskCardTest {
    private GuildTaskCard card(String key,int stage,boolean frozen) {
        return GuildTaskCard.current(new TaskSnapshot("task",key.startsWith("daily_")?"DAY":"WEEK",
            1,key,TEMPLATE_NAMES.get(key),5,5,1,stage,300,3,frozen));
    }
    @Test void allTemplatesHaveDetails() {
        for (var key:TEMPLATE_NAMES.keySet()) {
            var c=card(key,0,false);
            assertTrue(c.title().contains(TEMPLATE_NAMES.get(key)));
            assertTrue(c.rules().length>=2);
            assertFalse(String.join("",c.rules()).contains("完成指定项目"));
            assertEquals("&e进行中",c.state());
        }
    }
    @Test void onlyTogetherHasTwoStages() {
        assertEquals("&e第一阶段已完成",card(DAILY_TOGETHER,1,false).state());
        assertEquals(2,card(DAILY_TOGETHER,1,false).payout().length);
        assertEquals("&a已完成",card(DAILY_TOGETHER,2,false).state());
        assertEquals("&a已完成",card(DAILY_COMMISSION,1,false).state());
        assertEquals("&a已完成",card(WEEKLY_WAR,1,false).state());
        assertEquals("&c已冻结",card(PROJ_DAILY_COOP,0,true).state());
    }
}
