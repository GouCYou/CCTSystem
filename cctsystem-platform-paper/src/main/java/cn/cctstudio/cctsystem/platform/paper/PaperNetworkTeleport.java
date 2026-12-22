package cn.cctstudio.cctsystem.platform.paper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperNetworkTeleport {
    private final JavaPlugin plugin;

    private final PaperTeleport owner;
    private Object duelApi;
    private java.lang.reflect.Method inFight,inEvent;

    boolean fighting(Player player) {
        var duel=plugin.getServer().getPluginManager().getPlugin("StrikePractice");
        if(duel==null)return false;
        if(!duel.isEnabled())return true;
        try {
            if(duelApi==null){
                var loader=duel.getClass().getClassLoader();
                var type=loader.loadClass("ga.strikepractice.api.StrikePracticeAPI");
                inFight=type.getMethod("isInFight",Player.class);
                inEvent=type.getMethod("isInEvent",Player.class);
                duelApi=loader.loadClass("ga.strikepractice.StrikePractice").getMethod("getAPI").invoke(null);
            }
            return duelApi==null || Boolean.TRUE.equals(inFight.invoke(duelApi,player))
                || Boolean.TRUE.equals(inEvent.invoke(duelApi,player));
        } catch(ReflectiveOperationException|LinkageError error){return true;}
    }

    void social(Player p,String action,UUID token,String... args){
        if(p==null)return;
        String[] fields=new String[3+args.length];
        fields[0]="TP_SOCIAL";fields[1]=action;fields[2]=token.toString();
        System.arraycopy(args,0,fields,3,args.length);
        send(p,fields);
    }

    PaperNetworkTeleport(JavaPlugin plugin,PaperTeleport owner) {
        this.owner=owner;
        this.plugin = plugin;
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin,
            PaperNetworkChat.CHANNEL, this::receive);
    }

    void request(Player administrator, String mover, String target) {
        send(administrator, "TP_ADMIN_REQUEST", mover, target);
    }

    boolean consentTeleport(Player mover,Player target){
        if(parkourLoading(mover)||parkourLoading(target))return false;
        // Parkour validates destination bounds, switches courses and invalidates timed runs
        // only for CCTSystem-marked teleports. Never grant permissions or dispatch admin commands.
        if(plugin.getServer().getPluginManager().isPluginEnabled("CCTParkour"))
            return teleportLocation(mover,target.getLocation());
        return mover.teleport(target.getLocation(),TeleportCause.COMMAND);
    }

    boolean teleport(Player mover, Player target) {
        if (fighting(mover) || fighting(target) || mover.isDead() || target.isDead() || parkourLoading(mover) || parkourLoading(target)) return false;
        return teleportLocation(mover, target.getLocation());
    }

    boolean teleportOfflineLocal(Player mover, PaperOfflineLocations.LastLocation location) {
        if (location == null) return false;
        World world = plugin.getServer().getWorld(location.world());
        if (world == null) return false;
        return teleportLocation(mover, new Location(
            world, location.x(), location.y(), location.z(), location.yaw(), location.pitch()));
    }

    private boolean teleportLocation(Player mover, Location location) {
        if (fighting(mover) || mover.isDead() || parkourLoading(mover) || location == null || location.getWorld() == null) return false;
        mover.setMetadata("cctsystem.admin-teleport", new FixedMetadataValue(plugin, true));
        try {
            return mover.teleport(location, TeleportCause.COMMAND);
        } finally {
            mover.removeMetadata("cctsystem.admin-teleport", plugin);
        }
    }

    private void receive(String channel, Player mover, byte[] payload) {
        try (var input = new DataInputStream(new ByteArrayInputStream(payload))) {
            String type = input.readUTF();
            if(type.equals("TP_CHECK")){
                UUID token=UUID.fromString(input.readUTF());
                boolean consent=Boolean.parseBoolean(input.readUTF());
                plugin.getServer().getScheduler().runTask(plugin,()->{
                    if(mover.isOnline())social(mover,"checked",token,
                        Boolean.toString(consent?owner.eligible(mover):!fighting(mover)));
                });
            } else if(java.util.Set.of("TP_OFFER","TP_SENT","TP_END","TP_WARM").contains(type)){
                UUID token=UUID.fromString(input.readUTF());
                String[] data=new String[switch(type){case "TP_OFFER"->4;case "TP_WARM","TP_SENT"->2;default->1;}];
                for(int i=0;i<data.length;i++)data[i]=input.readUTF();
                if(input.available()==0)plugin.getServer().getScheduler().runTask(plugin,()->owner.receive(mover,type,token,data));
            } else if (type.equals("TP_ADMIN_ARRIVE") || type.equals("TP_SOCIAL_ARRIVE")) {
                UUID token = UUID.fromString(input.readUTF());
                UUID target = UUID.fromString(input.readUTF());
                long deadline = input.readLong();
                if (input.available() == 0) {
                    plugin.getServer().getScheduler().runTask(plugin, () -> complete(mover, token, target, deadline,type.equals("TP_SOCIAL_ARRIVE")));
                }
            } else if (type.equals("TP_ADMIN_ARRIVE_LOC")) {
                UUID token = UUID.fromString(input.readUTF());
                String worldName = input.readUTF();
                double x = input.readDouble();
                double y = input.readDouble();
                double z = input.readDouble();
                float yaw = input.readFloat();
                float pitch = input.readFloat();
                long deadline = input.readLong();
                if (input.available() == 0) {
                    plugin.getServer().getScheduler().runTask(plugin, () ->
                        completeLocation(mover, token, worldName, x, y, z, yaw, pitch, deadline));
                }
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // Discard malformed messages on the shared channel.
        }
    }

    private void complete(Player mover, UUID token, UUID targetId, long deadline,boolean consent) {
        if (!mover.isOnline() || System.currentTimeMillis() >= deadline) return;
        Player target = plugin.getServer().getPlayer(targetId);
        if (target != null && (parkourLoading(mover) || parkourLoading(target))) {
            plugin.getServer().getScheduler().runTaskLater(plugin,
                () -> complete(mover, token, targetId, deadline,consent), 2);
            return;
        }
        boolean success = target != null && (consent
            ? owner.eligible(mover) && owner.eligible(target) && mover.canSee(target) && target.canSee(mover)
                && consentTeleport(mover,target)
            : teleport(mover,target));
        if(success && consent)owner.arrived(mover);
        send(mover, "TP_ADMIN_RESULT", token.toString(), success ? "ok" : "failed");
    }

    private void completeLocation(Player mover, UUID token, String worldName, double x, double y, double z,
                                  float yaw, float pitch, long deadline) {
        if (!mover.isOnline() || System.currentTimeMillis() >= deadline) return;
        if (parkourLoading(mover)) {
            plugin.getServer().getScheduler().runTaskLater(plugin,
                () -> completeLocation(mover, token, worldName, x, y, z, yaw, pitch, deadline), 2);
            return;
        }
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
            || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            send(mover, "TP_ADMIN_RESULT", token.toString(), "failed");
            return;
        }
        World world = plugin.getServer().getWorld(worldName);
        if (world == null) {
            send(mover, "TP_ADMIN_RESULT", token.toString(), "world-missing");
            return;
        }
        boolean success = teleportLocation(mover, new Location(world, x, y, z, yaw, pitch));
        send(mover, "TP_ADMIN_RESULT", token.toString(), success ? "ok" : "failed");
    }

    private boolean parkourLoading(Player player) {
        return player.getMetadata("cctparkour.loading").stream().anyMatch(value ->
            value.getOwningPlugin() != null && value.getOwningPlugin().getName().equals("CCTParkour"));
    }

    private void send(Player player, String... fields) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(bytes)) {
            for (String field : fields) output.writeUTF(field);
            player.sendPluginMessage(plugin, PaperNetworkChat.CHANNEL, bytes.toByteArray());
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
