package dev.peak885.gradle.wool.tasks.remapping;

import blue.endless.jankson.JsonObject;
import blue.endless.jankson.JsonPrimitive;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.tinylog.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public abstract class GenerateMixinRefmapTask extends DefaultTask {

    private static final Pattern INTERNAL_CLASS_REF = Pattern.compile("L([^;]+);");

    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String OVERWRITE = "Lorg/spongepowered/asm/mixin/Overwrite;";
    private static final String ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
    private static final String INVOKER = "Lorg/spongepowered/asm/mixin/gen/Invoker;";
    private static final String AT = "Lorg/spongepowered/asm/mixin/injection/At;";

    @InputFiles
    public abstract ConfigurableFileCollection getCompiledClassesDirs();

    @InputFiles
    @Optional
    public abstract RegularFileProperty getMappingsJar();

    @InputFiles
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
    public abstract RegularFileProperty getOutputRefmapFile();

    @TaskAction
    public void generate() {
        Path outFile = getOutputRefmapFile().get().getAsFile().toPath();
        String sourceNs = getSourceNamespace().getOrElse(MappingLoader.NAMED);
        String targetNs = getTargetNamespace().getOrElse(MappingLoader.INTERMEDIARY);

        try {
            if (outFile.getParent() != null) {
                Files.createDirectories(outFile.getParent());
            }
        } catch (IOException e) {
            throw new GradleException("Failed creating refmap parent directory for " + outFile, e);
        }

        boolean identity = sourceNs.equals(targetNs);
        MappingLoader.MappingTables tables = identity ? null : loadTables(sourceNs, targetNs);
        if (tables == null) {
            getLogger().warn("Refmap {}: no mapping tables loaded", outFile.getFileName());
        } else {
            getLogger().lifecycle(
                    "Refmap {}: mapping tables loaded ({} classes, {} methods, {} fields)",
                    outFile.getFileName(),
                    tables.getClasses().size(),
                    tables.getMethods().size(),
                    tables.getFields().size()
            );
        }

        Map<String, Set<String>> classParents = new HashMap<>();
        if (getMappedMinecraftJar().isPresent()) {
            indexHierarchyFromJar(getMappedMinecraftJar().get().getAsFile().toPath(), classParents);
        }
        for (File cpFile : getClasspathEntries().getFiles()) {
            if (cpFile != null && cpFile.isFile() && cpFile.getName().endsWith(".jar")) {
                indexHierarchyFromJar(cpFile.toPath(), classParents);
            }
        }

        List<Path> classFiles = collectClassFiles(getCompiledClassesDirs().getFiles());
        for (Path classFile : classFiles) {
            try {
                byte[] bytes = Files.readAllBytes(classFile);
                ClassReader reader = new ClassReader(bytes);
                Set<String> supers = classParents.computeIfAbsent(reader.getClassName(), k -> new HashSet<>());
                if (reader.getSuperName() != null) {
                    supers.add(reader.getSuperName());
                }
                if (reader.getInterfaces() != null) {
                    Collections.addAll(supers, reader.getInterfaces());
                }
            } catch (IOException e) {
                Logger.warn(e, "Failed reading compiled class {} for hierarchy indexing", classFile);
            }
        }

        Map<String, Map<String, String>> perMixin = new LinkedHashMap<>();
        int mixinCount = 0;
        int entryCount = 0;
        for (Path classFile : classFiles) {
            try {
                byte[] bytes = Files.readAllBytes(classFile);
                ClassReader reader = new ClassReader(bytes);
                MixinClassScanner scanner = new MixinClassScanner(tables, classParents);
                reader.accept(scanner, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

                if (!scanner.isMixin) {
                    continue;
                }
                mixinCount++;

                if (!scanner.collectedMappings.isEmpty()) {
                    Map<String, String> mixinEntry = perMixin.computeIfAbsent(
                            scanner.mixinInternalName,
                            k -> new LinkedHashMap<>()
                    );
                    for (Map.Entry<String, String> refEntry : scanner.collectedMappings.entrySet()) {
                        if (mixinEntry.putIfAbsent(refEntry.getKey(), refEntry.getValue()) == null) {
                            entryCount++;
                        }
                    }
                }
            } catch (IOException e) {
                throw new GradleException("Failed scanning compiled class for Mixin refmap: " + classFile, e);
            }
        }

        if (!identity && mixinCount > 0 && tables == null) {
            throw new GradleException(
                    "Found " + mixinCount + " Mixin class(es) but no mapping tables were loaded. "
                            + "Check that the mappings jar exists and is wired into this task. Refmap not written."
            );
        }

        getLogger().lifecycle(
                "Refmap {}: scanned {} classes, {} mixin classes, {} with entries, {} entries total",
                outFile.getFileName(),
                classFiles.size(),
                mixinCount,
                perMixin.size(),
                entryCount
        );

        JsonObject root = new JsonObject();
        root.put("mappings", toJsonMappings(perMixin));

        JsonObject dataObj = new JsonObject();
        dataObj.put(targetNs, toJsonMappings(perMixin));
        root.put("data", dataObj);

        try {
            String jsonText = root.toJson(true, true);
            Files.write(outFile, jsonText.getBytes(StandardCharsets.UTF_8));
            Logger.info("Generated Mixin refmap {} ({} mixin classes)", outFile.getFileName(), perMixin.size());
        } catch (IOException e) {
            throw new GradleException("Failed writing Mixin refmap file: " + outFile, e);
        }
    }

    private MappingLoader.MappingTables loadTables(String sourceNs, String targetNs) {
        if (!getMappingsJar().isPresent()) {
            return null;
        }
        Path mappingsPath = getMappingsJar().get().getAsFile().toPath();
        if (!Files.isRegularFile(mappingsPath)) {
            getLogger().warn("Mappings jar does not exist: {}", mappingsPath);
            return null;
        }
        try {
            return new MappingLoader().loadMappingTables(mappingsPath, sourceNs, targetNs);
        } catch (IOException e) {
            throw new GradleException("Failed loading mappings for refmap generation from " + mappingsPath, e);
        }
    }

    private static JsonObject toJsonMappings(Map<String, Map<String, String>> perMixin) {
        JsonObject outer = new JsonObject();
        for (Map.Entry<String, Map<String, String>> mixinEntry : perMixin.entrySet()) {
            JsonObject inner = new JsonObject();
            for (Map.Entry<String, String> refEntry : mixinEntry.getValue().entrySet()) {
                inner.put(refEntry.getKey(), new JsonPrimitive(refEntry.getValue()));
            }
            outer.put(mixinEntry.getKey(), inner);
        }
        return outer;
    }

    private static List<Path> collectClassFiles(Set<File> roots) {
        List<Path> results = new ArrayList<>();
        for (File root : roots) {
            if (root == null || !root.exists()) {
                continue;
            }
            Path rootPath = root.toPath();
            if (Files.isRegularFile(rootPath) && rootPath.toString().endsWith(".class")) {
                results.add(rootPath);
            } else if (Files.isDirectory(rootPath)) {
                try (Stream<Path> walk = Files.walk(rootPath)) {
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".class"))
                            .forEach(results::add);
                } catch (IOException e) {
                    Logger.warn(e, "Failed walking classes directory {}", rootPath);
                }
            }
        }
        return results;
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

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static String remapDescriptor(String desc, MappingLoader.MappingTables tables) {
        if (tables == null || desc == null || desc.indexOf('L') < 0) {
            return desc;
        }
        Matcher m = INTERNAL_CLASS_REF.matcher(desc);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String internal = m.group(1);
            String mapped = tables.mapClass(internal);
            m.appendReplacement(sb, Matcher.quoteReplacement("L" + (mapped != null ? mapped : internal) + ";"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String findMethodMapped(
            Map<String, String> methods,
            Map<String, Set<String>> parents,
            String owner,
            String name,
            String desc,
            Set<String> visited
    ) {
        if (methods == null || owner == null || !visited.add(owner)) {
            return null;
        }
        String exact = methods.get(owner + "." + name + desc);
        if (exact != null) {
            return exact;
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String found = findMethodMapped(methods, parents, parent, name, desc, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Finds a method by name only and returns a full reference: L{owner};{mappedName}{mappedDesc}.
     * The owner is the class that declares the method, so inherited methods resolve to their parent.
     */
    private static String findMethodByNameInHierarchy(
            Map<String, String> methods,
            Map<String, Set<String>> parents,
            MappingLoader.MappingTables tables,
            String originalTarget,
            String owner,
            String methodName,
            Set<String> visited
    ) {
        if (methods == null || owner == null || !visited.add(owner)) {
            return null;
        }
        String prefix = owner + "." + methodName + "(";
        for (Map.Entry<String, String> entry : methods.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith(prefix)) {
                String fullDesc = key.substring(prefix.length() - 1);
                // The owner is the mixin's target class, even when the method is declared on a
                // superclass. Mixin resolves inherited members from the target.
                return "L" + tables.mapClass(originalTarget) + ";" + entry.getValue() + remapDescriptor(fullDesc, tables);
            }
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String found = findMethodByNameInHierarchy(methods, parents, tables, originalTarget, parent, methodName, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String findFieldMapped(
            Map<String, String> fields,
            Map<String, Set<String>> parents,
            String owner,
            String name,
            String desc,
            Set<String> visited
    ) {
        if (fields == null || owner == null || !visited.add(owner)) {
            return null;
        }
        String exact = fields.get(owner + "." + name + ":" + desc);
        if (exact != null) {
            return exact;
        }
        for (String parent : parents.getOrDefault(owner, Collections.emptySet())) {
            String found = findFieldMapped(fields, parents, parent, name, desc, visited);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static final class MixinClassScanner extends ClassVisitor {

        private final MappingLoader.MappingTables tables;
        private final Map<String, Set<String>> classParents;
        private String mixinInternalName;
        private boolean isMixin = false;
        private final Set<String> targets = new HashSet<>();
        private final Map<String, String> collectedMappings = new LinkedHashMap<>();

        MixinClassScanner(MappingLoader.MappingTables tables, Map<String, Set<String>> classParents) {
            super(Opcodes.ASM9);
            this.tables = tables;
            this.classParents = classParents;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            this.mixinInternalName = name;
            super.visit(version, access, name, signature, superName, interfaces);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            if (MIXIN.equals(descriptor)) {
                isMixin = true;
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(String name, Object value) {
                        addTarget(value);
                    }

                    @Override
                    public AnnotationVisitor visitArray(String name) {
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String elemName, Object value) {
                                addTarget(value);
                            }
                        };
                    }
                };
            }
            return null;
        }

        private void addTarget(Object value) {
            if (value instanceof Type) {
                targets.add(((Type) value).getInternalName());
            } else if (value instanceof String) {
                targets.add(((String) value).replace('.', '/'));
            }
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            FieldVisitor fv = super.visitField(access, name, descriptor, signature, value);
            return new FieldVisitor(Opcodes.ASM9, fv) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if (SHADOW.equals(desc) || OVERWRITE.equals(desc)) {
                        recordFieldRef(name, descriptor);
                    }
                    return super.visitAnnotation(desc, visible);
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
            return new MethodVisitor(Opcodes.ASM9, mv) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    AnnotationVisitor av = super.visitAnnotation(desc, visible);
                    if (SHADOW.equals(desc) || OVERWRITE.equals(desc)) {
                        recordMethodRef(name, descriptor);
                    }
                    // Always wrap, even when the delegate is null. Returning null here is what
                    // dropped every injector, accessor and invoker reference.
                    return new RefAnnotationVisitor(av, desc, descriptor);
                }
            };
        }

        private void recordFieldRef(String fieldName, String fieldDesc) {
            if (tables == null) {
                return;
            }
            String mappedDesc = remapDescriptor(fieldDesc, tables);
            for (String target : targets) {
                String mappedField = findFieldMapped(tables.getFields(), classParents, target, fieldName, fieldDesc, new HashSet<>());
                if (mappedField != null) {
                    String mappedOwner = tables.mapClass(target);
                    String key = fieldName + ":" + fieldDesc;
                    String val = "L" + mappedOwner + ";" + mappedField + ":" + mappedDesc;
                    collectedMappings.putIfAbsent(key, val);
                    return;
                }
            }
        }

        private void recordMethodRef(String methodName, String methodDesc) {
            if (tables == null || "<init>".equals(methodName) || "<clinit>".equals(methodName)) {
                return;
            }
            String mappedDesc = remapDescriptor(methodDesc, tables);
            for (String target : targets) {
                String mappedMethod = findMethodMapped(tables.getMethods(), classParents, target, methodName, methodDesc, new HashSet<>());
                if (mappedMethod != null) {
                    String mappedOwner = tables.mapClass(target);
                    String key = methodName + methodDesc;
                    String val = "L" + mappedOwner + ";" + mappedMethod + mappedDesc;
                    collectedMappings.putIfAbsent(key, val);
                    return;
                }
            }
        }

        /**
         * Records an @At target such as "Lnet/minecraft/Foo;bar(I)V" or "Lnet/minecraft/Foo;baz:I".
         * The key is the raw string as written in the source, which is what Mixin looks up.
         */
        private void recordAtTarget(String raw) {
            if (tables == null || raw == null || raw.isEmpty() || raw.charAt(0) != 'L') {
                return;
            }
            int semi = raw.indexOf(';');
            if (semi < 0) {
                return;
            }
            String owner = raw.substring(1, semi);
            String member = raw.substring(semi + 1);

            int paren = member.indexOf('(');
            if (paren >= 0) {
                String mName = member.substring(0, paren);
                String mDesc = member.substring(paren);
                if ("<init>".equals(mName) || "<clinit>".equals(mName)) {
                    return;
                }
                String mapped = findMethodMapped(tables.getMethods(), classParents, owner, mName, mDesc, new HashSet<>());
                if (mapped != null) {
                    collectedMappings.putIfAbsent(raw, "L" + tables.mapClass(owner) + ";" + mapped + remapDescriptor(mDesc, tables));
                }
                return;
            }

            int colon = member.indexOf(':');
            if (colon >= 0) {
                String fName = member.substring(0, colon);
                String fDesc = member.substring(colon + 1);
                String mapped = findFieldMapped(tables.getFields(), classParents, owner, fName, fDesc, new HashSet<>());
                if (mapped != null) {
                    collectedMappings.putIfAbsent(raw, "L" + tables.mapClass(owner) + ";" + mapped + ":" + remapDescriptor(fDesc, tables));
                }
            }
        }

        private final class RefAnnotationVisitor extends AnnotationVisitor {
            private final String annDesc;
            private final String methodDesc;

            RefAnnotationVisitor(AnnotationVisitor av, String annDesc, String methodDesc) {
                super(Opcodes.ASM9, av);
                this.annDesc = annDesc;
                this.methodDesc = methodDesc;
            }

            @Override
            public void visit(String name, Object value) {
                if (value instanceof String) {
                    String str = (String) value;
                    if (ACCESSOR.equals(annDesc) && "value".equals(name)) {
                        Type mt = Type.getMethodType(methodDesc);
                        String inferredDesc = mt.getReturnType().getSort() != Type.VOID
                                ? mt.getReturnType().getDescriptor()
                                : (mt.getArgumentTypes().length == 1 ? mt.getArgumentTypes()[0].getDescriptor() : "");
                        if (!inferredDesc.isEmpty()) {
                            recordFieldRef(str, inferredDesc);
                        }
                    } else if (INVOKER.equals(annDesc) && "value".equals(name)) {
                        recordMethodRef(str, methodDesc);
                    } else if (AT.equals(annDesc) && "target".equals(name)) {
                        recordAtTarget(str);
                    } else if ("method".equals(name)) {
                        recordMethodSelector(str);
                    }
                }
                super.visit(name, value);
            }

            @Override
            public AnnotationVisitor visitArray(String name) {
                AnnotationVisitor child = super.visitArray(name);
                if ("method".equals(name)) {
                    return new AnnotationVisitor(Opcodes.ASM9, child) {
                        @Override
                        public void visit(String elemName, Object value) {
                            if (value instanceof String) {
                                recordMethodSelector((String) value);
                            }
                            super.visit(elemName, value);
                        }
                    };
                }
                return new RefAnnotationVisitor(child, annDesc, methodDesc);
            }

            @Override
            public AnnotationVisitor visitAnnotation(String name, String descriptor) {
                AnnotationVisitor child = super.visitAnnotation(name, descriptor);
                return new RefAnnotationVisitor(child, descriptor, methodDesc);
            }

            private void recordMethodSelector(String selector) {
                if (tables == null || selector == null || selector.isEmpty()) {
                    return;
                }
                int paren = selector.indexOf('(');
                if (paren >= 0) {
                    String mName = selector.substring(0, paren);
                    String mDesc = selector.substring(paren);
                    recordMethodRef(mName, mDesc);
                    return;
                }
                recordMethodNameOnly(selector);
            }

            private void recordMethodNameOnly(String methodName) {
                if (tables == null || methodName.isEmpty()
                        || "<init>".equals(methodName) || "<clinit>".equals(methodName)) {
                    return;
                }
                Map<String, String> methods = tables.getMethods();
                for (String target : targets) {
                    String mappedEntry = findMethodByNameInHierarchy(
                            methods,
                            classParents,
                            tables,
                            target,
                            target,
                            methodName,
                            new HashSet<>()
                    );
                    if (mappedEntry != null) {
                        collectedMappings.putIfAbsent(methodName, mappedEntry);
                        return;
                    }
                }
            }
        }
    }
}