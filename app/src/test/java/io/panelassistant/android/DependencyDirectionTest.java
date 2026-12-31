package io.panelassistant.android;

import io.panelassistant.android.control.ControlApplyOutcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import static org.junit.Assert.*;

/** Keep lower layers independent of callers while the app still compiles as a single module. */
public class DependencyDirectionTest {
    private static final String ROOT = "io/panelassistant/android/";
    private static final List<String> LAYERS =
            List.of("foundation", "infrastructure", "devices", "features", "app");

    private static List<String> rules(String name) throws IOException {
        try (var stream = DependencyDirectionTest.class.getResourceAsStream("/architecture/" + name)) {
            assertNotNull(name, stream);
            return new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).lines()
                    .filter(line -> !line.isBlank() && !line.startsWith("#")).toList();
        }
    }

    // Source-text reason: the compiled SourceFile attribute has no directory. Read paths only.
    private static Map<String, Integer> layers() throws IOException {
        Map<String, String> legacy = new HashMap<>();
        for (String rule : rules("layers.txt")) {
            String[] fields = rule.split(" ");
            assertTrue(rule, LAYERS.contains(fields[0]));
            assertNull(rule, legacy.put(fields[1], fields[0]));
        }
        Map<String, Integer> layers = new HashMap<>();
        Path root = Path.of("src/main/kotlin");
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".kt")).toList()) {
                String path = root.relativize(file).toString().replace('\\', '/');
                int prefix = path.indexOf(ROOT);
                assertTrue(path, prefix >= 0);
                String name = path.substring(prefix + ROOT.length());
                String pkg = name.substring(0, name.lastIndexOf('/') + 1);
                String layer = prefix == 0 ? legacy.getOrDefault(name, legacy.getOrDefault(pkg, "app"))
                        : path.substring(0, prefix - 1);
                assertTrue(path, LAYERS.contains(layer));
                assertNull(name, layers.put(name, LAYERS.indexOf(layer)));
            }
        }
        return layers;
    }

    @Test public void lowerLayersDoNotGainDependenciesOnTheirCallers() throws Exception {
        var layers = layers();
        Map<String, String> sources = new HashMap<>();
        Map<String, Set<String>> references = new HashMap<>();
        var location = ControlApplyOutcome.class.getProtectionDomain().getCodeSource().getLocation();
        try (var jar = new JarFile(Path.of(location.toURI()).toFile())) {
            for (var entry : jar.stream().filter(e -> e.getName().startsWith(ROOT)
                    && e.getName().endsWith(".class")).toList()) {
                try (var stream = jar.getInputStream(entry)) {
                    ClassReader reader = new ClassReader(stream);
                    String owner = reader.getClassName();
                    Set<String> used = new HashSet<>();
                    references.put(owner, used);
                    // Let ASM visit descriptors, method bodies and annotations, including same-package
                    // calls. Strings, reflection and constants inlined by the compiler are not edges.
                    reader.accept(new ClassRemapper(new ClassWriter(0), new Remapper(Opcodes.ASM9) {
                        @Override public String map(String type) {
                            if (type.startsWith(ROOT)) used.add(type);
                            return type;
                        }
                    }) {
                        @Override public void visitSource(String file, String debug) {
                            String path = owner.substring(ROOT.length(), owner.lastIndexOf('/') + 1) + file;
                            if (layers.containsKey(path)) sources.put(owner, path);
                        }
                    }, ClassReader.SKIP_FRAMES);
                }
            }
        }

        // Inlined lambda classes can name a file in another package. Use the enclosing class.
        for (String name : references.keySet()) {
            int nested = name.indexOf('$');
            if (nested >= 0) sources.putIfAbsent(name, sources.get(name.substring(0, nested)));
        }
        Set<String> missing = new TreeSet<>(layers.keySet());
        missing.removeAll(sources.values());
        assertTrue("Missing compiled sources (check package and source path): " + missing, missing.isEmpty());

        Set<String> actual = new TreeSet<>();
        references.forEach((owner, used) -> {
            String from = sources.get(owner);
            if (from == null) return;
            for (String type : used) {
                String to = sources.get(type);
                if (to != null && layers.get(from) < layers.get(to)) actual.add(from + " -> " + to);
            }
        });
        Set<String> known = new TreeSet<>(rules("existing-links.txt"));
        Set<String> added = new TreeSet<>(actual);
        added.removeAll(known);
        known.removeAll(actual);
        assertTrue("New dependencies on higher layers:\n" + String.join("\n", added), added.isEmpty());
        assertTrue("Remove resolved links from existing-links.txt:\n" + String.join("\n", known), known.isEmpty());
    }
}
