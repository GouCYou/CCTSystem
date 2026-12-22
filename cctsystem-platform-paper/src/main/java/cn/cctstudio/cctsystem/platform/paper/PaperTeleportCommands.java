package cn.cctstudio.cctsystem.platform.paper;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.plugin.java.JavaPlugin;

final class PaperTeleportCommands implements Listener {
    static final String USE = "cctsystem.teleport.use";
    static final String FORCE = "cctsystem.teleport.force";
    static final String RELOAD = "cctsystem.teleport.reload";

    private static final Set<String> REQUEST_COMMANDS = Set.of("tpa", "tphere", "tpahere", "tpaccept", "tpdeny", "tpacancel");
    private static final Set<String> ADMIN_TELEPORTS = Set.of(
        "tpo", "tpohere", "tppos", "tpopos", "tpall", "tpallworld", "tpbypass"
    );
    private static final Set<String> DISABLED_CMI = Set.of("tpaall");
    private static final String PREFIX = "cctsystem:";

    private final JavaPlugin plugin;
    private final PaperTeleport teleport;
    private final boolean requestsEnabled;
    private PaperCmiTeleport cmiTeleport;

    PaperTeleportCommands(JavaPlugin plugin, PaperTeleport teleport, boolean requestsEnabled) {
        this.plugin = plugin;
        this.teleport = teleport;
        this.requestsEnabled = requestsEnabled;
    }

    void register() {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var registrar = event.registrar();
            registrar.register("tp", "传送到玩家身边或拉取玩家，管理员可直接传送", command("tp", requestsEnabled ? USE : FORCE));
            registrar.register("tpforce", "直接传送玩家", command("tpforce", FORCE));
            registrar.register("tphere", "邀请玩家传送过来，管理员可直接传送", command("tphere", requestsEnabled ? USE : FORCE));
            if (requestsEnabled) {
                registrar.register("tpahere", "邀请玩家传送到你身边", command("tpahere", USE));
                registrar.register("tpa", "发送传送请求", command("tpa", USE));
                registrar.register("tpaccept", "接受传送请求", command("tpaccept", USE));
                registrar.register("tpdeny", "拒绝传送请求", command("tpdeny", USE));
                registrar.register("tpacancel", "取消传送", command("tpacancel", USE));
                registrar.register("tpblock", "管理传送屏蔽名单", command("tpblock", USE));
                registrar.register("tpunblock", "解除传送屏蔽或自动拒绝", command("tpunblock", USE));
            }
            registrar.register("tpreload", "重载传送配置", command("tpreload", RELOAD));
        });
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        if (requestsEnabled) cmiTeleport = PaperCmiTeleport.install(plugin, this);
    }

    private BasicCommand command(String action, String permission) {
        return new BasicCommand() {
            @Override
            public void execute(CommandSourceStack source, String[] args) {
                CommandSender sender = source.getSender();
                if (!canUse(sender)) {
                    teleport.send(sender, "permission");
                } else if (action.equals("tp") && canForce(sender) && (!(sender instanceof Player) || vanillaArguments(args))) {
                    plugin.getServer().dispatchCommand(sender, "minecraft:tp " + String.join(" ", args));
                } else {
                    teleport.execute(sender, action, args);
                }
            }

            @Override
            public Collection<String> suggest(CommandSourceStack source, String[] args) {
                return teleport.suggest(source.getSender(), action, args);
            }

            @Override
            public boolean canUse(CommandSender sender) {
                if ((action.equals("tp") || action.equals("tphere")) && canForce(sender)) return true;
                return permission.equals(FORCE) ? canForce(sender) : sender.hasPermission(permission);
            }
        };
    }

    static boolean canForce(CommandSender sender) {
        return sender.isOp() || sender.hasPermission(FORCE) || sender.hasPermission("cctsystem.admin");
    }

    private static boolean vanillaArguments(String[] args) {
        return args.length >= 3 || Arrays.stream(args).anyMatch(argument -> argument.startsWith("@"));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerCommand(PlayerCommandPreprocessEvent event) {
        String[] parts = event.getMessage().substring(1).strip().split("\\s+");
        String label = parts[0].toLowerCase(Locale.ROOT);
        boolean cmi = commandName(label).equals("cmi") && parts.length > 1;
        int firstArgument = cmi ? 2 : 1;
        String action = action(parts);

        // Explicit CMI invocations retain CMI's own permission and argument checks.
        if (explicitCmiTp(label, parts)) return;
        if (action.equals("teleport")) action = "tp";
        Player player = event.getPlayer();
        if (action.equals("tp")) {
            if (canForce(player)) {
                if (!label.startsWith("minecraft:")) {
                    event.setMessage("/" + PREFIX + "tp" + arguments(parts, firstArgument));
                }
            } else if (requestsEnabled && player.hasPermission(USE)) {
                String[] rawArgs = Arrays.copyOfRange(parts, firstArgument, parts.length);
                if (label.startsWith("minecraft:") || vanillaArguments(rawArgs)) {
                    event.setCancelled(true);
                    teleport.send(player, "blocked-command");
                } else {
                    event.setMessage("/" + PREFIX + "tp" + arguments(parts, firstArgument));
                }
            } else {
                event.setCancelled(true);
                teleport.send(player, "blocked-command");
            }
            return;
        }
        if (isHere(action) && (!requestsEnabled || action.equals("tphere") && canForce(player))) {
            if (action.equals("tphere") && canForce(player)) {
                event.setMessage("/" + PREFIX + action + arguments(parts, firstArgument));
            } else {
                event.setCancelled(true);
                teleport.send(player, "blocked-command");
            }
            return;
        }
        if (requestsEnabled && REQUEST_COMMANDS.contains(action)) {
            if (!player.hasPermission(USE)) {
                event.setCancelled(true);
                teleport.send(player, "permission");
            } else {
                event.setMessage("/" + PREFIX + action + arguments(parts, firstArgument));
            }
            return;
        }

        if (DISABLED_CMI.contains(action)
            || !canForce(player)
                && (isForceAlias(label, action) || redirectsTeleport(label, new HashSet<>()))) {
            event.setCancelled(true);
            teleport.send(event.getPlayer(), "blocked-command");
        }
    }

    @EventHandler
    public void onCommandSend(PlayerCommandSendEvent event) {
        Player player = event.getPlayer();
        event.getCommands().removeIf(label -> {
            if ("cmi:tp".equalsIgnoreCase(label)) return false;
            String action = commandName(label);
            if (action.equals("tp") || isHere(action)) {
                if (label.contains(":") && !label.startsWith(PREFIX)) {
                    return !(action.equals("tp") && canForce(player) && label.startsWith("minecraft:"));
                }
                return !((action.equals("tp") || action.equals("tphere")) && canForce(player)
                    || requestsEnabled && player.hasPermission(USE));
            }
            return DISABLED_CMI.contains(action)
                || REQUEST_COMMANDS.contains(action) && label.contains(":") && !label.startsWith(PREFIX)
                    && !(canForce(player) && label.startsWith("minecraft:"))
                || !canForce(player)
                    && (isForceAlias(label, action) || redirectsTeleport(label, new HashSet<>()));
        });
    }

    static boolean explicitCmiTp(String label, String[] parts) {
        return label.equals("cmi:tp") || ((label.equals("cmi") || label.equals("cmi:cmi"))
            && parts.length > 1 && parts[1].equalsIgnoreCase("tp"));
    }

    private static boolean isHere(String action) {
        return action.equals("tphere") || action.equals("tpahere");
    }

    private static String arguments(String[] parts, int firstArgument) {
        return firstArgument == parts.length ? "" : " " + String.join(" ",
            Arrays.copyOfRange(parts, firstArgument, parts.length));
    }

    private boolean redirectsTeleport(String label, Set<String> visited) {
        if (!visited.add(label)) return false;
        String[] commands = plugin.getServer().getCommandAliases().get(label);
        if (commands == null) return false;
        for (String command : commands) {
            String[] parts = command.strip().toLowerCase(Locale.ROOT).split("\\s+");
            String nested = parts[0];
            String action = action(parts);
            if (REQUEST_COMMANDS.contains(action) || action.equals("tp") || DISABLED_CMI.contains(action)
                || action.equals("teleport") || isForceAlias(nested, action)
                || redirectsTeleport(nested, visited)) return true;
        }
        return false;
    }

    private String action(String[] parts) {
        String label = commandName(parts[0].toLowerCase(Locale.ROOT));
        if (!label.equals("cmi") || parts.length < 2) return label;
        String subcommand = parts[1].toLowerCase(Locale.ROOT);
        if (cmiTeleport == null || REQUEST_COMMANDS.contains(subcommand)
            || DISABLED_CMI.contains(subcommand) || ADMIN_TELEPORTS.contains(subcommand)) return subcommand;
        return cmiTeleport.correctedCommand(subcommand);
    }

    private boolean isForceAlias(String label, String action) {
        Set<String> configured = teleport.forceAliases();
        return ADMIN_TELEPORTS.contains(action) || configured.contains(label) || configured.contains(action);
    }

    private static String commandName(String label) {
        int namespace = label.indexOf(':');
        return namespace < 0 ? label : label.substring(namespace + 1);
    }
}
