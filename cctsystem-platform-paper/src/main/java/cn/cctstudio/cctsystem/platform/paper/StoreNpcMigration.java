package cn.cctstudio.cctsystem.platform.paper;
import java.io.File;
import java.util.UUID;
import org.bukkit.configuration.file.YamlConfiguration;

/** Citizens can save the old in-memory command on shutdown. Only migrate the two exact legacy NPCs. */
final class StoreNpcMigration {
    static void run(PaperBootstrap plugin,String node){
        int id=switch(node){case "lobby"->46;case "survival"->67;default->-1;};
        if(id<0)return;
        var citizens=plugin.getServer().getPluginManager().getPlugin("Citizens");
        if(citizens==null||!citizens.isEnabled())return;
        var yaml=YamlConfiguration.loadConfiguration(new File(citizens.getDataFolder(),"saves.yml"));
        String base="npc."+id+".";
        String uuid=id==46?"e871c7e7-b6b2-4245-9528-174eea37bbad":"06bf90c7-c803-46cc-b61e-2e6f3690aca1";
        if(!uuid.equals(yaml.getString(base+"uuid")))return;
        var commands=yaml.getMapList(base+"traits.commandtrait.commands");
        if(commands.size()!=1 || !commands.getFirst().equals(java.util.Map.of("command","cct vip","hand","RIGHT","player",true)))return;
        try {
            var cl=citizens.getClass().getClassLoader();
            var registry=cl.loadClass("net.citizensnpcs.api.CitizensAPI").getMethod("getNPCRegistry").invoke(null);
            var npc=cl.loadClass("net.citizensnpcs.api.npc.NPCRegistry").getMethod("getByUniqueId",UUID.class).invoke(registry,UUID.fromString(uuid));
            if(npc==null)return;
            var api=cl.loadClass("net.citizensnpcs.api.npc.NPC");
            var trait=cl.loadClass("net.citizensnpcs.trait.CommandTrait");
            var t=api.getMethod("getTraitNullable",Class.class).invoke(npc,trait);
            if(t==null||!Boolean.TRUE.equals(trait.getMethod("hasCommandId",int.class).invoke(t,0)))return;
            var builder=cl.loadClass(trait.getName()+"$NPCCommandBuilder");
            var hand=cl.loadClass(trait.getName()+"$Hand");
            Object command=builder.getConstructor(String.class,hand).newInstance("cct store",hand.getField("RIGHT").get(null));
            builder.getMethod("player",boolean.class).invoke(command,true);
            trait.getMethod("addCommand",builder).invoke(t,command);
            trait.getMethod("removeCommandById",int.class).invoke(t,0);
            api.getMethod("setName",String.class).invoke(npc,"&6&l点券商店<br>&r&f&l右键打开商店");
            plugin.getLogger().info("Updated store NPC "+id);
        }catch(ReflectiveOperationException|RuntimeException e){
            plugin.getLogger().warning("Unable to update store NPC "+id+": "+e.getMessage());
        }
    }
}
