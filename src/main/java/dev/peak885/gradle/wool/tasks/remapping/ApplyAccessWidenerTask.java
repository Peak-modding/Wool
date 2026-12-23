package dev.peak885.gradle.wool.tasks.remapping;

import net.fabricmc.accesswidener.AccessWidenerReader;
import net.fabricmc.accesswidener.AccessWidenerVisitor;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.jar.JarOutputStream;

/**
 * Applies an access widener file to a Minecraft jar. Only the entries listed in the file are
 * changed. Gradle tracks the widener file and the input jar as inputs, so this task reruns
 * only when either one changes.
 */
public abstract class ApplyAccessWidenerTask extends DefaultTask {

    @InputFile
    public abstract RegularFileProperty getInputJar();

    @InputFile
    public abstract RegularFileProperty getAccessWidenerFile();

    @Input
    public abstract Property<String> getNamespace();

    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    @TaskAction
    public void apply() throws IOException {
        Path inputJar = getInputJar().get().getAsFile().toPath();
        Path awFile = getAccessWidenerFile().get().getAsFile().toPath();
        Path outputJar = getOutputJar().get().getAsFile().toPath();
        String namespace = getNamespace().get();

        if (!Files.isRegularFile(inputJar)) {
            throw new GradleException("Input Minecraft JAR does not exist: " + inputJar);
        }
        if (!Files.isRegularFile(awFile)) {
            throw new GradleException("Access widener file does not exist: " + awFile);
        }

        Rules rules = parse(awFile, namespace);

        if (outputJar.getParent() != null) {
            Files.createDirectories(outputJar.getParent());
        }

        try (JarInputStream jis = new JarInputStream(Files.newInputStream(inputJar));
             JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outputJar))) {

            JarEntry entry;
            while ((entry = jis.getNextJarEntry()) != null) {
                String name = entry.getName();
                JarEntry outEntry = new JarEntry(name);
                outEntry.setTime(entry.getTime());
                jos.putNextEntry(outEntry);

                byte[] bytes = readAllBytes(jis);
                if (name.endsWith(".class") && !"module-info.class".equals(name)) {
                    bytes = transformClass(bytes, rules);
                }

                jos.write(bytes);
                jos.closeEntry();
            }
        }

        getLogger().lifecycle(
                "Applied access widener {} ({} entries) to {}",
                awFile.getFileName(),
                rules.entryCount,
                outputJar.getFileName()
        );
    }

    /**
     * Holds the parsed entries. A member can be listed more than once (for example both
     * "accessible" and "mutable"), so each key maps to the full set of access types.
     */
    private static final class Rules {
        final Map<String, Set<AccessWidenerReader.AccessType>> classes = new HashMap<>();
        final Map<String, Set<AccessWidenerReader.AccessType>> fields = new HashMap<>();
        final Map<String, Set<AccessWidenerReader.AccessType>> methods = new HashMap<>();
        int entryCount = 0;
    }

    private static Rules parse(Path awFile, String namespace) throws IOException {
        Rules rules = new Rules();
        AccessWidenerReader reader = new AccessWidenerReader(new AccessWidenerVisitor() {
            @Override
            public void visitHeader(String headerNamespace) {
            }

            @Override
            public void visitClass(String name, AccessWidenerReader.AccessType access, boolean transitive) {
                add(rules.classes, name, access);
            }

            @Override
            public void visitField(
                    String owner,
                    String name,
                    String descriptor,
                    AccessWidenerReader.AccessType access,
                    boolean transitive
            ) {
                add(rules.fields, owner + ";" + name + ";" + descriptor, access);
            }

            @Override
            public void visitMethod(
                    String owner,
                    String name,
                    String descriptor,
                    AccessWidenerReader.AccessType access,
                    boolean transitive
            ) {
                add(rules.methods, owner + ";" + name + ";" + descriptor, access);
            }

            private void add(
                    Map<String, Set<AccessWidenerReader.AccessType>> map,
                    String key,
                    AccessWidenerReader.AccessType access
            ) {
                map.computeIfAbsent(key, k -> new TreeSet<>()).add(access);
                rules.entryCount++;
            }
        });

        try (BufferedReader br = Files.newBufferedReader(awFile, StandardCharsets.UTF_8)) {
            reader.read(br, namespace);
        }
        return rules;
    }

    private static byte[] transformClass(byte[] classBytes, Rules rules) {
        ClassReader reader = new ClassReader(classBytes);
        String owner = reader.getClassName();
        Set<AccessWidenerReader.AccessType> classAccess = rules.classes.get(owner);

        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                int newAccess = classAccess == null ? access : applyClass(access, classAccess);
                super.visit(version, newAccess, name, signature, superName, interfaces);
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                Set<AccessWidenerReader.AccessType> types = rules.fields.get(owner + ";" + name + ";" + descriptor);
                int newAccess = types == null ? access : applyField(access, types);
                return super.visitField(newAccess, name, descriptor, signature, value);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                Set<AccessWidenerReader.AccessType> types = rules.methods.get(owner + ";" + name + ";" + descriptor);
                int newAccess = types == null ? access : applyMethod(access, types);
                return super.visitMethod(newAccess, name, descriptor, signature, exceptions);
            }
        }, 0);

        return writer.toByteArray();
    }

    // accessible: public. extendable: public and non-final. mutable does not apply to classes.
    private static int applyClass(int access, Set<AccessWidenerReader.AccessType> types) {
        int result = access;
        if (types.contains(AccessWidenerReader.AccessType.ACCESSIBLE)
                || types.contains(AccessWidenerReader.AccessType.EXTENDABLE)) {
            result = toPublic(result);
        }
        if (types.contains(AccessWidenerReader.AccessType.EXTENDABLE)) {
            result = removeFinal(result);
        }
        return result;
    }

    // accessible: public. mutable: non-final. extendable does not apply to fields.
    private static int applyField(int access, Set<AccessWidenerReader.AccessType> types) {
        int result = access;
        if (types.contains(AccessWidenerReader.AccessType.ACCESSIBLE)) {
            result = toPublic(result);
        }
        if (types.contains(AccessWidenerReader.AccessType.MUTABLE)) {
            result = removeFinal(result);
        }
        return result;
    }

    // accessible: public. extendable: public and non-final. mutable does not apply to methods.
    private static int applyMethod(int access, Set<AccessWidenerReader.AccessType> types) {
        int result = access;
        if (types.contains(AccessWidenerReader.AccessType.ACCESSIBLE)
                || types.contains(AccessWidenerReader.AccessType.EXTENDABLE)) {
            result = toPublic(result);
        }
        if (types.contains(AccessWidenerReader.AccessType.EXTENDABLE)) {
            result = removeFinal(result);
        }
        return result;
    }

    private static int toPublic(int access) {
        return (access & ~(Opcodes.ACC_PRIVATE | Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
    }

    private static int removeFinal(int access) {
        return access & ~Opcodes.ACC_FINAL;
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
}
