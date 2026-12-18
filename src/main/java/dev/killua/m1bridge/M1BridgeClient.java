package dev.killua.m1bridge;

import dev.killua.m1bridge.protocol.M1Protocol;
import dev.killua.m1bridge.lan.LanControlServer;
import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the in-game M1 connection lifecycle.
 *
 * M1 only opens its loopback listener while a world is loaded, so connection
 * attempts are retried in the background without blocking the render thread.
 */
public final class M1BridgeClient implements ClientModInitializer {
    public static final String MOD_ID = "m1_bridge";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final long RETRY_DELAY_SECONDS = 3;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(true);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "M1-Bridge-Connection");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile M1Protocol connection;
    private static volatile LanControlServer lanServer;

    @Override
    public void onInitializeClient() {
        LOGGER.info("M1 Bridge loaded; waiting for M1's in-world endpoint at 127.0.0.1:26000.");
        try {
            lanServer = new LanControlServer();
            lanServer.start();
        } catch (IOException e) {
            LOGGER.warn("LAN control page is unavailable: {}", e.getMessage());
        }
        WORKER.execute(M1BridgeClient::connectionLoop);
        Runtime.getRuntime().addShutdownHook(new Thread(M1BridgeClient::shutdown, "M1-Bridge-Shutdown"));
    }

    private static void connectionLoop() {
        while (RUNNING.get()) {
            M1Protocol candidate = new M1Protocol(
                    event -> LOGGER.info("M1 event: {}", event));

            try {
                candidate.connect();
                List<String> initialStatus = candidate.sendCommand("where");
                connection = candidate;
                LOGGER.info("Connected to M1. Initial status: {}", String.join(" | ", initialStatus));

                while (RUNNING.get() && candidate.isConnected()) {
                    TimeUnit.SECONDS.sleep(1);
                }
            } catch (IOException e) {
                LOGGER.debug("M1 is not available yet: {}", e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                LOGGER.warn("Unexpected M1 bridge connection error", e);
            } finally {
                if (connection == candidate) connection = null;
                candidate.close();
            }

            if (RUNNING.get()) {
                try {
                    TimeUnit.SECONDS.sleep(RETRY_DELAY_SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /**
     * Executes one M1 command on the bridge worker. This API is intended for
     * the authenticated LAN controller added in the next implementation stage.
     */
    public static synchronized List<String> executeM1Command(String command) throws IOException {
        M1Protocol active = connection;
        if (active == null || !active.isConnected()) {
            throw new IOException("M1 is not connected. Load a Minecraft world first.");
        }
        return active.sendCommand(command);
    }

    public static boolean isM1Connected() {
        M1Protocol active = connection;
        return active != null && active.isConnected();
    }

    private static void shutdown() {
        if (!RUNNING.compareAndSet(true, false)) return;
        M1Protocol active = connection;
        if (active != null) active.close();
        LanControlServer server = lanServer;
        if (server != null) server.close();
        WORKER.shutdownNow();
    }
}
