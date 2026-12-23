package dev.peak885.gradle.wool.tasks.remapping;

import blue.endless.jankson.Jankson;
import blue.endless.jankson.JsonArray;
import blue.endless.jankson.JsonElement;
import blue.endless.jankson.JsonObject;
import blue.endless.jankson.JsonPrimitive;
import blue.endless.jankson.api.SyntaxError;
import net.fabricmc.accesswidener.AccessWidenerReader;
import net.fabricmc.accesswidener.AccessWidenerRemapper;
import net.fabricmc.accesswidener.AccessWidenerWriter;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.tinylog.Logger;

import javax.inject.Inject;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public abstract class RemapModsTask extends DefaultTask {

    private static final String TARGET_RUNTIME_NAMESPACE = "named";
    private static final Jankson JANKSON = Jankson.builder().build();
    private static final Pattern INTERNAL_CLASS_REF = Pattern.compile("L([^;]+);");

    @Inject
    public RemapModsTask() {
        getOutputs().upToDateWhen(task -> false);
    }

    @Classpath
    public abstract ConfigurableFileCollection getInputMods();

    @InputFile
    public abstract RegularFileProperty getMappingsJar();

    @InputFile
    public abstract RegularFileProperty getMappedMinecraftJar();

    @Classpath
    public abstract ConfigurableFileCollection getClasspathEntries();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDir();

    @TaskAction
    public void remap() {
        Path outDir = getOutputDir().get().getAsFile().toPath();
        Path mappingsPath = getMappingsJar().get().getAsFile().toPath();

        try {
            Files.createDirectories(outDir);
        } catch (IOException e) {
            throw new GradleException("Failed creating remapped mods directory: " + outDir, e);
        }

        // 1. Collect active input mods and compute their cache stamps
        Map<String, File> activeMods = new LinkedHashMap<>();
        for (File modFile : getInputMods().getFiles()) {
            if (modFile != null && modFile.isFile() && modFile.getName().endsWith(".jar")) {
                activeMods.put(modFile.getName(), modFile);
            }
        }

        // 2. Nuke any cached JARs (and .sha256 stamps) that were removed from modImplementation
        try (Stream<Path> existingFiles = Files.list(outDir)) {
            existingFiles.forEach(path -> {
                String fileName = path.getFileName().toString();
                if (fileName.endsWith(".jar") && !activeMods.containsKey(fileName)) {
                    try {
                        Files.deleteIfExists(path);
                        Files.deleteIfExists(outDir.resolve(fileName + ".sha256"));
                        Logger.info("Removed stale remapped mod JAR: {}", fileName);
                    } catch (IOException e) {
                        Logger.warn(e, "Failed deleting stale remapped mod {}", path);
                    }
                } else if (fileName.endsWith(".jar.sha256")) {
                    String jarName = fileName.substring(0, fileName.length() - ".sha256".length());
                    if (!activeMods.containsKey(jarName)) {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException ignored) {
                        }
                    }
                }
            });
        } catch (IOException e) {
            throw new GradleException("Failed scanning remapped mods directory: " + outDir, e);
        }

        if (activeMods.isEmpty()) {
            return;
        }

        String mappingsHash = computeSha256(mappingsPath);
        Map<File, String> pendingStamps = new LinkedHashMap<>();

        for (File modFile : activeMods.values()) {
            Path targetJar = outDir.resolve(modFile.getName());
            Path stampFile = outDir.resolve(modFile.getName() + ".sha256");
            String expectedStamp = computeSha256(modFile.toPath()) + ":" + mappingsHash;

            if (Files.isRegularFile(targetJar) && Files.isRegularFile(stampFile)) {
                try {
                    String actualStamp = new String(Files.readAllBytes(stampFile), StandardCharsets.UTF_8).trim();
                    if (expectedStamp.equals(actualStamp)) {
                        Logger.info("Up-to-date remapped mod JAR (cached): {}", modFile.getName());
                        continue;
                    }
                } catch (IOException ignored) {
                }
            }
            pendingStamps.put(modFile, expectedStamp);
        }

        // Nothing needs remapping—skip loading mappings and indexing hierarchies completely!
        if (pendingStamps.isEmpty()) {
            return;
        }

        // 3. Only load mappings and index hierarchies when at least one mod actually changed
        MappingLoader.MappingTables tables;
        try {
            tables = new MappingLoader().loadMappingTables(
                    mappingsPath,
                    MappingLoader.INTERMEDIARY,
                    MappingLoader.NAMED
            );
        } catch (IOException e) {
            throw new GradleException("Failed loading mappings from " + mappingsPath, e);
        }

        Map<String, String> mappedToOriginalClass = buildMappedToOriginalIndex(tables);
        Map<String, Set<String>> sharedClassParents = new HashMap<>();

        if (getMappedMinecraftJar().isPresent()) {
            Path mappedMc = getMappedMinecraftJar().get().getAsFile().toPath();
            indexHierarchyFromJar(mappedMc, tables, mappedToOriginalClass, sharedClassParents);
        }

        for (File cpEntry : getClasspathEntries().getFiles()) {
            if (cpEntry != null && cpEntry.isFile() && cpEntry.getName().endsWith(".jar")) {
                indexHierarchyFromJar(cpEntry.toPath(), tables, mappedToOriginalClass, sharedClassParents);
            }
        }

        for (File modFile : activeMods.values()) {
            indexHierarchyFromJar(modFile.toPath(), tables, mappedToOriginalClass, sharedClassParents);
        }

        // 4. Remap only the new/changed mods and write their .sha256 stamps
        for (Map.Entry<File, String> entry : pendingStamps.entrySet()) {
            File modFile = entry.getKey();
            String stamp = entry.getValue();
            Path targetJar = outDir.resolve(modFile.getName());
            Path stampFile = outDir.resolve(modFile.getName() + ".sha256");

            try {
                remapModJar(
                        modFile.toPath(),
                        targetJar,
                        tables,
                        mappedToOriginalClass,
                        sharedClassParents,
                        TARGET_RUNTIME_NAMESPACE
                );
                Files.write(stampFile, stamp.getBytes(StandardCharsets.UTF_8));
                Logger.info("Remapped mod JAR: {} -> {}", modFile.getName(), targetJar);
            } catch (IOException e) {
                throw new GradleException("Failed remapping mod JAR " + modFile.getAbsolutePath(), e);
            }
        }
    }

    private static String computeSha256(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            byte[] hash = digest.digest();
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new GradleException("Failed hashing file " + file, e);
        }
    }

    private static Map<String, String> buildMappedToOriginalIndex(MappingLoader.MappingTables tables) {
        Map<String, String> index = new HashMap<>();
        for (Map.Entry<String, String> entry : tables.getClasses().entrySet()) {
            index.putIfAbsent(entry.getValue(), entry.getKey());
        }
        return index;
    }

    private static String toOriginalClassName(
            String internalName,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass
    ) {
        if (internalName == null) {
            return null;
        }
        if (tables.getClasses().containsKey(internalName)) {
            return internalName;
        }
        String mappedOrig = mappedToOriginalClass.get(internalName);
        if (mappedOrig != null) {
            return mappedOrig;
        }
        int dollar = internalName.lastIndexOf('$');
        if (dollar > 0) {
            String outerOrig = toOriginalClassName(internalName.substring(0, dollar), tables, mappedToOriginalClass);
            if (outerOrig != null) {
                return outerOrig + internalName.substring(dollar);
            }
        }
        return internalName;
    }

    private static String toOriginalDescriptor(
            String descriptor,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass
    ) {
        if (descriptor == null || descriptor.indexOf('L') < 0) {
            return descriptor;
        }
        Matcher matcher = INTERNAL_CLASS_REF.matcher(descriptor);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String rawInternal = matcher.group(1);
            String origInternal = toOriginalClassName(rawInternal, tables, mappedToOriginalClass);
            matcher.appendReplacement(sb, Matcher.quoteReplacement("L" + origInternal + ";"));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String remapDescriptorClasses(
            String descriptor,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass
    ) {
        if (descriptor == null || descriptor.indexOf('L') < 0) {
            return descriptor;
        }
        Matcher matcher = INTERNAL_CLASS_REF.matcher(descriptor);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String rawInternal = matcher.group(1);
            String origInternal = toOriginalClassName(rawInternal, tables, mappedToOriginalClass);
            String mappedInternal = tables.mapClass(origInternal);
            matcher.appendReplacement(sb, Matcher.quoteReplacement("L" + mappedInternal + ";"));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static void indexHierarchyFromJar(
            Path jarPath,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass,
            Map<String, Set<String>> classParents
    ) {
        if (jarPath == null || !Files.isRegularFile(jarPath)) {
            return;
        }
        try (JarInputStream jis = new JarInputStream(Files.newInputStream(jarPath))) {
            JarEntry entry;
            while ((entry = jis.getNextJarEntry()) != null) {
                if (entry.isDirectory()) {
                    jis.closeEntry();
                    continue;
                }
                byte[] bytes = readAllBytes(jis);
                if (entry.getName().endsWith(".class")) {
                    ClassReader reader = new ClassReader(bytes);
                    String origClass = toOriginalClassName(reader.getClassName(), tables, mappedToOriginalClass);
                    Set<String> supers = classParents.computeIfAbsent(origClass, k -> new HashSet<>());
                    if (reader.getSuperName() != null) {
                        supers.add(toOriginalClassName(reader.getSuperName(), tables, mappedToOriginalClass));
                    }
                    if (reader.getInterfaces() != null) {
                        for (String iface : reader.getInterfaces()) {
                            supers.add(toOriginalClassName(iface, tables, mappedToOriginalClass));
                        }
                    }
                } else if (entry.getName().endsWith(".jar")) {
                    indexHierarchyFromJarBytes(bytes, tables, mappedToOriginalClass, classParents);
                }
                jis.closeEntry();
            }
        } catch (IOException e) {
            Logger.warn(e, "Failed indexing hierarchy from {}", jarPath);
        }
    }

    private static void indexHierarchyFromJarBytes(
            byte[] jarBytes,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass,
            Map<String, Set<String>> classParents
    ) {
        Path tempJar = null;
        try {
            tempJar = Files.createTempFile("wool-index-nested-", ".jar");
            Files.write(tempJar, jarBytes);
            indexHierarchyFromJar(tempJar, tables, mappedToOriginalClass, classParents);
        } catch (IOException e) {
            Logger.warn(e, "Failed indexing nested jar hierarchy");
        } finally {
            if (tempJar != null) {
                try {
                    Files.deleteIfExists(tempJar);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void remapModJar(
            Path sourceJar,
            Path targetJar,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass,
            Map<String, Set<String>> sharedClassParents,
            String targetNamespace
    ) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        Map<String, Set<String>> classParents = new HashMap<>();
        for (Map.Entry<String, Set<String>> entry : sharedClassParents.entrySet()) {
            classParents.put(entry.getKey(), new HashSet<>(entry.getValue()));
        }

        Set<String> declaredTweakerPaths = new HashSet<>();
        Set<String> declaredMixinConfigs = new HashSet<>();
        Set<String> declaredRefmapPaths = new HashSet<>();
        Set<String> declaredNestedJars = new HashSet<>();

        try (JarInputStream jis = new JarInputStream(Files.newInputStream(sourceJar))) {
            JarEntry entry;
            while ((entry = jis.getNextJarEntry()) != null) {
                if (entry.isDirectory()) {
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
                    String origClass = toOriginalClassName(reader.getClassName(), tables, mappedToOriginalClass);
                    Set<String> supers = classParents.computeIfAbsent(origClass, k -> new HashSet<>());
                    if (reader.getSuperName() != null) {
                        supers.add(toOriginalClassName(reader.getSuperName(), tables, mappedToOriginalClass));
                    }
                    if (reader.getInterfaces() != null) {
                        for (String iface : reader.getInterfaces()) {
                            supers.add(toOriginalClassName(iface, tables, mappedToOriginalClass));
                        }
                    }
                } else if ("fabric.mod.json".equals(entryName)) {
                    declaredTweakerPaths.addAll(parseDeclaredTweakers(bytes));
                    declaredMixinConfigs.addAll(parseDeclaredMixins(bytes));
                    declaredNestedJars.addAll(parseDeclaredJars(bytes));
                }
                jis.closeEntry();
            }
        }

        for (String mixinConfig : declaredMixinConfigs) {
            byte[] mixinBytes = entries.get(mixinConfig);
            if (mixinBytes != null) {
                String refmap = parseRefmapFromMixinConfig(mixinBytes);
                if (refmap != null && !refmap.isEmpty()) {
                    declaredRefmapPaths.add(normalizeEntryPath(refmap));
                }
            }
        }

        Remapper fallbackRemapper = new ModClassRemapper(tables, mappedToOriginalClass, classParents, null);

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(targetJar))) {
            for (Map.Entry<String, byte[]> item : entries.entrySet()) {
                String entryName = item.getKey();
                byte[] bytes = item.getValue();

                if (entryName.endsWith(".refmap.json") || declaredRefmapPaths.contains(entryName)) {
                    Logger.info("Stripped refmap entry {} from {}", entryName, sourceJar.getFileName());
                    continue;
                }

                if (entryName.endsWith(".class")) {
                    ClassReader reader = new ClassReader(bytes);
                    MixinTargetCollector collector = new MixinTargetCollector();
                    reader.accept(collector, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

                    Remapper classRemapper = new ModClassRemapper(tables, mappedToOriginalClass, classParents, collector);
                    ClassWriter writer = new ClassWriter(reader, 0);
                    ClassVisitor outputVisitor = collector.isMixinClass
                            ? new MixinSelectorRemapperVisitor(writer, tables, mappedToOriginalClass, classParents, collector.targetClasses)
                            : writer;
                    reader.accept(new ClassRemapper(outputVisitor, classRemapper), ClassReader.EXPAND_FRAMES);

                    String mappedEntryName = tables.mapClass(entryName.substring(0, entryName.length() - ".class".length()))
                            + ".class";
                    jos.putNextEntry(new JarEntry(mappedEntryName));
                    jos.write(writer.toByteArray());
                    jos.closeEntry();
                    continue;
                }

                if (isNestedJarEntry(entryName, declaredNestedJars)) {
                    bytes = remapJarBytes(
                            entryName,
                            bytes,
                            tables,
                            mappedToOriginalClass,
                            classParents,
                            targetNamespace
                    );
                } else if (declaredMixinConfigs.contains(entryName) || entryName.endsWith(".mixins.json")) {
                    bytes = stripRefmapFromMixinConfig(entryName, bytes);
                } else if (isAccessWidenerFile(entryName, bytes, declaredTweakerPaths)) {
                    bytes = remapAccessWidener(entryName, bytes, fallbackRemapper, targetNamespace);
                } else if (isClassTweakerFile(entryName, bytes, declaredTweakerPaths)) {
                    bytes = rewriteClassTweakerNamespace(entryName, bytes, targetNamespace);
                }

                jos.putNextEntry(new JarEntry(entryName));
                jos.write(bytes);
                jos.closeEntry();
            }
        }
    }

    private static Set<String> parseDeclaredJars(byte[] modJsonBytes) {
        Set<String> jars = new HashSet<>();
        try {
            JsonObject root = JANKSON.load(new String(modJsonBytes, StandardCharsets.UTF_8));
            JsonElement jarsElement = root.get("jars");
            if (jarsElement instanceof JsonArray) {
                for (JsonElement elem : (JsonArray) jarsElement) {
                    if (elem instanceof JsonObject) {
                        JsonElement fileElem = ((JsonObject) elem).get("file");
                        if (fileElem instanceof JsonPrimitive) {
                            String path = ((JsonPrimitive) fileElem).asString();
                            if (path != null && !path.isEmpty()) {
                                jars.add(normalizeEntryPath(path));
                            }
                        }
                    } else if (elem instanceof JsonPrimitive) {
                        String path = ((JsonPrimitive) elem).asString();
                        if (path != null && !path.isEmpty()) {
                            jars.add(normalizeEntryPath(path));
                        }
                    }
                }
            }
        } catch (SyntaxError e) {
            Logger.warn(e, "Failed parsing fabric.mod.json for nested jars");
        }
        return jars;
    }

    private static boolean isNestedJarEntry(String entryName, Set<String> declaredNestedJars) {
        if (!entryName.endsWith(".jar")) {
            return false;
        }
        return entryName.startsWith("META-INF/jars/") || declaredNestedJars.contains(normalizeEntryPath(entryName));
    }

    private static byte[] remapJarBytes(
            String nestedEntryName,
            byte[] nestedJarBytes,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass,
            Map<String, Set<String>> sharedClassParents,
            String targetNamespace
    ) throws IOException {
        Path tempIn = Files.createTempFile("wool-nested-in-", ".jar");
        Path tempOut = Files.createTempFile("wool-nested-out-", ".jar");
        try {
            Files.write(tempIn, nestedJarBytes);
            remapModJar(tempIn, tempOut, tables, mappedToOriginalClass, sharedClassParents, targetNamespace);
            Logger.info("Remapped nested mod JAR: {}", nestedEntryName);
            return Files.readAllBytes(tempOut);
        } finally {
            Files.deleteIfExists(tempIn);
            Files.deleteIfExists(tempOut);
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

    private static Set<String> parseDeclaredMixins(byte[] modJsonBytes) {
        Set<String> mixins = new HashSet<>();
        try {
            JsonObject root = JANKSON.load(new String(modJsonBytes, StandardCharsets.UTF_8));
            JsonElement mixinsElement = root.get("mixins");
            if (mixinsElement instanceof JsonArray) {
                for (JsonElement elem : (JsonArray) mixinsElement) {
                    if (elem instanceof JsonPrimitive) {
                        String path = ((JsonPrimitive) elem).asString();
                        if (path != null && !path.isEmpty()) {
                            mixins.add(normalizeEntryPath(path));
                        }
                    } else if (elem instanceof JsonObject) {
                        JsonElement cfg = ((JsonObject) elem).get("config");
                        if (cfg instanceof JsonPrimitive) {
                            String path = ((JsonPrimitive) cfg).asString();
                            if (path != null && !path.isEmpty()) {
                                mixins.add(normalizeEntryPath(path));
                            }
                        }
                    }
                }
            }
        } catch (SyntaxError e) {
            Logger.warn(e, "Failed parsing fabric.mod.json for mixins");
        }
        return mixins;
    }

    private static String parseRefmapFromMixinConfig(byte[] mixinJsonBytes) {
        try {
            JsonObject root = JANKSON.load(new String(mixinJsonBytes, StandardCharsets.UTF_8));
            JsonElement refmapElem = root.get("refmap");
            if (refmapElem instanceof JsonPrimitive) {
                return ((JsonPrimitive) refmapElem).asString();
            }
        } catch (SyntaxError e) {
            Logger.warn(e, "Failed parsing mixin config JSON for refmap");
        }
        return null;
    }

    private static byte[] stripRefmapFromMixinConfig(String entryName, byte[] content) {
        try {
            JsonObject root = JANKSON.load(new String(content, StandardCharsets.UTF_8));
            if (root.containsKey("refmap")) {
                root.remove("refmap");
                Logger.info("Removed 'refmap' property from mixin config {}", entryName);
                return root.toJson(true, true).getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            Logger.warn(e, "Failed stripping refmap from mixin config {}, keeping original content", entryName);
        }
        return content;
    }

    private static byte[] remapAccessWidener(String entryName, byte[] content, Remapper remapper, String targetNamespace)
            throws IOException {
        AccessWidenerWriter writer = new AccessWidenerWriter();
        AccessWidenerRemapper awRemapper = new AccessWidenerRemapper(
                writer,
                remapper,
                MappingLoader.INTERMEDIARY,
                targetNamespace
        );
        AccessWidenerReader reader = new AccessWidenerReader(awRemapper);

        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(content), StandardCharsets.UTF_8))) {
            reader.read(br);
        }

        Logger.info("Remapped access widener {} to namespace {}", entryName, targetNamespace);
        return writer.writeString().getBytes(StandardCharsets.UTF_8);
    }

    private static Set<String> parseDeclaredTweakers(byte[] modJsonBytes) {
        Set<String> paths = new HashSet<>();
        try {
            JsonObject root = JANKSON.load(new String(modJsonBytes, StandardCharsets.UTF_8));

            JsonElement awElement = root.get("accessWidener");
            if (awElement instanceof JsonPrimitive) {
                String awPath = ((JsonPrimitive) awElement).asString();
                if (awPath != null && !awPath.isEmpty()) {
                    paths.add(normalizeEntryPath(awPath));
                }
            }

            JsonElement ctElement = root.get("classTweakers");
            if (ctElement instanceof JsonArray) {
                for (JsonElement elem : (JsonArray) ctElement) {
                    if (elem instanceof JsonPrimitive) {
                        String ctPath = ((JsonPrimitive) elem).asString();
                        if (ctPath != null && !ctPath.isEmpty()) {
                            paths.add(normalizeEntryPath(ctPath));
                        }
                    }
                }
            }
        } catch (SyntaxError e) {
            Logger.warn(e, "Failed parsing fabric.mod.json for accessWidener/classTweakers");
        }
        return paths;
    }

    private static boolean isAccessWidenerFile(String entryName, byte[] bytes, Set<String> declaredTweakerPaths) {
        if (entryName.endsWith(".accesswidener")) {
            return true;
        }
        String preview = stripBom(new String(bytes, 0, Math.min(bytes.length, 64), StandardCharsets.UTF_8)).trim();
        return preview.startsWith("accessWidener\t") || preview.startsWith("accessWidener ");
    }

    private static boolean isClassTweakerFile(String entryName, byte[] bytes, Set<String> declaredTweakerPaths) {
        if (declaredTweakerPaths.contains(normalizeEntryPath(entryName))
                || entryName.endsWith(".classtweaker")
                || entryName.endsWith(".ct")) {
            return true;
        }
        String preview = stripBom(new String(bytes, 0, Math.min(bytes.length, 64), StandardCharsets.UTF_8)).trim();
        return preview.startsWith("classTweaker\t") || preview.startsWith("classTweaker ");
    }

    private static byte[] rewriteClassTweakerNamespace(String entryName, byte[] content, String targetNamespace)
            throws IOException {
        String text = stripBom(new String(content, StandardCharsets.UTF_8));
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (header == null) {
                return content;
            }
            String[] parts = header.trim().split("\\s+");
            if (parts.length >= 4 && "classTweaker".equals(parts[0])) {
                String updatedHeader = parts[0] + "\t" + parts[1] + "\t" + parts[2] + "\t" + targetNamespace;
                Logger.info("Rewrote classTweaker header in {}: '{}' -> '{}'", entryName, header.trim(), updatedHeader);
                int lineEnd = text.indexOf('\n');
                if (lineEnd >= 0) {
                    return (updatedHeader + text.substring(lineEnd)).getBytes(StandardCharsets.UTF_8);
                }
                return updatedHeader.getBytes(StandardCharsets.UTF_8);
            }
        }
        return content;
    }

    private static String stripBom(String s) {
        return (!s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;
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

    private static String resolveMethodMapped(
            Map<String, String> methodsMap,
            Map<String, Set<String>> parents,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass,
            String owner,
            String name,
            String descriptor
    ) {
        String mapped = findMethodInHierarchy(methodsMap, parents, owner, name, descriptor, new HashSet<>());
        if (mapped != null) {
            return mapped;
        }
        String origDesc = toOriginalDescriptor(descriptor, tables, mappedToOriginalClass);
        if (origDesc != null && !origDesc.equals(descriptor)) {
            return findMethodInHierarchy(methodsMap, parents, owner, name, origDesc, new HashSet<>());
        }
        return null;
    }

    private static String resolveFieldMapped(
            Map<String, String> fieldsMap,
            Map<String, Set<String>> parents,
            MappingLoader.MappingTables tables,
            Map<String, String> mappedToOriginalClass,
            String owner,
            String name,
            String descriptor
    ) {
        String mapped = findFieldInHierarchy(fieldsMap, parents, owner, name, descriptor, new HashSet<>());
        if (mapped != null) {
            return mapped;
        }
        String origDesc = toOriginalDescriptor(descriptor, tables, mappedToOriginalClass);
        if (origDesc != null && !origDesc.equals(descriptor)) {
            return findFieldInHierarchy(fieldsMap, parents, owner, name, origDesc, new HashSet<>());
        }
        return null;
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
        if (descriptor != null && !descriptor.isEmpty()) {
            String exact = methodsMap.get(owner + "." + name + descriptor);
            if (exact != null) {
                return exact;
            }
        } else {
            String prefix = owner + "." + name + "(";
            for (Map.Entry<String, String> entry : methodsMap.entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    return entry.getValue();
                }
            }
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String mapped = findMethodInHierarchy(methodsMap, parents, parent, name, descriptor, visited);
            if (mapped != null) {
                return mapped;
            }
        }
        return null;
    }

    private static String findMethodFallback(Map<String, String> methodsMap, String name, String descriptor) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        if (descriptor != null && !descriptor.isEmpty()) {
            String suffix = "." + name + descriptor;
            for (Map.Entry<String, String> entry : methodsMap.entrySet()) {
                if (entry.getKey().endsWith(suffix)) {
                    return entry.getValue();
                }
            }
        }
        String infix = "." + name + "(";
        for (Map.Entry<String, String> entry : methodsMap.entrySet()) {
            if (entry.getKey().contains(infix)) {
                return entry.getValue();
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
        if (descriptor != null && !descriptor.isEmpty()) {
            String exact = fieldsMap.get(owner + "." + name + ":" + descriptor);
            if (exact != null) {
                return exact;
            }
        } else {
            String prefix = owner + "." + name + ":";
            for (Map.Entry<String, String> entry : fieldsMap.entrySet()) {
                if (entry.getKey().startsWith(prefix)) {
                    return entry.getValue();
                }
            }
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String mapped = findFieldInHierarchy(fieldsMap, parents, parent, name, descriptor, visited);
            if (mapped != null) {
                return mapped;
            }
        }
        return null;
    }

    private static String findFieldFallback(Map<String, String> fieldsMap, String name, String descriptor) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        if (descriptor != null && !descriptor.isEmpty()) {
            String suffix = "." + name + ":" + descriptor;
            for (Map.Entry<String, String> entry : fieldsMap.entrySet()) {
                if (entry.getKey().endsWith(suffix)) {
                    return entry.getValue();
                }
            }
        }
        String infix = "." + name + ":";
        for (Map.Entry<String, String> entry : fieldsMap.entrySet()) {
            if (entry.getKey().contains(infix)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static final class MixinTargetCollector extends ClassVisitor {

        private String mixinClassName;
        private boolean isMixinClass = false;
        private final Set<String> targetClasses = new HashSet<>();
        private final Set<String> shadowedFields = new HashSet<>();
        private final Set<String> shadowedMethods = new HashSet<>();

        MixinTargetCollector() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.mixinClassName = name;
            super.visit(version, access, name, signature, superName, interfaces);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            if ("Lorg/spongepowered/asm/mixin/Mixin;".equals(descriptor)) {
                isMixinClass = true;
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(String name, Object value) {
                        addTargetValue(value);
                    }

                    @Override
                    public AnnotationVisitor visitArray(String name) {
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String elemName, Object value) {
                                addTargetValue(value);
                            }
                        };
                    }
                };
            }
            return null;
        }

        private void addTargetValue(Object value) {
            if (value instanceof Type) {
                targetClasses.add(((Type) value).getInternalName());
            } else if (value instanceof String) {
                targetClasses.add(((String) value).replace('.', '/'));
            }
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            return new FieldVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if ("Lorg/spongepowered/asm/mixin/Shadow;".equals(desc)
                            || "Lorg/spongepowered/asm/mixin/Overwrite;".equals(desc)) {
                        shadowedFields.add(name + ":" + descriptor);
                    }
                    return null;
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            return new MethodVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if ("Lorg/spongepowered/asm/mixin/Shadow;".equals(desc)
                            || "Lorg/spongepowered/asm/mixin/Overwrite;".equals(desc)) {
                        shadowedMethods.add(name + descriptor);
                    }
                    return null;
                }
            };
        }
    }

    private static final class MixinSelectorRemapperVisitor extends ClassVisitor {

        private final MappingLoader.MappingTables tables;
        private final Map<String, String> mappedToOriginalClass;
        private final Map<String, Set<String>> parents;
        private final Set<String> targetClasses;

        MixinSelectorRemapperVisitor(
                ClassVisitor cv,
                MappingLoader.MappingTables tables,
                Map<String, String> mappedToOriginalClass,
                Map<String, Set<String>> parents,
                Set<String> targetClasses
        ) {
            super(Opcodes.ASM9, cv);
            this.tables = tables;
            this.mappedToOriginalClass = mappedToOriginalClass;
            this.parents = parents;
            this.targetClasses = targetClasses;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
            return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    AnnotationVisitor av = super.visitAnnotation(desc, visible);
                    if (av == null) {
                        return null;
                    }
                    return new SelectorAnnotationVisitor(
                            av, desc, descriptor, tables, mappedToOriginalClass, parents, targetClasses
                    );
                }
            };
        }
    }

    private static final class SelectorAnnotationVisitor extends AnnotationVisitor {

        private final String annotationDesc;
        private final String handlerDescriptor;
        private final MappingLoader.MappingTables tables;
        private final Map<String, String> mappedToOriginalClass;
        private final Map<String, Set<String>> parents;
        private final Set<String> targetClasses;

        SelectorAnnotationVisitor(
                AnnotationVisitor av,
                String annotationDesc,
                String handlerDescriptor,
                MappingLoader.MappingTables tables,
                Map<String, String> mappedToOriginalClass,
                Map<String, Set<String>> parents,
                Set<String> targetClasses
        ) {
            super(Opcodes.ASM9, av);
            this.annotationDesc = annotationDesc;
            this.handlerDescriptor = handlerDescriptor;
            this.tables = tables;
            this.mappedToOriginalClass = mappedToOriginalClass;
            this.parents = parents;
            this.targetClasses = targetClasses;
        }

        @Override
        public void visit(String name, Object value) {
            if (value instanceof String && "method".equals(name)) {
                String original = (String) value;
                String remapped = remapMethodSelector(original);
                if (!original.equals(remapped)) {
                    Logger.info("Remapped mixin method selector '{}' -> '{}'", original, remapped);
                } else if (original.startsWith("method_") || original.contains("class_")) {
                    Logger.warn("Unchanged mixin method selector '{}' (targets={})", original, targetClasses);
                }
                super.visit(name, remapped);
                return;
            }
            if (value instanceof String && "target".equals(name)) {
                String original = (String) value;
                String remapped = remapTargetMemberSelector(original);
                if (!original.equals(remapped)) {
                    Logger.info("Remapped mixin target selector '{}' -> '{}'", original, remapped);
                } else if (original.contains("method_") || original.contains("field_") || original.contains("class_")) {
                    Logger.warn("Unchanged mixin target selector '{}' (targets={})", original, targetClasses);
                }
                super.visit(name, remapped);
                return;
            }
            if (value instanceof String && "value".equals(name)) {
                if ("Lorg/spongepowered/asm/mixin/gen/Accessor;".equals(annotationDesc)) {
                    String original = (String) value;
                    String remapped = remapAccessorFieldValue(original);
                    if (!original.equals(remapped)) {
                        Logger.info("Remapped @Accessor value '{}' -> '{}'", original, remapped);
                    }
                    super.visit(name, remapped);
                    return;
                }
                if ("Lorg/spongepowered/asm/mixin/gen/Invoker;".equals(annotationDesc)) {
                    String original = (String) value;
                    String remapped = remapInvokerMethodValue(original);
                    if (!original.equals(remapped)) {
                        Logger.info("Remapped @Invoker value '{}' -> '{}'", original, remapped);
                    }
                    super.visit(name, remapped);
                    return;
                }
            }
            super.visit(name, value);
        }

        @Override
        public AnnotationVisitor visitArray(String name) {
            AnnotationVisitor child = super.visitArray(name);
            if (child == null) {
                return null;
            }
            if ("method".equals(name)) {
                return new AnnotationVisitor(Opcodes.ASM9, child) {
                    @Override
                    public void visit(String elemName, Object value) {
                        if (value instanceof String) {
                            String original = (String) value;
                            String remapped = remapMethodSelector(original);
                            if (!original.equals(remapped)) {
                                Logger.info("Remapped mixin method selector '{}' -> '{}'", original, remapped);
                            } else if (original.startsWith("method_") || original.contains("class_")) {
                                Logger.warn("Unchanged mixin method selector '{}' (targets={})", original, targetClasses);
                            }
                            super.visit(elemName, remapped);
                        } else {
                            super.visit(elemName, value);
                        }
                    }
                };
            }
            if ("target".equals(name)) {
                return new AnnotationVisitor(Opcodes.ASM9, child) {
                    @Override
                    public void visit(String elemName, Object value) {
                        if (value instanceof String) {
                            String original = (String) value;
                            String remapped = remapTargetMemberSelector(original);
                            if (!original.equals(remapped)) {
                                Logger.info("Remapped mixin target selector '{}' -> '{}'", original, remapped);
                            } else if (original.contains("method_") || original.contains("field_") || original.contains("class_")) {
                                Logger.warn("Unchanged mixin target selector '{}' (targets={})", original, targetClasses);
                            }
                            super.visit(elemName, remapped);
                        } else {
                            super.visit(elemName, value);
                        }
                    }
                };
            }
            return new SelectorAnnotationVisitor(
                    child, annotationDesc, handlerDescriptor, tables, mappedToOriginalClass, parents, targetClasses
            );
        }

        @Override
        public AnnotationVisitor visitAnnotation(String name, String descriptor) {
            AnnotationVisitor child = super.visitAnnotation(name, descriptor);
            if (child == null) {
                return null;
            }
            return new SelectorAnnotationVisitor(
                    child, descriptor, handlerDescriptor, tables, mappedToOriginalClass, parents, targetClasses
            );
        }

        private String remapAccessorFieldValue(String rawFieldName) {
            if (rawFieldName == null || rawFieldName.isEmpty()) {
                return rawFieldName;
            }
            Type methodType = Type.getMethodType(handlerDescriptor);
            Type[] argTypes = methodType.getArgumentTypes();
            Type returnType = methodType.getReturnType();
            String inferredDesc = returnType.getSort() != Type.VOID
                    ? returnType.getDescriptor()
                    : (argTypes.length == 1 ? argTypes[0].getDescriptor() : "");

            for (String target : targetClasses) {
                String origTarget = toOriginalClassName(target, tables, mappedToOriginalClass);
                String mapped = resolveFieldMapped(tables.getFields(), parents, tables, mappedToOriginalClass, origTarget, rawFieldName, inferredDesc);
                if (mapped == null && !inferredDesc.isEmpty()) {
                    mapped = findFieldInHierarchy(tables.getFields(), parents, origTarget, rawFieldName, "", new HashSet<>());
                }
                if (mapped != null) {
                    return mapped;
                }
            }
            String fallback = findFieldFallback(tables.getFields(), rawFieldName, inferredDesc);
            if (fallback == null && !inferredDesc.isEmpty()) {
                fallback = findFieldFallback(tables.getFields(), rawFieldName, "");
            }
            return fallback != null ? fallback : rawFieldName;
        }

        private String remapInvokerMethodValue(String rawMethodName) {
            if (rawMethodName == null || rawMethodName.isEmpty()) {
                return rawMethodName;
            }
            for (String target : targetClasses) {
                String origTarget = toOriginalClassName(target, tables, mappedToOriginalClass);
                String mapped = resolveMethodMapped(tables.getMethods(), parents, tables, mappedToOriginalClass, origTarget, rawMethodName, handlerDescriptor);
                if (mapped == null) {
                    mapped = findMethodInHierarchy(tables.getMethods(), parents, origTarget, rawMethodName, "", new HashSet<>());
                }
                if (mapped != null) {
                    return mapped;
                }
            }
            String fallback = findMethodFallback(tables.getMethods(), rawMethodName, handlerDescriptor);
            if (fallback == null) {
                fallback = findMethodFallback(tables.getMethods(), rawMethodName, "");
            }
            return fallback != null ? fallback : rawMethodName;
        }

        private String remapMethodSelector(String selector) {
            if (selector.startsWith("L") && selector.contains(";")) {
                return remapTargetMemberSelector(selector);
            }
            int parenIdx = selector.indexOf('(');
            String rawName = parenIdx >= 0 ? selector.substring(0, parenIdx) : selector;
            String rawDesc = parenIdx >= 0 ? selector.substring(parenIdx) : "";
            String mappedDesc = remapDescriptorClasses(rawDesc, tables, mappedToOriginalClass);
            for (String target : targetClasses) {
                String origTarget = toOriginalClassName(target, tables, mappedToOriginalClass);
                String mappedName = resolveMethodMapped(tables.getMethods(), parents, tables, mappedToOriginalClass, origTarget, rawName, rawDesc);
                if (mappedName == null && !rawDesc.isEmpty()) {
                    mappedName = findMethodInHierarchy(tables.getMethods(), parents, origTarget, rawName, "", new HashSet<>());
                }
                if (mappedName != null && !mappedName.equals(rawName)) {
                    return mappedName + mappedDesc;
                }
            }
            String fallback = findMethodFallback(tables.getMethods(), rawName, rawDesc);
            if (fallback == null && !rawDesc.isEmpty()) {
                fallback = findMethodFallback(tables.getMethods(), rawName, "");
            }
            if (fallback != null && !fallback.equals(rawName)) {
                return fallback + mappedDesc;
            }
            return rawName + mappedDesc;
        }

        private String remapTargetMemberSelector(String selector) {
            if (!selector.startsWith("L") || !selector.contains(";")) {
                return selector;
            }
            int semi = selector.indexOf(';');
            String origOwner = toOriginalClassName(selector.substring(1, semi), tables, mappedToOriginalClass);
            String mappedOwner = tables.mapClass(origOwner);
            String rest = selector.substring(semi + 1);

            int paren = rest.indexOf('(');
            if (paren >= 0) {
                String methodName = rest.substring(0, paren);
                String methodDesc = remapDescriptorClasses(rest.substring(paren), tables, mappedToOriginalClass);
                String mappedMethod = resolveMethodMapped(tables.getMethods(), parents, tables, mappedToOriginalClass, origOwner, methodName, rest.substring(paren));
                if (mappedMethod == null) {
                    mappedMethod = findMethodFallback(tables.getMethods(), methodName, rest.substring(paren));
                }
                if (mappedMethod == null) {
                    mappedMethod = methodName;
                }
                return "L" + mappedOwner + ";" + mappedMethod + methodDesc;
            }

            int colon = rest.indexOf(':');
            if (colon >= 0) {
                String fieldName = rest.substring(0, colon);
                String fieldDesc = remapDescriptorClasses(rest.substring(colon + 1), tables, mappedToOriginalClass);
                String mappedField = resolveFieldMapped(tables.getFields(), parents, tables, mappedToOriginalClass, origOwner, fieldName, rest.substring(colon + 1));
                if (mappedField == null) {
                    mappedField = findFieldFallback(tables.getFields(), fieldName, rest.substring(colon + 1));
                }
                if (mappedField == null) {
                    mappedField = fieldName;
                }
                return "L" + mappedOwner + ";" + mappedField + ":" + fieldDesc;
            }

            return "L" + mappedOwner + ";" + rest;
        }
    }

    private static final class ModClassRemapper extends Remapper {

        private final MappingLoader.MappingTables tables;
        private final Map<String, String> mappedToOriginalClass;
        private final Map<String, Set<String>> parents;
        private final MixinTargetCollector mixinInfo;
        private final Set<String> loggedUnresolvedShadows = new HashSet<>();

        private ModClassRemapper(
                MappingLoader.MappingTables tables,
                Map<String, String> mappedToOriginalClass,
                Map<String, Set<String>> parents,
                MixinTargetCollector mixinInfo
        ) {
            this.tables = tables;
            this.mappedToOriginalClass = mappedToOriginalClass;
            this.parents = parents;
            this.mixinInfo = mixinInfo;
        }

        @Override
        public String map(String internalName) {
            return tables.mapClass(internalName);
        }

        @Override
        public String mapMethodName(String owner, String name, String descriptor) {
            if ("<init>".equals(name) || "<clinit>".equals(name)) {
                return name;
            }

            if (mixinInfo != null
                    && mixinInfo.isMixinClass
                    && owner.equals(mixinInfo.mixinClassName)
                    && mixinInfo.shadowedMethods.contains(name + descriptor)) {
                for (String target : mixinInfo.targetClasses) {
                    String origTarget = toOriginalClassName(target, tables, mappedToOriginalClass);
                    String mapped = resolveMethodMapped(tables.getMethods(), parents, tables, mappedToOriginalClass, origTarget, name, descriptor);
                    if (mapped != null) {
                        return mapped;
                    }
                }
                if (name.startsWith("method_")) {
                    String mapped = findMethodFallback(tables.getMethods(), name, descriptor);
                    if (mapped == null) {
                        mapped = findMethodFallback(tables.getMethods(), name, toOriginalDescriptor(descriptor, tables, mappedToOriginalClass));
                    }
                    if (mapped != null) {
                        return mapped;
                    }
                }
                String key = "method:" + mixinInfo.mixinClassName + "#" + name + descriptor;
                if (loggedUnresolvedShadows.add(key)) {
                    Logger.warn("Unresolved @Shadow/@Overwrite method {} in mixin {} (targets={})",
                            name + descriptor, mixinInfo.mixinClassName, mixinInfo.targetClasses);
                }
                return name;
            }

            String origOwner = toOriginalClassName(owner, tables, mappedToOriginalClass);
            String mapped = resolveMethodMapped(tables.getMethods(), parents, tables, mappedToOriginalClass, origOwner, name, descriptor);
            if (mapped == null && name.startsWith("method_")) {
                mapped = findMethodFallback(tables.getMethods(), name, descriptor);
                if (mapped == null) {
                    mapped = findMethodFallback(tables.getMethods(), name, toOriginalDescriptor(descriptor, tables, mappedToOriginalClass));
                }
            }
            return mapped != null ? mapped : name;
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            if (mixinInfo != null
                    && mixinInfo.isMixinClass
                    && owner.equals(mixinInfo.mixinClassName)
                    && mixinInfo.shadowedFields.contains(name + ":" + descriptor)) {
                for (String target : mixinInfo.targetClasses) {
                    String origTarget = toOriginalClassName(target, tables, mappedToOriginalClass);
                    String mapped = resolveFieldMapped(tables.getFields(), parents, tables, mappedToOriginalClass, origTarget, name, descriptor);
                    if (mapped != null) {
                        return mapped;
                    }
                }
                if (name.startsWith("field_")) {
                    String mapped = findFieldFallback(tables.getFields(), name, descriptor);
                    if (mapped == null) {
                        mapped = findFieldFallback(tables.getFields(), name, toOriginalDescriptor(descriptor, tables, mappedToOriginalClass));
                    }
                    if (mapped != null) {
                        return mapped;
                    }
                }
                String key = "field:" + mixinInfo.mixinClassName + "#" + name + ":" + descriptor;
                if (loggedUnresolvedShadows.add(key)) {
                    Logger.warn("Unresolved @Shadow/@Overwrite field {}:{} in mixin {} (targets={})",
                            name, descriptor, mixinInfo.mixinClassName, mixinInfo.targetClasses);
                }
                return name;
            }

            String origOwner = toOriginalClassName(owner, tables, mappedToOriginalClass);
            String mapped = resolveFieldMapped(tables.getFields(), parents, tables, mappedToOriginalClass, origOwner, name, descriptor);
            if (mapped == null && name.startsWith("field_")) {
                mapped = findFieldFallback(tables.getFields(), name, descriptor);
                if (mapped == null) {
                    mapped = findFieldFallback(tables.getFields(), name, toOriginalDescriptor(descriptor, tables, mappedToOriginalClass));
                }
            }
            return mapped != null ? mapped : name;
        }
    }
}