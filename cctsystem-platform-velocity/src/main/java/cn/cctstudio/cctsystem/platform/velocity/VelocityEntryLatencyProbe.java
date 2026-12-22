package cn.cctstudio.cctsystem.platform.velocity;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Periodically measures the public Minecraft entry (cctstudio.cn) from Velocity
 * so the website status endpoint reports real server-side entry latency instead
 * of calling a third-party TCPing API.
 */
final class VelocityEntryLatencyProbe implements AutoCloseable {
    static final String DEFAULT_HOST = "cctstudio.cn";
    static final int DEFAULT_PORT = 25565;
    static final long DEFAULT_INTERVAL_SECONDS = 15L;
    static final int DEFAULT_TIMEOUT_MS = 4_000;
    static final long DEFAULT_STALE_MS = 60_000L;
    private static final int SAMPLE_WINDOW = 3;

    @FunctionalInterface
    interface Measurer {
        double measure(String host, int port, String virtualHost, int timeoutMs) throws IOException;
    }

    private final String host;
    private final int port;
    private final String virtualHost;
    private final long intervalSeconds;
    private final int timeoutMs;
    private final long staleMs;
    private final Measurer measurer;
    private final LongSupplier clockMs;
    private final ScheduledExecutorService executor;
    private final Deque<Integer> recentSamples = new ArrayDeque<>(SAMPLE_WINDOW);
    private volatile Integer latestMedianMs;
    private volatile long lastSuccessMs = Long.MIN_VALUE;

    VelocityEntryLatencyProbe() {
        this(
            DEFAULT_HOST,
            DEFAULT_PORT,
            DEFAULT_HOST,
            DEFAULT_INTERVAL_SECONDS,
            DEFAULT_TIMEOUT_MS,
            DEFAULT_STALE_MS,
            VelocityEntryLatencyProbe::measureStatus,
            VelocityEntryLatencyProbe::monotonicMs
        );
    }

    VelocityEntryLatencyProbe(
        String host,
        int port,
        String virtualHost,
        long intervalSeconds,
        int timeoutMs,
        long staleMs,
        Measurer measurer,
        LongSupplier clockMs
    ) {
        this.host = host;
        this.port = port;
        this.virtualHost = virtualHost;
        this.intervalSeconds = intervalSeconds;
        this.timeoutMs = timeoutMs;
        this.staleMs = staleMs;
        this.measurer = measurer;
        this.clockMs = clockMs;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "CCTSystem-entry-latency-probe");
            thread.setDaemon(true);
            return thread;
        });
    }

    void start() {
        executor.scheduleWithFixedDelay(this::probeOnce, 2L, intervalSeconds, TimeUnit.SECONDS);
    }

    void probeOnce() {
        try {
            double elapsedMs = measurer.measure(host, port, virtualHost, timeoutMs);
            if (!Double.isFinite(elapsedMs) || elapsedMs < 0.0) {
                return;
            }
            int sample = (int) Math.round(elapsedMs);
            synchronized (recentSamples) {
                recentSamples.addLast(sample);
                while (recentSamples.size() > SAMPLE_WINDOW) {
                    recentSamples.removeFirst();
                }
                int[] values = recentSamples.stream().mapToInt(Integer::intValue).toArray();
                Arrays.sort(values);
                latestMedianMs = values[values.length / 2];
                lastSuccessMs = clockMs.getAsLong();
            }
        } catch (IOException | RuntimeException ignored) {
            // Leave the previous fresh sample intact until staleMs expires.
        }
    }

    Integer currentLatencyMs() {
        long recordedAt = lastSuccessMs;
        Integer value = latestMedianMs;
        if (value == null || recordedAt == Long.MIN_VALUE) {
            return null;
        }
        long ageMs = clockMs.getAsLong() - recordedAt;
        if (ageMs < 0 || ageMs > staleMs) {
            return null;
        }
        return value;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    static double measureStatus(String host, int port, String virtualHost, int timeoutMs) throws IOException {
        InetAddress address = InetAddress.getByName(host);
        long started = System.nanoTime();
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try (Socket socket = new Socket()) {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(address, port), timeoutMs);
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            DataOutputStream handshake = new DataOutputStream(payload);
            writeVarInt(handshake, 0);
            writeVarInt(handshake, 777);
            byte[] hostname = virtualHost.getBytes(StandardCharsets.UTF_8);
            writeVarInt(handshake, hostname.length);
            handshake.write(hostname);
            handshake.writeShort(port);
            writeVarInt(handshake, 1);

            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            writeVarInt(out, payload.size());
            payload.writeTo(out);
            out.write(new byte[]{1, 0});
            out.flush();

            InputStream input = socket.getInputStream();
            int length = readVarInt(socket, input, deadline);
            if (length < 3 || length > 262_144) {
                throw new IOException("Invalid status packet length");
            }
            byte[] packet = new byte[length];
            int position = 0;
            while (position < length) {
                setDeadline(socket, deadline);
                int read = input.read(packet, position, length - position);
                if (read < 0) {
                    throw new EOFException("Incomplete status response");
                }
                position += read;
            }
            if (packet[0] != 0) {
                throw new IOException("Not a status response");
            }
            int jsonSize = 0;
            int prefix = 1;
            for (int i = 0; ; i++) {
                if (i == 5 || prefix >= packet.length) {
                    throw new IOException("Invalid status string");
                }
                int b = packet[prefix++] & 255;
                jsonSize |= (b & 127) << (i * 7);
                if ((b & 128) == 0) {
                    break;
                }
            }
            if (jsonSize != packet.length - prefix || jsonSize == 0 || packet[prefix] != '{') {
                throw new IOException("Invalid status JSON framing");
            }
            return (System.nanoTime() - started) / 1_000_000.0;
        }
    }

    private static long monotonicMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private static void setDeadline(Socket socket, long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0L) {
            throw new SocketTimeoutException("Probe deadline exceeded");
        }
        socket.setSoTimeout((int) Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remaining)));
    }

    private static int readVarInt(Socket socket, InputStream input, long deadline) throws IOException {
        int result = 0;
        for (int i = 0; i < 5; i++) {
            setDeadline(socket, deadline);
            int b = input.read();
            if (b < 0) {
                throw new EOFException();
            }
            result |= (b & 127) << (i * 7);
            if ((b & 128) == 0) {
                return result;
            }
        }
        throw new IOException("Invalid VarInt");
    }

    private static void writeVarInt(DataOutputStream output, int value) throws IOException {
        do {
            int part = value & 127;
            value >>>= 7;
            output.writeByte(part | (value == 0 ? 0 : 128));
        } while (value != 0);
    }
}
