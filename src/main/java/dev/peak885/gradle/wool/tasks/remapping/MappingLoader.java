package dev.peak885.gradle.wool.tasks.remapping;

import net.minecraftforge.srgutils.IMappingFile;
import net.minecraftforge.srgutils.INamedMappingFile;
import org.jetbrains.annotations.NotNull;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Reads a Yarn mappings jar (tiny v2: official, intermediary, named) with srgutils and builds
 * official (obfuscated) -> named (readable) tables for the remapper.
 */
public class MappingLoader {

    public static final String TINY_ENTRY = "mappings/mappings.tiny";

    public static final String OFFICIAL = "official";
    public static final String INTERMEDIARY = "intermediary";
    public static final String NAMED = "named";

    /**
     * Stands in for an empty name column while the file is read. srgutils drops trailing empty
     * columns, which would shift the names of that line, so empty columns are swapped for this
     * character first. Any name equal to it is treated as "not mapped".
     */
    private static final String EMPTY_MARKER = "\uE000";

    public static final class MappingTables {
        private final Map<String, String> classes;
        private final Map<String, String> fields;
        private final Map<String, String> methods;

        public MappingTables(
                @NotNull Map<String, String> classes,
                @NotNull Map<String, String> fields,
                @NotNull Map<String, String> methods
        ) {
            this.classes = Objects.requireNonNull(classes, "classes");
            this.fields = Objects.requireNonNull(fields, "fields");
            this.methods = Objects.requireNonNull(methods, "methods");
        }

        @NotNull
        public Map<String, String> getClasses() {
            return classes;
        }

        @NotNull
        public Map<String, String> getFields() {
            return fields;
        }

        @NotNull
        public Map<String, String> getMethods() {
            return methods;
        }

        /**
         * Maps a class name. Yarn leaves some inner classes (e.g. "a$1") out of the file. Those
         * take their enclosing class's mapped name plus their own suffix, the same rule Loom uses.
         */
        @NotNull
        public String mapClass(@NotNull String internalName) {
            String mapped = resolveClass(internalName);
            return mapped != null ? mapped : internalName;
        }

        private String resolveClass(String name) {
            String known = classes.get(name);
            if (known != null) {
                return known;
            }
            int dollar = name.lastIndexOf('$');
            if (dollar <= 0) {
                return null;
            }
            String outer = resolveClass(name.substring(0, dollar));
            return outer == null ? null : outer + name.substring(dollar);
        }
    }

    @NotNull
    public MappingTables loadFromYarnJar(@NotNull Path mappingsJar) throws IOException {
        Objects.requireNonNull(mappingsJar, "mappingsJar");

        INamedMappingFile file;
        try (JarFile jar = new JarFile(mappingsJar.toFile())) {
            JarEntry entry = jar.getJarEntry(TINY_ENTRY);
            if (entry == null) {
                throw new IOException("Missing " + TINY_ENTRY + " in " + mappingsJar);
            }
            try (InputStream in = jar.getInputStream(entry)) {
                file = INamedMappingFile.load(new ByteArrayInputStream(markEmptyColumns(in)));
            }
        }

        List<String> namespaces = file.getNames();
        if (!namespaces.contains(OFFICIAL)) {
            throw new IOException(mappingsJar + " has no '" + OFFICIAL + "' namespace: " + namespaces);
        }

        Map<String, String> classes = new HashMap<>();
        Map<String, String> fields = new HashMap<>();
        Map<String, String> methods = new HashMap<>();

        // Named is preferred. Intermediary only fills in what named leaves empty.
        if (namespaces.contains(NAMED)) {
            collect(file.getMap(OFFICIAL, NAMED), classes, fields, methods);
        }
        if (namespaces.contains(INTERMEDIARY)) {
            collect(file.getMap(OFFICIAL, INTERMEDIARY), classes, fields, methods);
        }

        return new MappingTables(classes, fields, methods);
    }

    /**
     * Replaces every empty name column (after the first) with {@link #EMPTY_MARKER} so srgutils
     * keeps the column positions of each line. Leading tabs (indentation) are left alone.
     */
    private static byte[] markEmptyColumns(InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String header = reader.readLine();
        if (header == null) {
            throw new IOException("Empty tiny mappings file");
        }

        StringBuilder out = new StringBuilder(header).append('\n');
        String line;
        while ((line = reader.readLine()) != null) {
            int indent = 0;
            while (indent < line.length() && line.charAt(indent) == '\t') {
                indent++;
            }
            String[] cols = line.substring(indent).split("\t", -1);
            for (int i = 1; i < cols.length; i++) {
                if (cols[i].isEmpty()) {
                    cols[i] = EMPTY_MARKER;
                }
            }
            out.append(repeatTabs(indent)).append(String.join("\t", cols)).append('\n');
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String repeatTabs(int count) {
        StringBuilder tabs = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            tabs.append('\t');
        }
        return tabs.toString();
    }

    /** Adds every usable name from one official -> target map, without overwriting earlier entries. */
    private static void collect(
            IMappingFile map,
            Map<String, String> classes,
            Map<String, String> fields,
            Map<String, String> methods
    ) {
        for (IMappingFile.IClass cls : map.getClasses()) {
            String owner = cls.getOriginal();
            String mappedOwner = cls.getMapped();
            if (isEmpty(owner) || isEmpty(mappedOwner)) {
                continue;
            }
            classes.putIfAbsent(owner, mappedOwner);

            for (IMappingFile.IField field : cls.getFields()) {
                if (isEmpty(field.getOriginal()) || isEmpty(field.getMapped()) || isEmpty(field.getDescriptor())) {
                    continue;
                }
                fields.putIfAbsent(owner + "." + field.getOriginal() + ":" + field.getDescriptor(), field.getMapped());
            }

            for (IMappingFile.IMethod method : cls.getMethods()) {
                if (isEmpty(method.getOriginal()) || isEmpty(method.getMapped()) || isEmpty(method.getDescriptor())) {
                    continue;
                }
                methods.putIfAbsent(owner + "." + method.getOriginal() + method.getDescriptor(), method.getMapped());
            }
        }
    }

    @NotNull
    public MappingTables loadMappingTables(
            @NotNull Path mappingsJar,
            @NotNull String fromNs,
            @NotNull String toNs
    ) throws IOException {
        Objects.requireNonNull(mappingsJar, "mappingsJar");
        Objects.requireNonNull(fromNs, "fromNs");
        Objects.requireNonNull(toNs, "toNs");

        INamedMappingFile file;
        try (JarFile jar = new JarFile(mappingsJar.toFile())) {
            JarEntry entry = jar.getJarEntry(TINY_ENTRY);
            if (entry == null) {
                throw new IOException("Missing " + TINY_ENTRY + " in " + mappingsJar);
            }
            try (InputStream in = jar.getInputStream(entry)) {
                file = INamedMappingFile.load(new ByteArrayInputStream(markEmptyColumns(in)));
            }
        }

        List<String> namespaces = file.getNames();
        if (!namespaces.contains(fromNs)) {
            throw new IOException(mappingsJar + " has no '" + fromNs + "' namespace: " + namespaces);
        }
        if (!namespaces.contains(toNs)) {
            throw new IOException(mappingsJar + " has no '" + toNs + "' namespace: " + namespaces);
        }

        Map<String, String> classes = new HashMap<>();
        Map<String, String> fields = new HashMap<>();
        Map<String, String> methods = new HashMap<>();

        collect(file.getMap(fromNs, toNs), classes, fields, methods);
        return new MappingTables(classes, fields, methods);
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty() || EMPTY_MARKER.equals(value);
    }
}
