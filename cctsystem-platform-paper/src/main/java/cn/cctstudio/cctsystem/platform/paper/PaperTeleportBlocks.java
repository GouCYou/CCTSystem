package cn.cctstudio.cctsystem.platform.paper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

final class PaperTeleportBlocks {
    static final long PERMANENT = 0L;

    private final Path file;
    private final Map<UUID, Map<UUID, Block>> entries = new HashMap<>();

    enum Mode {
        DENY,
        SILENT;

        static Mode parse(String value) {
            if (value == null || value.isBlank()) return DENY;
            return switch (value.trim().toUpperCase(Locale.ROOT)) {
                case "DENY" -> DENY;
                case "SILENT", "IGNORE", "BLOCK" -> SILENT;
                default -> throw new IllegalArgumentException("Invalid teleport block mode: " + value);
            };
        }
    }

    record Block(String name, long expiresAt, Mode mode) {
        Block(String name, long expiresAt) {
            this(name, expiresAt, Mode.DENY);
        }

        boolean permanent() {
            return expiresAt == PERMANENT;
        }

        boolean activeAt(long now) {
            return permanent() || expiresAt > now;
        }
    }

    PaperTeleportBlocks(Path file) throws IOException, InvalidConfigurationException {
        this.file = file;
        if (Files.notExists(file)) return;
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file.toFile());
        long now = System.currentTimeMillis();
        for (String ownerKey : yaml.getKeys(false)) {
            var owner = yaml.getConfigurationSection(ownerKey);
            if (owner == null) throw new InvalidConfigurationException("Invalid block owner: " + ownerKey);
            UUID ownerId = UUID.fromString(ownerKey);
            Map<UUID, Block> blocks = new HashMap<>();
            for (String key : owner.getKeys(false)) {
                String name = owner.getString(key + ".name");
                boolean hasExpiry = owner.contains(key + ".expires-at");
                long expiry = owner.getLong(key + ".expires-at", -1L);
                Mode mode;
                try {
                    mode = Mode.parse(owner.getString(key + ".mode"));
                } catch (IllegalArgumentException failure) {
                    throw new InvalidConfigurationException("Invalid saved teleport block mode: " + key);
                }
                if (name == null || !hasExpiry || expiry < 0) {
                    throw new InvalidConfigurationException("Invalid saved teleport block: " + key);
                }
                Block block = new Block(name, expiry, mode);
                if (block.activeAt(now)) {
                    blocks.put(UUID.fromString(key), block);
                }
            }
            if (!blocks.isEmpty()) entries.put(ownerId, blocks);
        }
    }

    Block get(UUID owner, UUID sender, long now) {
        Block entry = entries.getOrDefault(owner, Map.of()).get(sender);
        return entry != null && entry.activeAt(now) ? entry : null;
    }

    boolean contains(UUID owner, UUID sender, long now) {
        return get(owner, sender, now) != null;
    }

    Map<UUID, Block> active(UUID owner, long now) {
        Map<UUID, Block> active = new HashMap<>(entries.getOrDefault(owner, Map.of()));
        active.values().removeIf(entry -> !entry.activeAt(now));
        return active;
    }

    void update(UUID owner, UUID sender, Block block) throws IOException {
        long now = System.currentTimeMillis();
        Map<UUID, Block> updated = active(owner, now);
        if (block == null) updated.remove(sender);
        else updated.put(sender, block);
        YamlConfiguration yaml = new YamlConfiguration();
        for (UUID id : entries.keySet()) {
            if (!id.equals(owner)) append(yaml, id, entries.get(id), now);
        }
        append(yaml, owner, updated, now);

        Path temporary = Files.createTempFile(file.getParent(), "teleport-blocks-", ".yml");
        try {
            yaml.save(temporary.toFile());
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }

        if (updated.isEmpty()) entries.remove(owner);
        else entries.put(owner, updated);
        entries.values().forEach(blocks -> blocks.values().removeIf(entry -> !entry.activeAt(now)));
        entries.values().removeIf(Map::isEmpty);
    }

    private static void append(YamlConfiguration yaml, UUID owner, Map<UUID, Block> blocks, long now) {
        blocks.forEach((sender, block) -> {
            if (!block.activeAt(now)) return;
            String path = owner + "." + sender;
            yaml.set(path + ".name", block.name());
            yaml.set(path + ".expires-at", block.expiresAt());
            yaml.set(path + ".mode", block.mode().name());
        });
    }
}
