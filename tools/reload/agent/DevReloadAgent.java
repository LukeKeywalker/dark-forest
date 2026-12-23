package darkforest.reload;

import java.io.IOException;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.net.ProtocolFamily;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Development-only HotSwap agent for ./dev and ./verify reload (B-owned; rewrite plan §2).
 *
 * NOT part of any production image: the agent jar is built in source mode by
 * tools/reload/agent/AgentBoot.java and attached to the dev server child JVM only.
 *
 * Privacy model (coordinator review): the control channel is a Unix domain socket at a
 * RUN-OWNED path (DF_AGENT_SOCKET, mode 600) — never a TCP debug port. Redefinition is
 * restricted to the class directories this run declared at startup
 * (DF_AGENT_ALLOWED_CLASSES, colon-separated absolute paths); anything outside them is
 * rejected without touching the JVM.
 *
 * Line protocol over the socket:
 *   PING                 -> PONG
 *   LOADED <fqcn>        -> LOADED yes|no
 *   REDEFINE <fqcn>      -> OK redefined <fqcn>
 *                          | ERR STRUCTURAL <detail>
 *                          | ERR NOT_LOADED <detail>
 *                          | ERR <detail>
 *   SHUTDOWN             -> SHUTDOWN bye
 *
 * REDEFINE searches only the allowed directories for <fqcn-with-slashes>.class and calls
 * Instrumentation.redefineClasses. Only method-body changes are legal; anything the JVM
 * rejects (new methods/fields, signature changes, initialization) is reported as
 * STRUCTURAL so the supervisor restarts the child JVM instead. Sockets owned by the
 * running server are never touched by a successful redefinition.
 */
public final class DevReloadAgent {

    private static volatile Instrumentation instrumentation;
    private static volatile List<Path> allowedDirs = List.of();

    private static final Pattern FQCN_CHARS = Pattern.compile("[A-Za-z0-9_.$]+");

    public static void premain(String args, Instrumentation inst) {
        instrumentation = inst;
        allowedDirs = parseAllowedDirs(System.getenv("DF_AGENT_ALLOWED_CLASSES"));
        String socketPath = System.getenv("DF_AGENT_SOCKET");
        if (socketPath == null || socketPath.isBlank()) {
            throw new IllegalStateException("DF_AGENT_SOCKET (run-owned Unix socket path) is required");
        }
        if (allowedDirs.isEmpty()) {
            throw new IllegalStateException(
                    "DF_AGENT_ALLOWED_CLASSES (colon-separated class directories) is required");
        }
        Thread control = new Thread(() -> controlLoop(Path.of(socketPath)), "df-reload-agent-control");
        control.setDaemon(true);
        control.start();
    }

    private static List<Path> parseAllowedDirs(String env) {
        if (env == null || env.isBlank()) return List.of();
        List<Path> dirs = new ArrayList<>();
        for (String part : env.split(java.io.File.pathSeparator)) {
            if (part.isBlank()) continue;
            Path p = Path.of(part).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) dirs.add(p);
        }
        return List.copyOf(dirs);
    }

    private static void controlLoop(Path socketFile) {
        try {
            Files.deleteIfExists(socketFile);
            ProtocolFamily family = StandardProtocolFamily.UNIX;
            try (ServerSocketChannel server = ServerSocketChannel.open(family)) {
                server.bind(UnixDomainSocketAddress.of(socketFile));
                // Private to this run: owner-only access, run-owned directory.
                try {
                    Files.setPosixFilePermissions(socketFile,
                            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                } catch (Exception ignored) {
                    // Non-POSIX filesystem: the run-owned temp path is still private.
                }
                while (true) {
                    SocketChannel channel = server.accept();
                    handle(channel);
                }
            }
        } catch (Exception e) {
            System.err.println("[df-reload-agent] control loop stopped: " + e);
        }
    }

    private static void handle(SocketChannel channel) {
        // Unix-domain SocketChannels do NOT support socket().getInputStream() /
        // getOutputStream() (UnsupportedOperationException) — read/write the channel
        // with NIO ByteBuffers and do line framing manually.
        try (SocketChannel ch = channel) {
            ByteBuffer buf = ByteBuffer.allocate(16384);
            StringBuilder pending = new StringBuilder();
            while (true) {
                buf.clear();
                int read = ch.read(buf);
                if (read == -1) break; // client closed the connection
                buf.flip();
                byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                pending.append(new String(bytes, StandardCharsets.UTF_8));
                int nl;
                while ((nl = pending.indexOf("\n")) >= 0) {
                    String line = pending.substring(0, nl).trim();
                    pending.delete(0, nl + 1);
                    String reply = execute(line);
                    writeLine(ch, reply + "\n");
                    if (reply.startsWith("SHUTDOWN")) return;
                }
            }
        } catch (Exception e) {
            // A broken control connection must never take the server down.
            System.err.println("[df-reload-agent] control connection error: " + e);
        }
    }

    private static void writeLine(SocketChannel ch, String text) throws IOException {
        ByteBuffer out = StandardCharsets.UTF_8.encode(text);
        while (out.hasRemaining()) {
            ch.write(out);
        }
    }

    private static String execute(String command) {
        if (command.isEmpty()) return "ERR empty";
        String[] parts = command.split(" ", 2);
        switch (parts[0]) {
            case "PING":
                return "PONG";
            case "LOADED":
                if (parts.length < 2) return "ERR usage";
                return "LOADED " + (isLoaded(parts[1].trim()) ? "yes" : "no");
            case "REDEFINE":
                if (parts.length < 2) return "ERR usage";
                return redefine(parts[1].trim());
            case "SHUTDOWN":
                return "SHUTDOWN bye";
            default:
                return "ERR unknown command: " + parts[0];
        }
    }

    private static boolean isLoaded(String fqcn) {
        Instrumentation inst = instrumentation;
        if (inst == null || !validFqcn(fqcn)) return false;
        for (Class<?> c : inst.getAllLoadedClasses()) {
            if (c.getName().equals(fqcn)) return true;
        }
        return false;
    }

    private static boolean validFqcn(String fqcn) {
        return fqcn != null && !fqcn.isBlank() && fqcn.length() <= 512
                && !fqcn.startsWith(".") && !fqcn.endsWith(".")
                && !fqcn.contains("..") && !fqcn.contains("/") && !fqcn.contains("\\\\")
                && FQCN_CHARS.matcher(fqcn).matches();
    }

    private static String redefine(String fqcn) {
        Instrumentation inst = instrumentation;
        if (inst == null) return "ERR agent not installed";
        if (!inst.isRedefineClassesSupported()) return "ERR STRUCTURAL redefine unsupported";
        if (!validFqcn(fqcn)) return "ERR bad class name: " + fqcn;
        if (!isLoaded(fqcn)) return "ERR NOT_LOADED " + fqcn + " is not currently loaded";

        Path classFile = findClassFile(fqcn);
        if (classFile == null) return "ERR missing class file for " + fqcn;
        try {
            byte[] bytes = Files.readAllBytes(classFile);
            Class<?> loaded = null;
            for (Class<?> c : inst.getAllLoadedClasses()) {
                if (c.getName().equals(fqcn)) { loaded = c; break; }
            }
            if (loaded == null) return "ERR NOT_LOADED " + fqcn;
            inst.redefineClasses(new ClassDefinition(loaded, bytes));
            return "OK redefined " + fqcn;
        } catch (UnsupportedOperationException | UnsatisfiedLinkError
                 | IllegalStateException e) {
            // New/removed methods, signature changes, or other structural edits: the
            // supervisor must restart the child JVM instead.
            return "ERR STRUCTURAL " + describe(e);
        } catch (ClassNotFoundException e) {
            return "ERR NOT_LOADED " + describe(e);
        } catch (Exception e) {
            return "ERR " + describe(e);
        }
    }

    /** Only the run-declared class directories are searched; nothing else is reachable. */
    private static Path findClassFile(String fqcn) {
        String relative = fqcn.replace('.', '/') + ".class";
        for (Path dir : allowedDirs) {
            Path candidate = dir.resolve(relative).normalize();
            // Defense in depth: the resolved path must stay inside the declared dir.
            if (candidate.startsWith(dir) && Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static String describe(Throwable e) {
        String msg = e.getMessage();
        String simple = e.getClass().getSimpleName();
        return msg == null ? simple : simple + ": " + msg;
    }

    private DevReloadAgent() {}
}