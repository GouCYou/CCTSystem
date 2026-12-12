package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.bridge.BridgeRpcRouter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

/** Read the immutable lobby catalog. Website purchases share the game reservation and fulfilment path. */
final class CommunityWeb {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Product(String sku, String section, String name, String icon, int price, boolean temporary,
                   String type, String value,String requiredRank) {
        Product(String sku,String section,String name,String icon,int price,boolean temporary,String type,String value){
            this(sku,section,name,icon,price,temporary,type,value,"default");
        }
        String revision() { return hash(toString()).toString(); }
        Purchase order(UUID player, String key) {
            return new Purchase(hash("web-store:" + player + ":" + key), player, sku, price, temporary, type, value,requiredRank);
        }
    }
    private static UUID hash(String text) { return UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8)); }

    static Map<String,Product> catalog(CommunityMenus menus) {
        var catalog = new LinkedHashMap<String,Product>();
        var cfg = menus.config;
        for (String section : menus.keys("sections")) {
            String root = "sections." + section + ".";
            if (!cfg.getBoolean(root+"enabled", true) || "membership".equals(cfg.getString(root+"action"))) continue;
            for (String id : menus.keys(root+"products")) {
                String base = root+"products."+id+".";
                if (!cfg.getBoolean(base+"enabled",true)) continue;
                var product = new Product(section+"."+id,cfg.getString(root+"name",section),cfg.getString(base+"name",id),
                    menus.icon(base).name(),cfg.getInt(base+"price"),cfg.getBoolean(base+"allow-temporary"),
                    cfg.getString(base+"type",""),cfg.getString(base+"value",""),menus.requiredRank(base));
                if (product.price()>0 && product.sku().matches("[a-zA-Z0-9_-]{1,60}\\.[a-zA-Z0-9_-]{1,60}")
                    && Set.of("PREFIX","SUFFIX","MYSTERY_DUST","SURVIVAL_COINS","MYSTERY_BOX").contains(product.type())
                    && !product.value().isBlank() && (Set.of("PREFIX","SUFFIX").contains(product.type()) ||
                        product.value().matches("[1-9][0-9]{0,6}"))) catalog.put(product.sku(),product);
            }
        }
        return Collections.unmodifiableMap(catalog);
    }
    static void register(BridgeRpcRouter router, CommunityMenus menus) {
        var tasks=Map.copyOf(menus.network.tasks);
        router.register("community.overview", payload -> {
            String uid=UUID.fromString(payload.path("playerUuid").asText()).toString();
            return menus.db.tx(c -> overview(c,uid,menus.groups.caps,tasks,menus.catalog.values()));
        });
        router.registerCall("store.purchase", call -> {
            var payload=call.payload();
            var player=UUID.fromString(payload.path("playerUuid").asText());
            var item=menus.catalog.get(payload.path("sku").asText());
            String key=call.idempotencyKey();
            if (key==null || !key.matches("[A-Za-z0-9._:-]{8,80}") || item==null ||
                !item.revision().equals(payload.path("revision").asText()) ||
                item.price()!=payload.path("price").asInt(-1)) return CompletableFuture.completedFuture(status("CHANGED"));
            Purchase order=item.order(player,key);
            // The order primary key prevents concurrent retries from charging twice, including mailed goods.
            return menus.db.buy(order,()->item.equals(menus.catalog.get(item.sku()))).handle((message,error) -> {
                if (error instanceof CompletionException) error=error.getCause();
                return error instanceof Refused ? "REFUSED" : "UNKNOWN";
            }).thenCompose(fallback -> menus.db.tx(c -> {
                var state=one(c,"SELECT state FROM cct_shop_orders WHERE id=? AND uid=? AND sku=?",order.id(),player,item.sku());
                return status(state==null ? fallback : state);
            }));
        });
    }
    static JsonNode status(String state) {return JSON.createObjectNode().put("state",state);}
    static int count(Connection c,String query,Object...args)throws SQLException {
        return Integer.parseInt(one(c,"SELECT COUNT(*) FROM "+query,args));
    }
    static ObjectNode overview(Connection c,String uid,List<Integer> caps,Map<String,CommunityNetwork.Task> tasks,
                               Collection<Product> catalog)throws SQLException {
        var out=JSON.createObjectNode();
        var level=rows(c,"SELECT lvl,xp,goal FROM cct_levels WHERE uid=?",uid);
        var data=level.isEmpty()?new String[]{"1","0","0"}:level.getFirst();
        out.put("level",Integer.parseInt(data[0])).put("xp",Long.parseLong(data[1])).put("goal",Long.parseLong(data[2]));
        var tickets=out.putArray("tickets");
        long total=0;
        for (var t:rows(c,"SELECT SUM(available),DATE_FORMAT(expires,'%Y-%m-%dT%H:%i:%s.%fZ') FROM cct_tickets WHERE uid=? AND available>0 AND expires>UTC_TIMESTAMP(3) GROUP BY expires ORDER BY expires",uid)) {
            long amount=Long.parseLong(t[0]); total+=amount;
            if (tickets.size()<30) tickets.addObject().put("amount",amount).put("expiresAt",t[1].substring(0,23)+"Z");
        }
        out.put("temporary",total);
        out.put("friends",count(c,"cct_friends WHERE (a=? OR b=?) AND state='friends'",uid,uid));
        out.put("requests",count(c,"cct_friends WHERE (a=? OR b=?) AND sender<>? AND state='pending' AND expires_at>UTC_TIMESTAMP()",uid,uid,uid));
        out.put("mail",count(c,"cct_player_mail WHERE player_uuid=UUID_TO_BIN(?) AND read_at IS NULL AND (expires_at IS NULL OR expires_at>?)",uid,System.currentTimeMillis()));
        var party=CommunityGroups.group(c,uid,"party",false);
        out.put("party",party==null?0:count(c,"cct_members WHERE gid=? AND role<>'pending'",party[0]));
        var g=CommunityGroups.group(c,uid,"guild",false);
        out.putNull("guild");
        if (g!=null) {
            int lvl=Integer.parseInt(g[2]);
            var guild=out.putObject("guild").put("name",g[11]).put("role",g[1]).put("level",lvl).put("xp",Long.parseLong(g[13]))
                .put("tag",lvl>=5?g[6]:"").put("wearing",lvl>=5&&CommunityGroups.yes(g[9])).put("notice",g[5])
                .put("coins",Long.parseLong(g[7])).put("capacity",caps.get(Math.clamp(lvl,1,10)-1))
                .put("members",count(c,"cct_members WHERE gid=? AND role<>'pending'",g[0]));
            var progress=guild.putArray("tasks");
            for (var entry:tasks.entrySet()) {
                String done=one(c,"SELECT progress FROM cct_guild_tasks WHERE gid=? AND task=? AND day_key=?",g[0],entry.getKey(),CommunityNetwork.day());
                progress.addObject().put("name",entry.getKey()).put("goal",entry.getValue().goal())
                    .put("coins",entry.getValue().coins()).put("progress",done==null?0:Integer.parseInt(done));
            }
        }
        var guilds=out.putArray("guilds");
        for(var row:rows(c,"SELECT g.name,g.lvl,COUNT(m.uid),g.mode,g.guild_xp FROM cct_groups g JOIN cct_members m ON m.gid=g.id WHERE g.listed AND g.kind='guild' AND g.mode<>'pending' AND g.closing IS NULL AND m.role<>'pending' GROUP BY g.id ORDER BY g.lvl DESC,g.guild_xp DESC,g.name LIMIT 50"))
            guilds.addObject().put("name",row[0]).put("level",Integer.parseInt(row[1])).put("members",Integer.parseInt(row[2])).put("mode",row[3]).put("xp",Long.parseLong(row[4]));
        var plots=out.putArray("plots");
        for(var row:rows(c,"SELECT plot_id,likes FROM cct_plot_catalog WHERE uid=? AND updated>UTC_TIMESTAMP()-INTERVAL 5 MINUTE ORDER BY likes DESC LIMIT 30",uid))
            plots.addObject().put("id",row[0]).put("likes",Integer.parseInt(row[1]));
        var products=out.putArray("products");
        String rank=RankGate.active(c,UUID.fromString(uid));
        for(var p:catalog) products.addObject().put("sku",p.sku()).put("section",p.section()).put("name",p.name())
            .put("icon",p.icon()).put("price",p.price()).put("temporary",p.temporary()).put("revision",p.revision())
            .put("requiredRank",p.requiredRank()).put("eligible",RankGate.allows(rank,p.requiredRank())).put("type",p.type()).put("value",p.value());
        var orders=out.putArray("orders");
        for(var row:rows(c,"SELECT sku,price,permanent,state FROM cct_shop_orders WHERE uid=? ORDER BY created DESC,id DESC LIMIT 10",uid))
            orders.addObject().put("sku",row[0]).put("price",Integer.parseInt(row[1])).put("permanent",Integer.parseInt(row[2])).put("state",row[3]);
        return out;
    }
}
