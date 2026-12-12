package cn.cctstudio.cctsystem.skins;

import java.util.UUID;
import java.util.concurrent.CompletionStage;

public interface SkinAvatarService {
    CompletionStage<String> head(UUID playerUuid,String playerName,UUID officialId);
    CompletionStage<SkinAvatar> avatar(UUID playerUuid, String playerName);
}
