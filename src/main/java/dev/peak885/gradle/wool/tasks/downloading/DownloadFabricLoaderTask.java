package dev.peak885.gradle.wool.tasks.downloading;

import blue.endless.jankson.Jankson;
import blue.endless.jankson.JsonArray;
import blue.endless.jankson.JsonElement;
import blue.endless.jankson.JsonObject;
import dev.peak885.gradle.wool.http.HttpClient;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public abstract class DownloadFabricLoaderTask extends DefaultTask {

    private static final String META_BASE = "https://meta.legacyfabric.net/v2/versions/loader/";
    private static final String DEFAULT_MAVEN = "https://repo.legacyfabric.net/";

    @Input
    public abstract Property<String> getMinecraftVersion();

    @Input
    @Optional
    public abstract Property<String> getFabricVersion();

    @OutputDirectory
    public abstract DirectoryProperty getLibrariesDir();

    @TaskAction
    public void run() {
        if (!getFabricVersion().isPresent()) {
            getLogger().lifecycle("No fabricVersion set in wool {}, skipping Legacy Fabric loader download.");
            return;
        }

        String mcVersion = getMinecraftVersion().get();
        String loaderVersion = getFabricVersion().get();
        Path outputDir = getLibrariesDir().get().getAsFile().toPath();
        String profileUrl = META_BASE + mcVersion + "/" + loaderVersion + "/profile/json";

        try {
            Files.createDirectories(outputDir);
            Jankson jankson = Jankson.builder().build();

            try (HttpClient http = new HttpClient()) {
                String profileJson;
                try {
                    profileJson = http.getString(profileUrl);
                } catch (IOException e) {
                    throw new GradleException(
                            "Could not fetch Legacy Fabric loader " + loaderVersion + " for Minecraft " + mcVersion
                                    + " from " + profileUrl
                                    + ". Check valid versions at " + META_BASE + mcVersion, e);
                }

                JsonObject profile = jankson.load(profileJson);
                JsonArray libraries = profile.get(JsonArray.class, "libraries");
                if (libraries == null) {
                    throw new GradleException("No libraries in Legacy Fabric profile for " + loaderVersion);
                }

                int total = 0;
                int downloaded = 0;

                for (JsonElement elem : libraries) {
                    if (!(elem instanceof JsonObject)) {
                        continue;
                    }
                    JsonObject lib = (JsonObject) elem;

                    // Stock Minecraft natives are already handled separately; skip native-only entries.
                    if (lib.containsKey("natives")) {
                        continue;
                    }

                    String name = lib.get(String.class, "name");
                    if (name == null) {
                        continue;
                    }

                    String base = lib.get(String.class, "url");
                    if (base == null || base.isEmpty()) {
                        base = DEFAULT_MAVEN;
                    }
                    if (!base.endsWith("/")) {
                        base = base + "/";
                    }

                    String relPath = mavenPath(name);
                    String fileName = relPath.substring(relPath.lastIndexOf('/') + 1);
                    Path destination = outputDir.resolve(fileName);

                    boolean existedBefore = Files.isRegularFile(destination);
                    // No SHA-1 is given in the profile, so existing files are kept as-is.
                    http.downloadFile(base + relPath, destination, null);

                    total++;
                    if (!existedBefore) {
                        downloaded++;
                    }
                }

                getLogger().lifecycle(
                        "Legacy Fabric loader {} for {} ready in {} ({} libraries, {} newly downloaded).",
                        loaderVersion,
                        mcVersion,
                        outputDir,
                        total,
                        downloaded
                );
            }
        } catch (GradleException e) {
            throw e;
        } catch (Exception e) {
            throw new GradleException("Failed to download Legacy Fabric loader " + loaderVersion, e);
        }
    }

    /**
     * Converts a Maven coordinate (group:artifact:version[:classifier]) into a repository path.
     */
    private static String mavenPath(String coords) {
        String[] parts = coords.split(":");
        if (parts.length < 3) {
            throw new GradleException("Invalid Maven coordinate in Fabric profile: " + coords);
        }
        String group = parts[0].replace('.', '/');
        String artifact = parts[1];
        String version = parts[2];
        String classifier = parts.length >= 4 ? "-" + parts[3] : "";
        String fileName = artifact + "-" + version + classifier + ".jar";
        return group + "/" + artifact + "/" + version + "/" + fileName;
    }
}