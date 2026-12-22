package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class PaperFriendMessagesTest {
    @Test
    void recognizesPrivateMessageAliasesAndNamespaces() {
        for (String command : new String[]{
            "/msg Alex hi",
            "/tell Alex hi",
            "/w Alex hi",
            "/whisper Alex hi",
            "/message Alex hi",
            "/pm Alex hi",
            "/m Alex hi",
            "/minecraft:msg Alex hi",
            "/minecraft:tell Alex hi",
            "/minecraft:w Alex hi",
            "/cmi:msg Alex hi",
            "/cmi:whisper Alex hi",
            "/r hi",
            "/reply hi",
            "/cmi:r hi",
            "/cmi:reply hi"
        }) {
            assertTrue(PaperFriendMessages.isPrivateMessageCommand(command), command);
        }
        assertEquals("tell", PaperFriendMessages.baseCommand("/MINECRAFT:TELL Alex hi"));
        assertEquals("reply", PaperFriendMessages.baseCommand("/cmi:reply hi"));
        assertFalse(PaperFriendMessages.isPrivateMessageCommand("/cct friends"));
        assertFalse(PaperFriendMessages.isPrivateMessageCommand("/party invite Alex"));
        assertFalse(PaperFriendMessages.isPrivateMessageCommand("/em"));
        assertFalse(PaperFriendMessages.isPrivateMessageCommand("/em menu"));
    }
}
