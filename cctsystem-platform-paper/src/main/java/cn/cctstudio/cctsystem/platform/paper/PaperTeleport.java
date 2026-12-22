package cn.cctstudio.cctsystem.platform.paper;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

final class PaperTeleport implements Listener {
    private static final Set<String> SERVER_IDS = Set.of("lobby", "survival", "creative", "duel", "duels", "parkour");
    private static final Title.Times COUNTDOWN_TIMES =
        Title.Times.times(Duration.ZERO, Duration.ofMillis(1100), Duration.ZERO);

    private final JavaPlugin plugin;
    private final PaperNicknameService nicknames;
    private final PaperVanishService vanish;
    private final PaperOfflineLocations offlineLocations;
    private final Path configFile;
    private final Path blocksFile;
    private final PaperNetworkTeleport network;
    // Paper's main thread owns all request, countdown and cooldown state.
    private final Map<UUID, Request> pending = new LinkedHashMap<>();
    private final Map<UUID, Warmup> warmups = new HashMap<>();
    private final Map<UUID, Long> requestCooldowns = new HashMap<>();
    private final Map<UUID, Long> successCooldowns = new HashMap<>();
    private final BukkitTask task;
    private PaperTeleportSettings settings;
    private PaperTeleportBlocks blocks;
    private int ticks;

    record Request(UUID id, UUID sender, UUID recipient, Component senderName,
                           Component recipientName, long deadline, boolean here, boolean silent) {
        Request(UUID id, UUID sender, UUID recipient, Component senderName,
                Component recipientName, long deadline, boolean here) {
            this(id, sender, recipient, senderName, recipientName, deadline, here, false);
        }

        Request silenced() {
            return silent ? this : new Request(id, sender, recipient, senderName, recipientName, deadline, here, true);
        }

        UUID mover() { return here ? recipient : sender; }
        UUID destination() { return here ? sender : recipient; }
        Component destinationName() { return here ? senderName : recipientName; }
    }

    private static final class Warmup {
        final Request request;
        final Location start;
        final boolean cancelOnMove;
        final long deadline;
        long displayedSeconds;
        boolean completing;

        Warmup(Request request, Location start, boolean cancelOnMove, long deadline) {
            this.request = request;
            this.start = start;
            this.cancelOnMove = cancelOnMove;
            this.deadline = deadline;
        }
    }

    static boolean supports(String serverId) {
        return SERVER_IDS.contains(serverId.toLowerCase(Locale.ROOT));
    }

    PaperTeleport(JavaPlugin plugin, PaperNicknameService nicknames, PaperVanishService vanish,
                  PaperOfflineLocations offlineLocations, boolean requestsEnabled)
        throws IOException, InvalidConfigurationException {
        this.plugin = plugin;
        this.nicknames = nicknames;
        this.vanish = vanish;
        this.offlineLocations = offlineLocations;
        configFile = plugin.getDataFolder().toPath().resolve("teleport.yml");
        blocksFile = configFile.resolveSibling("teleport-blocks.yml");
        settings = PaperTeleportSettings.load(plugin, null);
        reload();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        network = new PaperNetworkTeleport(plugin,this);
        new PaperTeleportCommands(plugin, this, requestsEnabled).register();
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
    }

    void close() {
        task.cancel();
        warmups.keySet().forEach(id -> {
            Player player = online(id);
            if (player != null) player.clearTitle();
        });
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            if (player.getOpenInventory().getTopInventory().getHolder(false) instanceof BlockMenu) {
                player.closeInventory();
            }
        }
    }

    private boolean reload() {
        try {
            PaperTeleportSettings updated = PaperTeleportSettings.load(plugin, configFile);
            PaperTeleportBlocks loaded = blocks == null ? new PaperTeleportBlocks(blocksFile) : blocks;
            settings = updated;
            blocks = loaded;
            return true;
        } catch (IOException | InvalidConfigurationException | IllegalArgumentException failure) {
            plugin.getLogger().warning("Could not load teleport settings or block list: " + failure.getMessage());
            return false;
        }
    }

    Set<String> forceAliases() {
        return settings.forceAliases;
    }

    record RequestPlan(String targetName, boolean here, String errorKey) {}

    static RequestPlan resolveRequestPair(String moverArg, String destinationArg,
                                          boolean moverIsSelf, boolean destinationIsSelf) {
        if (moverIsSelf && destinationIsSelf) return new RequestPlan(null, false, "self");
        if (moverIsSelf) return new RequestPlan(destinationArg, false, null);
        if (destinationIsSelf) return new RequestPlan(moverArg, true, null);
        return new RequestPlan(null, false, "pair-requires-self");
    }

    void execute(CommandSender sender, String action, String[] args) {
        switch (action) {
            case "tpreload" -> {
                if (args.length != 0) send(sender, "reload-usage");
                else send(sender, reload() ? "reloaded" : "reload-failed");
            }
            case "tp" -> {
                if (PaperTeleportCommands.canForce(sender)) force(sender, args, true);
                else if (sender instanceof Player player) playerCommand(player, "tp", args);
                else send(sender, "only-player");
            }
            case "tpforce" -> force(sender, args, false);
            default -> {
                if (sender instanceof Player player) playerCommand(player, action, args);
                else send(sender, "only-player");
            }
        }
    }

    private void playerCommand(Player player, String action, String[] args) {
        switch (action) {
            case "tp", "tpa" -> {
                if (args.length == 1) {
                    request(player, args[0], false);
                } else if (args.length == 2) {
                    RequestPlan plan = resolveRequestPair(
                        args[0], args[1], isSelf(player, args[0]), isSelf(player, args[1]));
                    if (plan.errorKey() != null) send(player, plan.errorKey());
                    else request(player, plan.targetName(), plan.here());
                } else {
                    send(player, action.equals("tp") ? "tp-request-usage" : "request-usage");
                }
            }
            case "tphere", "tpahere" -> {
                if (args.length != 1) {
                    send(player, action + "-usage");
                } else if (directHere(action, PaperTeleportCommands.canForce(player))) {
                    force(player, new String[]{args[0], player.getName()}, false);
                } else {
                    request(player, args[0], true);
                }
            }
            case "tpaccept", "tpdeny" -> {
                boolean accept = action.equals("tpaccept");
                if (args.length <= 1) respond(player, accept, args.length == 1 ? args[0] : null);
                else send(player, accept ? "accept-usage" : "deny-usage");
            }
            case "tpacancel" -> {
                if (args.length == 0) cancel(player);
                else send(player, "cancel-usage");
            }
            case "tpblock" -> blockCommand(player, args);
            case "tpunblock" -> {
                if (blocks == null) send(player, "unavailable");
                else if (args.length == 1) removeBlock(player, args[0]);
                else send(player, "unblock-usage");
            }
            default -> throw new IllegalArgumentException("Unknown teleport command: " + action);
        }
    }

    List<String> suggest(CommandSender sender, String action, String[] args) {
        String input = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        List<String> suggestions = switch (action) {
            case "tp", "tpa", "tpforce" -> {
                if (args.length > 2) yield List.of();
                boolean direct = action.equals("tpforce")
                    || action.equals("tp") && PaperTeleportCommands.canForce(sender);
                if (args.length == 2 && !direct && sender instanceof Player self) {
                    if (isSelf(self, args[0])) {
                        yield visiblePlayers(sender, false);
                    }
                    yield List.of(nicknames.displayName(self));
                }
                yield visiblePlayers(sender, true);
            }
            case "tphere", "tpahere" -> {
                if (args.length > 1) yield List.of();
                yield visiblePlayers(sender, false);
            }
            case "tpaccept", "tpdeny" -> {
                if (!(sender instanceof Player player) || args.length > 1) yield List.of();
                yield pending.values().stream()
                    .filter(request -> !request.silent() && request.recipient().equals(player.getUniqueId())
                        && request.deadline() > now())
                    .map(request -> {
                        if(remote.containsKey(request.id()))return remote.get(request.id());
                        Player candidate=online(request.sender());
                        return candidate!=null && visible(player,candidate)?nicknames.displayName(candidate):null;
                    }).filter(java.util.Objects::nonNull).toList();
            }
            case "tpblock" -> {
                if (!(sender instanceof Player player)) yield List.of();
                if (args.length <= 1) yield List.of("list", "remove");
                if (args.length != 2 || !args[0].equalsIgnoreCase("remove") || blocks == null) yield List.of();
                yield blocks.active(player.getUniqueId(), System.currentTimeMillis()).values().stream()
                    .map(PaperTeleportBlocks.Block::name).toList();
            }
            case "tpunblock" -> {
                if (!(sender instanceof Player player) || args.length > 1 || blocks == null) yield List.of();
                yield blocks.active(player.getUniqueId(), System.currentTimeMillis()).values().stream()
                    .map(PaperTeleportBlocks.Block::name).toList();
            }
            default -> List.of();
        };
        return suggestions.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(input))
            .distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    static boolean directHere(String action, boolean admin) {
        return admin && action.equals("tphere");
    }

    private List<String> visiblePlayers(CommandSender sender, boolean includeSelf) {
        List<String> online = plugin.getServer().getOnlinePlayers().stream()
            .filter(player -> (includeSelf || sender != player)
                && (!(sender instanceof Player viewer) || viewer == player || visible(viewer, player)))
            .map(nicknames::displayName).toList();
        if(directory==null)return online;
        return java.util.stream.Stream.concat(online.stream(),directory.publicNames().values().stream()
            .filter(name->includeSelf || !(sender instanceof Player p) || !isSelf(p,name))).distinct().toList();
    }

    private Component coloredId(Player player) {
        return PaperTeleportSettings.unbold(
            CommunityMenus.text(SocialChat.coloredId(nicknames.displayName(player), nicknames.prefixLegacy(player))));
    }

    private boolean isSelf(Player player, String name) {
        return name.equalsIgnoreCase(player.getName())
            || name.equalsIgnoreCase(nicknames.displayName(player))
            || find(name) == player;
    }

    private Warmup active(UUID id) {
        Warmup moving = warmups.get(id);
        if (moving != null) return moving;
        return warmups.values().stream().filter(w -> w.request.sender().equals(id)).findFirst().orElse(null);
    }

    private PaperNetworkMentions directory;
    void directory(PaperNetworkMentions value){ directory=value; }

    private final Map<UUID,UUID> outgoing=new HashMap<>();
    private final Map<UUID,String> remote=new HashMap<>();
    private final Set<UUID> travelling=new java.util.HashSet<>();

    private void notifyRequest(Player recipient,Request request){
        recipient.sendMessage(settings.message(request.here()?"received-here":"received",Map.of("player",request.senderName())));
        Component separator=settings.text("buttons.separator");
        recipient.sendMessage(Component.empty().append(button("accept","tpaccept",request))
            .append(separator).append(button("deny","tpdeny",request))
            .append(separator).append(button("block","tpblock select",request)));
        recipient.playSound(cn.cctstudio.cctsystem.bridge.NetworkMention.NOTIFICATION_SOUND,Sound.Emitter.self());
    }

    boolean eligible(Player player){
        return player!=null && player.isOnline() && !player.isDead() && player.hasPermission(PaperTeleportCommands.USE)
            && !vanish.isVanished(player.getUniqueId()) && !network.fighting(player);
    }

    private void askRemote(Player sender,String name,boolean here){
        if(!eligible(sender)||name.length()>32){send(sender,"target-missing");return;}
        UUID id=UUID.randomUUID(),uid=sender.getUniqueId();
        outgoing.put(uid,id);
        requestCooldowns.put(uid,now()+settings.requestCooldownMillis);
        network.social(sender,"ask",id,name,Boolean.toString(here),Long.toString(settings.expiryMillis));
        plugin.getServer().getScheduler().runTaskLater(plugin,()->{
            if(outgoing.remove(uid,id))send(online(uid),"interrupted");
        },settings.expiryMillis/50+20);
    }

    void receive(Player p,String type,UUID token,String[] data){
        if(!p.isOnline())return;
        UUID uid=p.getUniqueId();
        switch(type){
            case "TP_OFFER" -> {
                UUID from=UUID.fromString(data[0]);
                if(blocks==null || !eligible(p) || pending.containsKey(from)){
                    network.social(p,network.fighting(p)?"duel":"missing",token);
                    return;
                }
                var block=blocks.get(uid,from,System.currentTimeMillis());
                if(block!=null && block.mode()==PaperTeleportBlocks.Mode.DENY){
                    network.social(p,"deny",token);return;
                }
                Request request=new Request(token,from,uid,Component.text(data[1]),coloredId(p),
                    now()+Long.parseLong(data[3]),Boolean.parseBoolean(data[2]),block!=null);
                remote.put(token,data[1]);
                pending.put(from,request);
                network.social(p,"shown",token);
                if(!request.silent())notifyRequest(p,request);
            }
            case "TP_SENT" -> {
                if(token.equals(outgoing.get(uid)))p.sendMessage(settings.message(
                    Boolean.parseBoolean(data[1])?"sent-here":"sent",Map.of("player",Component.text(data[0]),
                    "seconds",Component.text(seconds(settings.expiryMillis)))));
            }
            case "TP_END" -> {
                pending.values().removeIf(r->r.id().equals(token));
                remote.remove(token);
                if ("moved".equals(data[0])) {
                    outgoing.remove(uid, token);
                    send(p, "moved-recipient");
                    return;
                }
                Warmup w=warmups.get(uid);
                if(w!=null && w.request.id().equals(token) && travelling.remove(token)){
                    finish(w);send(p,"interrupted");
                }
                if(outgoing.remove(uid,token))p.sendMessage(Component.text(switch(data[0]){
                    case "duel" -> "对方正在决斗中，暂时无法传送.";
                    case "accepted" -> "对方已同意跨服传送请求.";
                    case "deny" -> "对方已拒绝跨服传送请求.";
                    case "expired" -> "跨服传送请求已过期.";
                    default -> "玩家不在线或当前无法接收跨服请求.";
                }));
            }
            case "TP_WARM" -> {
                if(!eligible(p)||active(uid)!=null || successCooldowns.getOrDefault(uid,0L)>now()){
                    network.social(p,"cancel",token);send(p,"busy");return;
                }
                Request r=new Request(token,uid,UUID.fromString(data[0]),coloredId(p),Component.text(data[1]),now()+30000,false);
                travelling.add(token);
                Warmup w=new Warmup(r,p.getLocation(),settings.cancelOnMove,now()+settings.warmupMillis);
                warmups.put(uid,w);
                advance(w,now());
            }
        }
    }

    void arrived(Player p){successCooldowns.put(p.getUniqueId(),now()+settings.successCooldownMillis);}

    private void request(Player sender, String name, boolean here) {
        UUID id = sender.getUniqueId();
        long now = now();
        expire(now);
        if (blocks == null) {
            send(sender, "unavailable");
        } else if (active(id) != null) {
            send(sender, "warming-up");
        } else if (outgoing.containsKey(id) || pending.containsKey(id)) {
            send(sender, "pending");
        } else if (successCooldowns.getOrDefault(id, now) > now) {
            sendSeconds(sender, "success-cooldown", successCooldowns.get(id) - now);
        } else if (requestCooldowns.getOrDefault(id, now) > now) {
            sendSeconds(sender, "request-cooldown", requestCooldowns.get(id) - now);
        } else {
            Player recipient = find(name);
            if (recipient == sender) {
                send(sender, "self");
            } else if (network.fighting(sender) || recipient!=null && network.fighting(recipient)) {
                sender.sendMessage(Component.text("决斗进行中，暂时无法传送."));
            } else if (recipient==null) {
                askRemote(sender,name,here);
            } else if (!available(sender, recipient)) {
                send(sender, "target-missing");
            } else {
                PaperTeleportBlocks.Block block = blocks.get(recipient.getUniqueId(), id, System.currentTimeMillis());
                if (block != null && block.mode() == PaperTeleportBlocks.Mode.DENY) {
                    requestCooldowns.put(id, now + settings.requestCooldownMillis);
                    send(sender, "auto-denied", coloredId(recipient));
                } else {
                    boolean silent = block != null && block.mode() == PaperTeleportBlocks.Mode.SILENT;
                    Request request = new Request(UUID.randomUUID(), id, recipient.getUniqueId(),
                        coloredId(sender), coloredId(recipient), now + settings.expiryMillis, here, silent);
                    pending.put(id, request);
                    requestCooldowns.put(id, now + settings.requestCooldownMillis);
                    sender.sendMessage(settings.message(here ? "sent-here" : "sent", Map.of("player", request.recipientName(),
                        "seconds", Component.text(seconds(settings.expiryMillis)))));
                    if (!silent) notifyRequest(recipient,request);
                }
            }
        }
    }

    private Component button(String key, String command, Request request) {
        String path = "buttons." + key;
        return settings.text(path + ".text")
            .clickEvent(ClickEvent.runCommand("/cctsystem:" + command + " @" + request.id()))
            .hoverEvent(settings.text(path + (request.here() && key.equals("accept") ? ".hover-here" : ".hover")));
    }

    private void respond(Player recipient, boolean accept, String choice) {
        Request request = incoming(recipient, choice);
        if (request == null || !pending.remove(request.sender(), request)) return;
        if(remote.remove(request.id())!=null){
            boolean allowed=eligible(recipient) && active(recipient.getUniqueId())==null;
            network.social(recipient,!allowed?"missing":accept?"accept":"deny",request.id());
            if(!allowed)send(recipient,"busy");
            else send(recipient,accept?"accepted":"denied",request.senderName());
            return;
        }
        Player sender = online(request.sender());
        if (!available(sender, recipient)) {
            notifyInterrupted(request);
            return;
        }
        if (!accept) {
            send(recipient, "denied", request.senderName());
            send(sender, "denied-sender", request.recipientName());
            return;
        }
        if (active(request.sender()) != null || active(request.recipient()) != null) {
            send(sender, "busy");
            send(recipient, "busy");
            return;
        }
        send(recipient, "accepted", request.senderName());
        send(sender, "accepted-sender", request.recipientName());

        long now = now();
        Warmup warmup = new Warmup(request, (request.here() ? recipient : sender).getLocation(), settings.cancelOnMove, now + settings.warmupMillis);
        warmups.put(request.mover(), warmup);
        advance(warmup, now);
    }

    private Request incoming(Player recipient, String choice) {
        expire(now());
        UUID owner = recipient.getUniqueId();
        boolean token = choice != null && choice.startsWith("@");
        Player selected = choice == null || token ? null : find(choice);
        Request match = null;
        for (Request candidate : pending.values()) {
            if (candidate.silent() || !candidate.recipient().equals(owner)) continue;
            if (token && choice.equals("@" + candidate.id())) return candidate;
            if (choice == null || choice.equalsIgnoreCase(remote.get(candidate.id())) || selected != null && candidate.sender().equals(selected.getUniqueId())) {
                match = candidate;
            }
        }
        if (match == null) send(recipient, token ? "stale" : "no-incoming");
        return match;
    }

    private void cancel(Player sender) {
        UUID id = sender.getUniqueId();
        expire(now());
        UUID remoteId=outgoing.remove(id);
        if(remoteId!=null){network.social(sender,"cancel",remoteId);send(sender,"cancelled");return;}
        Warmup warmup = active(id);
        Request request;
        if (warmup != null && !warmup.completing) {
            finish(warmup);
            request = warmup.request;
        } else {
            request = pending.remove(id);
        }
        if (request == null) {
            send(sender, "no-outgoing");
        } else {
            send(sender, "cancelled");
            if (!request.silent()) {
                send(online(other(request, id)), "cancelled-recipient",
                    id.equals(request.sender()) ? request.senderName() : request.recipientName());
            }
        }
    }

    private void tick() {
        long now = now();
        if (++ticks == 20) {
            ticks = 0;
            expire(now);
            requestCooldowns.values().removeIf(deadline -> deadline <= now);
            successCooldowns.values().removeIf(deadline -> deadline <= now);
        }
        if (!warmups.isEmpty()) {
            for (Warmup warmup : new ArrayList<>(warmups.values())) advance(warmup, now);
        }
    }

    private void expire(long now) {
        pending.values().removeIf(request -> {
            if (request.deadline() > now) return false;
            if(remote.remove(request.id())!=null){
                network.social(online(request.recipient()),"expired",request.id());
            }else send(online(request.sender()), "expired-sender", request.recipientName());
            if (!request.silent()) {
                send(online(request.recipient()), "expired-recipient", request.senderName());
            }
            return true;
        });
    }

    private void advance(Warmup warmup, long now) {
        Request request = warmup.request;
        if (warmups.get(request.mover()) != warmup) return;
        Player mover = online(request.mover());
        Player destination = online(request.destination());
        boolean cross=travelling.contains(request.id());
        if (cross ? !eligible(mover) : !available(mover, destination)) {
            finish(warmup);
            notifyInterrupted(request);
        } else if (warmup.cancelOnMove && moved(warmup.start, mover.getLocation())) {
            cancelMovement(warmup);
        } else if (warmup.deadline > now) {
            long remaining = seconds(warmup.deadline - now);
            if (remaining != warmup.displayedSeconds) countdown(mover, warmup, remaining);
        } else {
            warmup.completing = true;
            if(cross){
                finish(warmup);
                network.social(mover,"go",request.id());
                return;
            }
            boolean success = false;
            try {
                success = network.consentTeleport(mover,destination);
            } catch (RuntimeException failure) {
                plugin.getLogger().log(java.util.logging.Level.WARNING, "Could not complete player teleport", failure);
            } finally {
                finish(warmup);
            }
            if (success) {
                long until = now() + settings.successCooldownMillis;
                successCooldowns.put(request.sender(), until);
                successCooldowns.put(request.mover(), until);
                if (settings.particles) {
                    mover.spawnParticle(Particle.REVERSE_PORTAL, mover.getLocation().add(0, 1, 0),
                        30, 0.45, 0.55, 0.45, 0.08);
                }
                if (settings.successSound != null) {
                    mover.playSound(Sound.sound(settings.successSound, Sound.Source.PLAYER, 0.8f, 1.0f));
                }
                send(mover, "success", request.destinationName());
            } else {
                send(mover, "failed");
                send(destination, "failed");
            }
        }
    }

    private void countdown(Player sender, Warmup warmup, long remaining) {
        warmup.displayedSeconds = remaining;
        Map<String, Component> values = Map.of("seconds", Component.text(remaining));
        String subtitle = warmup.cancelOnMove ? "countdown-subtitle" : "countdown-subtitle-movement-allowed";
        sender.showTitle(Title.title(settings.message("countdown-title", values),
            settings.message(subtitle, values), COUNTDOWN_TIMES));
        if (settings.particles) {
            sender.spawnParticle(Particle.PORTAL, sender.getLocation().add(0, 1, 0),
                24, 0.45, 0.55, 0.45, 0.12);
        }
        if (settings.countdownSound != null) {
            sender.playSound(Sound.sound(settings.countdownSound, Sound.Source.PLAYER, 0.7f, 1.0f));
        }
    }

    private void finish(Warmup warmup) {
        finish(warmup, false);
    }

    private void finish(Warmup warmup, boolean moved) {
        warmups.remove(warmup.request.mover(), warmup);
        Player sender = online(warmup.request.mover());
        if (travelling.remove(warmup.request.id()) && !warmup.completing) {
            if (moved) network.social(sender, "cancel", warmup.request.id(), "moved");
            else network.social(sender, "cancel", warmup.request.id());
        }
        if (sender != null && warmup.displayedSeconds > 0) sender.clearTitle();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        checkMovement(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        checkMovement(event.getPlayer(), event.getTo());
    }

    private void checkMovement(Player player, Location destination) {
        Warmup warmup = warmups.get(player.getUniqueId());
        if (warmup != null && !warmup.completing && warmup.cancelOnMove
            && destination != null && moved(warmup.start, destination)) {
            cancelMovement(warmup);
        }
    }

    private static boolean moved(Location from, Location to) {
        return from.getWorld() != to.getWorld() || from.distanceSquared(to) > 0.000001;
    }

    private void cancelMovement(Warmup warmup) {
        boolean crossServer = travelling.contains(warmup.request.id());
        finish(warmup, true);
        send(online(warmup.request.mover()), "moved");
        if (!crossServer) send(online(warmup.request.destination()), "moved-recipient");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        if (offlineLocations != null) {
            offlineLocations.save(player.getUniqueId(), player.getName(), player.getLocation());
        }
        interrupt(player.getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        interrupt(event.getEntity().getUniqueId());
    }

    private void interrupt(UUID id) {
        UUID token=outgoing.remove(id);
        if(token!=null)network.social(online(id),"cancel",token);
        pending.values().removeIf(request -> {
            if (!involves(request, id)) return false;
            if(remote.remove(request.id())!=null)network.social(online(request.recipient()),"cancel",request.id());
            UUID otherId = other(request, id);
            if (!request.silent() || otherId.equals(request.sender())) {
                send(online(otherId), "interrupted");
            }
            return true;
        });
        for (Warmup warmup : new ArrayList<>(warmups.values())) {
            if (!warmup.completing && involves(warmup.request, id)) {
                finish(warmup);
                send(online(other(warmup.request, id)), "interrupted");
            }
        }
    }

    private static boolean involves(Request request, UUID id) {
        return request.sender().equals(id) || request.recipient().equals(id);
    }

    private static UUID other(Request request, UUID id) {
        return request.sender().equals(id) ? request.recipient() : request.sender();
    }

    private void notifyInterrupted(Request request) {
        send(online(request.sender()), "interrupted");
        send(online(request.recipient()), "interrupted");
    }

    private Player find(String name) {
        return plugin.getServer().getPlayerExact(nicknames.commandTarget(name));
    }

    private Player online(UUID id) {
        return plugin.getServer().getPlayer(id);
    }

    private boolean available(Player sender, Player recipient) {
        return sender != null && recipient != null && !sender.isDead() && !recipient.isDead()
            && sender.hasPermission(PaperTeleportCommands.USE) && recipient.hasPermission(PaperTeleportCommands.USE)
            && !network.fighting(sender) && !network.fighting(recipient)
            && visible(sender, recipient) && visible(recipient, sender);
    }

    private boolean visible(Player viewer, Player target) {
        return viewer.canSee(target) && (!vanish.isVanished(target.getUniqueId())
            || viewer.hasPermission("cctsystem.vanish.see"));
    }

    private void force(CommandSender administrator, String[] args, boolean standardCommand) {
        Player player;
        Player target;
        if (args.length == 1 && administrator instanceof Player self) {
            player = self;
            target = find(args[0]);
        } else if (args.length == 2) {
            player = find(args[0]);
            target = find(args[1]);
        } else {
            send(administrator, standardCommand ? "admin-tp-usage" : "force-usage");
            return;
        }
        if (player == null || target == null) {
            if (administrator instanceof Player carrier && java.util.Arrays.stream(args).allMatch(
                name -> !name.isBlank() && name.length() <= 32)) {
                network.request(carrier, args.length == 1 ? "" : player == null ? args[0] : player.getName(),
                    target == null ? args[args.length - 1] : target.getName());
            } else if (player != null && args.length == 2 && offlineLocations != null) {
                Player mover = player;
                offlineLocations.find(args[1]).whenComplete((found, failure) ->
                    plugin.getServer().getScheduler().runTask(plugin, () -> {
                        if (failure != null || found.isEmpty()) {
                            send(administrator, "force-target-missing");
                            return;
                        }
                        PaperOfflineLocations.LastLocation loc = found.get();
                        if (!mover.isOnline()) {
                            send(administrator, "force-target-missing");
                            return;
                        }
                        if (!offlineLocations.isLocal(loc.serverId())) {
                            send(administrator, "force-target-missing");
                            return;
                        }
                        if (!network.teleportOfflineLocal(mover, loc)) {
                            send(administrator, "failed");
                            return;
                        }
                        administrator.sendMessage(settings.message("force-success-offline", Map.of(
                            "player", coloredId(mover),
                            "target", PaperTeleportSettings.unbold(Component.text(loc.name(), net.kyori.adventure.text.format.NamedTextColor.GRAY)),
                            "server", Component.text(serverDisplayName(loc.serverId())),
                            "world", Component.text(loc.world()),
                            "x", Component.text((int) Math.floor(loc.x())),
                            "y", Component.text((int) Math.floor(loc.y())),
                            "z", Component.text((int) Math.floor(loc.z())))));
                    }));
            } else {
                send(administrator, "force-target-missing");
            }
        } else if (player == target) {
            return;
        } else if (!network.teleport(player, target)) {
            send(administrator, "failed");
        } else {
            administrator.sendMessage(settings.message("force-success", Map.of(
                "player", coloredId(player), "target", coloredId(target))));
        }
    }

    private void blockCommand(Player player, String[] args) {
        if (blocks == null) {
            send(player, "unavailable");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("select") && args[1].startsWith("@")) {
            Request request = incoming(player, args[1]);
            if (request != null) player.openInventory(new BlockMenu(request, settings).getInventory());
        } else if (args.length == 1 && args[0].equalsIgnoreCase("list")) {
            listBlocks(player);
        } else if (args.length == 2 && args[0].equalsIgnoreCase("remove")) {
            removeBlock(player, args[1]);
        } else {
            send(player, "block-usage");
        }
    }

    private void listBlocks(Player player) {
        long now = System.currentTimeMillis();
        var entries = blocks.active(player.getUniqueId(), now);
        if (entries.isEmpty()) {
            send(player, "block-empty");
            return;
        }
        send(player, "block-header");
        Map<String, Long> nameCounts = new HashMap<>();
        entries.values().forEach(block -> nameCounts.merge(block.name().toLowerCase(Locale.ROOT), 1L, Long::sum));
        entries.entrySet().stream()
            .sorted(Comparator.comparing(entry -> entry.getValue().name(), String.CASE_INSENSITIVE_ORDER))
            .forEach(entry -> {
                PaperTeleportBlocks.Block block = entry.getValue();
                long remainingMinutes = block.permanent() ? 0L : (block.expiresAt() - now + 59_999) / 60_000;
                Component duration = block.permanent()
                    ? settings.message("block-duration-permanent")
                    : Component.text("剩余 " + formatMinutes(remainingMinutes));
                Component mode = settings.message(block.mode() == PaperTeleportBlocks.Mode.SILENT
                    ? "block-mode-silent" : "block-mode-deny");
                Component line = settings.message("block-entry", Map.of(
                    "player", PaperTeleportSettings.unbold(Component.text(block.name())),
                    "mode", mode,
                    "duration", duration,
                    "minutes", block.permanent() ? duration : Component.text(remainingMinutes)));
                String target = nameCounts.getOrDefault(block.name().toLowerCase(Locale.ROOT), 0L) == 1
                    ? block.name() : entry.getKey().toString();
                player.sendMessage(line.hoverEvent(settings.message("block-entry-hover"))
                    .clickEvent(ClickEvent.suggestCommand("/tpunblock " + target)));
            });
    }

    private void removeBlock(Player player, String name) {
        UUID owner = player.getUniqueId();
        Map<UUID, PaperTeleportBlocks.Block> entries = blocks.active(owner, System.currentTimeMillis());
        UUID selected = entries.keySet().stream().filter(id -> id.toString().equalsIgnoreCase(name))
            .findFirst().orElse(null);
        if (selected == null) {
            Player current = find(name);
            if (current != null && visible(player, current) && entries.containsKey(current.getUniqueId())) {
                selected = current.getUniqueId();
            } else {
                List<UUID> matches = entries.entrySet().stream()
                    .filter(entry -> entry.getValue().name().equalsIgnoreCase(name)).map(Map.Entry::getKey).toList();
                if (matches.size() == 1) selected = matches.getFirst();
            }
        }
        if (selected == null) {
            send(player, "block-not-found");
        } else if (saveBlock(player, selected, null)) {
            send(player, "block-removed", PaperTeleportSettings.unbold(Component.text(entries.get(selected).name())));
        }
    }

    private boolean saveBlock(Player player, UUID sender, PaperTeleportBlocks.Block block) {
        try {
            blocks.update(player.getUniqueId(), sender, block);
            return true;
        } catch (IOException failure) {
            plugin.getLogger().warning("Could not save teleport block list: " + failure.getMessage());
            send(player, "block-save-failed");
            return false;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof BlockMenu menu)) return;
        boolean cancelled = event.isCancelled();
        event.setCancelled(true);
        if (cancelled || !(event.getWhoClicked() instanceof Player player)
            || !event.isLeftClick() && !event.isRightClick()) return;
        var option = menu.options.get(event.getRawSlot());
        if (option == null) return;
        // Bukkit requires inventory views to be closed outside the click callback.
        plugin.getServer().getScheduler().runTask(plugin, () -> chooseBlock(player, menu, option));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof BlockMenu) event.setCancelled(true);
    }

    private void chooseBlock(Player player, BlockMenu menu, PaperTeleportSettings.BlockOption option) {
        if (!player.isOnline() || player.getOpenInventory().getTopInventory() != menu.inventory) return;
        player.closeInventory();
        if (!player.hasPermission(PaperTeleportCommands.USE)) {
            send(player, "permission");
            return;
        }
        Request request = incoming(player, "@" + menu.request.id());
        if (request == null) return;
        Player sender = online(request.sender());
        String remoteName=remote.get(request.id());
        if (remoteName==null && !available(sender, player)) {
            pending.remove(request.sender(), request);
            notifyInterrupted(request);
            return;
        }
        long expiresAt = option.permanent()
            ? PaperTeleportBlocks.PERMANENT
            : System.currentTimeMillis() + option.minutes() * 60_000L;
        if (!saveBlock(player, request.sender(), new PaperTeleportBlocks.Block(
            remoteName!=null?remoteName:nicknames.displayName(sender), expiresAt, option.mode()))) {
            return;
        }
        if (option.mode() == PaperTeleportBlocks.Mode.SILENT) {
            pending.replace(request.sender(), request, request.silenced());
        } else {
            pending.remove(request.sender(), request);
            if(remote.remove(request.id())!=null)network.social(player,"deny",request.id());
            else send(sender, "denied-sender", request.recipientName());
        }
        String key = option.mode() == PaperTeleportBlocks.Mode.SILENT
            ? (option.permanent() ? "block-silent-permanent-confirmed" : "block-silent-confirmed")
            : (option.permanent() ? "block-deny-permanent-confirmed" : "block-deny-confirmed");
        Component duration = option.permanent()
            ? settings.message("block-duration-permanent")
            : Component.text(formatMinutes(option.minutes()));
        player.sendMessage(settings.message(key, Map.of(
            "player", request.senderName(),
            "minutes", Component.text(option.minutes()),
            "duration", duration)));
    }

    static String formatMinutes(long minutes) {
        if (minutes <= 0) return "0 分钟";
        long hours = minutes / 60;
        long remain = minutes % 60;
        if (hours == 0) return minutes + " 分钟";
        if (remain == 0) return hours + " 小时";
        return hours + " 小时 " + remain + " 分钟";
    }

    private final class BlockMenu implements InventoryHolder {
        private final Request request;
        private final Map<Integer, PaperTeleportSettings.BlockOption> options;
        private final Inventory inventory;

        BlockMenu(Request request, PaperTeleportSettings settings) {
            this.request = request;
            options = settings.options;
            inventory = plugin.getServer().createInventory(this, settings.blockMenuRows * 9,
                noItalic(settings.text("block-menu.title")));
            options.forEach((slot, option) -> {
                ItemStack item = new ItemStack(option.icon());
                item.editMeta(meta -> {
                    meta.displayName(noItalic(option.name()));
                    meta.lore(option.lore().stream().map(PaperTeleport::noItalic).toList());
                });
                inventory.setItem(slot, item);
            });
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private static Component noItalic(Component component) {
        return component.decoration(TextDecoration.ITALIC, false)
            .children(component.children().stream().map(PaperTeleport::noItalic).toList());
    }

    void send(CommandSender sender, String message) {
        if (sender != null) sender.sendMessage(settings.message(message));
    }

    private void send(CommandSender sender, String message, Component player) {
        if (sender != null) sender.sendMessage(settings.message(message, Map.of("player", player)));
    }

    private void sendSeconds(CommandSender sender, String message, long millis) {
        sender.sendMessage(settings.message(message, Map.of("seconds", Component.text(seconds(millis)))));
    }

    private static String serverDisplayName(String serverId) {
        if (serverId == null) return "";
        return switch (serverId.toLowerCase(Locale.ROOT)) {
            case "lobby" -> "大厅";
            case "survival" -> "生存服";
            case "creative" -> "创造服";
            case "duel", "duels" -> "决斗服";
            case "parkour" -> "跑酷服";
            case "overhonor" -> "守望荣耀";
            default -> serverId;
        };
    }

    private static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private static long seconds(long millis) {
        return (millis + 999) / 1000;
    }
}
