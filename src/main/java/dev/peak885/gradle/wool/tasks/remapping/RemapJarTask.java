package dev.peak885.gradle.wool.tasks.remapping;

import net.fabricmc.accesswidener.AccessWidenerReader;
import net.fabricmc.accesswidener.AccessWidenerRemapper;
import net.fabricmc.accesswidener.AccessWidenerWriter;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.tinylog.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;

public abstract class RemapJarTask extends DefaultTask {

    @InputFile
    public abstract RegularFileProperty getInputJar();

    @InputFile
    public abstract RegularFileProperty getMappingsJar();

    @InputFile
    @Optional
    public abstract RegularFileProperty getMappedMinecraftJar();

    @Classpath
    public abstract ConfigurableFileCollection getClasspathEntries();

    @Input
    @Optional
    public abstract Property<String> getSourceNamespace();

    @Input
    @Optional
    public abstract Property<String> getTargetNamespace();

    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    @TaskAction
    public void remap() {
        Path inputPath = getInputJar().get().getAsFile().toPath();
        Path outputPath = getOutputJar().get().getAsFile().toPath();
        Path mappingsPath = getMappingsJar().get().getAsFile().toPath();

        String sourceNs = getSourceNamespace().getOrElse(MappingLoader.NAMED);
        String targetNs = getTargetNamespace().getOrElse(MappingLoader.INTERMEDIARY);

        if (!Files.isRegularFile(inputPath)) {
            throw new GradleException("Input mod JAR does not exist: " + inputPath);
        }

        try {
            if (outputPath.getParent() != null) {
                Files.createDirectories(outputPath.getParent());
            }
        } catch (IOException e) {
            throw new GradleException("Failed creating output directory for " + outputPath, e);
        }

        MappingLoader.MappingTables tables;
        try {
            tables = new MappingLoader().loadMappingTables(
                    mappingsPath,
                    sourceNs,
                    targetNs
            );
        } catch (IOException e) {
            throw new GradleException(
                    "Failed loading mappings (" + sourceNs + " -> " + targetNs + ") from " + mappingsPath,
                    e
            );
        }

        Map<String, Set<String>> classParents = new HashMap<>();

        if (getMappedMinecraftJar().isPresent()) {
            Path mappedMc = getMappedMinecraftJar().get().getAsFile().toPath();
            indexHierarchyFromJar(mappedMc, classParents);
        }

        for (File cpEntry : getClasspathEntries().getFiles()) {
            if (cpEntry != null && cpEntry.isFile() && cpEntry.getName().endsWith(".jar")) {
                indexHierarchyFromJar(cpEntry.toPath(), classParents);
            }
        }

        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (JarInputStream jis = new JarInputStream(Files.newInputStream(inputPath))) {
            JarEntry entry;
            while ((entry = jis.getNextJarEntry()) != null) {
                if (entry.isDirectory()) {
                    jis.closeEntry();
                    continue;
                }
                String entryName = normalizeEntryPath(entry.getName());
                if (isSignatureFile(entryName)) {
                    jis.closeEntry();
                    continue;
                }
                byte[] bytes = readAllBytes(jis);
                entries.put(entryName, bytes);

                if (entryName.endsWith(".class")) {
                    ClassReader reader = new ClassReader(bytes);
                    Set<String> supers = classParents.computeIfAbsent(reader.getClassName(), k -> new HashSet<>());
                    if (reader.getSuperName() != null) {
                        supers.add(reader.getSuperName());
                    }
                    if (reader.getInterfaces() != null) {
                        Collections.addAll(supers, reader.getInterfaces());
                    }
                }
                jis.closeEntry();
            }
        } catch (IOException e) {
            throw new GradleException("Failed reading input mod JAR: " + inputPath, e);
        }

        Remapper remapper = new JarMemberRemapper(tables, classParents);

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outputPath))) {
            for (Map.Entry<String, byte[]> item : entries.entrySet()) {
                String entryName = item.getKey();
                byte[] bytes = item.getValue();

                if (entryName.endsWith(".class")) {
                    ClassReader reader = new ClassReader(bytes);
                    ClassWriter writer = new ClassWriter(reader, 0);
                    reader.accept(new ClassRemapper(writer, remapper), ClassReader.EXPAND_FRAMES);

                    String classInternalName = entryName.substring(0, entryName.length() - ".class".length());
                    String mappedInternalName = tables.mapClass(classInternalName);
                    String outEntryName = (mappedInternalName != null ? mappedInternalName : classInternalName) + ".class";

                    jos.putNextEntry(new JarEntry(outEntryName));
                    jos.write(writer.toByteArray());
                    jos.closeEntry();
                } else {
                    if (entryName.endsWith(".accesswidener")) {
                        bytes = remapAccessWidener(entryName, bytes, remapper);
                    }
                    jos.putNextEntry(new JarEntry(entryName));
                    jos.write(bytes);
                    jos.closeEntry();
                }
            }
        } catch (IOException e) {
            throw new GradleException("Failed writing remapped mod JAR: " + outputPath, e);
        }

        Logger.info("Remapped mod JAR ({} -> {}): {} -> {}", sourceNs, targetNs, inputPath.getFileName(), outputPath);
    }

    private static byte[] remapAccessWidener(String entryName, byte[] content, Remapper remapper)
            throws IOException {
        AccessWidenerWriter writer = new AccessWidenerWriter();
        AccessWidenerRemapper awRemapper = new AccessWidenerRemapper(
                writer,
                remapper,
                MappingLoader.NAMED,
                MappingLoader.INTERMEDIARY
        );
        AccessWidenerReader reader = new AccessWidenerReader(awRemapper);

        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(content), StandardCharsets.UTF_8))) {
            reader.read(br);
        }

        Logger.info("Remapped access widener {} to intermediary", entryName);
        return writer.writeString().getBytes(StandardCharsets.UTF_8);
    }

    private static void indexHierarchyFromJar(Path jarPath, Map<String, Set<String>> classParents) {
        if (jarPath == null || !Files.isRegularFile(jarPath)) {
            return;
        }
        try (JarInputStream jis = new JarInputStream(Files.newInputStream(jarPath))) {
            JarEntry entry;
            while ((entry = jis.getNextJarEntry()) != null) {
                if (!entry.isDirectory() && entry.getName().endsWith(".class")) {
                    byte[] bytes = readAllBytes(jis);
                    ClassReader reader = new ClassReader(bytes);
                    Set<String> supers = classParents.computeIfAbsent(reader.getClassName(), k -> new HashSet<>());
                    if (reader.getSuperName() != null) {
                        supers.add(reader.getSuperName());
                    }
                    if (reader.getInterfaces() != null) {
                        Collections.addAll(supers, reader.getInterfaces());
                    }
                }
                jis.closeEntry();
            }
        } catch (IOException e) {
            Logger.warn(e, "Failed indexing hierarchy from {}", jarPath);
        }
    }

    private static boolean isSignatureFile(String entryName) {
        if (!entryName.startsWith("META-INF/")) {
            return false;
        }
        String upper = entryName.toUpperCase(Locale.ROOT);
        return upper.endsWith(".SF")
                || upper.endsWith(".RSA")
                || upper.endsWith(".DSA")
                || upper.endsWith(".EC")
                || upper.startsWith("META-INF/SIG-");
    }

    private static String normalizeEntryPath(String path) {
        String p = path.replace('\\', '/');
        return p.startsWith("/") ? p.substring(1) : p;
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String findMethodInHierarchy(
            Map<String, String> methodsMap,
            Map<String, Set<String>> parents,
            String owner,
            String name,
            String descriptor,
            Set<String> visited
    ) {
        if (owner == null || !visited.add(owner)) {
            return null;
        }
        String exact = methodsMap.get(owner + "." + name + descriptor);
        if (exact != null) {
            return exact;
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String mapped = findMethodInHierarchy(methodsMap, parents, parent, name, descriptor, visited);
            if (mapped != null) {
                return mapped;
            }
        }
        return null;
    }

    private static String findFieldInHierarchy(
            Map<String, String> fieldsMap,
            Map<String, Set<String>> parents,
            String owner,
            String name,
            String descriptor,
            Set<String> visited
    ) {
        if (owner == null || !visited.add(owner)) {
            return null;
        }
        String exact = fieldsMap.get(owner + "." + name + ":" + descriptor);
        if (exact != null) {
            return exact;
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String mapped = findFieldInHierarchy(fieldsMap, parents, parent, name, descriptor, visited);
            if (mapped != null) {
                return mapped;
            }
        }
        return null;
    }

    private static final class JarMemberRemapper extends Remapper {

        private final MappingLoader.MappingTables tables;
        private final Map<String, Set<String>> parents;

        private JarMemberRemapper(
                MappingLoader.MappingTables tables,
                Map<String, Set<String>> parents
        ) {
            this.tables = tables;
            this.parents = parents;
        }

        @Override
        public String map(String internalName) {
            String mapped = tables.mapClass(internalName);
            return mapped != null ? mapped : internalName;
        }

        @Override
        public String mapMethodName(String owner, String name, String descriptor) {
            if ("<init>".equals(name) || "<clinit>".equals(name)) {
                return name;
            }
            String mapped = findMethodInHierarchy(tables.getMethods(), parents, owner, name, descriptor, new HashSet<>());
            return mapped != null ? mapped : name;
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            String mapped = findFieldInHierarchy(tables.getFields(), parents, owner, name, descriptor, new HashSet<>());
            return mapped != null ? mapped : name;
        }
    }
}