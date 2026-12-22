package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.*;
import static net.kyori.adventure.text.format.NamedTextColor.*;
import static net.kyori.adventure.text.Component.text;

final class SocialChat {
    private static final Component BORDER=text("-".repeat(53),BLUE).decorate(TextDecoration.STRIKETHROUGH);
    static Component frame(Component body){
        return Component.empty().append(BORDER).appendNewline().append(body).appendNewline().append(BORDER);
    }
    static Component button(String label,NamedTextColor color,String cmd,String hint){
        return text(label,color).clickEvent(ClickEvent.runCommand("/cct "+cmd)).hoverEvent(text(hint,YELLOW));
    }
    static Component help(String kind){
        boolean guild=kind.equals("guild"),friends=kind.equals("friends");
        String root=friends?"/friend ":guild?"/guild ":"/party ";
        String[] lines=(friends?"""
            list [页码]|查看好友列表
            add <玩家>|发送好友申请
            accept <玩家>|接受好友申请
            deny <玩家>|拒绝或撤回申请
            requests|查看好友申请
            best <玩家>|切换特别关注
            nickname <玩家> [备注]|设置或清除备注
            notifications|切换好友上下线提醒
            remove <玩家>|删除好友
            block <玩家>|屏蔽玩家
            unblock <玩家>|解除屏蔽
            blocked|查看屏蔽列表
            jump <玩家>|前往好友所在服务器
            privacy|设置状态与隐私
            setting 5|切换在线与忙碌
            menu|打开好友菜单
            """:guild?"""
            list [页码]|查看公会成员
            chat [消息]|切换频道或发送一条公会消息
            menu|打开公会菜单
            create <名称>|创建公会
            info [公会名]|查看公会资料
            browse|浏览公开公会
            join <公会>|申请加入公会
            invite <玩家>|邀请玩家
            invites|查看收到的公会邀请
            accept <公会>|接受公会邀请
            deny <公会>|拒绝公会邀请
            requests|审核入会申请
            approve <玩家>|同意入会申请
            reject <玩家>|拒绝入会申请
            motd [行号] [内容]|查看或编辑进服公告
            promote <玩家>|提升职位
            demote <玩家>|降低职位
            kick <玩家>|移除成员
            transfer <玩家>|转让会长
            rename <新名称>|修改公会名称（30 天冷却，禁止符号）
            tag <简称>|设置公会简称（纯英文转大写，7 天冷却）
            wear|佩戴或取下简称
            settings|管理公会设置
            log|查看公会记录
            leave|退出公会
            disband|确认解散公会
            cancel|取消解散公会
            """:"""
            create|创建派对
            invite <玩家>|邀请玩家，也可用 /p 玩家名
            invites|查看收到的派对邀请
            jump <队员>|前往队员所在子服
            summon <队员>|邀请队员来此子服
            accept <玩家>|接受派对邀请
            deny <玩家>|拒绝派对邀请
            list [页码]|查看派对成员
            chat [消息]|切换频道或发送一条派对消息
            promote <玩家>|提升职位
            demote <玩家>|降低职位
            transfer <玩家>|转让队长
            kick <玩家>|移除队员
            settings|管理派对设置
            leave|退出派对
            disband|确认解散派对
            menu|打开派对菜单
            """).strip().split("\\n");
        var body=Component.text().append(text(friends?"好友指令":guild?"公会指令":"派对指令",GREEN));
        for(String line:lines){
            String usage=line.substring(0,line.indexOf('|'));
            String fill=root+usage.split(" ")[0]+" ";
            Component entry=text(root+usage,YELLOW).append(text(" - ",DARK_GRAY))
                .append(text(line.substring(line.indexOf('|')+1),AQUA))
                .hoverEvent(text("点击将指令填入聊天框",GRAY)).clickEvent(ClickEvent.suggestCommand(fill));
            body.appendNewline().append(entry);
        }
        var edge=guild?BORDER.color(AQUA):BORDER;
        return Component.empty().append(edge).appendNewline().append(body.build()).appendNewline().append(edge);
    }
    private static final java.util.regex.Pattern COLOR_CODE =
        java.util.regex.Pattern.compile("(?i)&x(&[0-9a-f]){6}|&#[0-9a-f]{6}|&[0-9a-fr]");
    static String extractColor(String prefixLegacy){
        if(prefixLegacy==null||prefixLegacy.isBlank())return "&7";
        String normalized=prefixLegacy.replace('§','&');
        String last="&7";
        var matcher=COLOR_CODE.matcher(normalized);
        while(matcher.find()){
            String token=matcher.group();
            last=token.equalsIgnoreCase("&r")?"&7":token;
        }
        return last;
    }
    static String coloredId(String name,String prefixLegacy){
        return extractColor(prefixLegacy)+name;
    }
    static Component message(String raw){return message(raw,null);}
    static String actor(String raw){
        if(!raw.startsWith("@")||raw.indexOf('|')<0)return "";
        if(raw.startsWith("@guild|")){
            String[] parts=raw.split("\\|",-1);
            return parts.length>=3?parts[2]:"";
        }
        return raw.substring(raw.indexOf('|')+1);
    }
    static Component channel(String raw, PaperNetworkMentions.Directory directory) {
        String[] fields = raw.split("[|]", 3);
        if (fields.length != 3) return Component.empty();
        String[] header = fields[0].split("[+]", 2);
        boolean guild = header[0].equals("!guild");
        if (!guild && !header[0].equals("!party")) return Component.empty();
        var all = header.length == 2 ? MentionColorPreset.fromKey(header[1]) : Optional.<MentionColorPreset>empty();
        Component body = cn.cctstudio.cctsystem.bridge.NetworkMention.coloredBody(fields[2], part -> part.contains("@")
            ? PaperChatMention.formatMentions(part, directory.names(), directory.colors(),
                all.isPresent(), all.orElse(MentionColorPreset.defaultPreset())).component()
            : text(part));
        return text(guild ? "公会 > " : "派对 > ", guild ? DARK_GREEN : BLUE)
            .append(CommunityMenus.text(fields[1])).append(text("：", GRAY)).append(body.color(WHITE));
    }

    static Component message(String raw,Component ranked){
        if(raw.startsWith("!guild|")||raw.startsWith("!party|")){
            return channel(raw, PaperNetworkMentions.Directory.EMPTY);
        }
        if(raw.startsWith("["))return text(raw);
        String[] parts=raw.split("\\|",-1);
        if(parts[0].equals("@guild")&&(parts.length==2||parts.length==3)&&parts[1].matches("[\\p{L}\\p{N}_.~-]{1,32}")){
            String guildName=parts[1];
            Component guildTitle=text(guildName,AQUA);
            Component header;
            if(parts.length==3&&!parts[2].isBlank()){
                Component inviter=ranked==null?text(parts[2],WHITE):ranked;
                header=inviter.append(text(" 邀请你加入公会 ",YELLOW)).append(guildTitle).append(text("！",YELLOW));
            }else{
                header=text("公会 ",YELLOW).append(guildTitle).append(text(" 邀请你加入！",YELLOW));
            }
            header=header.append(text(" 邀请有效期为 24 小时.",GRAY));
            Component buttons=button("[接受]",GREEN,"guild accept "+guildName,"点击接受")
                .append(text("  ")).append(button("[拒绝]",RED,"guild deny "+guildName,"点击拒绝"));
            return frame(header.appendNewline().append(buttons));
        }
        if(parts.length!=2||!parts[1].matches("[\\p{L}\\p{N}_.~-]{1,32}"))return frame(raw.contains("&")?CommunityMenus.text("&e"+raw):text(raw,YELLOW));
        String name=parts[1];
        Component player=ranked==null?text(name,GRAY):ranked;
        if(parts[0].equals("@partyOn")||parts[0].equals("@partyOff")){
            boolean online=parts[0].equals("@partyOn");
            return text("派对 > ",BLUE).append(player).append(text(online?" 上线了.":" 下线了.",online?YELLOW:GRAY));
        }
        if(parts[0].equals("@guildOn")||parts[0].equals("@guildOff")){
            boolean online=parts[0].equals("@guildOn");
            return text("公会 > ",DARK_GREEN).append(player).append(text(online?" 上线了.":" 下线了.",online?YELLOW:GRAY));
        }
        if(parts[0].equals("@online")||parts[0].equals("@offline")){
            boolean online=parts[0].equals("@online");
            return text("好友 > ",DARK_GREEN).append(player).append(text(online?" 上线了.":" 下线了.",online?YELLOW:GRAY));
        }
        return frame(switch(parts[0]){
            case "@friend","@party","@guild"->{
                boolean friend=parts[0].equals("@friend"),guild=parts[0].equals("@guild");
                String route=friend?"friends":guild?"guild":"party";
                Component header=friend?text("好友申请来自 ",YELLOW).append(player):
                    player.append(text(guild?" 邀请你加入公会！":" 邀请你加入派对！",YELLOW));
                header=header.append(text(friend||guild?" 邀请有效期为 24 小时.":" 邀请有效期为 60 秒.",GRAY));
                Component buttons=button("[接受]",GREEN,route+" accept "+name,"点击接受")
                    .append(text("  ")).append(button("[拒绝]",RED,route+" deny "+name,"点击拒绝"));
                if(friend)buttons=buttons.append(text("  ")).append(button("[屏蔽]",DARK_RED,"friends block "+name,"屏蔽该玩家"));
                yield header.appendNewline().append(buttons);
            }
            case "@added"->text("你和 ",YELLOW).append(player).append(text(" 成为了好友！",GREEN));
            case "@sent"->text("已向 ",YELLOW).append(player).append(text(" 发送好友申请！",YELLOW));
            case "@removed"->player.append(text(" 已从好友列表中移除.",YELLOW));
            case "@invited"->text("你邀请了 ",YELLOW).append(player).append(text(" 加入派对！邀请有效期为 60 秒.",YELLOW));
            case "@joined"->player.append(text(" 加入了派对！",YELLOW));
            case "@guildJoined"->player.append(text(" 加入了公会！",YELLOW));
            case "@accepted"->text("你加入了 ",YELLOW).append(player).append(text(" 的派对！",YELLOW));
            case "@summon"->player.append(text(" 邀请你前往所在子服. ",YELLOW))
                .append(button("[前往]",GREEN,"party jump "+name,"前往队员所在子服"));
            case "@kicked"->player.append(text(" 被移出了派对.",YELLOW));
            case "@left"->player.append(text(" 离开了派对.",YELLOW));
            default->text(raw,YELLOW);
        });
    }
    static Component roster(String kind,List<String[]> rows,String number){
        boolean friends=kind.equals("friends"),guild=kind.equals("guild");
        var data=friends?rows.stream().filter(r->!Set.of("已申请","待处理申请").contains(r[1])).toList():rows;
        int total=Math.max(1,(data.size()+7)/8);
        int page=number.matches("[0-9]{1,6}")?Math.clamp(Integer.parseInt(number),1,total):1;
        String cmd=kind+(friends?" list ":" roster ");
        var body=Component.text().append(text((friends?"好友列表":guild?"公会成员":"派对成员")+" ("+data.size()+")   ",GOLD));
        if(page>1)body.append(button("◀ ",GREEN,cmd+(page-1),"上一页"));
        body.append(text("第 "+page+" / "+total+" 页",YELLOW));
        if(page<total)body.append(button(" ▶",GREEN,cmd+(page+1),"下一页"));
        for(int i=(page-1)*8;i<Math.min(page*8,data.size());i++){
            var r=data.get(i);
            String state=friends?r[1]:guild?CommunityGroups.role(r[1]):CommunityGroups.partyRole(r[1]);
            Component title=r.length>10?CommunityMenus.text(r[10]):text(r[0],GRAY);
            if(kind.equals("party")&&r.length>10)state+="  "+(r[8]==null?"离线":r[8]);
            if(friends&&r.length>10)state=r[8]==null?"离线":"正在"+r[8];
            if(r.length>11&&r[8]!=null&&Boolean.parseBoolean(r[11]))state+="  忙碌";
            body.appendNewline().append(title.clickEvent(ClickEvent.runCommand("/cct "+r[2])).hoverEvent(text("点击查看玩家资料",YELLOW)))
                .append(text("  "+state,state.equals("离线")?GRAY:GREEN));
        }
        if(data.isEmpty())body.appendNewline().append(text(friends?"使用 /f add 玩家名 添加好友.":guild?"你还没有加入公会.":"你还没有加入派对.",GRAY));
        if(friends&&rows.size()>data.size())body.appendNewline().append(button("[查看好友申请]",YELLOW,"friends requests","打开好友列表"));
        return frame(body.build());
    }
}
