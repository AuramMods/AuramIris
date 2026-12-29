import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import xyz.wagyourtail.jvmdg.cli.Main;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Build-only bridge between the reobfuscated Forge jar and JVMDowngrader. */
public final class Java17Mod {
    private static final String EXECUTORS = "art/arcane/iris/auram/internal/ForgeExecutors";
    private static final String STUBS = "art/arcane/iris/auram/internal/compat";

    // JVMDG 2.0.1 has no stubs for these two factories. Restrict the substitutions to
    // this adapter, so Iris targets with virtual threads retain their full concurrency.
    private static final Map<String, Factory> FACTORIES = Map.of(
            "art/arcane/iris/world/history/GenerationPackRepository.class",
            new Factory("newVirtualThreadPerTaskExecutor", "()Ljava/util/concurrent/ExecutorService;", "packFlushes"),
            "art/arcane/volmlib/util/editor/relay/EditorRelayClient.class",
            new Factory("newThreadPerTaskExecutor",
                    "(Ljava/util/concurrent/ThreadFactory;)Ljava/util/concurrent/ExecutorService;", "bounded"));

    public static void main(String[] args) throws Throwable {
        Path source = Path.of(args[0]);
        Path target = Path.of(args[1]);
        // The shader writes a downlevelled API next to its input. Leave Gradle's cache untouched.
        Files.copy(Path.of(args[2]), Path.of("api.jar"), StandardCopyOption.REPLACE_EXISTING);
        rewrite(source, Path.of("prepared.jar"), FACTORIES);
        Main.main(new String[]{"-c", "61", "-a", "api.jar", "--disable-inlining",
                "downgrade", "-cp", Files.readString(Path.of(args[3])), "-t", "prepared.jar", "-",
                "shade", "-d", "api.jar", "-p", STUBS, "-t", "-", "shaded.jar"});
        // The downgrader's parallel zip writer varies timestamps and entry order.
        rewrite(Path.of("shaded.jar"), Path.of("release.jar"), Map.of());
        Files.createDirectories(target.getParent());
        Files.move(Path.of("release.jar"), target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void rewrite(Path input, Path output, Map<String, Factory> factories) throws IOException {
        try (ZipFile source = new ZipFile(input.toFile());
             ZipOutputStream dest = new ZipOutputStream(Files.newOutputStream(output))) {
            // Streaming jar readers look for the manifest before any other file.
            var entries = source.stream().sorted(Comparator.comparing(
                    (ZipEntry entry) -> !entry.getName().equals(JarFile.MANIFEST_NAME))
                    .thenComparing(ZipEntry::getName)).toList();
            for (ZipEntry entry : entries) {
                String name = entry.getName();
                ZipEntry copy = new ZipEntry(name);
                copy.setTimeLocal(LocalDateTime.of(1980, 2, 1, 0, 0));
                dest.putNextEntry(copy);
                try (var stream = source.getInputStream(entry)) {
                    Factory factory = factories.get(name);
                    if (factory != null) {
                        dest.write(factory.replace(stream.readAllBytes()));
                    } else if (name.equals("iris-language-guides/index.properties")) {
                        // Properties.store adds a build-time comment to this generated index.
                        String index = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                        dest.write(index.replaceFirst("^#.*\\R", "").getBytes(StandardCharsets.UTF_8));
                    } else {
                        stream.transferTo(dest);
                    }
                }
                dest.closeEntry();
            }
        }
    }

    private record Factory(String name, String descriptor, String replacement) {
        byte[] replace(byte[] bytes) {
            ClassNode node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            for (var method : node.methods) {
                for (var instruction : method.instructions) {
                    if (instruction instanceof MethodInsnNode call && call.owner.equals("java/util/concurrent/Executors")
                            && call.name.equals(name) && call.desc.equals(descriptor)) {
                        call.owner = EXECUTORS;
                        call.name = replacement;
                    }
                }
            }
            ClassWriter writer = new ClassWriter(0);
            node.accept(writer);
            return writer.toByteArray();
        }
    }
}
