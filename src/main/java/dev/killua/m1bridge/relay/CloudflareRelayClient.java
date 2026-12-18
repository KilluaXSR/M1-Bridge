package dev.killua.m1bridge.relay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.killua.m1bridge.M1BridgeClient;
import dev.killua.m1bridge.control.ClientInputController;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Outbound-only WSS client for the Cloudflare relay. It never opens an inbound
 * phone port and accepts only short-lived, bounded movement frames.
 */
public final class CloudflareRelayClient implements AutoCloseable {
    private static final URI ENDPOINT = URI.create("wss://m1-control-bridge.m1-control-bridge.workers.dev/ws");
    private static final String PAIR_URL = "https://m1-control-bridge.m1-control-bridge.workers.dev/pair";
    private static final Path TOKEN_FILE = FabricLoader.getInstance().getConfigDir().resolve("m1-bridge-relay.token");

    private final Supplier<String> pairingCode;
    private final AtomicBoolean running = new AtomicBoolean();
    private final Set<String> seenCommands = new LinkedHashSet<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "M1-Cloudflare-Relay");
        t.setDaemon(true);
        return t;
    });
    private volatile String token;
    private volatile WebSocket activeSocket;

    public CloudflareRelayClient(Supplier<String> pairingCode) {
        this.pairingCode = pairingCode;
        this.token = readToken();
    }

    public void start() {
        if (running.compareAndSet(false, true)) worker.execute(this::connectionLoop);
    }

    private void connectionLoop() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .build();
        while (running.get()) {
            CountDownLatch closed = new CountDownLatch(1);
            RelayListener listener = new RelayListener(closed);
            try {
                WebSocket socket = client.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(12))
                        .buildAsync(ENDPOINT, listener)
                        .get(15, TimeUnit.SECONDS);
                activeSocket = socket;
                String currentToken = token;
                if (currentToken != null && !currentToken.isBlank()) {
                    send(socket, "{\"type\":\"hello\",\"token\":\"" + currentToken + "\"}");
                } else {
                    String code = pairingCode.get();
                    if (code == null || !code.matches("[0-9]{8}")) {
                        throw new IOException("Pairing code is unavailable.");
                    }
                    send(socket, "{\"type\":\"hello\",\"pairingCode\":\"" + code + "\"}");
                }
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (running.get()) M1BridgeClient.notifyUser("تعذر اتصال Cloudflare؛ ستتم إعادة المحاولة.");
            } finally {
                activeSocket = null;
                ClientInputController.stop();
            }
            if (running.get()) {
                try { TimeUnit.SECONDS.sleep(4); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
        client.shutdownNow();
    }

    private final class RelayListener implements WebSocket.Listener {
        private final CountDownLatch closed;
        private final StringBuilder fragments = new StringBuilder();

        private RelayListener(CountDownLatch closed) { this.closed = closed; }

        @Override public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            fragments.append(data);
            if (last) {
                String message = fragments.toString();
                fragments.setLength(0);
                handleMessage(webSocket, message);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (statusCode == 1008) clearToken();
            ClientInputController.stop();
            closed.countDown();
            return CompletableFuture.completedFuture(null);
        }

        @Override public void onError(WebSocket webSocket, Throwable error) {
            ClientInputController.stop();
            closed.countDown();
        }
    }

    private void handleMessage(WebSocket socket, String raw) {
        try {
            JsonObject message = JsonParser.parseString(raw).getAsJsonObject();
            String type = message.has("type") ? message.get("type").getAsString() : "";
            switch (type) {
                case "pair_pending" -> M1BridgeClient.notifyUser(
                        "الاتصال السحابي ينتظر الاقتران. افتح صفحة /pair في رابط M1 Bridge وأدخل رمز الاقتران الظاهر هنا.");
                case "paired" -> {
                    String newToken = message.get("token").getAsString();
                    if (newToken.length() < 40 || newToken.length() > 128) throw new IllegalArgumentException("Invalid relay token");
                    token = newToken;
                    saveToken(newToken);
                    M1BridgeClient.notifyUser("تم اقتران M1 Bridge مع Cloudflare بنجاح.");
                }
                case "ready" -> M1BridgeClient.notifyUser("اتصال Cloudflare جاهز.");
                case "control", "stop" -> applyCommand(message);
                default -> { }
            }
        } catch (RuntimeException e) {
            M1BridgeClient.LOGGER.warn("Rejected Cloudflare relay message: {}", e.getMessage());
        }
    }

    private void applyCommand(JsonObject command) {
        String id = command.has("commandId") ? command.get("commandId").getAsString() : "";
        long issuedAt = command.has("issuedAt") ? command.get("issuedAt").getAsLong() : 0;
        long expiresAt = command.has("expiresAt") ? command.get("expiresAt").getAsLong() : 0;
        long now = System.currentTimeMillis();
        if (id.length() < 8 || id.length() > 80 || issuedAt > now + 2000 ||
                now - issuedAt > 10_000 || expiresAt < now || expiresAt <= issuedAt ||
                expiresAt - issuedAt > 10_000 || !remember(id)) return;

        if ("stop".equals(command.get("type").getAsString())) {
            ClientInputController.stop();
            return;
        }
        if (!"control".equals(command.get("type").getAsString()) || !M1BridgeClient.isWorldLoaded()) return;
        if (!command.has("keys") || !command.get("keys").isJsonArray()) return;
        Set<String> keys = new LinkedHashSet<>();
        command.getAsJsonArray("keys").forEach(value -> {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Invalid key");
            }
            keys.add(value.getAsString());
        });
        int ticks = command.get("durationTicks").getAsInt();
        float yaw = command.has("yawDelta") ? command.get("yawDelta").getAsFloat() : 0;
        float pitch = command.has("pitchDelta") ? command.get("pitchDelta").getAsFloat() : 0;
        if (!ClientInputController.submit(keys, ticks, yaw, pitch)) {
            throw new IllegalArgumentException("Control frame outside safety bounds");
        }
    }

    private synchronized boolean remember(String id) {
        if (!seenCommands.add(id)) return false;
        while (seenCommands.size() > 256) seenCommands.remove(seenCommands.iterator().next());
        return true;
    }

    private static void send(WebSocket socket, String text) {
        socket.sendText(text, true).join();
    }

    private String readToken() {
        try {
            if (Files.isRegularFile(TOKEN_FILE)) {
                String value = Files.readString(TOKEN_FILE, StandardCharsets.UTF_8).trim();
                if (value.length() >= 40 && value.length() <= 128) return value;
            }
        } catch (IOException ignored) { }
        return null;
    }

    private void saveToken(String value) {
        try {
            Files.createDirectories(TOKEN_FILE.getParent());
            Files.writeString(TOKEN_FILE, value, StandardCharsets.UTF_8);
        } catch (IOException e) {
            M1BridgeClient.LOGGER.warn("Could not persist relay token: {}", e.getMessage());
        }
    }

    private void clearToken() {
        token = null;
        try { Files.deleteIfExists(TOKEN_FILE); } catch (IOException ignored) { }
    }

    @Override public void close() {
        if (!running.compareAndSet(true, false)) return;
        WebSocket socket = activeSocket;
        if (socket != null) socket.sendClose(WebSocket.NORMAL_CLOSURE, "Client shutdown");
        ClientInputController.stop();
        worker.shutdownNow();
    }
}
