package dev.killua.m1bridge.protocol;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Single-client M1 text-protocol connection with serialized requests. */
public final class M1Protocol implements AutoCloseable {
    public static final String HOST = "127.0.0.1";
    public static final int PORT = 26000;
    public static final String END = "<<END";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(12);
    private static final int MAX_FRAME_LINES = 512;

    private final Consumer<String> eventSink;
    private final BlockingQueue<PendingReply> replies = new ArrayBlockingQueue<>(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private Socket socket;
    private BufferedReader reader;
    private BufferedWriter writer;
    private Thread readerThread;

    public M1Protocol(Consumer<String> eventSink) {
        this.eventSink = Objects.requireNonNull(eventSink, "eventSink");
    }

    /** Discards M1's greeting, enables RAW mode, then starts the event/reply reader. */
    public synchronized void connect() throws IOException {
        if (socket != null) throw new IllegalStateException("Already connected");

        socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getByName(HOST), PORT),
                Math.toIntExact(CONNECT_TIMEOUT.toMillis()));
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.setSoTimeout(5_000); // Bound the greeting and RAW ON handshake reads.

        reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));

        readFrame(reader); // Initial greeting is intentionally discarded.
        writer.write("RAW ON");
        writer.newLine();
        writer.flush();
        readFrame(reader); // RAW ON acknowledgement.
        socket.setSoTimeout(0); // The dedicated reader owns subsequent blocking reads.

        readerThread = new Thread(this::readLoop, "M1-Bridge-M1-Reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    /** Sends one command and waits for its END-framed reply. */
    public synchronized List<String> sendCommand(String command) throws IOException {
        Objects.requireNonNull(command, "command");
        if (command.isBlank() || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0)
            throw new IllegalArgumentException("Command must be one non-empty line");
        if (!isConnected()) throw new IOException("M1 connection is not available");

        PendingReply pending = new PendingReply();
        if (!replies.offer(pending)) throw new IOException("Another M1 command is already pending");

        try {
            writer.write(command);
            writer.newLine();
            writer.flush();
            return List.copyOf(pending.future.get(COMMAND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException e) {
            replies.remove(pending);
            // A late sentinel could otherwise be mistaken for the next command's reply.
            close();
            throw new IOException("Timed out waiting for M1 response; connection was closed to prevent reply desynchronization", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            replies.remove(pending);
            throw new IOException("Interrupted while waiting for M1", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("M1 reader failed", e.getCause());
        } finally {
            replies.remove(pending);
        }
    }

    private void readLoop() {
        List<String> frame = new ArrayList<>();
        try {
            String line;
            while (!closed.get() && (line = reader.readLine()) != null) {
                if (END.equals(line.trim())) {
                    PendingReply pending = replies.peek();
                    if (pending != null) pending.future.complete(List.copyOf(frame));
                    frame.clear();
                } else if (isEvent(line)) {
                    eventSink.accept(line);
                } else if (frame.size() < MAX_FRAME_LINES) {
                    frame.add(line);
                } else {
                    throw new IOException("M1 response exceeded the frame line limit");
                }
            }
            if (!closed.get()) {
                failPending(new IOException("M1 closed the connection"));
                close();
            }
        } catch (IOException | RuntimeException e) {
            if (!closed.get()) {
                failPending(e);
                close();
            }
        }
    }

    private static boolean isEvent(String line) {
        return line.startsWith("[alert]") || line.startsWith("[agent]")
                || line.startsWith("[auto-upgrade]") || line.startsWith("[chat]");
    }

    private static List<String> readFrame(BufferedReader input) throws IOException {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = input.readLine()) != null) {
            if (END.equals(line.trim())) return lines;
            if (lines.size() >= MAX_FRAME_LINES)
                throw new IOException("M1 handshake frame exceeded the line limit");
            lines.add(line);
        }
        throw new IOException("M1 closed the socket before completing a frame");
    }

    private void failPending(Throwable cause) {
        PendingReply pending = replies.peek();
        if (pending != null) pending.future.completeExceptionally(cause);
    }

    public boolean isConnected() {
        return socket != null && socket.isConnected() && !socket.isClosed() && !closed.get();
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        failPending(new IOException("M1 connection closed"));
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        if (readerThread != null) readerThread.interrupt();
    }

    private static final class PendingReply {
        private final CompletableFuture<List<String>> future = new CompletableFuture<>();
    }
}
