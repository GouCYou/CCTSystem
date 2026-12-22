package cn.cctstudio.cctsystem.exchange;

import java.time.Instant;
import java.time.LocalDate;

public record ExchangeQuotaResetResult(
    LocalDate weekStart,
    Instant nextResetAt,
    int affectedPlayers,
    int clearedPoints
) {
}
