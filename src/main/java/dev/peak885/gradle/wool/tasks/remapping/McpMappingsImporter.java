package dev.peak885.gradle.wool.tasks.remapping;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Builds an MCP mappings jar for a Minecraft version.
 *
 * <p>Joins three sources by official (obfuscated) name:
 * <ul>
 *   <li>Yarn's tiny file, for official to intermediary names and official descriptors.</li>
 *   <li>Forge's {@code joined.srg}, for official to SRG names.</li>
 *   <li>MCP's {@code fields.csv} and {@code methods.csv}, for SRG to MCP names.</li>
 * </ul>
 * The output is a tiny v2 file with {@code official}, {@code intermediary} and {@code named}
 * columns, where {@code named} holds the MCP names. It is packaged as
 * {@code mappings/mappings.tiny} in a jar that {@link MappingLoader} reads unchanged.
 */
public final class McpMappingsImporter {

    static final String TINY_ENTRY = "mappings/mappings.tiny";
    static final String SRG_ENTRY = "joined.srg";
    static final String FIELDS_CSV = "fields.csv";
    static final String METHODS_CSV = "methods.csv";

    public static final class Stats {
        public int classes;
        public int fieldsMcp;
        public int fieldsSrgFallback;
        public int methodsMcp;
        public int methodsSrgFallback;
        public int methodsYarnFallback;

        @Override
        public String toString() {
            return "classes=" + classes
                    + " fieldsMcp=" + fieldsMcp
                    + " fieldsSrgFallback=" + fieldsSrgFallback
                    + " methodsMcp=" + methodsMcp
                    + " methodsSrgFallback=" + methodsSrgFallback
                    + " methodsYarnFallback=" + methodsYarnFallback;
        }
    }

    private McpMappingsImporter() {
    }

    /**
     * Writes the tiny file and the mappings jar.
     *
     * @param yarnJar     Yarn mappings jar containing {@code mappings/mappings.tiny}
     * @param mcpStable   MCP stable zip containing {@code fields.csv} and {@code methods.csv}
     * @param srgZip      SRG zip containing {@code joined.srg}
     * @param outTiny     path for the tiny file
     * @param outJar      path for the mappings jar
     */
    public static Stats generate(Path yarnJar, Path mcpStable, Path srgZip, Path outTiny, Path outJar)
            throws IOException {

        List<YarnClass> yarn = readYarn(readZipEntry(yarnJar, TINY_ENTRY));
        Map<String, String> mcpFields = readMcpCsv(readZipEntry(mcpStable, FIELDS_CSV));
        Map<String, String> mcpMethods = readMcpCsv(readZipEntry(mcpStable, METHODS_CSV));
        Srg srg = readSrg(readZipEntry(srgZip, SRG_ENTRY));

        Stats stats = new Stats();
        StringBuilder out = new StringBuilder();
        out.append("tiny\t2\t0\tofficial\tintermediary\tnamed\n");

        for (YarnClass c : yarn) {
            String named = srg.classes.get(c.official);
            if (named == null) {
                named = c.yarnNamed;
            } else {
                stats.classes++;
            }
            out.append("c\t").append(c.official).append('\t')
                    .append(c.intermediary).append('\t').append(named).append('\n');

            for (YarnMember m : c.members) {
                if (m.field) {
                    String srgName = srg.fields.get(key(c.official, m.official));
                    String mcpName;
                    if (srgName == null) {
                        mcpName = m.yarnNamed;
                        stats.fieldsSrgFallback++;
                    } else if (mcpFields.containsKey(srgName)) {
                        mcpName = mcpFields.get(srgName);
                        stats.fieldsMcp++;
                    } else {
                        mcpName = srgName;
                        stats.fieldsSrgFallback++;
                    }
                    out.append("\tf\t").append(m.desc).append('\t').append(m.official).append('\t')
                            .append(m.intermediary).append('\t').append(mcpName).append('\n');
                } else {
                    String srgName = srg.methods.get(key(c.official, m.official, m.desc));
                    String mcpName;
                    if (srgName == null) {
                        mcpName = m.yarnNamed;
                        stats.methodsYarnFallback++;
                    } else if (mcpMethods.containsKey(srgName)) {
                        mcpName = mcpMethods.get(srgName);
                        stats.methodsMcp++;
                    } else {
                        mcpName = srgName;
                        stats.methodsSrgFallback++;
                    }
                    out.append("\tm\t").append(m.desc).append('\t').append(m.official).append('\t')
                            .append(m.intermediary).append('\t').append(mcpName).append('\n');
                }
            }
        }

        byte[] bytes = out.toString().getBytes(StandardCharsets.UTF_8);
        writeFile(outTiny, bytes);
        writeJar(outJar, bytes);
        return stats;
    }

    // ---- Yarn tiny v2 ----

    private static final class YarnClass {
        final String official;
        final String intermediary;
        final String yarnNamed;
        final List<YarnMember> members = new ArrayList<>();

        YarnClass(String official, String intermediary, String yarnNamed) {
            this.official = official;
            this.intermediary = intermediary;
            this.yarnNamed = yarnNamed;
        }
    }

    private static final class YarnMember {
        final boolean field;
        final String desc;
        final String official;
        final String intermediary;
        final String yarnNamed;

        YarnMember(boolean field, String desc, String official, String intermediary, String yarnNamed) {
            this.field = field;
            this.desc = desc;
            this.official = official;
            this.intermediary = intermediary;
            this.yarnNamed = yarnNamed;
        }
    }

    private static List<YarnClass> readYarn(byte[] data) throws IOException {
        List<YarnClass> classes = new ArrayList<>();
        YarnClass current = null;
        String[] lines = new String(data, StandardCharsets.UTF_8).split("\\r?\\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int depth = 0;
            while (depth < line.length() && line.charAt(depth) == '\t') {
                depth++;
            }
            String[] p = line.substring(depth).split("\t", -1);
            if (depth == 0 && p[0].equals("c")) {
                requireColumns(p, 4, line);
                current = new YarnClass(p[1], p[2], p[3]);
                classes.add(current);
            } else if (depth == 1 && (p[0].equals("f") || p[0].equals("m"))) {
                if (current == null) {
                    throw new IOException("Member before class in Yarn tiny: " + line);
                }
                requireColumns(p, 5, line);
                current.members.add(new YarnMember(p[0].equals("f"), p[1], p[2], p[3], p[4]));
            }
        }
        return classes;
    }

    // ---- MCP CSV (Apache Commons CSV) ----

    private static Map<String, String> readMcpCsv(byte[] data) throws IOException {
        Map<String, String> names = new HashMap<>();
        try (CSVParser parser = CSVFormat.DEFAULT.withFirstRecordAsHeader()
                .parse(new InputStreamReader(new ByteArrayInputStream(data), StandardCharsets.UTF_8))) {
            for (CSVRecord record : parser) {
                names.put(record.get("searge"), record.get("name"));
            }
        }
        return names;
    }

    // ---- joined.srg ----

    private static final class Srg {
        final Map<String, String> classes = new HashMap<>();   // official -> srg/MCP class name
        final Map<String, String> fields = new HashMap<>();    // official owner, name -> srg name
        final Map<String, String> methods = new HashMap<>();   // official owner, name, desc -> srg name
    }

    private static Srg readSrg(byte[] data) throws IOException {
        Srg srg = new Srg();
        for (String raw : new String(data, StandardCharsets.UTF_8).split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] p = line.split(" ");
            if (p[0].equals("CL:")) {
                requireColumns(p, 3, line);
                srg.classes.put(p[1], p[2]);
            } else if (p[0].equals("FD:")) {
                requireColumns(p, 3, line);
                int slash = p[1].lastIndexOf('/');
                String owner = p[1].substring(0, slash);
                String name = p[1].substring(slash + 1);
                srg.fields.put(key(owner, name), lastSegment(p[2]));
            } else if (p[0].equals("MD:")) {
                requireColumns(p, 4, line);
                int slash = p[1].lastIndexOf('/');
                String owner = p[1].substring(0, slash);
                String name = p[1].substring(slash + 1);
                srg.methods.put(key(owner, name, p[2]), lastSegment(p[3]));
            }
        }
        return srg;
    }

    // ---- helpers ----

    private static String key(String... parts) {
        return String.join("\t", parts);
    }

    private static String lastSegment(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static void requireColumns(String[] p, int count, String line) throws IOException {
        if (p.length < count) {
            throw new IOException("Malformed mapping line (expected " + count + " columns): " + line);
        }
    }

    private static byte[] readZipEntry(Path zipPath, String entryName) throws IOException {
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            ZipEntry entry = zip.getEntry(entryName);
            if (entry == null) {
                throw new IOException("Missing " + entryName + " in " + zipPath);
            }
            try (java.io.InputStream in = zip.getInputStream(entry)) {
                return readAll(in);
            }
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void writeFile(Path path, byte[] bytes) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.write(path, bytes);
    }

    private static void writeJar(Path jarPath, byte[] tinyBytes) throws IOException {
        if (jarPath.getParent() != null) {
            Files.createDirectories(jarPath.getParent());
        }
        try (OutputStream os = Files.newOutputStream(jarPath);
             ZipOutputStream zip = new ZipOutputStream(os)) {
            zip.putNextEntry(new ZipEntry(TINY_ENTRY));
            zip.write(tinyBytes);
            zip.closeEntry();
        }
    }

    /**
     * Command line usage: {@code McpMappingsImporter <yarn.jar> <mcp_stable.zip> <mcp-srg.zip> <outDir>}.
     * Writes {@code mcp.tiny} and {@code mcp-mappings.jar} into {@code outDir}.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            System.err.println("usage: McpMappingsImporter <yarn.jar> <mcp_stable.zip> <mcp-srg.zip> <outDir>");
            System.exit(1);
        }
        Path outDir = Paths.get(args[3]);
        Stats stats = generate(
                Paths.get(args[0]),
                Paths.get(args[1]),
                Paths.get(args[2]),
                outDir.resolve("mcp.tiny"),
                outDir.resolve("mcp-mappings.jar")
        );
        System.out.println(stats);
    }
}
