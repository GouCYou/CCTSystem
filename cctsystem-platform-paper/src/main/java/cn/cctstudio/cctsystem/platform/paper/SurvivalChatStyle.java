package cn.cctstudio.cctsystem.platform.paper;

final class SurvivalChatStyle {
    static String chatColor(String rank, String prefix) {
        String title = prefix.replaceAll("(?i)[&§](?:#[0-9a-f]{6}|[0-9a-fk-orx])", "").strip();
        return !RankGate.allows(rank, "vip") || title.isEmpty() || title.equals("[-]") || title.equals("无称号")
            ? "&7" : "&f";
    }

    static String chatProfile(String name, String rank, CommunityMenus.Summary summary) {
        String profile = "<gray>玩家 <white>" + safeField(name)
            + "<newline><gray>Rank " + rank.replaceAll("[^\\p{L}\\p{N} &#+._\\[\\]-]", "");
        if (summary != null) {
            profile += "<newline><gray>CCTStudio 等级 <aqua>" + safeField(summary.level())
                + "<newline><gray>公会 <white>" + safeField(summary.guild());
        }
        return profile + "<newline><newline><yellow>点击 @ 提及该玩家";
    }

    private static String safeField(String value) {
        return value == null ? "—" : value.replaceAll("(?i)[&§][0-9a-fk-orx]", "")
            .replaceAll("[^\\p{L}\\p{N} _+·.—-]", "");
    }

}
