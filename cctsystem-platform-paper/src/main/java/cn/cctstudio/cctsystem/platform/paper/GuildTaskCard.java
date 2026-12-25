package cn.cctstudio.cctsystem.platform.paper;

import static cn.cctstudio.cctsystem.platform.paper.GuildProgressionService.*;

record GuildTaskCard(String id, String title, String state, String progress, String reward,
                     String[] rules, String[] payout) {
    static GuildTaskCard current(TaskSnapshot s) {
        boolean together = DAILY_TOGETHER.equals(s.templateKey());
        boolean daily = "DAY".equals(s.periodType());
        boolean done = s.stagePaid() >= (together ? 2 : 1);
        String state = s.frozen() ? "&c已冻结" : done ? "&a已完成"
            : s.stagePaid() == 1 ? "&e第一阶段已完成" : "&e进行中";
        String[] rules = switch (s.templateKey()) {
            case DAILY_TOGETHER -> new String[]{"今天有 &b"+s.targetN()+" &7名成员达标",
                "每人有效在线至少 &b20 &7分钟", "并获得至少 &b1 &7个玩法单位"};
            case DAILY_COMMISSION -> new String[]{"至少 &b"+s.targetN()+" &7名成员参与",
                "合计取得 &b"+s.goal()+" &7个玩法单位", "每人最多计入 &b3 &7个"};
            case WEEKLY_WAR -> new String[]{"完成本周的 &b2 &7个公会项目",
                "并有 &b4 &7天完成每日同行第二阶段"};
            default -> new String[]{"本周需 &b"+s.targetN()+" &7名成员分别达标", switch (s.templateKey()) {
                case PROJ_ELITE_EXPEDITION -> "精英战斗获得 &b30 &7分，其中同会组队至少 &b10 &7分";
                case PROJ_SURVIVAL_SUPPLY -> "至少 &b2 &7天，从 &b2 &7类来源累计 &b12 &7个生存单位，每类最多计 &b9 &7个";
                case PROJ_PARKOUR_RELAY -> "至少 &b2 &7天参加跑酷，累计 &b15 &7分";
                case PROJ_COOP_BUILD -> "至少 &b3 &7天参与建造，累计 &b10 &7个建造单位";
                case PROJ_DUEL_SPARRING -> "至少 &b2 &7天参加公开决斗，共 &b10 &7场，对手至少 &b3 &7人";
                case PROJ_DAILY_COOP -> "至少 &b4 &7天每天获得 &b4 &7个玩法单位";
                default -> "完成指定项目";
            }};
        };
        return new GuildTaskCard(s.taskId(), (daily ? "[每日] " : "[每周] ")+s.displayName(), state,
            s.progress()+" &7/ &b"+s.goal(), rewards(s.rewardCoins(),s.rewardXp()), rules,
            together ? new String[]{"首人达标： &61 公会币 &7· &b100 公会经验",
                "人数达标： &6再得 2 公会币 &7· &b200 公会经验"} : new String[0]);
    }

    static String rewards(long coins, long xp) {
        return "&6"+coins+" 公会币 &7· &b"+xp+" 公会经验";
    }
}
