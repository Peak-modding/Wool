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
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public abstract class DownloadMinecraftLibrariesTask extends DefaultTask {

    private static final String VERSION_MANIFEST_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";

    @Input
    public abstract Property<String> getMinecraftVersion();

    @OutputDirectory
    public abstract DirectoryProperty getLibrariesDir();

    @TaskAction
    public void run() {
        String targetVersion = getMinecraftVersion().get();
        Path outputDir = getLibrariesDir().get().getAsFile().toPath();

        try {
            Files.createDirectories(outputDir);
            Jankson jankson = Jankson.builder().build();
            String currentOs = detectOsName();
            int downloaded = 0;

            try (HttpClient http = new HttpClient()) {
                String manifestJson = http.getString(VERSION_MANIFEST_URL);
                JsonObject manifestObj = jankson.load(manifestJson);
                String versionUrl = findVersionUrl(manifestObj, targetVersion);
                if (versionUrl == null) {
                    throw new GradleException("Minecraft version not found in manifest: " + targetVersion);
                }

                String versionJson = http.getString(versionUrl);
                JsonObject versionObj = jankson.load(versionJson);
                JsonArray libraries = versionObj.get(JsonArray.class, "libraries");
                if (libraries == null) {
                    throw new GradleException("No 'libraries' array in version metadata for " + targetVersion);
                }

                for (JsonElement elem : libraries) {
                    if (!(elem instanceof JsonObject)) {
                        continue;
                    }
                    JsonObject lib = (JsonObject) elem;
                    if (!isAllowedForOs(lib.get(JsonArray.class, "rules"), currentOs)) {
                        continue;
                    }

                    JsonObject downloads = lib.get(JsonObject.class, "downloads");
                    if (downloads == null) {
                        continue;
                    }

                    JsonObject artifact = downloads.get(JsonObject.class, "artifact");
                    if (artifact != null) {
                        if (downloadArtifact(http, artifact, outputDir)) {
                            downloaded++;
                        }
                    }

                    String nativeClassifier = resolveNativeClassifier(lib.get(JsonObject.class, "natives"), currentOs);
                    JsonObject classifiers = downloads.get(JsonObject.class, "classifiers");
                    if (nativeClassifier != null && classifiers != null) {
                        JsonObject nativeArtifact = classifiers.get(JsonObject.class, nativeClassifier);
                        if (nativeArtifact != null && downloadArtifact(http, nativeArtifact, outputDir)) {
                            downloaded++;
                        }
                    }
                }
            }

            getLogger().lifecycle(
                    "Minecraft {} libraries ready in {} ({} newly downloaded).",
                    targetVersion,
                    outputDir,
                    downloaded
            );
        } catch (GradleException e) {
            throw e;
        } catch (Exception e) {
            throw new GradleException("Failed to download Minecraft libraries for " + targetVersion, e);
        }
    }

    private static boolean downloadArtifact(
            HttpClient http,
            JsonObject artifactObj,
            Path outputDir
    ) throws Exception {
        String url = artifactObj.get(String.class, "url");
        String path = artifactObj.get(String.class, "path");
        String sha1 = artifactObj.get(String.class, "sha1");
        if (url == null || path == null) {
            return false;
        }

        Path destination = outputDir.resolve(path);
        boolean existedBefore = Files.isRegularFile(destination);
        http.downloadFile(url, destination, sha1);
        return !existedBefore;
    }

    private static String resolveNativeClassifier(JsonObject nativesObj, String currentOs) {
        if (nativesObj == null) {
            return null;
        }
        String classifier = nativesObj.get(String.class, currentOs);
        if (classifier == null) {
            return null;
        }
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String bits = (arch.contains("64") || arch.contains("aarch64")) ? "64" : "32";
        return classifier.replace("${arch}", bits);
    }

    private static String findVersionUrl(JsonObject manifestObj, String targetVersion) {
        JsonArray versions = manifestObj.get(JsonArray.class, "versions");
        if (versions == null) {
            return null;
        }
        for (JsonElement elem : versions) {
            if (!(elem instanceof JsonObject)) {
                continue;
            }
            JsonObject entry = (JsonObject) elem;
            if (targetVersion.equals(entry.get(String.class, "id"))) {
                return entry.get(String.class, "url");
            }
        }
        return null;
    }

    private static boolean isAllowedForOs(JsonArray rules, String currentOs) {
        if (rules == null || rules.isEmpty()) {
            return true;
        }
        boolean allowed = false;

        for (JsonElement elem : rules) {
            if (!(elem instanceof JsonObject)) {
                continue;
            }
            JsonObject rule = (JsonObject) elem;
            String action = rule.get(String.class, "action");
            JsonObject osObj = rule.get(JsonObject.class, "os");

            boolean matches = true;
            if (osObj != null) {
                String requiredOs = osObj.get(String.class, "name");
                if (requiredOs != null && !requiredOs.equalsIgnoreCase(currentOs)) {
                    matches = false;
                }
            }

            if (matches) {
                allowed = "allow".equalsIgnoreCase(action);
            }
        }
        return allowed;
    }

    private static String detectOsName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "windows";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            return "osx";
        }
        return "linux";
    }
}