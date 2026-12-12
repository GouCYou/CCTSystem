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
    private static final Set<String> SERVER_IDS = Set.of("lobby", "survival", "creative");
    private static final Title.Times COUNTDOWN_TIMES =
        Title.Times.times(Duration.ZERO, Duration.ofMillis(1100), Duration.ZERO);

    private final JavaPlugin plugin;
    private final PaperNicknameService nicknames;
    private final PaperVanishService vanish;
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

    PaperTeleport(JavaPlugin plugin, PaperNicknameService nicknames, PaperVanishService vanish, boolean requestsEnabled)
        throws IOException, InvalidConfigurationException {
        this.plugin = plugin;
        this.nicknames = nicknames;
        this.vanish = vanish;
        configFile = plugin.getDataFolder().toPath().resolve("teleport.yml");
        blocksFile = configFile.resolveSibling("teleport-blocks.yml");
        settings = PaperTeleportSettings.load(plugin, null);
        reload();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        network = new PaperNetworkTeleport(plugin);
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

    void execute(CommandSender sender, String action, String[] args) {
        switch (action) {
            case "tpreload" -> {
                if (args.length != 0) send(sender, "reload-usage");
                else send(sender, reload() ? "reloaded" : "reload-failed");
            }
            case "tp", "tpforce" -> force(sender, args, action.equals("tp"));
            default -> {
                if (sender instanceof Player player) playerCommand(player, action, args);
                else send(sender, "only-player");
            }
        }
    }

    private void playerCommand(Player player, String action, String[] args) {
        switch (action) {
            case "tpa", "tphere", "tpahere" -> {
                if (args.length != 1) {
                    send(player, action.equals("tpa") ? "request-usage" : action + "-usage");
                } else if (directHere(action, PaperTeleportCommands.canForce(player))) {
                    force(player, new String[]{args[0], player.getName()}, false);
                } else {
                    request(player, args[0], !action.equals("tpa"));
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
            case "tpa", "tphere", "tpahere", "tpforce" -> {
                int maximum = action.equals("tpforce") ? 2 : 1;
                if (args.length > maximum) yield List.of();
                yield plugin.getServer().getOnlinePlayers().stream()
                    .filter(player -> sender != player && (!(sender instanceof Player viewer)
                        || visible(viewer, player)))
                    .map(nicknames::displayName).toList();
            }
            case "tpaccept", "tpdeny" -> {
                if (!(sender instanceof Player player) || args.length > 1) yield List.of();
                yield pending.values().stream()
                    .filter(request -> !request.silent() && request.recipient().equals(player.getUniqueId())
                        && request.deadline() > now())
                    .map(request -> online(request.sender()))
                    .filter(candidate -> candidate != null && visible(player, candidate))
                    .map(nicknames::displayName).toList();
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

    private Warmup active(UUID id) {
        Warmup moving = warmups.get(id);
        if (moving != null) return moving;
        return warmups.values().stream().filter(w -> w.request.sender().equals(id)).findFirst().orElse(null);
    }

    private void request(Player sender, String name, boolean here) {
        UUID id = sender.getUniqueId();
        long now = now();
        expire(now);
        if (blocks == null) {
            send(sender, "unavailable");
        } else if (active(id) != null) {
            send(sender, "warming-up");
        } else if (pending.containsKey(id)) {
            send(sender, "pending");
        } else if (successCooldowns.getOrDefault(id, now) > now) {
            sendSeconds(sender, "success-cooldown", successCooldowns.get(id) - now);
        } else if (requestCooldowns.getOrDefault(id, now) > now) {
            sendSeconds(sender, "request-cooldown", requestCooldowns.get(id) - now);
        } else {
            Player recipient = find(name);
            if (recipient == sender) {
                send(sender, "self");
            } else if (!available(sender, recipient)) {
                send(sender, "target-missing");
            } else {
                PaperTeleportBlocks.Block block = blocks.get(recipient.getUniqueId(), id, System.currentTimeMillis());
                if (block != null && block.mode() == PaperTeleportBlocks.Mode.DENY) {
                    requestCooldowns.put(id, now + settings.requestCooldownMillis);
                    send(sender, "auto-denied", nicknames.identity(recipient));
                } else {
                    boolean silent = block != null && block.mode() == PaperTeleportBlocks.Mode.SILENT;
                    Request request = new Request(UUID.randomUUID(), id, recipient.getUniqueId(),
                        nicknames.identity(sender), nicknames.identity(recipient), now + settings.expiryMillis, here, silent);
                    pending.put(id, request);
                    requestCooldowns.put(id, now + settings.requestCooldownMillis);
                    sender.sendMessage(settings.message(here ? "sent-here" : "sent", Map.of("player", request.recipientName(),
                        "seconds", Component.text(seconds(settings.expiryMillis)))));
                    if (!silent) {
                        recipient.sendMessage(settings.message(here ? "received-here" : "received", Map.of("player", request.senderName())));
                        Component separator = settings.text("buttons.separator");
                        recipient.sendMessage(Component.empty().append(button("accept", "tpaccept", request))
                            .append(separator).append(button("deny", "tpdeny", request))
                            .append(separator).append(button("block", "tpblock select", request)));
                    }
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
            if (choice == null || selected != null && candidate.sender().equals(selected.getUniqueId())) {
                match = candidate;
            }
        }
        if (match == null) send(recipient, token ? "stale" : "no-incoming");
        return match;
    }

    private void cancel(Player sender) {
        UUID id = sender.getUniqueId();
        expire(now());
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
            send(online(request.sender()), "expired-sender", request.recipientName());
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
        if (!available(mover, destination)) {
            finish(warmup);
            notifyInterrupted(request);
        } else if (warmup.cancelOnMove && moved(warmup.start, mover.getLocation())) {
            cancelMovement(warmup);
        } else if (warmup.deadline > now) {
            long remaining = seconds(warmup.deadline - now);
            if (remaining != warmup.displayedSeconds) countdown(mover, warmup, remaining);
        } else {
            warmup.completing = true;
            boolean success = false;
            try {
                success = mover.teleport(destination.getLocation(), PlayerTeleportEvent.TeleportCause.COMMAND);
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
        warmups.remove(warmup.request.mover(), warmup);
        Player sender = online(warmup.request.mover());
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
        finish(warmup);
        send(online(warmup.request.mover()), "moved");
        send(online(warmup.request.destination()), "moved-recipient");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        interrupt(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        interrupt(event.getEntity().getUniqueId());
    }

    private void interrupt(UUID id) {
        pending.values().removeIf(request -> {
            if (!involves(request, id)) return false;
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
            } else {
                send(administrator, "force-target-missing");
            }
        } else if (player == target) {
            return;
        } else if (!network.teleport(player, target)) {
            send(administrator, "failed");
        } else {
            administrator.sendMessage(settings.message("force-success", Map.of(
                "player", nicknames.identity(player), "target", nicknames.identity(target))));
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
                    "player", Component.text(block.name()),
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
            send(player, "block-removed", Component.text(entries.get(selected).name()));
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
        if (!available(sender, player)) {
            pending.remove(request.sender(), request);
            notifyInterrupted(request);
            return;
        }
        long expiresAt = option.permanent()
            ? PaperTeleportBlocks.PERMANENT
            : System.currentTimeMillis() + option.minutes() * 60_000L;
        if (!saveBlock(player, request.sender(), new PaperTeleportBlocks.Block(
            nicknames.displayName(sender), expiresAt, option.mode()))) {
            return;
        }
        if (option.mode() == PaperTeleportBlocks.Mode.SILENT) {
            pending.replace(request.sender(), request, request.silenced());
        } else {
            pending.remove(request.sender(), request);
            send(sender, "denied-sender", request.recipientName());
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

    private static long now() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private static long seconds(long millis) {
        return (millis + 999) / 1000;
    }
}
