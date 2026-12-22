package cn.cctstudio.cctsystem.platform.velocity;

import com.velocitypowered.api.proxy.*;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.*;
import com.velocitypowered.api.scheduler.Scheduler;
import java.io.*;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VelocityTeleportTest {
    static <T> T fake(Class<T> type,BiFunction<String,Object[],Object> fn){
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},
            (self,m,args)->m.getName().equals("equals")?self==args[0]:fn.apply(m.getName(),args)));
    }
    static DataInputStream fields(String... values)throws IOException{
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);
        for(var s:values)out.writeUTF(s);
        return new DataInputStream(new ByteArrayInputStream(bytes.toByteArray()));
    }
    static class Side {
        UUID id=UUID.randomUUID();
        String check;
        List<String> moved = new ArrayList<>();
        List<String> packets=new ArrayList<>();
        ServerConnection connection;
        Player player=fake(Player.class,(m,args)->switch(m){
            case "getCurrentServer" -> Optional.ofNullable(connection);
            case "isActive" -> true;
            case "getUniqueId" -> id;
            default -> null;
        });
        Side(String server){
            var info=new ServerInfo(server,new InetSocketAddress("localhost",25565));
            var registered=fake(RegisteredServer.class,(m,args)->info);
            connection=fake(ServerConnection.class,(m,args)->switch(m){
                case "getServer" -> registered;
                case "getServerInfo" -> info;
                case "getPlayer" -> player;
                case "sendPluginMessage" -> {
                    try{
                        var in=new DataInputStream(new ByteArrayInputStream((byte[])args[1]));
                        String type=in.readUTF();
                        packets.add(type);
                        if (type.equals("TP_END")) {
                            String token = in.readUTF();
                            if (in.readUTF().equals("moved")) moved.add(token);
                        }
                        if(type.equals("TP_CHECK"))check=in.readUTF();
                    }
                    catch(IOException e){throw new AssertionError(e);}
                    yield true;
                }
                default -> null;
            });
        }
    }
    @Test void onlyRecipientCanAcceptAndOnlyMoverWarmsUp()throws IOException{
        for(boolean here:List.of(false,true)){
            var a=new Side("survival");
            var b=new Side("duel");
            Scheduler.TaskBuilder[] task=new Scheduler.TaskBuilder[1];
            task[0]=fake(Scheduler.TaskBuilder.class,(m,args)->m.equals("delay")?task[0]:null);
            var scheduler=fake(Scheduler.class,(m,args)->task[0]);
            var proxy=fake(ProxyServer.class,(m,args)->switch(m){
                case "getScheduler" -> scheduler;
                case "getPlayer" -> Optional.of(a.id.equals(args[0])?a.player:b.player);
                default -> List.of(a.player,b.player);
            });
            var channel=MinecraftChannelIdentifier.from("cctsystem:network");
            var directory=new VelocityNetworkMentions(proxy,channel,x->false,x->null);
            for(var side:List.of(a,b)){
                var bytes=new ByteArrayOutputStream();
                var out=new DataOutputStream(bytes);
                out.writeUTF(side==a?"Alice":"Bob");out.writeBoolean(false);out.writeInt(0);out.writeInt(0);
                directory.update(side.connection,new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
            }
            var tp=new VelocityNetworkTeleport(this,proxy,channel,()->null,()->null);
            String id=UUID.randomUUID().toString();
            tp.social(a.connection,fields("ask",id,"Bob",""+here,"60000"),directory);
            tp.social(a.connection,fields("accept",id),directory);
            tp.social(a.connection,fields("go",id),directory);
            assertEquals(List.of("TP_OFFER"),b.packets);
            assertTrue(a.packets.isEmpty());
            tp.social(b.connection,fields("accept",id),directory);
            tp.social(b.connection,fields("accept",id),directory);
            assertEquals(1,Collections.frequency((here?b:a).packets,"TP_WARM"));
            assertFalse((here?a:b).packets.contains("TP_WARM"));
            tp.social(a.connection,fields("cancel",id),directory);
            tp.social((here?b:a).connection,fields("go",id),directory);
            assertFalse(a.packets.contains("TP_CHECK")||b.packets.contains("TP_CHECK"));
            String next=UUID.randomUUID().toString();
            tp.social(a.connection,fields("ask",next,"Bob",""+here,"60000"),directory);
            tp.social(b.connection,fields("accept",next),directory);
            Side mover=here?b:a, target=here?a:b;
            String moving = UUID.randomUUID().toString();
            tp.social(a.connection,fields("ask",moving,"Bob",""+here,"60000"),directory);
            tp.social(b.connection,fields("accept",moving),directory);
            tp.social(mover.connection,fields("cancel",moving,"moved"),directory);
            tp.social(mover.connection,fields("cancel",moving,"moved"),directory);
            tp.social(mover.connection,fields("go",moving),directory);
            assertNull(target.check);
            assertEquals(List.of(moving), target.moved);
            assertTrue(mover.moved.isEmpty());
            tp.social(mover.connection,fields("go",next),directory);
            assertNotNull(target.check);
            tp.social(mover.connection,fields("checked",target.check,"true"),directory);
            assertNull(mover.check);
            tp.social(target.connection,fields("checked",target.check,"false"),directory);
            tp.social(target.connection,fields("checked",target.check,"true"),directory);
            assertNull(mover.check);
        }
    }
}
