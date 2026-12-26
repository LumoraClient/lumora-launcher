package dev.lumora.social.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The server as in production (own process, PostgreSQL, behind a proxy), only without the check at Mojang. */
final class ServerProcess implements AutoCloseable {
    static final String MEMORY = "test-memory ";
    private static final Pattern LISTENING = Pattern.compile("Social server listening on 127\\.0\\.0\\.1:(\\d+)");
    /** What the server only writes when something is wrong with it. */
    private static final Pattern TROUBLE = Pattern.compile("Request .* failed|Saving failed|saving failed|refused a row|Exception|Error");

    private final Process process;
    private final Thread reader;
    private final CompletableFuture<Integer> port = new CompletableFuture<>();
    private final BlockingQueue<Long> memory = new LinkedBlockingQueue<>();
    private final Deque<String> lastLines = new ArrayDeque<>();
    final Queue<String> trouble = new ConcurrentLinkedQueue<>();

    /** @param dir an empty folder of the test; @param database the JDBC address, given only through the environment */
    ServerProcess(Path dir, String database, String... javaOptions) throws IOException {
        Files.createDirectories(dir);
        // the class path is too long for a command line on Windows
        Path options = dir.resolve("java-options");
        Files.writeString(options, "-cp \"" + System.getProperty("java.class.path").replace('\\', '/') + "\"\n");
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(javaOptions));
        command.add("@" + options);
        command.add(ServerChild.class.getName());
        command.addAll(List.of("--bind", "127.0.0.1", "--port", "0", "--dev-auth", "--behind-proxy", "--data", dir.toString()));
        ProcessBuilder b = new ProcessBuilder(command).redirectErrorStream(true);
        b.environment().putAll(Map.of("LUMORA_DB_URL", database, "LUMORA_DB_USER", TestPostgres.USER, "LUMORA_DB_PASSWORD", "test"));
        process = b.start();
        reader = new Thread(this::read, "server-output");
        reader.setDaemon(true);
        reader.start();
    }

    private void read() {
        try (BufferedReader r = process.inputReader(StandardCharsets.UTF_8)) {
            for (String line = r.readLine(); line != null; line = r.readLine()) {
                if (line.startsWith(MEMORY)) {
                    memory.add(Long.parseLong(line.substring(MEMORY.length()).strip()));
                    continue;
                }
                synchronized (lastLines) {
                    lastLines.addLast(line);
                    if (lastLines.size() > 40) {
                        lastLines.removeFirst();
                    }
                }
                Matcher m = LISTENING.matcher(line);
                if (m.find()) {
                    port.complete(Integer.parseInt(m.group(1)));
                } else if (TROUBLE.matcher(line).find()) {
                    trouble.add(line);
                }
            }
        } catch (IOException e) {
            // the process was ended
        }
        port.completeExceptionally(new IOException("the server ended"));
    }

    /** Waits until the server takes connections. */
    int port() throws IOException, InterruptedException {
        try {
            return port.get(60, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("the server did not start:\n" + output(), e);
        }
    }

    String output() {
        synchronized (lastLines) {
            return String.join("\n", lastLines);
        }
    }

    /** Bytes in use on the heap after a collection. */
    long memory() throws IOException, InterruptedException {
        process.getOutputStream().write('\n');
        process.getOutputStream().flush();
        Long used = memory.poll(30, TimeUnit.SECONDS);
        if (used == null) {
            throw new IOException("the server does not tell its memory:\n" + output());
        }
        return used;
    }

    /** Ends the process at once, without a chance to save anything. */
    void kill() throws InterruptedException {
        process.destroyForcibly();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            throw new AssertionError("the server process does not end");
        }
        reader.join(10_000);
    }

    @Override
    public void close() {
        try {
            kill();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
