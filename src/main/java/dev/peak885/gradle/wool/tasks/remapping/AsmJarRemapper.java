package dev.peak885.gradle.wool.tasks.remapping;

import org.jetbrains.annotations.NotNull;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

public class AsmJarRemapper extends Remapper {

    private final MappingLoader.MappingTables tables;

    /**
     * Class hierarchy of the input jar: class internal name -> its superclass and interfaces.
     * Filled by {@link #remapJar(Path, Path)} before any class is remapped.
     */
    private final Map<String, List<String>> parents = new HashMap<>();

    public AsmJarRemapper(@NotNull MappingLoader.MappingTables tables) {
        this.tables = Objects.requireNonNull(tables, "tables");
    }

    @Override
    public String map(String internalName) {
        return tables.mapClass(internalName);
    }

    @Override
    public String mapFieldName(String owner, String name, String descriptor) {
        String mapped = findInHierarchy(tables.getFields(), owner, name, ":" + descriptor, new HashSet<String>());
        return mapped != null ? mapped : name;
    }

    @Override
    public String mapMethodName(String owner, String name, String descriptor) {
        String mapped = findInHierarchy(tables.getMethods(), owner, name, descriptor, new HashSet<String>());
        return mapped != null ? mapped : name;
    }

    /**
     * Looks up a member mapping on the owner, then on its supertypes. Bytecode often references
     * an inherited member through a subclass (e.g. invokevirtual Sub.foo where foo is declared in Base),
     * and the mapping table only lists the member under the class that declares it.
     */
    private String findInHierarchy(
            Map<String, String> memberMap,
            String owner,
            String name,
            String suffix,
            Set<String> visited
    ) {
        if (owner == null || !visited.add(owner)) {
            return null;
        }

        String mapped = memberMap.get(owner + "." + name + suffix);
        if (mapped != null) {
            return mapped;
        }

        for (String parent : parents.getOrDefault(owner, Collections.<String>emptyList())) {
            mapped = findInHierarchy(memberMap, parent, name, suffix, visited);
            if (mapped != null) {
                return mapped;
            }
        }
        return null;
    }

    @NotNull
    public Path remapJar(@NotNull Path inputJar, @NotNull Path outputJar) throws IOException {
        Objects.requireNonNull(inputJar, "inputJar");
        Objects.requireNonNull(outputJar, "outputJar");

        Path parent = outputJar.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        loadHierarchy(inputJar);

        Path tempJar = outputJar.resolveSibling(
                outputJar.getFileName().toString() + "." + UUID.randomUUID() + ".tmp"
        );

        try {
            try (JarFile jarIn = new JarFile(inputJar.toFile());
                 OutputStream fileOut = Files.newOutputStream(tempJar);
                 JarOutputStream jarOut = new JarOutputStream(fileOut)) {

                Enumeration<JarEntry> entries = jarIn.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String entryName = entry.getName();

                    if (entry.isDirectory() || isSignatureFile(entryName)) {
                        // Signature files describe the original bytes. Once classes are remapped
                        // they no longer match, and Java throws a SecurityException when reading them.
                        continue;
                    }

                    try (InputStream entryIn = jarIn.getInputStream(entry)) {
                        if (entryName.endsWith(".class")) {
                            byte[] remappedBytes = remapClass(readAllBytes(entryIn));
                            String internalName = entryName.substring(0, entryName.length() - ".class".length());
                            String mappedName = map(internalName) + ".class";
                            jarOut.putNextEntry(new JarEntry(mappedName));
                            jarOut.write(remappedBytes);
                            jarOut.closeEntry();
                        } else {
                            jarOut.putNextEntry(new JarEntry(entryName));
                            copyStream(entryIn, jarOut);
                            jarOut.closeEntry();
                        }
                    }
                }
            }

            Files.move(tempJar, outputJar, StandardCopyOption.REPLACE_EXISTING);
            return outputJar;
        } finally {
            Files.deleteIfExists(tempJar);
        }
    }

    private void loadHierarchy(Path inputJar) throws IOException {
        parents.clear();

        try (JarFile jarIn = new JarFile(inputJar.toFile())) {
            Enumeration<JarEntry> entries = jarIn.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String entryName = entry.getName();
                if (entry.isDirectory() || !entryName.endsWith(".class")) {
                    continue;
                }

                byte[] bytes;
                try (InputStream entryIn = jarIn.getInputStream(entry)) {
                    bytes = readAllBytes(entryIn);
                }

                ClassReader reader = new ClassReader(bytes);
                List<String> supers = new ArrayList<>();
                if (reader.getSuperName() != null) {
                    supers.add(reader.getSuperName());
                }
                if (reader.getInterfaces() != null) {
                    Collections.addAll(supers, reader.getInterfaces());
                }
                parents.put(reader.getClassName(), supers);
            }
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

    private byte[] remapClass(byte[] originalBytes) {
        ClassReader reader = new ClassReader(originalBytes);
        ClassWriter writer = new ClassWriter(0);
        ClassVisitor accessFixer = new PackageAccessFixerVisitor(writer);
        ClassRemapper remapper = new ClassRemapper(accessFixer, this);
        reader.accept(remapper, 0);
        return writer.toByteArray();
    }

    private static final class PackageAccessFixerVisitor extends ClassVisitor {
        PackageAccessFixerVisitor(ClassVisitor cv) {
            super(Opcodes.ASM9, cv);
        }

        private static int widenAccess(int access) {
            if ((access & Opcodes.ACC_PRIVATE) != 0) {
                return access;
            }
            // Replace package-private or protected with public
            return (access & ~(Opcodes.ACC_PROTECTED)) | Opcodes.ACC_PUBLIC;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            super.visit(version, widenAccess(access), name, signature, superName, interfaces);
        }

        @Override
        public void visitInnerClass(String name, String outerName, String innerName, int access) {
            super.visitInnerClass(name, outerName, innerName, widenAccess(access));
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            return super.visitField(widenAccess(access), name, descriptor, signature, value);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            // Keep static initializers untouched
            if ("<clinit>".equals(name)) {
                return super.visitMethod(access, name, descriptor, signature, exceptions);
            }
            return super.visitMethod(widenAccess(access), name, descriptor, signature, exceptions);
        }
    }

    private static byte[] readAllBytes(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copyStream(in, out);
        return out.toByteArray();
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }
}
