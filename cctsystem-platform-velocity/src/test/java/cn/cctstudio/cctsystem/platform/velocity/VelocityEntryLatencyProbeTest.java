package cn.cctstudio.cctsystem.platform.velocity;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VelocityEntryLatencyProbeTest {
    @Test
    void reportsMedianOfRecentSuccessfulSamplesAndExpiresWhenStale() {
        AtomicLong now = new AtomicLong(1_000L);
        double[] samples = {28.2, 42.6, 31.4, 29.1};
        AtomicInteger index = new AtomicInteger();

        try (VelocityEntryLatencyProbe probe = new VelocityEntryLatencyProbe(
            "cctstudio.cn",
            25565,
            "cctstudio.cn",
            15,
            4000,
            60_000,
            (host, port, vhost, timeout) -> samples[index.getAndIncrement()],
            now::get
        )) {
            assertNull(probe.currentLatencyMs());

            probe.probeOnce();
            assertEquals(28, probe.currentLatencyMs());

            now.addAndGet(15_000L);
            probe.probeOnce();
            assertEquals(43, probe.currentLatencyMs());

            now.addAndGet(15_000L);
            probe.probeOnce();
            assertEquals(31, probe.currentLatencyMs());

            now.addAndGet(15_000L);
            probe.probeOnce();
            assertEquals(31, probe.currentLatencyMs());

            now.addAndGet(60_001L);
            assertNull(probe.currentLatencyMs());
        }
    }

    @Test
    void measuresStatusResponseAndRejectsMalformedOrTimedOutEndpoints() throws Exception {
        try (ServerSocket server = new ServerSocket(0);
             ExecutorService worker = Executors.newSingleThreadExecutor()) {
            Future<?> okTask = worker.submit(() -> {
                try (var socket = server.accept()) {
                    int size = socket.getInputStream().read();
                    socket.getInputStream().readNBytes(size + 2);
                    Thread.sleep(50);
                    socket.getOutputStream().write(new byte[]{4, 0, 2, '{', '}'});
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            double ms = VelocityEntryLatencyProbe.measureStatus(
                "localhost", server.getLocalPort(), "cctstudio.cn", 2_000
            );
            assertTrue(ms >= 40.0, () -> "Expected >= 40ms, got " + ms);
            okTask.get(3, TimeUnit.SECONDS);

            Future<?> timeoutTask = worker.submit(() -> {
                try (var socket = server.accept()) {
                    Thread.sleep(300);
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
            assertThrows(
                SocketTimeoutException.class,
                () -> VelocityEntryLatencyProbe.measureStatus("127.0.0.1", server.getLocalPort(), "cctstudio.cn", 120)
            );
            timeoutTask.get(3, TimeUnit.SECONDS);
        }
    }
}
