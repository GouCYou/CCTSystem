package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PaperNetworkMentionsTest {
    @Test
    void completesTheLastMentionInBothShoutCommands() {
        assertEquals("", PaperNetworkMentions.completionPrefix("/shout @"));
        assertEquals("所", PaperNetworkMentions.completionPrefix("/shout @所"));
        assertEquals("所有人", PaperNetworkMentions.completionPrefix("/shout @所有人"));
        assertEquals("al", PaperNetworkMentions.completionPrefix("/cct shout 你好 @Al"));
        assertEquals(".bedrock", PaperNetworkMentions.completionPrefix("/cctsystem:shout @.Bedrock"));
        assertNull(PaperNetworkMentions.completionPrefix("/shout 你好"));
        assertNull(PaperNetworkMentions.completionPrefix("/msg @Al"));
    }

    @Test
    void recognizesTheInstalledChatFormatterTemplates() {
        for (String identity : new String[]{"%cctsystem_identity%", "%cctsystem_identity_no_world%"}) {
            String format = "<hover:show_text:'<gray>点击 @提及该玩家</gray>'>"
                + "<click:suggest_command:'@%cctsystem_name% '>" + identity + "</click></hover> &7: &r{message}";
            assertEquals("\uE000" + identity + "\uE001 &7: &r{message}", PaperChatStyleProvider.markMention(format));
        }
    }
}
