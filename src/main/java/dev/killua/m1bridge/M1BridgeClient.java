package dev.killua.m1bridge;

import dev.killua.m1bridge.lan.LanControlServer;
import dev.killua.m1bridge.control.BridgeKeys;
import dev.killua.m1bridge.control.ClientInputController;
import dev.killua.m1bridge.relay.CloudflareRelayClient;
import dev.killua.m1bridge.protocol.M1Protocol;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.ChatFormatting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the M1 connection and reports important bridge events in Minecraft chat.
 */
public final class M1BridgeClient implements ClientModInitializer {
    public static final String MOD_ID = "m1_bridge";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final long RETRY_DELAY_SECONDS = 3;
    private static final AtomicBoolean RUNNING = new AtomicBoolean(true);
    private static final AtomicBoolean STATUS_QUERY_RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean STATUS_QUERY_PENDING = new AtomicBoolean(false);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "M1-Bridge-Connection");
        thread.setDaemon(true);
        return thread;
    });
    private static final ExecutorService COMMAND_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "M1-Bridge-Status");
        thread.setDaemon(true);
        return thread;
    });
    private static final ScheduledExecutorService CLIENT_MONITOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "M1-Bridge-Client-Monitor");
                thread.setDaemon(true);
                return thread;
            });
    private static final ConcurrentLinkedQueue<String> CHAT_NOTICES = new ConcurrentLinkedQueue<>();

    private static volatile M1Protocol connection;
    private static volatile LanControlServer lanServer;
    private static volatile CloudflareRelayClient relayClient;
    private static volatile boolean worldLoaded;
    private static Object observedWorld;

    @Override
    public void onInitializeClient() {
        ClientInputController.initialize();
        BridgeKeys.initialize();
        LOGGER.info("M1 Bridge loaded; waiting for M1's endpoint at 127.0.0.1:26000.");
        try {
            lanServer = new LanControlServer();
            lanServer.start();
            notice("جسر M1 يعمل.");
            notice("صفحة التحكم: " + lanServer.getControlUrl());
            notice("رمز الاقتران: " + lanServer.getPairingCode());
            relayClient = new CloudflareRelayClient(lanServer::getPairingCode);
            relayClient.start();
        } catch (IOException e) {
            LOGGER.warn("LAN control page is unavailable: {}", e.getMessage());
            notice("تعذر تشغيل صفحة التحكم: " + e.getMessage());
        }

        startClientMonitor();
        WORKER.execute(M1BridgeClient::connectionLoop);
        Runtime.getRuntime().addShutdownHook(new Thread(M1BridgeClient::shutdown, "M1-Bridge-Shutdown"));
    }

    private static void startClientMonitor() {
        CLIENT_MONITOR.scheduleAtFixedRate(() -> {
            if (!RUNNING.get()) return;
            try {
                Minecraft client = Minecraft.getInstance();
                client.execute(() -> updateClientState(client));
            } catch (RuntimeException e) {
                LOGGER.debug("Could not schedule client status check: {}", e.toString());
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private static void updateClientState(Minecraft client) {
        if (!RUNNING.get()) return;

        // Deliver notices only on Minecraft's client thread.
        String message;
        while ((message = CHAT_NOTICES.poll()) != null) {
            if (client.player != null) {
                client.gui.hud.getChat().addClientSystemMessage(Component.literal("[M1 Bridge] " + message).withStyle(ChatFormatting.RED));
            } else {
                CHAT_NOTICES.add(message);
                break;
            }
        }

        Object currentWorld = client.level;
        boolean loaded = client.player != null && currentWorld != null;
        worldLoaded = loaded;

        if (currentWorld != observedWorld) {
            if (currentWorld == null && observedWorld != null) {
                rotatePairingCode();
            }
            observedWorld = currentWorld;
            if (loaded) {
                notice("تم اكتشاف دخول العالم؛ جارٍ تحديث حالة العالم عبر M1...");
                STATUS_QUERY_PENDING.set(true);
                requestWorldStatus();
            } else if (currentWorld == null) {
                LOGGER.debug("Minecraft world is not loaded.");
            }
        } else if (loaded && STATUS_QUERY_PENDING.get()) {
            requestWorldStatus();
        }
    }

    private static void requestWorldStatus() {
        if (!worldLoaded || !isM1Connected()
                || !STATUS_QUERY_PENDING.get()
                || !STATUS_QUERY_RUNNING.compareAndSet(false, true)) return;

        COMMAND_WORKER.execute(() -> {
            try {
                List<String> status = executeM1Command("where");
                notice("تأكيد: حدّث الجسر حالة العالم بنجاح.");
                if (status != null) {
                    for (int i = 0; i < Math.min(status.size(), 4); i++) {
                        String line = status.get(i);
                        if (line != null && !line.isBlank()) notice(line);
                    }
                }
                STATUS_QUERY_PENDING.set(false);
            } catch (IOException e) {
                notice("لم يكتمل تحديث حالة العالم: " + e.getMessage());
                STATUS_QUERY_PENDING.set(false);
            } finally {
                STATUS_QUERY_RUNNING.set(false);
            }
        });
    }

    private static void connectionLoop() {
        boolean previouslyConnected = false;
        while (RUNNING.get()) {
            M1Protocol candidate = new M1Protocol(
                    event -> LOGGER.info("M1 event: {}", event));

            try {
                candidate.connect();
                List<String> initialStatus = candidate.sendCommand("where");
                connection = candidate;
                LOGGER.info("Connected to M1. Initial status: {}", String.join(" | ", initialStatus));
                if (!previouslyConnected) notice("تم الاتصال مع M1 بنجاح.");
                previouslyConnected = true;
                if (worldLoaded) {
                    STATUS_QUERY_PENDING.set(true);
                    requestWorldStatus();
                }

                while (RUNNING.get() && candidate.isConnected()) {
                    TimeUnit.SECONDS.sleep(1);
                }
                if (RUNNING.get()) notice("انقطع اتصال M1؛ يحاول الجسر إعادة الاتصال...");
            } catch (IOException e) {
                if (previouslyConnected && RUNNING.get()) {
                    notice("تعذر الاتصال مع M1؛ ستتم إعادة المحاولة.");
                    previouslyConnected = false;
                }
                LOGGER.debug("M1 is not available yet: {}", e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException e) {
                LOGGER.warn("Unexpected M1 bridge connection error", e);
                notice("حدث خطأ في اتصال M1: " + e.getMessage());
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

    public static void rotatePairingCode() {
        LanControlServer server = lanServer;
        if (server == null) return;
        String freshCode = server.rotatePairingCode();
        notice("تم إنشاء رمز اقتران جديد: " + freshCode);
        CloudflareRelayClient relay = relayClient;
        if (relay != null) relay.refreshPairingCode();
    }

    public static void showPairingCode() {
        LanControlServer server = lanServer;
        if (server == null) {
            notice("رمز الاقتران غير متاح: خادم الجسر لم يبدأ.");
            return;
        }
        notice("رمز الاقتران الحالي: " + server.getPairingCode());
        notice("صفحة الاقتران: https://m1-control-bridge.m1-control-bridge.workers.dev/pair");
    }

    public static void showConnectionStatus() {
        CloudflareRelayClient relay = relayClient;
        notice("M1: " + (isM1Connected() ? "متصل" : "غير متصل"));
        notice("العالم: " + (worldLoaded ? "مفتوح" : "غير مفتوح"));
        notice("Cloudflare: " + (relay == null ? "غير متاح" : relay.getStatus()));
    }

    public static void notifyUser(String message) { notice(message); }

    private static void notice(String message) {
        if (message != null && !message.isBlank()) CHAT_NOTICES.offer(message);
    }

    public static synchronized List<String> executeM1Command(String command) throws IOException {
        M1Protocol active = connection;
        if (active == null || !active.isConnected()) {
            throw new IOException("M1 is not connected. Load a Minecraft world first.");
        }
        return active.sendCommand(command);
    }

    public static boolean isWorldLoaded() {
        return worldLoaded;
    }

    public static boolean isM1Connected() {
        M1Protocol active = connection;
        return active != null && active.isConnected();
    }

    private static void shutdown() {
        if (!RUNNING.compareAndSet(true, false)) return;
        ClientInputController.stop();
        M1Protocol active = connection;
        if (active != null) active.close();
        CloudflareRelayClient relay = relayClient;
        if (relay != null) relay.close();
        LanControlServer server = lanServer;
        if (server != null) server.close();
        WORKER.shutdownNow();
        COMMAND_WORKER.shutdownNow();
        CLIENT_MONITOR.shutdownNow();
    }
}
