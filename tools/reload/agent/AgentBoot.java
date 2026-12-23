import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Source-mode builder for the dev-only HotSwap agent (B-owned).
 *
 * The host JDK may lack a javac executable but ships the jdk.compiler module, so the
 * agent is compiled here with javax.tools.ToolProvider and packaged as a javaagent
 * jar. Usage (Java 21 single-file source mode):
 *
 *   java tools/reload/agent/AgentBoot.java <output-jar>     # build the jar
 *   java tools/reload/agent/AgentBoot.java --check          # compile-only self check
 *
 * The produced jar carries Premain-Class/Can-Redefine-Classes manifest attributes and
 * is referenced only by ./dev and ./verify reload. Production images never include it.
 */
public final class AgentBoot {

    private static final String AGENT_FQCN = "darkforest.reload.DevReloadAgent";

    /** Compiled output: the temp classes root plus the produced class files. */
    private record Compiled(Path root, List<File> files) {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--check".equals(args[0])) {
            Compiled compiled = compile();
            if (compiled.files().isEmpty()) {
                System.err.println("[agent-boot] check failed: no class files produced");
                System.exit(1);
            }
            System.out.println("[agent-boot] check ok: compiled " + compiled.files().size()
                    + " class file(s) via ToolProvider (jdk.compiler)");
            return;
        }
        if (args.length != 1) {
            System.err.println("usage: java AgentBoot.java <output-jar> | --check");
            System.exit(2);
        }
        Path output = Path.of(args[0]);
        Compiled compiled = compile();
        if (compiled.files().isEmpty()) {
            System.err.println("[agent-boot] compilation produced no class files");
            System.exit(1);
        }
        if (output.toAbsolutePath().getParent() != null) {
            Files.createDirectories(output.toAbsolutePath().getParent());
        }
        try (JarOutputStream jar = new JarOutputStream(
                Files.newOutputStream(output), manifest())) {
            for (File classFile : compiled.files()) {
                String entry = compiled.root().relativize(classFile.toPath())
                        .toString().replace(File.separatorChar, '/');
                jar.putNextEntry(new ZipEntry(entry));
                Files.copy(classFile.toPath(), jar);
                jar.closeEntry();
            }
        }
        System.out.println("[agent-boot] wrote " + output.toAbsolutePath());
    }

    /** Compiles DevReloadAgent.java with ToolProvider; temp dir removed on exit. */
    private static Compiled compile() throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException(
                    "jdk.compiler not available: run with a JDK 21 that includes it");
        }
        Path source = findSource();
        Path classesDir = Files.createTempDirectory("df-reload-agent-classes");
        classesDir.toFile().deleteOnExit();
        try (StandardJavaFileManager fileManager =
                     compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(source.toFile());
            // No --release option: the agent is compiled for the JVM that runs it
            // (pinned JDK 21 on this machine; class-file version then always matches
            // the server child JVM). Output goes to the temp dir, never the cwd.
            List<String> options = List.of("-d", classesDir.toAbsolutePath().toString());
            JavaCompiler.CompilationTask task =
                    compiler.getTask(null, fileManager, null, options, List.of(), units);
            if (!task.call()) {
                throw new IllegalStateException("agent compilation failed");
            }
        }
        List<File> produced = new ArrayList<>();
        try (var stream = Files.walk(classesDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".class"))
                    .forEach(p -> produced.add(p.toFile()));
        }
        return new Compiled(classesDir, produced);
    }

    private static Path findSource() {
        for (String candidate : List.of(
                "tools/reload/agent/DevReloadAgent.java",
                "DevReloadAgent.java")) {
            Path p = Path.of(candidate);
            if (Files.isRegularFile(p)) return p;
        }
        throw new IllegalStateException("agent source DevReloadAgent.java not found");
    }

    private static Manifest manifest() {
        Manifest manifest = new Manifest();
        Attributes info = manifest.getMainAttributes();
        info.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        info.put(new Attributes.Name("Premain-Class"), AGENT_FQCN);
        info.put(new Attributes.Name("Can-Redefine-Classes"), "true");
        info.put(new Attributes.Name("Can-Retransform-Classes"), "true");
        info.put(new Attributes.Name("Implementation-Title"), "darkforest-dev-reload-agent");
        info.put(new Attributes.Name("Implementation-Vendor"),
                "darkforest (dev-only; never shipped in production images)");
        return manifest;
    }

    private AgentBoot() {}
}