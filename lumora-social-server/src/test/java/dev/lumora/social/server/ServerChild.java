package dev.lumora.social.server;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.charset.StandardCharsets;

/**
 * The server in a process of its own ({@link ServerProcess}): the real {@link Main}, which also tells its memory and never
 * outlives the test, because it ends as soon as nobody holds its standard input.
 */
public final class ServerChild {
    private ServerChild() {
    }

    public static void main(String[] args) throws Exception {
        Thread t = new Thread(ServerChild::commands, "test-commands");
        t.setDaemon(true);
        t.start();
        Main.main(args);
    }

    private static void commands() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
            while (in.readLine() != null) {
                MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
                memory.gc();
                System.out.println(ServerProcess.MEMORY + memory.getHeapMemoryUsage().getUsed());
            }
        } catch (IOException e) {
            // the test is gone
        }
        Runtime.getRuntime().halt(1);
    }
}
