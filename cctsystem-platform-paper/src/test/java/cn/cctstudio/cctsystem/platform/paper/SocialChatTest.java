package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import net.kyori.adventure.text.Component;

class SocialChatTest {
    static List<String> commands(Component c){
        List<String> result=new ArrayList<>();
        if(c.clickEvent()!=null)result.add(c.clickEvent().value());
        c.children().forEach(child->result.addAll(commands(child)));
        return result;
    }
    @Test void chat(){
        assertEquals(List.of("/cct party accept Alex","/cct party deny Alex"),commands(SocialChat.message("@party|Alex")));
        assertEquals(List.of("/cct party jump Alex"),commands(SocialChat.message("@summon|Alex")));
        assertTrue(SocialChat.message("@partyOff|Alex").toString().contains("下线了"));
        assertTrue(SocialChat.message("@partyOn|Alex").toString().contains("上线了"));
        assertTrue(commands(SocialChat.message("[公会] Steve » @party|Alex")).isEmpty());
        assertTrue(commands(SocialChat.message("@party|Alex kick Bob")).isEmpty());
        assertEquals(3,commands(SocialChat.message("@friend|Alex")).size());
        var rows=new ArrayList<String[]>();
        for(int n=1;n<=9;n++)rows.add(new String[]{"A"+n,"离线","friends view A"+n});
        rows.add(new String[]{"B","已申请","friends view B"});
        assertEquals(List.of("/cct friends list 1","/cct friends view A9","/cct friends requests"),commands(SocialChat.roster("friends",rows,"2")));
        assertEquals(List.of("/cct guild manage Alex"),commands(SocialChat.roster("guild",Collections.singletonList(new String[]{"Alex","admin","guild manage Alex"}),"")));
    }
    @Test void shortcuts(){
        assertArrayEquals(new String[]{"party","invite","Alex"},SocialRows.normalize(new String[]{"party","Alex"}));
        for(String cmd:List.of("invite","promote","demote","kick","transfer","accept")){
            var args=new String[]{"party",cmd,"Alex"};
            assertArrayEquals(args,SocialRows.normalize(args));
        }
        assertEquals("roster",SocialRows.normalize(new String[]{"guild","list"})[1]);
        assertEquals("list",SocialRows.normalize(new String[]{"friends","list"})[1]);
    }

    @Test void helpAndChat(){
        for(String kind:List.of("friends","party","guild")){
            var lines=SocialChat.help(kind);
            assertTrue(commands(lines).size()>=10);
            assertTrue(commands(lines).stream().allMatch(x->x.startsWith("/")&&x.endsWith(" ")));
        }
        var line=SocialChat.message("!guild|&b[MVP] Alex|hello | &4text");
        assertTrue(commands(line).isEmpty());
        assertTrue(line.toString().contains("hello | &4text"));
        assertTrue(SocialChat.message("@friend|Alex",Component.text("[MVP+] Alex")).toString().contains("[MVP+] Alex"));
        assertEquals("Alex",SocialChat.actor("@guild|星辰|Alex"));
        assertEquals("",SocialChat.actor("@guild|星辰"));
        var invite=SocialChat.message("@guild|星辰|Alex",Component.text("[MVP+] Alex"));
        assertEquals(List.of("/cct guild accept 星辰","/cct guild deny 星辰"),commands(invite));
        assertTrue(invite.toString().contains("[MVP+] Alex")&&invite.toString().contains("星辰")&&invite.toString().contains("aqua"));
    }
    @Test void configuredSlotsAndGuildGate(){
        var positions=CommunityMenus.shopSlots(new int[]{-1,19,19,45,9,44,4});
        assertEquals(19,positions[1]);
        assertEquals(9,positions[4]);
        assertEquals(44,positions[5]);
        assertEquals(7,Arrays.stream(positions).distinct().count());
        assertTrue(Arrays.stream(positions).allMatch(i->i>=9&&i<45));
        assertFalse(CommunityMenus.bar(new String[]{"1","0","0"}).contains("未设置目标"));
        assertTrue(RankGate.allows("mvp",CommunityDb.GUILD_RANK));
        assertTrue(RankGate.allows("helper",CommunityDb.GUILD_RANK));
        assertTrue(RankGate.allows("mod","mvpp"));
        assertTrue(RankGate.allows("admin","mvpp"));
        assertTrue(RankGate.allows("owner","mvpp"));
        assertFalse(RankGate.allows("vip_plus",CommunityDb.GUILD_RANK));
    }
    @Test void ranksAndLayout(){
        assertTrue(RankGate.allows("vip_plus","vip"));
        assertTrue(RankGate.allows("mvpp","MVP+"));
        assertFalse(RankGate.allows("mvp","mvpp"));
        assertFalse(RankGate.allows("mvpp","invalid"));
        assertTrue(RankGate.allows("default",""));
        assertEquals(List.of("default","vip","vip","vip","mvp","mvp","mvp","mvpp","mvpp","mvpp"),
            Arrays.stream(MentionColorPreset.values()).map(MentionColorPreset::requiredRank).toList());
        assertTrue(CommunityMenus.bar(new String[]{"1","50","100"}).contains("■".repeat(8)+"&7"+"■".repeat(8)));
        for(int count=1;count<=20;count++){
            var slots=new HashSet<Integer>();
            for(int i=0;i<count;i++){
                int slot=CommunityMenus.shopSlot(i,count);
                assertTrue(slot>=9&&slot<45&&slots.add(slot));
            }
        }
        assertEquals("2 天 11 小时前",SocialDirectory.age(59*3600));
        var requests=List.of(new String[]{"A","已申请"},new String[]{"B","待处理申请"},new String[]{"C","离线"});
        assertEquals(1,SocialRows.friends(requests,0,"").size());
        assertEquals("B",SocialRows.friends(requests,3,"").getFirst()[0]);
        assertEquals("A",SocialRows.friends(requests,4,"").getFirst()[0]);
    }
}
