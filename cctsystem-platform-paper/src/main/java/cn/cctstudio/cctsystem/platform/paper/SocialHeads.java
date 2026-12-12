package cn.cctstudio.cctsystem.platform.paper;

import com.destroystokyo.paper.profile.ProfileProperty;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.messaging.PluginMessageListener;

final class SocialHeads implements PluginMessageListener {
    private final PaperBootstrap plugin;
    private final Map<UUID,Cached> cache=new HashMap<>();
    private final Map<UUID,Request> pending=new HashMap<>();
    record Cached(String hash,long until){}
    record Target(Player viewer,Inventory inventory,int slot){}
    record Request(UUID token,UUID carrier,List<Target> targets){}
    SocialHeads(PaperBootstrap plugin){
        this.plugin=plugin;
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin,PaperNetworkChat.CHANNEL,this);
    }
    void load(Player viewer,Inventory inv,int slot,UUID id,String name){
        Target target=new Target(viewer,inv,slot);
        Cached known=cache.get(id);
        if(known!=null&&known.until>System.currentTimeMillis()){apply(target,id,known.hash);return;}
        Request existing=pending.get(id);
        if(existing!=null){existing.targets.add(target);return;}
        Request req=new Request(UUID.randomUUID(),viewer.getUniqueId(),new ArrayList<>(List.of(target)));
        pending.put(id,req);
        try{
            var bytes=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(bytes)){
                out.writeUTF("HEAD_LOOKUP");out.writeUTF(req.token.toString());
                out.writeUTF(id.toString());out.writeUTF(name);
            }
            viewer.sendPluginMessage(plugin,PaperNetworkChat.CHANNEL,bytes.toByteArray());
        }catch(IOException ex){pending.remove(id);return;}
        Bukkit.getScheduler().runTaskLater(plugin,()->pending.remove(id,req),400L);
    }
    @Override public void onPluginMessageReceived(String channel,Player carrier,byte[] data){
        try(var input=new DataInputStream(new ByteArrayInputStream(data))){
            if(!"HEAD_RESULT".equals(input.readUTF()))return;
            UUID token=UUID.fromString(input.readUTF()),id=UUID.fromString(input.readUTF());
            String hash=input.readUTF();
            Request req=pending.get(id);
            if(req==null||!req.token.equals(token)||!req.carrier.equals(carrier.getUniqueId())
                ||!hash.isEmpty()&&!hash.matches("[0-9a-f]{32,128}"))return;
            pending.remove(id);
            if(cache.size()>=2048)cache.clear();
            cache.put(id,new Cached(hash,System.currentTimeMillis()+(hash.isEmpty()?30000:180000)));
            for(Target t:req.targets)if(t.viewer.isOnline()&&t.viewer.getOpenInventory().getTopInventory()==t.inventory)apply(t,id,hash);
        }catch(IOException|IllegalArgumentException ignored){}
    }
    private void apply(Target t,UUID id,String hash){
        if(hash.isBlank())return;
        var item=t.inventory.getItem(t.slot);
        if(item==null||!(item.getItemMeta() instanceof SkullMeta skull))return;
        var profile=Bukkit.createProfileExact(UUID.nameUUIDFromBytes((id+hash).getBytes(StandardCharsets.UTF_8)),null);
        String json="{\"textures\":{\"SKIN\":{\"url\":\"http://textures.minecraft.net/texture/"+hash+"\"}}}";
        profile.setProperty(new ProfileProperty("textures",Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8))));
        skull.setPlayerProfile(profile);item.setItemMeta(skull);t.inventory.setItem(t.slot,item);
    }
}
