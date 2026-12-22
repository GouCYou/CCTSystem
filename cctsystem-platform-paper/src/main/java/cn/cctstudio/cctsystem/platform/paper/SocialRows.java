package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;

final class SocialRows {
    private SocialRows(){}
    static List<String[]> friends(List<String[]> all,int filter,String query){
        String search=query.toLowerCase(Locale.ROOT);
        return all.stream().filter(row->row[0].toLowerCase(Locale.ROOT).contains(search))
            .filter(row->switch(filter){
                case 1 -> !Set.of("离线","待处理申请","已申请").contains(row[1]);
                case 2 -> row[0].startsWith("★ ")&&!Set.of("已申请","待处理申请").contains(row[1]);
                case 3 -> row[1].equals("待处理申请");
                case 4 -> row[1].equals("已申请");
                default -> !Set.of("已申请","待处理申请").contains(row[1]);
            }).toList();
    }
    static final Set<String> PARTY=Set.of("jump","summon","invite","accept","deny","join","leave","list","roster","members","manage","chat","create","kick","leader","promote","demote","transfer","disband","invites","help","settings","menu","remove","decline","l","i");
    static String[] normalize(String[] args){
        if(args.length<2)return args;
        String kind=args[0].toLowerCase(Locale.ROOT),op=args[1].toLowerCase(Locale.ROOT);
        if(kind.equals("party")&&args.length==2&&!PARTY.contains(op))return new String[]{"party","invite",args[1]};
        var next=args.clone();
        if(kind.equals("party")||kind.equals("guild"))next[1]=switch(op){
            case "leader"->"transfer";case "remove"->"kick";case "decline"->"deny";
            case "l","list"->"roster";case "i"->"invite";default->op;
        };
        if(kind.equals("friends"))next[1]=switch(op){case "best"->"favorite";case "nickname"->"note";case "l"->"list";case "decline"->"deny";default->op;};
        return next;
    }
    static boolean can(String[] team,String op){
        if(team[11]==null&&op.equals("invite"))return true;
        if(team[11]==null&&team[1].equals("admin"))return Set.of("invite","kick").contains(op);
        if(team[11]!=null&&Set.of("style","buy","equip","project").contains(op))
            return canManageGuildShop(team);
        return team[1].equals("leader") || team[1].equals("deputy")&&Set.of("kick","approve","invite","notice").contains(op)
            || team[1].equals("admin")&&Arrays.asList(team[10].split(",")).contains(op);
    }
    static boolean canManageGuildShop(String[] team){
        return team!=null&&team[11]!=null&&(team[1].equals("leader")||team[1].equals("deputy"));
    }
}
