package cn.cctstudio.cctsystem.platform.paper;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.junit.jupiter.api.Test;

final class PaperCmiTeleportTest {
    @Test
    void onlyCancelsTeleportRequestsFromSharedHandlerList() {
        var balanceChange = new SharedCmiEvent();
        var equipmentChange = new CancellableCmiEvent();
        var teleportRequest = new TeleportRequest();

        assertDoesNotThrow(() -> PaperCmiTeleport.cancelRequest(TeleportRequest.class, balanceChange));
        PaperCmiTeleport.cancelRequest(TeleportRequest.class, equipmentChange);
        PaperCmiTeleport.cancelRequest(TeleportRequest.class, teleportRequest);

        assertFalse(equipmentChange.isCancelled());
        assertTrue(teleportRequest.isCancelled());
    }

    private static class SharedCmiEvent extends Event {
        private static final HandlerList HANDLERS = new HandlerList();

        @Override
        public HandlerList getHandlers() {
            return HANDLERS;
        }
    }

    private static class CancellableCmiEvent extends SharedCmiEvent implements Cancellable {
        private boolean cancelled;

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void setCancelled(boolean cancelled) {
            this.cancelled = cancelled;
        }
    }

    private static final class TeleportRequest extends CancellableCmiEvent {}
}
