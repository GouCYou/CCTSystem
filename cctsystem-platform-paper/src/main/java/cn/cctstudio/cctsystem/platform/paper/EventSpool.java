package cn.cctstudio.cctsystem.platform.paper;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import org.bukkit.Bukkit;

/**
 * 节点本地持久化事件重试队列与统一提交器。
 * <p>Bukkit 事件在主线程只提取不可变字段并提交到此器；写库失败时落盘至 JSONL 并在后续定时重试，
 * 复用源头生成的 sourceKey 保证全网幂等去重。
 */
final class EventSpool {
    private final CommunityMenus menus;
    private final File spoolFile;
    private final Object fileLock = new Object();
    private final AtomicBoolean draining = new AtomicBoolean();
    volatile ProgressionConfig config;

    EventSpool(CommunityMenus menus, ProgressionConfig config) {
        this.menus = menus;
        this.config = config;
        this.spoolFile = new File(menus.plugin.getDataFolder(), "progression-spool.jsonl");
        Bukkit.getScheduler().runTaskTimerAsynchronously(menus.plugin, this::drainSpool, 300L, 300L);
    }

    void submit(ProgressionEngine.ActivityEvent event) {
        if (!menus.plugin.isEnabled()) return;
        ProgressionConfig cfg = this.config;
        if (!cfg.personalEnabled && !cfg.guildEnabled) return;
        menus.db.tx(c -> ProgressionEngine.processEvent(c, cfg, event, Instant.now()))
            .whenComplete((result, error) -> {
                if (error != null) {
                    appendToDisk(event);
                    menus.plugin.getLogger().log(Level.WARNING, "Progression event deferred to local spool: " + event.source(), error);
                    return;
                }
                if (result != null && menus.plugin.isEnabled()) {
                    notifyOnMain(event.uid(), result);
                }
            });
    }

    private void notifyOnMain(String uid, ProgressionEngine.SettlementResult res) {
        if (res.newLevel() <= res.oldLevel() && res.guildNotices().isEmpty()) return;
        Bukkit.getScheduler().runTask(menus.plugin, () -> {
            var player = Bukkit.getPlayer(UUID.fromString(uid));
            if (player != null && player.isOnline()) {
                if (res.newLevel() > res.oldLevel()) {
                    player.sendMessage(CommunityMenus.text("&6&l全服等级提升 &eLv." + res.oldLevel() + " &7→ &aLv." + res.newLevel()));
                    menus.refresh(player, null);
                }
            }
        });
    }

    private void appendToDisk(ProgressionEngine.ActivityEvent event) {
        synchronized (fileLock) {
            try {
                File parent = spoolFile.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                var node = ProgressionEngine.JSON.createObjectNode()
                    .put("eventId", event.eventId())
                    .put("source", event.source())
                    .put("sourceKey", event.sourceKey())
                    .put("uid", event.uid())
                    .put("occurredAt", event.occurredAt().toEpochMilli())
                    .put("payload", event.payloadJson());
                try (BufferedWriter writer = Files.newBufferedWriter(
                    spoolFile.toPath(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND
                )) {
                    writer.write(ProgressionEngine.JSON.writeValueAsString(node));
                    writer.newLine();
                }
            } catch (IOException ex) {
                menus.plugin.getLogger().log(Level.SEVERE, "Failed to persist progression event spool", ex);
            }
        }
    }

    private void drainSpool() {
        if (!draining.compareAndSet(false, true)) return;
        try {
            List<String> lines;
            synchronized (fileLock) {
                if (!spoolFile.exists() || spoolFile.length() == 0) return;
                lines = Files.readAllLines(spoolFile.toPath(), StandardCharsets.UTF_8);
            }
            if (lines.isEmpty()) return;
            List<String> remaining = new ArrayList<>();
            ProgressionConfig cfg = this.config;
            for (String line : lines) {
                if (line == null || line.isBlank()) continue;
                try {
                    JsonNode n = ProgressionEngine.JSON.readTree(line);
                    var ev = new ProgressionEngine.ActivityEvent(
                        n.path("eventId").asText(),
                        n.path("source").asText(),
                        n.path("sourceKey").asText(),
                        n.path("uid").asText(),
                        Instant.ofEpochMilli(n.path("occurredAt").asLong()),
                        n.path("payload").asText("{}")
                    );
                    menus.db.tx(c -> ProgressionEngine.processEvent(c, cfg, ev, Instant.now())).join();
                } catch (Exception ex) {
                    remaining.add(line);
                }
            }
            synchronized (fileLock) {
                if (remaining.isEmpty()) Files.deleteIfExists(spoolFile.toPath());
                else Files.write(spoolFile.toPath(), remaining, StandardCharsets.UTF_8);
            }
        } catch (IOException ex) {
            menus.plugin.getLogger().log(Level.WARNING, "Unable to drain progression spool", ex);
        } finally {
            draining.set(false);
        }
    }
}
