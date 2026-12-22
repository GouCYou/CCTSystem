package cn.cctstudio.cctsystem.platform.paper;

import java.sql.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

final class TicketCommands {
    static final String USAGE="/cctadmin wallet check <玩家> 或 give <玩家名,玩家名|@online|@all> <每人点券> <7d|12h|30m|北京时间yyyy-MM-dd'T'HH:mm> [确认]";
    static final DateTimeFormatter FORMAT=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm").withResolverStyle(ResolverStyle.STRICT);
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    static Instant expiry(String raw,Instant now){
        try {
            Instant end;
            if(raw.matches("[0-9]{1,9}[dhm]?")){
                long n=Long.parseLong(raw.replaceAll("[dhm]$",""));
                end=now.plusSeconds(n*(raw.endsWith("m")?60L:raw.endsWith("h")?3600L:86400L));
            }else end=LocalDateTime.parse(raw,FORMAT).atZone(ZONE).toInstant();
            check(end.isAfter(now)&&!end.isAfter(now.plus(Duration.ofDays(3650))),"有效期应大于零且不超过 3650 天.");
            return end;
        }catch(DateTimeException e){throw new Refused("有效期示例：7d、12h、30m 或 2027-01-01T00:00（北京时间）");}
    }
    static String execute(Connection c,String issuer,String[] args)throws SQLException {
        if(args.length==3&&args[1].equalsIgnoreCase("check")){
            var id=lookup(c,args[2]);
            var records=rows(c,"SELECT SUM(available),DATE_FORMAT(DATE_ADD(expires,INTERVAL 8 HOUR),'%Y-%m-%d %H:%i:%s') FROM cct_tickets WHERE uid=? AND available>0 AND expires>UTC_TIMESTAMP(3) GROUP BY expires ORDER BY expires",id);
            long total=records.stream().mapToLong(r->Long.parseLong(r[0])).sum();
            var reply=new StringBuilder(args[2]+" 的有效限时点券："+total);
            for(var row:records)reply.append("\n").append(row[0]).append(" 点券，到期时间（北京）").append(row[1]);
            return reply.toString();
        }
        check((args.length==5||args.length==6)&&args[1].equalsIgnoreCase("give"),USAGE);
        check(args[3].matches("[1-9][0-9]{0,8}"),"点券数量应为正整数，最多 9 位.");
        int amount=Integer.parseInt(args[3]);
        Instant end=expiry(args[4],Instant.now());
        var ids=new LinkedHashSet<String>();
        String selector=args[2].replace('，',',');
        if(selector.equalsIgnoreCase("@online")||selector.equalsIgnoreCase("@all")){
            String sql=selector.equalsIgnoreCase("@all")?"SELECT BIN_TO_UUID(player_uuid) FROM cct_players":
                "SELECT o.uid FROM cct_presence o JOIN cct_players p ON p.player_uuid=UUID_TO_BIN(o.uid) WHERE o.node<>'login' AND o.updated>UTC_TIMESTAMP()-INTERVAL 30 SECOND";
            for(var row:rows(c,sql))ids.add(row[0]);
        }else for(String name:selector.split(",",-1))ids.add(lookup(c,name));
        check(!ids.isEmpty(),"没有符合条件的玩家.");
        String summary=ids.size()+" 人，每人 "+amount+" 限时点券，共 "+(long)ids.size()*amount+"，北京时间 "+FORMAT.format(end.atZone(ZONE))+" 到期.";
        if((selector.startsWith("@")||selector.contains(",")||args.length==6)&&!(args.length==6&&args[5].equals("确认")))
            return "预览 "+summary+" 如需发放，请在原指令末尾加上 确认";
        try(var st=c.prepareStatement("INSERT INTO cct_tickets(batch,uid,amount,available,expires,issuer) VALUES(UUID(),?,?,?,?,?)")){
            for(String id:ids){
                st.setString(1,id);st.setInt(2,amount);st.setInt(3,amount);
                st.setObject(4,LocalDateTime.ofInstant(end,ZoneOffset.UTC));st.setString(5,issuer);st.addBatch();
            }
            st.executeBatch();
        }
        return "已发放 "+summary;
    }
    static void admin(CommunityMenus menus,CommandSender sender,String[] args){
        if(args.length<2||args[1].equalsIgnoreCase("help")){sender.sendMessage(USAGE);return;}
        String issuer=sender instanceof Player p?p.getUniqueId().toString():"console";
        menus.db.tx(c->execute(c,issuer,args)).whenComplete((reply,error)->{
            if(!menus.plugin.isEnabled())return;
            org.bukkit.Bukkit.getScheduler().runTask(menus.plugin,()->{
                Throwable cause=error instanceof java.util.concurrent.CompletionException?error.getCause():error;
                if(cause==null)sender.sendMessage(reply);
                else if(cause instanceof Refused)sender.sendMessage(cause.getMessage());
                else {
                    menus.plugin.getLogger().log(java.util.logging.Level.WARNING,"Wallet operation failed",cause);
                    sender.sendMessage("操作异常，请先查询记录再重试.");
                }
            });
        });
    }
}
