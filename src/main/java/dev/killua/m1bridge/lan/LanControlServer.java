package dev.killua.m1bridge.lan;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.killua.m1bridge.M1BridgeClient;
import dev.killua.m1bridge.control.ClientInputController;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Small HTTP control surface for trusted home Wi-Fi. It binds to one private
 * IPv4 address, never to all interfaces, and requires pairing plus a bearer token.
 */
public final class LanControlServer implements AutoCloseable {
    private static final int PORT = 8765;
    private static final int MAX_BODY = 8192;
    private static final long PAIR_WINDOW_MS = 60_000;
    private static final int MAX_PAIR_ATTEMPTS = 5;

    private final AtomicBoolean running = new AtomicBoolean();
    private final SecureRandom random = new SecureRandom();
    private volatile String pairingCode;
    private final String bindAddress;
    private volatile String bearerToken;
    private volatile long pairWindowStart;
    private volatile int pairAttempts;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    public LanControlServer() throws IOException {
        InetAddress address = findPrivateIpv4();
        bindAddress = address.getHostAddress();
        pairingCode = createPairingCode();
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(address, PORT), 4);
    }

    public synchronized void start() {
        if (!running.compareAndSet(false, true)) return;
        acceptThread = new Thread(this::acceptLoop, "M1-Bridge-LAN-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        M1BridgeClient.LOGGER.info("M1 Bridge control page is ready at http://{}:{}/ (pairing details are shown in Minecraft chat).",
                bindAddress, PORT);
    }

    public String getControlUrl() {
        return "http://" + bindAddress + ":" + PORT + "/";
    }

    public String getPairingCode() {
        return pairingCode;
    }

    /** Rotate the one-time code so a previously consumed code cannot be reused. */
    public synchronized String rotatePairingCode() {
        pairingCode = createPairingCode();
        return pairingCode;
    }

    private String createPairingCode() {
        return String.format(Locale.ROOT, "%08d", random.nextInt(100_000_000));
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket socket = serverSocket.accept();
                socket.setSoTimeout(15_000);
                Thread worker = new Thread(() -> handle(socket), "M1-Bridge-LAN-Client");
                worker.setDaemon(true);
                worker.start();
            } catch (SocketException e) {
                if (running.get()) M1BridgeClient.LOGGER.warn("LAN listener stopped unexpectedly", e);
            } catch (IOException e) {
                if (running.get()) M1BridgeClient.LOGGER.warn("LAN accept failed", e);
            }
        }
    }

    private void handle(Socket socket) {
        try (socket;
             BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
             BufferedOutputStream output = new BufferedOutputStream(socket.getOutputStream())) {
            Request request = readRequest(input);
            if (request == null) return;
            String expectedHost = bindAddress + ":" + PORT;
            if (!expectedHost.equalsIgnoreCase(request.headers.getOrDefault("host", ""))) {
                respond(output, 403, "text/plain; charset=utf-8", "Invalid Host");
                return;
            }
            String origin = request.headers.get("origin");
            if (origin != null && !("http://" + expectedHost).equalsIgnoreCase(origin)) {
                respond(output, 403, "text/plain; charset=utf-8", "Invalid Origin");
                return;
            }
            route(request, output);
        } catch (Exception e) {
            M1BridgeClient.LOGGER.debug("LAN request rejected: {}", e.toString());
        }
    }

    private void route(Request request, OutputStream output) throws IOException {
        if ("GET".equals(request.method) && "/".equals(request.path)) {
            String page = loadPage();
            respond(output, 200, "text/html; charset=utf-8", page);
            return;
        }
        if ("POST".equals(request.method) && "/api/pair".equals(request.path)) {
            if (!allowPairAttempt()) {
                respond(output, 429, "application/json; charset=utf-8", "{\"error\":\"Too many attempts; wait one minute.\"}");
                return;
            }
            String supplied = jsonString(request.body, "code");
            if (supplied == null || !constantTimeEquals(pairingCode, supplied)) {
                respond(output, 401, "application/json; charset=utf-8", "{\"error\":\"Incorrect pairing code.\"}");
                return;
            }
            // Consume the one-time code immediately after successful validation.
            rotatePairingCode();
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            bearerToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            respond(output, 200, "application/json; charset=utf-8",
                    "{\"token\":\"" + bearerToken + "\"}");
            return;
        }
        if ("POST".equals(request.method) && "/api/revoke".equals(request.path)) {
            if (!authorized(request)) {
                respond(output, 401, "application/json; charset=utf-8", "{\"error\":\"Unauthorized.\"}");
                return;
            }
            bearerToken = null;
            respond(output, 200, "application/json; charset=utf-8", "{\"revoked\":true}");
            return;
        }
        if ("GET".equals(request.method) && "/api/status".equals(request.path)) {
            if (!authorized(request)) {
                respond(output, 401, "application/json; charset=utf-8", "{\"error\":\"Pair this device first.\"}");
                return;
            }
            respond(output, 200, "application/json; charset=utf-8",
                    "{\"connected\":" + M1BridgeClient.isM1Connected() + "}");
            return;
        }

        if ("POST".equals(request.method) && "/api/stop".equals(request.path)) {
            if (!authorized(request)) {
                respond(output, 401, "application/json; charset=utf-8", "{\"error\":\"Unauthorized.\"}");
                return;
            }
            ClientInputController.stop();
            respond(output, 200, "application/json; charset=utf-8", "{\"stopQueued\":true}");
            return;
        }
        if ("POST".equals(request.method) && "/api/control".equals(request.path)) {
            if (!authorized(request)) {
                respond(output, 401, "application/json; charset=utf-8", "{\"error\":\"Unauthorized.\"}");
                return;
            }
            try {
                JsonObject body = JsonParser.parseString(request.body).getAsJsonObject();
                var keyJson = body.getAsJsonArray("keys");
                Set<String> keys = new HashSet<>();
                if (keyJson == null || keyJson.size() > 7) throw new IllegalArgumentException();
                for (var element : keyJson) {
                    if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()
                            || !keys.add(element.getAsString())) throw new IllegalArgumentException();
                }
                int ticks = body.has("durationTicks") ? body.get("durationTicks").getAsInt() : 1;
                float yaw = body.has("yawDelta") ? body.get("yawDelta").getAsFloat() : 0.0f;
                float pitch = body.has("pitchDelta") ? body.get("pitchDelta").getAsFloat() : 0.0f;
                if (!M1BridgeClient.isWorldLoaded()) {
                    respond(output, 503, "application/json; charset=utf-8", "{\"error\":\"Minecraft world is not loaded.\"}");
                    return;
                }
                if (!ClientInputController.submit(keys, ticks, yaw, pitch)) {
                    respond(output, 400, "application/json; charset=utf-8",
                            "{\"error\":\"Invalid frame: allowed keys only, 1-20 ticks, look delta +/-45 degrees.\"}");
                    return;
                }
                respond(output, 200, "application/json; charset=utf-8",
                        "{\"accepted\":true,\"durationTicks\":" + ticks + "}");
            } catch (RuntimeException e) {
                respond(output, 400, "application/json; charset=utf-8", "{\"error\":\"Malformed control frame.\"}");
            }
            return;
        }
        if ("POST".equals(request.method) && "/api/command".equals(request.path)) {
            if (!authorized(request)) {
                respond(output, 401, "application/json; charset=utf-8", "{\"error\":\"Unauthorized.\"}");
                return;
            }
            String command = jsonString(request.body, "command");
            if (command == null || command.isBlank() || command.length() > 256
                    || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) {
                respond(output, 400, "application/json; charset=utf-8", "{\"error\":\"Invalid command.\"}");
                return;
            }
            try {
                var result = M1BridgeClient.executeM1Command(command);
                StringBuilder json = new StringBuilder("{\"lines\":[");
                for (int i = 0; i < result.size(); i++) {
                    if (i > 0) json.append(',');
                    json.append(new com.google.gson.Gson().toJson(result.get(i)));
                }
                json.append("]}");
                respond(output, 200, "application/json; charset=utf-8", json.toString());
            } catch (IOException e) {
                respond(output, 503, "application/json; charset=utf-8",
                        "{\"error\":\"" + jsonEscape(e.getMessage()) + "\"}");
            }
            return;
        }
        respond(output, 404, "text/plain; charset=utf-8", "Not found");
    }

    private synchronized boolean allowPairAttempt() {
        long now = System.currentTimeMillis();
        if (now - pairWindowStart >= PAIR_WINDOW_MS) {
            pairWindowStart = now;
            pairAttempts = 0;
        }
        return ++pairAttempts <= MAX_PAIR_ATTEMPTS;
    }

    private boolean authorized(Request request) {
        String expected = bearerToken;
        if (expected == null) return false;
        String header = request.headers.getOrDefault("authorization", "");
        return header.startsWith("Bearer ") && constantTimeEquals(expected, header.substring(7));
    }

    private static Request readRequest(InputStream input) throws IOException {
        String requestLine = readLine(input, 2048);
        if (requestLine == null || requestLine.isBlank()) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length != 3 || !parts[2].startsWith("HTTP/1.")) throw new IOException("Bad request line");
        Map<String, String> headers = new HashMap<>();
        int total = 0;
        while (true) {
            String line = readLine(input, 4096);
            if (line == null) throw new EOFException("Incomplete headers");
            total += line.length();
            if (total > 12_000) throw new IOException("Headers too large");
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon <= 0) throw new IOException("Bad header");
            headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    line.substring(colon + 1).trim());
        }
        if (headers.containsKey("transfer-encoding")) throw new IOException("Chunked requests are not supported");
        int length = 0;
        try { length = Integer.parseInt(headers.getOrDefault("content-length", "0")); }
        catch (NumberFormatException e) { throw new IOException("Bad content length"); }
        if (length < 0 || length > MAX_BODY) throw new IOException("Body too large");
        byte[] body = input.readNBytes(length);
        if (body.length != length) throw new EOFException("Incomplete body");
        String target = parts[1];
        if (target.contains("?") || target.contains("#")) target = target.split("[?#]", 2)[0];
        return new Request(parts[0], target, headers, new String(body, StandardCharsets.UTF_8));
    }

    private static String readLine(InputStream input, int max) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int b;
        while ((b = input.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') bytes.write(b);
            if (bytes.size() > max) throw new IOException("HTTP line too long");
        }
        if (b == -1 && bytes.size() == 0) return null;
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static String loadPage() throws IOException {
        try (InputStream in = LanControlServer.class.getResourceAsStream("/web/index.html")) {
            if (in == null) throw new FileNotFoundException("Missing /web/index.html");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String jsonString(String json, String key) {
        try {
            var value = JsonParser.parseString(json).getAsJsonObject().get(key);
            return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                    ? value.getAsString() : null;
        } catch (RuntimeException e) { return null; }
    }

    private static String jsonEscape(String value) {
        String quoted = new com.google.gson.Gson().toJson(value == null ? "Request failed" : value);
        return quoted.substring(1, quoted.length() - 1);
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static InetAddress findPrivateIpv4() throws SocketException, IOException {
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            if (!network.isUp() || network.isLoopback()) continue;
            Enumeration<InetAddress> addresses = network.getInetAddresses();
            while (addresses.hasMoreElements()) {
                InetAddress address = addresses.nextElement();
                if (address instanceof Inet4Address && !address.isLoopbackAddress()
                        && !address.isLinkLocalAddress() && (address.isSiteLocalAddress())) return address;
            }
        }
        throw new IOException("No private Wi-Fi IPv4 address found. Connect the phone and iPad to the same Wi-Fi.");
    }

    private static void respond(OutputStream out, int status, String contentType, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        String reason = switch (status) {
            case 200 -> "OK"; case 400 -> "Bad Request"; case 401 -> "Unauthorized";
            case 403 -> "Forbidden"; case 404 -> "Not Found"; case 429 -> "Too Many Requests";
            case 503 -> "Service Unavailable"; default -> "Error";
        };
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }

    @Override public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) { }
            return;
        }
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) { }
        bearerToken = null;
    }

    private record Request(String method, String path, Map<String, String> headers, String body) {}
}
