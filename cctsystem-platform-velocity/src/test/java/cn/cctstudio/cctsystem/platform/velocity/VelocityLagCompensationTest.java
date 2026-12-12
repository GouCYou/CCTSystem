package cn.cctstudio.cctsystem.platform.velocity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox.Reward;
import cn.cctstudio.cctsystem.storage.mysql.PlayerMailbox.RewardType;
import java.util.List;
import org.junit.jupiter.api.Test;

class VelocityLagCompensationTest {
    @Test
    void formatsCompensationNoticeWithCommaAndDynamicRewards() {
        assertEquals(
            "网络波动补偿已发放，1000 生存金币已到账",
            VelocityLagCompensation.noticeMessage(List.of(new Reward(RewardType.SURVIVAL_COINS, 1000, null)))
        );
        assertEquals(
            "网络波动补偿已发放，5 点券已到账",
            VelocityLagCompensation.noticeMessage(List.of(new Reward(RewardType.POINTS, 5, null)))
        );
        assertEquals(
            "网络波动补偿已发放，1000 生存金币、5 点券已到账",
            VelocityLagCompensation.noticeMessage(List.of(
                new Reward(RewardType.SURVIVAL_COINS, 1000, null),
                new Reward(RewardType.POINTS, 5, null)
            ))
        );
        assertEquals(
            "网络波动补偿已发放",
            VelocityLagCompensation.noticeMessage(List.of())
        );
    }
}
