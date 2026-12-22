package cn.cctstudio.cctsystem.platform.paper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

final class ProfileStats {
    static final Map<String,String> LABELS;
    static {
        var labels=new LinkedHashMap<String,String>();
        labels.put("health","&c❤生命值");
        labels.put("strength","&4➽力量");
        labels.put("toughness","&5✦韧性");
        labels.put("regeneration","&6❥再生");
        labels.put("luck","&2☘幸运");
        labels.put("wisdom","&9✿智慧");
        LABELS=Collections.unmodifiableMap(labels);
    }
    static String decimal(String value,boolean coins){
        if(value==null||value.isBlank())return "—";
        String number=value.replaceAll("(?i)[§&][0-9a-fk-orx]","").strip();
        if(coins)number=number.replace(",","").replace("$","").strip();
        try {
            var n=new BigDecimal(number).setScale(1,RoundingMode.HALF_UP);
            return coins?String.format(Locale.ROOT,"%,.1f",n):n.toPlainString();
        }catch(NumberFormatException ignored){return "—";}
    }
    static String source(String key){
        if(key.equals("coins"))return "cmi_user_balance_formatted";
        return LABELS.containsKey(key)?"aureliumskills_"+key:null;
    }
}
