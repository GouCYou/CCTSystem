package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class ProfileAndDuelsTest {
    @Test void oneDecimalAndColorSources(){
        assertEquals("5.2",ProfileStats.decimal("5.200000000000001",false));
        assertEquals("12,912.4",ProfileStats.decimal("§e12,912.40$",true));
        assertEquals("18.0",ProfileStats.decimal("18",false));
        assertEquals("2.4",ProfileStats.decimal("2.35",false));
        assertEquals("—",ProfileStats.decimal("%aureliumskills_health%",false));
        assertEquals("aureliumskills_luck",ProfileStats.source("luck"));
        assertNull(ProfileStats.source("playerpoints_points"));
        assertEquals(6,ProfileStats.LABELS.size());
    }
    @Test void onlyLocalPlayersAndCurrentLeader(){
        UUID a=UUID.randomUUID(),b=UUID.randomUUID(),c=UUID.randomUUID();
        String[] ab={a.toString(),b.toString()},ac={a.toString(),c.toString()},ba={b.toString(),a.toString()};
        var original=List.of(ab,ac);
        assertTrue(DuelParty.localTeams(original,Set.of(b,c)).isEmpty());
        assertEquals(Map.of(a,Set.of(a,b)),DuelParty.localTeams(original,Set.of(a,b)));
        assertTrue(DuelParty.localTeams(original,Set.of(a)).isEmpty());
        assertEquals(Map.of(b,Set.of(b,a)),DuelParty.localTeams(Collections.singletonList(ba),Set.of(a,b,c)));
    }
    @Test void capIncludesCaptainAndCommandsDoNotStealInvites(){
        var ids=new HashSet<UUID>();
        for(int i=0;i<10;i++)ids.add(UUID.randomUUID());
        assertFalse(DuelParty.oversized(ids,10));
        ids.add(UUID.randomUUID());
        assertTrue(DuelParty.oversized(ids,10));
        assertTrue(DuelParty.isFightCommand("FIGHT"));
        assertTrue(DuelParty.isFightCommand("match"));
        assertFalse(DuelParty.isFightCommand("invite"));
        assertFalse(DuelParty.isFightCommand("GouC"));
    }
}
