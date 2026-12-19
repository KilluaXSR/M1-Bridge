package dev.killua.m1bridge.relay;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.killua.m1bridge.M1BridgeClient;
import dev.killua.m1bridge.control.ClientInputController;
import net.fabricmc.loader.api.FabricLoader;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Android-compatible outbound WSS client. Uses the platform TLS stack and a
 * small RFC 6455 framing implementation; it does not depend on java.net.http.
 */
public final class CloudflareRelayClient implements AutoCloseable {
    private static final String HOST = "m1-control-bridge.m1-control-bridge.workers.dev";
    private static final int PORT = 443;
    private static final String PATH = "/ws";
    private static final Path TOKEN_FILE = FabricLoader.getInstance().getConfigDir().resolve("m1-bridge-relay.token");
    private static final int MAX_FRAME = 8192;

    private final Supplier<String> pairingCode;
    private final AtomicBoolean running = new AtomicBoolean();
    private final SecureRandom random = new SecureRandom();
    private final Set<String> seenCommands = new LinkedHashSet<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "M1-Cloudflare-Relay");
        t.setDaemon(true);
        return t;
    });
    private volatile String status = "connecting";
    public String getStatus() { return status; }
    private volatile String token;
    private volatile SSLSocket activeSocket;
    private volatile OutputStream activeOutput;

    public CloudflareRelayClient(Supplier<String> pairingCode) {
        this.pairingCode = pairingCode;
        this.token = readToken();
    }

    public void start() {
        if (running.compareAndSet(false, true)) worker.execute(this::connectionLoop);
    }

    private void connectionLoop() {
        while (running.get()) {
            try (SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket()) {
                status = "connecting";
                activeSocket = socket;
                socket.connect(new InetSocketAddress(HOST, PORT), 12000);
                socket.setSoTimeout(30000);
                socket.startHandshake();
                InputStream input = new BufferedInputStream(socket.getInputStream());
                OutputStream output = new BufferedOutputStream(socket.getOutputStream());
                performUpgrade(input, output);
                activeOutput = output;
                String currentToken = token;
                if (currentToken != null && !currentToken.isBlank()) {
                    String code = pairingCode.get();
                    if (code == null || !code.matches("[0-9]{8}")) throw new IOException("Pairing code unavailable");
                    sendText(output, "{\"type\":\"hello\",\"token\":\"" + currentToken + "\",\"pairingCode\":\"" + code + "\"}");
                } else {
                    String code = pairingCode.get();
                    if (code == null || !code.matches("[0-9]{8}")) throw new IOException("Pairing code unavailable");
                    sendText(output, "{\"type\":\"hello\",\"pairingCode\":\"" + code + "\"}");
                }
                readLoop(input, output);
            } catch (SocketTimeoutException e) {
                if (running.get()) M1BridgeClient.LOGGER.debug("Cloudflare relay idle timeout");
            } catch (Exception e) {
                if (running.get()) M1BridgeClient.LOGGER.warn("Cloudflare relay disconnected: {}", e.getMessage());
            } finally {
                activeSocket = null;
                activeOutput = null;
                status = "disconnected";
                ClientInputController.stop();
            }
            if (running.get()) {
                try { TimeUnit.SECONDS.sleep(4); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    private void performUpgrade(InputStream input, OutputStream output) throws Exception {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        String request = "GET " + PATH + " HTTP/1.1\r\nHost: " + HOST + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
                + "Origin: https://" + HOST + "\r\n\r\n";
        output.write(request.getBytes(StandardCharsets.US_ASCII));
        output.flush();

        String status = readHttpLine(input);
        if (status == null || !status.contains(" 101 ")) throw new IOException("WebSocket upgrade rejected: " + status);
        Map<String, String> headers = new HashMap<>();
        String line;
        while ((line = readHttpLine(input)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }
        String accept = headers.get("sec-websocket-accept");
        String expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        if (!expected.equals(accept)) throw new IOException("Invalid WebSocket handshake response");
    }

    private static String readHttpLine(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') break;
            if (value != '\r') bytes.write(value);
            if (bytes.size() > 4096) throw new IOException("HTTP header too long");
        }
        if (value == -1 && bytes.size() == 0) return null;
        return bytes.toString(StandardCharsets.US_ASCII);
    }

    private void readLoop(InputStream input, OutputStream output) throws IOException {
        while (running.get()) {
            int first = input.read();
            if (first < 0) throw new EOFException("Relay socket closed");
            int second = input.read();
            if (second < 0) throw new EOFException("Incomplete WebSocket frame");
            int opcode = first & 0x0F;
            boolean masked = (second & 0x80) != 0;
            long length = second & 0x7F;
            if (length == 126) length = ((input.read() & 0xff) << 8) | (input.read() & 0xff);
            else if (length == 127) throw new IOException("Oversized relay frame");
            if (length > MAX_FRAME) throw new IOException("Relay frame exceeds limit");
            byte[] mask = masked ? input.readNBytes(4) : null;
            if (masked && mask.length != 4) throw new EOFException("Incomplete mask");
            byte[] payload = input.readNBytes((int) length);
            if (payload.length != length) throw new EOFException("Incomplete WebSocket payload");
            if (masked) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];

            if (opcode == 8) {
                if (payload.length >= 2) {
                    int closeCode = ((payload[0] & 0xff) << 8) | (payload[1] & 0xff);
                    if (closeCode == 1008) clearToken();
                }
                sendFrame(output, 8, payload);
                return;
            }
            if (opcode == 9) { sendFrame(output, 10, payload); continue; }
            if (opcode == 10) continue;
            if (opcode == 1) handleMessage(new String(payload, StandardCharsets.UTF_8));
        }
    }

    private void handleMessage(String raw) {
        try {
            JsonObject message = JsonParser.parseString(raw).getAsJsonObject();
            String type = message.has("type") ? message.get("type").getAsString() : "";
            switch (type) {
                case "pair_pending" -> { status = "pair_pending"; M1BridgeClient.notifyUser(
                        "اتصال Cloudflare ينتظر الاقتران. افتح https://" + HOST + "/pair وأدخل رمز الاقتران الظاهر في Minecraft."); }
                case "paired" -> {
                    String newToken = message.get("token").getAsString();
                    if (newToken.length() < 40 || newToken.length() > 128) throw new IllegalArgumentException("Invalid relay token");
                    token = newToken;
                    status = "paired";
                    M1BridgeClient.rotatePairingCode();
                    saveToken(newToken);
                    M1BridgeClient.notifyUser("تم اقتران M1 Bridge مع Cloudflare بنجاح.");
                }
                case "ready" -> { status = "ready"; M1BridgeClient.notifyUser("اتصال Cloudflare جاهز."); }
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
                now - issuedAt > 10000 || expiresAt < now || expiresAt <= issuedAt ||
                expiresAt - issuedAt > 10000 || !remember(id)) return;
        if ("stop".equals(command.get("type").getAsString())) {
            ClientInputController.stop();
            return;
        }
        if (!"control".equals(command.get("type").getAsString()) || !M1BridgeClient.isWorldLoaded()) return;
        if (!command.has("keys") || !command.get("keys").isJsonArray()) return;
        Set<String> keys = new LinkedHashSet<>();
        command.getAsJsonArray("keys").forEach(value -> {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Invalid key");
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

    /** Publish a rotated one-time pairing code to the already-open relay socket. */
    public void refreshPairingCode() {
        OutputStream output = activeOutput;
        if (output == null || !running.get()) return;
        String code = pairingCode.get();
        if (code == null || !code.matches("[0-9]{8}")) return;
        try {
            String currentToken = token;
            if (currentToken != null && !currentToken.isBlank()) {
                sendText(output, "{\"type\":\"hello\",\"token\":\"" + currentToken + "\",\"pairingCode\":\"" + code + "\"}");
                status = "ready";
            } else {
                sendText(output, "{\"type\":\"hello\",\"pairingCode\":\"" + code + "\"}");
                status = "pair_pending";
            }
        } catch (IOException e) {
            M1BridgeClient.LOGGER.warn("Could not refresh Cloudflare pairing code: {}", e.getMessage());
            SSLSocket socket = activeSocket;
            if (socket != null) try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private void sendText(OutputStream output, String text) throws IOException {
        sendFrame(output, 1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendFrame(OutputStream output, int opcode, byte[] payload) throws IOException {
        if (payload.length > MAX_FRAME) throw new IOException("Frame too large");
        synchronized (output) {
            output.write(0x80 | opcode);
            if (payload.length < 126) output.write(0x80 | payload.length);
            else {
                output.write(0x80 | 126);
                output.write((payload.length >>> 8) & 0xff);
                output.write(payload.length & 0xff);
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            output.write(mask);
            for (int i = 0; i < payload.length; i++) output.write(payload[i] ^ mask[i & 3]);
            output.flush();
        }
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
        SSLSocket socket = activeSocket;
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
        ClientInputController.stop();
        worker.shutdownNow();
    }
}
