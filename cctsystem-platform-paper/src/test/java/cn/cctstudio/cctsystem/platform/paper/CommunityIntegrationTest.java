package cn.cctstudio.cctsystem.platform.paper;
import java.util.*;
import java.sql.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;
import cn.cctstudio.cctsystem.points.PointsMutationDisposition;

@EnabledIfEnvironmentVariable(named="CCTSYSTEM_TEST_MYSQL_URL",matches=".+")
class CommunityIntegrationTest {
    Connection c;
    CommunityGroups groups=new CommunityGroups(List.of(10,15,20,25,30,35,40,45,48,50),Map.of("bold",new CommunityGroups.Style("bold",8,100,"fl","加粗")));
    String user()throws SQLException{
        String id=UUID.randomUUID().toString(),name=id.substring(0,8);
        update(c,"INSERT INTO cct_players(player_uuid,current_name,normalized_name,first_seen_at,last_seen_at) VALUES(UUID_TO_BIN(?),?,?,NOW(),NOW())",id,name,name);
        return id;
    }
    @BeforeEach void setup()throws Exception{
        c=DriverManager.getConnection(System.getenv("CCTSYSTEM_TEST_MYSQL_URL"),System.getenv("CCTSYSTEM_TEST_MYSQL_USER"),System.getenv("CCTSYSTEM_TEST_MYSQL_PASSWORD"));
        c.setAutoCommit(false);
    }
    @AfterEach void close()throws Exception{c.rollback();c.close();}
    @Test void exclusiveTitles()throws Exception{
        String a=user(),name=a.substring(0,8);
        for(String value:List.of("低","群主","过期")){
            int weight=List.of("低","群主","过期").indexOf(value);
            update(c,"INSERT INTO cct_player_titles(title_id,player_uuid,affix_type,display_value,sort_weight,expires_at,granted_by) VALUES(UUID_TO_BIN(UUID()),UUID_TO_BIN(?),'PREFIX',?,?,IF(?=2,UTC_TIMESTAMP()-INTERVAL 1 DAY,NULL),'legacy-import')",a,value,weight,weight);
        }
        assertEquals("群主",SocialDirectory.read(c,List.of(name)).get(name).exclusive());
        assertEquals("群主",CommunityMenus.card(c,a)[7]);
        assertEquals("admin",SocialDirectory.highest("default","admin","mvpp"));
    }
    @Test void invitationPickerAndNonFriendTeam()throws Exception{
        String a=user(),b=user(),d=user(),an=a.substring(0,8),bn=b.substring(0,8),dn=d.substring(0,8);
        groups.friend(c,a,"add",bn);
        assertTrue(CommunityMenus.inviteCandidates(c,a,"guild").isEmpty());
        groups.friend(c,b,"accept",an);
        assertEquals(bn,CommunityMenus.inviteCandidates(c,a,"guild").getFirst()[0]);
        groups.change(c,a,"party","invite",dn);
        groups.change(c,d,"party","accept",an);
        assertEquals(d,rows(c,SurvivalParty.SQL+" AND a.uid=?",a).getFirst()[1]);
        assertTrue(rows(c,SurvivalParty.SQL+" AND a.uid=?",d).isEmpty());
        groups.change(c,d,"party","invite",bn);
        groups.change(c,b,"party","accept",dn);
        assertTrue(CommunityMenus.inviteCandidates(c,a,"party").isEmpty());
        for(String id:List.of(a,d))update(c,"REPLACE INTO cct_presence(uid,node,public_name,updated) VALUES(?,'lobby',?,UTC_TIMESTAMP())",id,id.substring(0,8));
        groups.change(c,d,"party","summon",an);
        assertEquals("1",one(c,"SELECT COUNT(*) FROM cct_social_inbox WHERE uid=? AND message=?",a,"@summon|"+dn));
        groups.change(c,d,"party","leave","");
        assertEquals("1",one(c,"SELECT COUNT(*) FROM cct_social_inbox WHERE uid=? AND message=?",a,"@left|"+dn));
        assertThrows(Refused.class,()->groups.change(c,b,"party","summon",dn));
    }
    @Test void tickets()throws Exception{
        String id=user();
        for(int days:List.of(7,-1,3))update(c,"INSERT INTO cct_tickets VALUES(UUID(),?,20,20,DATE_ADD(UTC_TIMESTAMP(),INTERVAL ? DAY),'test')",id,days);
        assertEquals("40",profile(c,id)[3]);
        for(boolean allow:new boolean[]{false,true}){
            Purchase p=new Purchase(UUID.randomUUID(),UUID.fromString(id),"test",30,allow,"SUFFIX","星辰");
            assertEquals(allow?0:30,reserve(c,p));
            assertEquals(allow?"0":"20",one(c,"SELECT available FROM cct_tickets WHERE uid=? AND expires>UTC_TIMESTAMP() ORDER BY expires LIMIT 1",id));
            assertThrows(Refused.class,()->reserve(c,p));
            finish(c,p,PointsMutationDisposition.REJECTED);
            assertEquals("40",profile(c,id)[3]);
        }
        Purchase p=new Purchase(UUID.randomUUID(),UUID.fromString(id),"test",50,true,"SUFFIX","星辰");
        assertEquals(10,reserve(c,p));finish(c,p,PointsMutationDisposition.COMPLETED);
        assertThrows(Refused.class,()->finish(c,p,PointsMutationDisposition.COMPLETED));
        assertEquals("1",one(c,"SELECT COUNT(*) FROM cct_player_titles WHERE player_uuid=UUID_TO_BIN(?)",id));
        assertEquals("0",profile(c,id)[3]);
    }
    @Test void mailAndPrivacy()throws Exception{
        String a=user(),b=user(),bn=b.substring(0,8),an=a.substring(0,8);
        var order=new Purchase(UUID.randomUUID(),UUID.fromString(a),"dust",20,false,"MYSTERY_DUST","100");
        assertEquals(20,reserve(c,order));
        finish(c,order,PointsMutationDisposition.COMPLETED);
        assertEquals("100",one(c,"SELECT amount FROM cct_mail_attachments WHERE mail_id=UUID_TO_BIN(?)",order.id()));
        groups.friend(c,b,"setting","0");
        assertThrows(Refused.class,()->groups.friend(c,a,"add",bn));
        groups.friend(c,b,"setting","0");groups.friend(c,a,"add",bn);
        groups.friend(c,b,"accept",an);
        groups.friend(c,a,"favorite",bn);
        groups.friend(c,b,"block",an);
        assertTrue(CommunityGroups.blocked(c,a,b));
        assertThrows(Refused.class,()->groups.friend(c,a,"add",bn));
    }
    void grantMvpPlus(String a)throws Exception{
        update(c,"INSERT IGNORE INTO cct_membership_tiers(tier_key,display_name,priority,luckperms_group,duration_days,price_points,upgrade_credit_rate_bps,display_material,benefits_json,enabled) VALUES('mvp_plus','MVP+',400,'mvpp',30,10,0,'PAPER',JSON_ARRAY(),1)");
        update(c,"INSERT INTO cct_membership_entitlements(entitlement_id,player_uuid,tier_key,state,starts_at,expires_at,source_type,source_ref,created_by) VALUES(UUID_TO_BIN(UUID()),UUID_TO_BIN(?),'mvp_plus','ACTIVE',UTC_TIMESTAMP()-INTERVAL 1 DAY,UTC_TIMESTAMP()+INTERVAL 1 DAY,'TEST','test','test')",a);
    }
    @Test void guildEligibilityAndRanking()throws Exception{
        String a=user();
        var p=new Purchase(UUID.randomUUID(),UUID.fromString(a),"guild.create",50,false,"guild","测试"+a.substring(0,7),"default");
        assertEquals("mvp",p.requiredRank());
        assertThrows(Refused.class,()->reserve(c,p));
        assertNull(one(c,"SELECT state FROM cct_shop_orders WHERE id=?",p.id()));
        grantMvpPlus(a);
        update(c,"UPDATE cct_membership_entitlements SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE player_uuid=UUID_TO_BIN(?)",a);
        assertThrows(Refused.class,()->reserve(c,p));
        update(c,"UPDATE cct_membership_entitlements SET expires_at=UTC_TIMESTAMP()+INTERVAL 1 DAY WHERE player_uuid=UUID_TO_BIN(?)",a);
        reserve(c,p);
        assertFalse(rows(c,CommunityNetwork.GUILD_TOP).stream().anyMatch(r->r[0].equals(p.value())));
        finish(c,p,PointsMutationDisposition.COMPLETED);
        var guild=CommunityMenus.guildCard(c,a,"");
        assertEquals(p.value(),guild[0]);
        assertEquals("1",guild[1]);
        assertEquals("1",guild[7]);
        assertEquals("mvpp",CommunityMenus.card(c,a)[10]);
        assertEquals(p.value(),CommunityMenus.guildCard(c,user(),p.value())[0]);
        update(c,"UPDATE cct_groups SET listed=0 WHERE id=?",p.id());
        assertTrue(rows(c,CommunityNetwork.GUILD_TOP).stream().anyMatch(r->Arrays.equals(r,new String[]{p.value(),"1","0"})));
    }
    @Test void membershipAndRoles()throws Exception{
        String a=user(),b=user(),an=a.substring(0,8),bn=b.substring(0,8);
        groups.friend(c,a,"add",bn);
        assertThrows(Refused.class,()->groups.friend(c,a,"accept",bn));
        groups.friend(c,b,"accept",an);
        groups.change(c,a,"party","invite",bn);
        groups.change(c,b,"party","join",an);
        grantMvpPlus(a);
        Purchase p=new Purchase(UUID.randomUUID(),UUID.fromString(a),"guild.create",50,false,"guild","星辰"+an);
        assertEquals(50,reserve(c,p));finish(c,p,PointsMutationDisposition.COMPLETED);
        groups.change(c,b,"guild","join",p.value());
        groups.change(c,a,"guild","approve",bn);
        assertThrows(Refused.class,()->groups.change(c,b,"guild","transfer",an));
        groups.change(c,a,"guild","deputy",bn);
        assertThrows(Refused.class,()->groups.change(c,a,"guild","tag","star"));
        update(c,"UPDATE cct_groups SET lvl=8,coins=100 WHERE id=?",p.id());
        groups.change(c,a,"guild","tag","star");
        assertEquals("",groups.suffix(CommunityGroups.group(c,b,"guild",false)));
        groups.change(c,b,"guild","wear","");
        groups.change(c,a,"guild","style","bold");
        groups.change(c,a,"guild","style","bold");
        assertEquals(" &r&7[&f&lSTAR&r&7]&r",groups.suffix(CommunityGroups.group(c,b,"guild",false)));
        assertThrows(Refused.class,()->groups.change(c,a,"guild","transfer",bn));
        grantMvpPlus(b);
        groups.change(c,a,"guild","transfer",bn);
        assertEquals("leader",CommunityGroups.group(c,b,"guild",false)[1]);
        assertEquals("leader",CommunityGroups.group(c,a,"party",false)[1]);
    }

    @Test void webOverviewAndPurchaseIdentity() throws Exception {
        String a=user(),b=user();
        var item=new CommunityWeb.Product("titles.star","称号专区","星海旅人","END_CRYSTAL",50,true,"SUFFIX","星辰");
        var order=item.order(UUID.fromString(a),"request1");
        assertEquals(order.id(),item.order(UUID.fromString(a),"request1").id());
        assertNotEquals(order.id(),item.order(UUID.fromString(b),"request1").id());
        update(c,"INSERT INTO cct_tickets VALUES(UUID(),?,20,20,UTC_TIMESTAMP()+INTERVAL 1 DAY,'test'),(UUID(),?,40,40,UTC_TIMESTAMP()-INTERVAL 1 DAY,'test'),(UUID(),?,60,60,UTC_TIMESTAMP()+INTERVAL 2 DAY,'test')",a,a,b);
        grantMvpPlus(a);
        var guild=new Purchase(UUID.randomUUID(),UUID.fromString(a),"guild.create",50,false,"guild","测试"+a.substring(0,6));
        reserve(c,guild);finish(c,guild,PointsMutationDisposition.COMPLETED);
        update(c,"UPDATE cct_groups SET listed=1 WHERE id=?",guild.id());
        var profile=CommunityWeb.overview(c,a,groups.caps,Map.of("fishing",new CommunityNetwork.Task(5,1)),List.of(item));
        assertEquals(20,profile.path("temporary").asInt());
        assertEquals(1,profile.path("tickets").size());
        assertEquals("leader",profile.path("guild").path("role").asText());
        assertEquals(1,profile.path("guild").path("tasks").size());
        assertEquals("END_CRYSTAL",profile.path("products").get(0).path("icon").asText());
        assertTrue(CommunityWeb.overview(c,b,groups.caps,Map.of(),List.of()).path("guild").isNull());
        assertEquals(30,reserve(c,order));
        finish(c,order,PointsMutationDisposition.COMPLETED);
        assertThrows(Refused.class,()->reserve(c,order));
    }

    @Test void partyAndFriendEvents()throws Exception{
        String a=user(),b=user(),an=a.substring(0,8),bn=b.substring(0,8);
        assertEquals("@sent|"+bn,groups.friend(c,a,"add",bn));
        assertEquals("@friend|"+an,one(c,"SELECT message FROM cct_social_inbox WHERE uid=?",b));
        assertEquals("@added|"+an,groups.friend(c,b,"accept",an));
        update(c,"REPLACE INTO cct_presence(uid,node,public_name,public_title,updated) VALUES(?,'lobby',?,'',UTC_TIMESTAMP())",a,an);
        assertEquals("lobby",CommunityMenus.card(c,a)[3]);
        groups.friend(c,a,"setting","3");
        assertEquals("离线",CommunityMenus.card(c,a)[3]);
        groups.change(c,a,"party","invite",bn);
        groups.change(c,b,"party","deny",an);
        assertThrows(Refused.class,()->groups.change(c,b,"party","accept",an));
        groups.change(c,a,"party","invite",bn);
        assertEquals("@accepted|"+an,groups.change(c,b,"party","accept",an));
        assertEquals(2,CommunityMenus.team(c,a,"party").members().size());
        groups.change(c,a,"party","promote",bn);
        assertEquals("admin",CommunityGroups.group(c,b,"party",false)[1]);
        assertThrows(Refused.class,()->groups.change(c,b,"party","transfer",an));
        groups.change(c,a,"party","demote",bn);
        groups.change(c,a,"party","promote",bn);
        groups.change(c,a,"party","promote",bn);
        assertEquals("leader",CommunityGroups.group(c,b,"party",false)[1]);
    }
    @Test void guildWelcomeAndMaxLevel()throws Exception{
        String a=user(),b=user(),bn=b.substring(0,8);
        grantMvpPlus(a);
        var g=new Purchase(UUID.randomUUID(),UUID.fromString(a),"guild.create",50,false,"guild","星光"+bn);
        reserve(c,g);finish(c,g,PointsMutationDisposition.COMPLETED);
        groups.change(c,a,"guild","invite",bn);
        groups.change(c,b,"guild","accept",g.value());
        assertThrows(Refused.class,()->groups.change(c,b,"guild","motd","1 test"));
        groups.change(c,a,"guild","motd","1 &6欢迎 &a回来");
        groups.change(c,a,"guild","motd","2 中间");
        groups.change(c,a,"guild","motd","3 &b末行");
        groups.change(c,a,"guild","motd","2");
        assertThrows(Refused.class,()->groups.change(c,a,"guild","motd","4 test"));
        assertThrows(Refused.class,()->groups.change(c,a,"guild","motd","2 &o斜体"));
        update(c,"UPDATE cct_groups SET lvl=10,listed=1 WHERE id=?",g.id());
        for(int i=0;i<3;i++)CommunityNetwork.rewardTask(c,g.id().toString(),"fishing",new CommunityNetwork.Task(2,1,50),"2026-12-13");
        var data=CommunityGroups.group(c,b,"guild",false);
        assertArrayEquals(new String[]{"50","&6欢迎 &a回来","","&b末行"},Arrays.copyOfRange(data,13,17));
        assertEquals("10",CommunityMenus.card(c,b)[5]);
        assertEquals(50,CommunityWeb.overview(c,b,groups.caps,Map.of(),List.of()).path("guild").path("xp").asInt());
    }

    @Test void pendingExpiresAndCanBeResent()throws Exception{
        String a=user(),b=user(),an=a.substring(0,8),bn=b.substring(0,8);
        groups.friend(c,a,"add",bn);
        assertEquals("1",one(c,"SELECT expires_at>UTC_TIMESTAMP()+INTERVAL 23 HOUR FROM cct_friends WHERE sender=?",a));
        update(c,"UPDATE cct_friends SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE sender=?",a);
        assertThrows(Refused.class,()->groups.friend(c,b,"accept",an));
        groups.friend(c,a,"add",bn);
        groups.friend(c,b,"accept",an);
        assertEquals("1",one(c,"SELECT expires_at IS NULL FROM cct_friends WHERE sender=?",a));
    }
    @Test void checkRankBeforeEitherWalletAndIncludeInDirectory()throws Exception{
        String a=user(),an=a.substring(0,8);
        UUID id=UUID.fromString(a);
        var item=new CommunityWeb.Product("titles.test","专区","测试","PAPER",15,true,"SUFFIX","测试","mvpp");
        assertNotEquals(item.revision(),new CommunityWeb.Product("titles.test","专区","测试","PAPER",15,true,"SUFFIX","测试").revision());
        update(c,"INSERT INTO cct_tickets VALUES(UUID(),?,20,20,UTC_TIMESTAMP()+INTERVAL 1 DAY,'test')",a);
        var order=item.order(id,"ranktest");
        assertThrows(Refused.class,()->reserve(c,order));
        assertEquals("20",profile(c,a)[3]);
        grantMvpPlus(a);
        assertEquals("mvpp",SocialDirectory.read(c,List.of(an)).get(an).rank());
        assertEquals(0,reserve(c,order));
        finish(c,order,PointsMutationDisposition.COMPLETED);
        assertEquals("titles.test",one(c,"SELECT o.sku FROM cct_player_titles t LEFT JOIN cct_shop_orders o ON o.id=BIN_TO_UUID(t.title_id) AND o.uid=BIN_TO_UUID(t.player_uuid) WHERE t.player_uuid=UUID_TO_BIN(?)",id));
        update(c,"UPDATE cct_membership_entitlements SET expires_at=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE player_uuid=UUID_TO_BIN(?)",id);
        assertEquals("default",RankGate.active(c,id));
        assertFalse(CommunityWeb.overview(c,a,groups.caps,Map.of(),List.of(item)).path("products").get(0).path("eligible").asBoolean());
    }

    @Test void onlineSummaryIncludesActiveTitleAndHidesVanished()throws Exception{
        assertEquals("[群主]",CommunityNetwork.plainTitle("&e[群主] "));
        assertEquals("[MVP+]",CommunityNetwork.plainTitle("&6[MVP&e+&6] "));
        assertEquals("[星河]",CommunityNetwork.plainTitle("&#ffaa00星河"));
        assertEquals("",CommunityNetwork.plainTitle("&7"));
        assertEquals("",CommunityNetwork.plainTitle("&7[-]"));
        String a=user(),b=user(),v=user(),z=user();
        update(c,"DELETE FROM cct_presence");
        update(c,"REPLACE INTO cct_presence(uid,node,public_name,public_title,public_weight,updated) VALUES(?,'survival','Amy','',0,UTC_TIMESTAMP())",z);
        update(c,"REPLACE INTO cct_presence(uid,node,public_name,public_title,public_weight,updated) VALUES(?,'survival','dinosayscnm','[群主]',7,UTC_TIMESTAMP())",a);
        update(c,"REPLACE INTO cct_presence(uid,node,public_name,public_title,public_weight,updated) VALUES(?,'survival','XiaoLin','[MVP+]',4,UTC_TIMESTAMP())",b);
        update(c,"REPLACE INTO cct_presence(uid,node,public_name,public_title,public_weight,updated) VALUES(?,'survival',NULL,'[服主]',8,UTC_TIMESTAMP())",v);
        update(c,"REPLACE INTO cct_presence(uid,node,public_name,public_title,public_weight,updated) VALUES(?,'lobby','www_YZY','',0,UTC_TIMESTAMP())",user());
        String summary=CommunityNetwork.onlineSummary(c);
        assertEquals("lobby · 1 · www_YZY\nsurvival · 3 · [群主] dinosayscnm、[MVP+] XiaoLin、Amy",summary);

        assertEquals("OWNER",CommunityNetwork.rankDisplay("owner"));
        assertEquals("[MVP+]",CommunityNetwork.rankDisplay("mvpp"));
        assertEquals("[VIP+]",CommunityNetwork.rankDisplay("vip_plus"));
        assertEquals("-",CommunityNetwork.rankDisplay("default"));
        grantMvpPlus(b);
        update(c,"UPDATE cct_players SET last_seen_at=NOW(3)-INTERVAL 2 HOUR WHERE player_uuid=UUID_TO_BIN(?)",a);
        update(c,"DELETE FROM cct_presence WHERE uid=?",a);
        String onlineProfile=CommunityNetwork.profileSummary(c,b,ignored->"2025-01-01");
        assertTrue(onlineProfile.contains(" · [MVP+] · "));
        assertTrue(onlineProfile.contains(" · 在线 · 2025-01-01"));
        assertFalse(onlineProfile.contains("限时点券"));
        String offlineProfile=CommunityNetwork.profileSummary(c,a,ignored->"2024-09-01");
        assertTrue(offlineProfile.contains(" · 离线（2 小时前） · 2024-09-01"));

        String leader=user(),deputy=user(),admin=user(),member=user(),solo=user();
        grantMvpPlus(leader);
        String titleId=UUID.randomUUID().toString();
        update(c,"INSERT INTO cct_player_titles(title_id,player_uuid,affix_type,display_value,sort_weight,expires_at,granted_by) VALUES(UUID_TO_BIN(?),UUID_TO_BIN(?),'PREFIX','&e[群主]',7,NULL,'test')",titleId,deputy);
        update(c,"INSERT INTO cct_player_title_selection(player_uuid,affix_type,selection_key) VALUES(UUID_TO_BIN(?),'PREFIX',?)",deputy,"personal:"+titleId);
        String gid=UUID.randomUUID().toString();
        update(c,"INSERT INTO cct_groups(id,kind,name,lvl,guild_xp,tag,coins) VALUES(?,'guild','星河',7,1200,'STAR',500)",gid);
        update(c,"INSERT INTO cct_members(uid,kind,gid,role) VALUES(?,'guild',?,'leader'),(?,'guild',?,'deputy'),(?,'guild',?,'admin'),(?,'guild',?,'member')",
            leader,gid,deputy,gid,admin,gid,member,gid);
        assertEquals(
            "星河 · [STAR] · [MVP+] "+leader.substring(0,8)+" · 7 · 1200 · 500 · 4 · [群主] "+deputy.substring(0,8)+"（副会长）、"+admin.substring(0,8)+"（管理员）",
            CommunityNetwork.guildSummary(c,member));
        String soloGid=UUID.randomUUID().toString();
        update(c,"INSERT INTO cct_groups(id,kind,name,lvl,guild_xp,tag,coins) VALUES(?,'guild','孤星',1,0,'',0)",soloGid);
        update(c,"INSERT INTO cct_members(uid,kind,gid,role) VALUES(?,'guild',?,'leader')",solo,soloGid);
        assertEquals("孤星 · - · "+solo.substring(0,8)+" · 1 · 0 · 0 · 1 · -",CommunityNetwork.guildSummary(c,solo));

        update(c,"DELETE FROM cct_node_metrics");
        assertEquals(
            "survival · OFFLINE\ncreative · OFFLINE\nduel · OFFLINE\nparkour · OFFLINE\nlogin · OFFLINE\nlobby · OFFLINE",
            CommunityNetwork.statusSummary(c));
        CommunityNetwork.recordNodeMetrics(c,"login",new CommunityNetwork.NodeMetrics(20.0,20.0,20.0,1.9,620,1024,2048));
        CommunityNetwork.recordNodeMetrics(c,"survival",new CommunityNetwork.NodeMetrics(19.84,19.91,20.02,18.64,5120,6144,8192));
        CommunityNetwork.recordNodeMetrics(c,"lobby",new CommunityNetwork.NodeMetrics(20.0,20.0,20.0,4.2,1280,2048,4096));
        update(c,"REPLACE INTO cct_node_metrics(node,tps_1m,tps_5m,tps_15m,mspt,mem_used_mb,mem_alloc_mb,mem_max_mb,updated) VALUES('creative',20.0,20.0,20.0,5.0,1024,2048,4096,UTC_TIMESTAMP(3)-INTERVAL 60 SECOND)");
        assertEquals(
            "survival · 19.8 · 19.9 · 20.0 · 18.6 · 5120 · 8192\n"
            +"creative · OFFLINE\n"
            +"duel · OFFLINE\n"
            +"parkour · OFFLINE\n"
            +"login · 20.0 · 20.0 · 20.0 · 1.9 · 620 · 2048\n"
            +"lobby · 20.0 · 20.0 · 20.0 · 4.2 · 1280 · 4096",
            CommunityNetwork.statusSummary(c));
    }

    @Test void batchAndExpiry()throws Exception{
        String a=user().substring(0,8),b=user().substring(0,8),names=a+","+b+","+a;
        String[] args={"wallet","give",names,"30","12h"};
        assertTrue(TicketCommands.execute(c,"console",args).startsWith("预览 2 人"));
        String[] check={"wallet","check",a};
        assertTrue(TicketCommands.execute(c,"console",check).endsWith("：0"));
        assertTrue(TicketCommands.execute(c,"console",new String[]{"wallet","give",names,"30","12h","确认"}).contains("共 60"));
        assertTrue(TicketCommands.execute(c,"console",check).contains("：30"));
        assertThrows(Refused.class,()->TicketCommands.execute(c,"console",new String[]{"wallet","give",a,"5","0"}));
        var now=java.time.Instant.parse("2026-12-13T00:00:00Z");
        assertEquals(now.plusSeconds(1800),TicketCommands.expiry("2026-12-13T08:30",now));
        assertEquals(now.plusSeconds(1800),TicketCommands.expiry("30m",now));
        assertEquals(now.plusSeconds(86400),TicketCommands.expiry("1",now));
    }
    @Test void onlineOnlyAndBusy()throws Exception{
        String a=user(),b=user(),an=a.substring(0,8),bn=b.substring(0,8);
        update(c,"INSERT INTO cct_presence(uid,node,public_name,updated) VALUES(?,'lobby',?,UTC_TIMESTAMP()),(?,'login',?,UTC_TIMESTAMP())",a,an,b,bn);
        TicketCommands.execute(c,"console",new String[]{"wallet","give","@online","11","1d","确认"});
        assertTrue(TicketCommands.execute(c,"console",new String[]{"wallet","check",an}).contains("：11"));
        assertTrue(TicketCommands.execute(c,"console",new String[]{"wallet","check",bn}).endsWith("：0"));
        assertTrue(TicketCommands.execute(c,"console",new String[]{"wallet","give","@all","3","1d"}).startsWith("预览"));
        groups.friend(c,a,"setting","5");
        assertTrue(SocialDirectory.read(c,List.of(an)).get(an).busy());
        update(c,"SET time_zone='+08:00'");
        update(c,"UPDATE cct_players SET last_seen_at=NOW()-INTERVAL 9 HOUR WHERE player_uuid=UUID_TO_BIN(?)",b);
        assertEquals("9 小时前",CommunityMenus.card(c,b)[9]);
    }
}
