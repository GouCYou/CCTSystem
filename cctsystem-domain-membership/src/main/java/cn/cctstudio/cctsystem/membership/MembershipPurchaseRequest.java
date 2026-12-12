package cn.cctstudio.cctsystem.membership;

import java.util.UUID;

public record MembershipPurchaseRequest(
    UUID playerUuid,
    String tierKey,
    int months,
    UpgradeMode upgradeMode,
    String idempotencyKey,
    String origin,
    String discountCode,
    Integer confirmedPrice
) {
    public MembershipPurchaseRequest(UUID playerUuid,String tierKey,int months,UpgradeMode mode,String key,String origin,String code){
        this(playerUuid,tierKey,months,mode,key,origin,code,null);
    }
    public MembershipPurchaseRequest(UUID playerUuid, String tierKey, int months, UpgradeMode mode, String key, String origin) {
        this(playerUuid,tierKey,months,mode,key,origin,null);
    }
}
