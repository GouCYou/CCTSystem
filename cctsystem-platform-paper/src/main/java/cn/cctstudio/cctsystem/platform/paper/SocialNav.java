package cn.cctstudio.cctsystem.platform.paper;

import java.util.*;
import java.nio.charset.StandardCharsets;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.SkullMeta;
import com.destroystokyo.paper.profile.ProfileProperty;
import static cn.cctstudio.cctsystem.platform.paper.CommunityMenus.text;

final class SocialNav {
    // Public alphabet skins, Minecraft Heads (Purple F, Blue P, Lime G, Black S).
    record Tab(String label,String route,Material glass,String hash,String description) {}
    static final List<Tab> TABS=List.of(
        new Tab("个人档案","me",Material.ORANGE_STAINED_GLASS_PANE,"","查看角色信息、点券与会员"),
        new Tab("好友","friends",Material.PURPLE_STAINED_GLASS_PANE,"c113c20be886c387fe5554fefb4e6bc5dd6cc5a3899dcc26cbe3447481ce6","查看好友和好友申请"),
        new Tab("组队","party",Material.LIGHT_BLUE_STAINED_GLASS_PANE,"d489ee15cced4b549930282fcbeb0ff4c1276f630396bba6ba7c03edd90d5","邀请玩家一起游戏"),
        new Tab("公会","guild",Material.LIME_STAINED_GLASS_PANE,"af0a8a0be5d3f3f94bd32a3ed9262e662a5da911919fee91ebccf3b79bf658","查看公会等级、成员和任务"),
        new Tab("设置","friends privacy",Material.GRAY_STAINED_GLASS_PANE,"af22d7cd53d5bfe61eafbc2fb1ac94443eec24f455292139ac9fbdb83d0d09","设置好友、组队与隐私偏好")
    );
    static ItemStack item(Material material,String title,String... lore){
        var item=new ItemStack(material);
        item.editMeta(meta->{
            meta.displayName(text(title.startsWith("&")?title:"&a"+title));
            meta.lore(Arrays.stream(lore).map(s->text("&7"+s)).toList());
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES,ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
        });
        return item;
    }
    static void head(ItemStack item,UUID id,String name){
        var online=Bukkit.getPlayer(id);
        var meta=(SkullMeta)item.getItemMeta();
        if(online!=null)meta.setPlayerProfile(online.getPlayerProfile());
        else meta.setOwningPlayer(Bukkit.getOfflinePlayer(id));
        item.setItemMeta(meta);
    }
    static void draw(Inventory inventory,Player player,int active,java.util.function.BiConsumer<Integer,String> route){
        for(int i=0;i<TABS.size();i++){
            var tab=TABS.get(i);
            var icon=item(Material.PLAYER_HEAD,tab.label,tab.description,"",active==i?"&a当前页面":"&e点击查看！");
            if(i==0)head(icon,player.getUniqueId(),player.getName());
            else {
                var profile=Bukkit.createProfileExact(UUID.nameUUIDFromBytes(tab.hash.getBytes(StandardCharsets.UTF_8)),null);
                String data="{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/"+tab.hash+"\"}}}";
                profile.setProperty(new ProfileProperty("textures",Base64.getEncoder().encodeToString(data.getBytes(StandardCharsets.UTF_8))));
                var skull=(SkullMeta)icon.getItemMeta();
                skull.setPlayerProfile(profile);
                icon.setItemMeta(skull);
            }
            inventory.setItem(i+2,icon);
            route.accept(i+2,tab.route);
        }
        var pane=item(TABS.get(active).glass," ");
        for(int slot=9;slot<18;slot++)inventory.setItem(slot,pane);
    }
}
