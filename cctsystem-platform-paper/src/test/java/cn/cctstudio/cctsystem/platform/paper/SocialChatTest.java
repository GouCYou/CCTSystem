package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import net.kyori.adventure.text.Component;

class SocialChatTest {
    @Test void colorsAreAuthorizedBeforeChannelTransport() {
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        for (String rank : RankGate.KEYS) {
            boolean allowed = RankGate.allows(rank, "mvpp");
            String payload = cn.cctstudio.cctsystem.bridge.NetworkMention.encodeColors("§aHi &#123abcTest&r!",allowed);
            var line = SocialChat.channel("!party|Alex|"+payload,PaperNetworkMentions.Directory.EMPTY);
            assertEquals(allowed ? "Hi Test!" : "&aHi &#123abcTest&r!",plain.serialize(line.children().getLast()));
            if (allowed) assertEquals(0x123abc,line.children().getLast().children().get(1).color().value());
        }
    }

    static List<String> commands(Component c){
        List<String> result=new ArrayList<>();
        if(c.clickEvent()!=null)result.add(c.clickEvent().value());
        c.children().forEach(child->result.addAll(commands(child)));
        return result;
    }
    @Test void bothChannelsUseRemoteRgbAndPreservePlainText() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        var output = new java.io.DataOutputStream(bytes);
        output.writeShort(1);
        output.writeUTF("Alex");
        var legacy = PaperNetworkMentions.readDirectory(new java.io.DataInputStream(
            new java.io.ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(MentionColorPreset.GOLD, legacy.colors().get("alex"));
        output.writeInt(MentionColorPreset.OCEAN.startRgb());
        output.writeInt(MentionColorPreset.OCEAN.endRgb());
        var directory = PaperNetworkMentions.readDirectory(new java.io.DataInputStream(
            new java.io.ByteArrayInputStream(bytes.toByteArray())));
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        for (String channel : List.of("!guild", "!party")) {
            var line = SocialChat.channel(channel+"|Steve|@alex | &4 @Hidden @所有人 @Alex", directory);
            var body = line.children().getLast();
            assertEquals("@Alex | &4 @Hidden @所有人 @Alex", plain.serialize(body));
            assertEquals(MentionColorPreset.OCEAN.render("@Alex"),body.children().getFirst());
            assertEquals(MentionColorPreset.OCEAN.render("@Alex"),body.children().getLast());
            assertEquals(3, body.children().size());
            var all = SocialChat.channel(channel+"+mint|Steve|@所有人", directory);
            assertEquals(MentionColorPreset.MINT.render("@所有人"),all.children().getLast().children().getFirst());
        }
    }

    @Test void chat(){
        assertEquals(List.of("/cct party accept Alex","/cct party deny Alex"),commands(SocialChat.message("@party|Alex")));
        assertEquals(List.of("/cct party jump Alex"),commands(SocialChat.message("@summon|Alex")));
        assertTrue(SocialChat.message("@partyOff|Alex").toString().contains("下线了"));
        assertTrue(SocialChat.message("@partyOn|Alex").toString().contains("上线了"));
        var guildOn=SocialChat.message("@guildOn|Alex",Component.text("[MVP+] Alex"));
        assertTrue(guildOn.toString().contains("公会 > ")&&guildOn.toString().contains("[MVP+] Alex")&&guildOn.toString().contains("上线了"));
        var guildOff=SocialChat.message("@guildOff|Alex",Component.text("[MVP+] Alex"));
        assertTrue(guildOff.toString().contains("公会 > ")&&guildOff.toString().contains("[MVP+] Alex")&&guildOff.toString().contains("下线了"));
        assertEquals("Alex",SocialChat.actor("@guildOn|Alex"));
        assertEquals("Alex",SocialChat.actor("@guildOff|Alex"));
        assertEquals("Ja5M1n3",SocialChat.actor("@guildJoined|Ja5M1n3"));
        var guildJoined=SocialChat.message("@guildJoined|Ja5M1n3",Component.text("[MVP] Ja5M1n3"));
        assertTrue(guildJoined.toString().contains("[MVP] Ja5M1n3")&&guildJoined.toString().contains("加入了公会！"));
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
        var config = cn.cctstudio.cctsystem.core.config.MembershipConfig.defaults();
        assertEquals(List.of("default","vip","vip","vipp","vipp","mvp","mvp","mvpp","mvpp","mvpp"),
            Arrays.stream(MentionColorPreset.values()).map(p -> config.mentionRank(p.ordinal())).toList());
        for (String staff : List.of("helper","mod","admin","owner"))
            assertTrue(RankGate.allows(staff,config.mentionRank(9)));
        var custom = new cn.cctstudio.cctsystem.core.config.MembershipConfig(60,365,null,config.tiers(),List.of(1,3,3,2));
        assertEquals("vipp",custom.mentionRank(2));
        assertTrue(custom.tiers().get(2).benefits().contains("累计解锁 7 种艾特配色"));
        assertThrows(IllegalArgumentException.class, () -> new cn.cctstudio.cctsystem.core.config.MembershipConfig(
            60,365,null,config.tiers(),List.of(1,2,3,4)));
        assertTrue(CommunityMenus.bar(new String[]{"1","50","100"}).contains("■".repeat(8)+"&7"+"■".repeat(8)));
        for(int count=1;count<=20;count++){
            var slots=new HashSet<Integer>();
            for(int i=0;i<count;i++){
                int slot=CommunityMenus.shopSlot(i,count);
                assertTrue(slot>=9&&slot<45&&slots.add(slot));
            }
        }
        assertEquals("2 天 11 小时前",SocialDirectory.age(59*3600));
        assertEquals("&4",SocialChat.extractColor("&4[服主]"));
        assertEquals("&6",SocialChat.extractColor("&6[MVP&e+&6]"));
        assertEquals("&#FF55AA",SocialChat.extractColor("&#FF55AA[星河]"));
        assertEquals("&7",SocialChat.extractColor(""));
        assertEquals("&cAlex",SocialChat.coloredId("Alex","&c[管理员]"));
        assertEquals("&bAlex",SocialChat.coloredId("Alex","&b&l[MVP]"));
        assertEquals("&aAlex",SocialChat.coloredId("Alex","&a[VIP&e+&a]"));
        var requests=List.of(new String[]{"A","已申请"},new String[]{"B","待处理申请"},new String[]{"C","离线"});
        assertEquals(1,SocialRows.friends(requests,0,"").size());
        assertEquals("B",SocialRows.friends(requests,3,"").getFirst()[0]);
        assertEquals("A",SocialRows.friends(requests,4,"").getFirst()[0]);
    }
}
