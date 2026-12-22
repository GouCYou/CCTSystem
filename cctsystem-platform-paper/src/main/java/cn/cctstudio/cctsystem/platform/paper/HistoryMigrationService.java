package cn.cctstudio.cctsystem.platform.paper;

import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static cn.cctstudio.cctsystem.platform.paper.CommunityDb.*;

/**
 * 老玩家历史经验一次性迁移与安全回滚服务。
 * <ul>
 *   <li>同一历史发奖键固定为 {@code legacy-v1:<uid>}，即使更换 batchId 重跑也不会重复领取。</li>
 *   <li>仅补足 {@code max(0, computedXp - oldTotalXp)}，不回退既有经验。</li>
 *   <li>回滚使用原流水的反向差额，完整保留上线后正常获得的经验，并撤回迁移授予且不再满足的里程碑外观。</li>
 * </ul>
 */
final class HistoryMigrationService {
    record Entry(
        String uid,
        String inputSummaryJson,
        long timeXp,
        long survivalXp,
        long parkourXp,
        long creativeXp,
        String checksum
    ) {
        long computedTotal() {
            return Math.max(0L, timeXp) + Math.max(0L, survivalXp) + Math.max(0L, parkourXp) + Math.max(0L, creativeXp);
        }
    }

    record BatchSummary(int total, int applied, int skipped, int zeroDelta, long totalXpGranted) {}
    record RollbackSummary(int rolledBack, int skipped, long totalXpReverted) {}

    private HistoryMigrationService() {}

    static BatchSummary applyBatch(Connection c, ProgressionConfig cfg, String batchId, List<Entry> entries)
        throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Transaction required");
        check(cfg.migrationEnabled, "历史迁移开关未启用");
        check(batchId != null && batchId.matches("[A-Za-z0-9._-]{3,64}"), "批次号格式无效");

        int applied = 0, skipped = 0, zeroDelta = 0;
        long totalGranted = 0L;
        String fixedPrefix = cfg.migrationFixedPrefix;

        for (Entry entry : entries) {
            if (one(c, "SELECT current_name FROM cct_players WHERE player_uuid=UUID_TO_BIN(?) FOR UPDATE", entry.uid()) == null) {
                skipped++;
                continue;
            }
            // 固定历史防重键：无论换什么 batchId，每名玩家只允许领一次历史迁移
            String fixedEventId = fixedPrefix + ":" + entry.uid();
            if (one(c, "SELECT 1 FROM cct_xp_ledger WHERE uid=? AND event_id=? AND reason='HISTORY_MIGRATION'",
                entry.uid(), fixedEventId) != null) {
                skipped++;
                continue;
            }

            ProgressionEngine.ensureLevelRow(c, entry.uid());
            var lvlRow = rows(c, "SELECT lvl, xp, total_xp FROM cct_levels WHERE uid=? FOR UPDATE", entry.uid()).getFirst();
            long oldTotal = Math.max(
                Long.parseLong(lvlRow[2]),
                ProgressionFormula.legacyTotalXp(Integer.parseInt(lvlRow[0]), Long.parseLong(lvlRow[1]))
            );
            long computed = entry.computedTotal();
            long delta = Math.max(0L, computed - oldTotal);

            int rec = update(c, """
                INSERT IGNORE INTO cct_history_import(
                    batch_id, uid, input_summary, time_xp, survival_xp, parkour_xp, creative_xp,
                    before_xp, delta_xp, checksum, rule_version, status
                ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                batchId, entry.uid(), entry.inputSummaryJson() == null ? "{}" : entry.inputSummaryJson(),
                entry.timeXp(), entry.survivalXp(), entry.parkourXp(), entry.creativeXp(),
                oldTotal, delta, entry.checksum(), cfg.ruleVersion, delta > 0 ? "APPLIED" : "NOOP");
            if (rec == 0) {
                skipped++;
                continue;
            }

            if (delta == 0L) {
                zeroDelta++;
                continue;
            }

            var mutation = ProgressionEngine.applyPersonalXpDelta(
                c, cfg, entry.uid(), fixedEventId, "HISTORY_MIGRATION", delta, fixedPrefix
            );

            // 发送一封历史经验结算通知邮件
            StringBuilder body = new StringBuilder();
            body.append("你的历史游玩记录已结算为全服经验 +").append(delta).append("，当前全服等级 Lv.").append(mutation.newLevel()).append(".\n");
            body.append("其中：游玩时长 ").append(entry.timeXp())
                .append("、生存 ").append(entry.survivalXp())
                .append("、跑酷 ").append(entry.parkourXp())
                .append("、创造 ").append(entry.creativeXp()).append(".");
            UUID mailId = UUID.nameUUIDFromBytes(("history-mail:" + fixedEventId).getBytes(StandardCharsets.UTF_8));
            PlayerMailbox.sendInTransaction(c, mailId, UUID.fromString(entry.uid()),
                new PlayerMailbox.Draft("全服等级历史经验结算通知", body.toString(), null, List.of()),
                "系统", false);

            applied++;
            totalGranted += delta;
        }
        return new BatchSummary(entries.size(), applied, skipped, zeroDelta, totalGranted);
    }

    /**
     * 按原流水的反向差额回滚某次历史迁移批次，保留上线后正常获得的经验。
     */
    static RollbackSummary rollbackBatch(Connection c, ProgressionConfig cfg, String batchId) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Transaction required");
        var imported = rows(c, """
            SELECT uid, delta_xp FROM cct_history_import
            WHERE batch_id=? AND status='APPLIED'
            FOR UPDATE
            """, batchId);
        int rolledBack = 0, skipped = 0;
        long reverted = 0L;

        for (var row : imported) {
            String uid = row[0];
            long delta = Long.parseLong(row[1]);
            if (delta <= 0) {
                skipped++;
                continue;
            }
            if (one(c, "SELECT current_name FROM cct_players WHERE player_uuid=UUID_TO_BIN(?) FOR UPDATE", uid) == null) {
                skipped++;
                continue;
            }
            String rollbackEventId = "rollback:" + batchId + ":" + uid;
            ProgressionEngine.applyPersonalXpDelta(
                c, cfg, uid, rollbackEventId, "HISTORY_ROLLBACK", -delta, batchId
            );
            update(c, "UPDATE cct_history_import SET status='ROLLED_BACK', updated_at=UTC_TIMESTAMP(3) WHERE batch_id=? AND uid=?",
                batchId, uid);
            rolledBack++;
            reverted += delta;
        }
        return new RollbackSummary(rolledBack, skipped, reverted);
    }

    static List<Entry> parseSnapshot(String jsonText) throws Exception {
        JsonNode root = ProgressionEngine.JSON.readTree(jsonText);
        JsonNode items = root.isArray() ? root : root.path("entries");
        List<Entry> list = new ArrayList<>();
        if (!items.isArray()) return list;
        for (JsonNode n : items) {
            String uid = n.path("uid").asText("").strip();
            if (uid.isEmpty()) continue;
            UUID.fromString(uid);
            list.add(new Entry(
                uid,
                n.has("inputSummary") ? n.get("inputSummary").toString() : "{}",
                Math.max(0L, n.path("timeXp").asLong(0)),
                Math.max(0L, n.path("survivalXp").asLong(0)),
                Math.max(0L, n.path("parkourXp").asLong(0)),
                Math.max(0L, n.path("creativeXp").asLong(0)),
                n.path("checksum").asText("")
            ));
        }
        return list;
    }
}
