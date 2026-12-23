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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public abstract class DownloadMinecraftAssetsTask extends DefaultTask {

    private static final String VERSION_MANIFEST_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
    private static final String ASSET_BASE_URL =
            "https://resources.download.minecraft.net/";

    @Input
    public abstract Property<String> getMinecraftVersion();

    @OutputDirectory
    public abstract DirectoryProperty getAssetsDir();

    @TaskAction
    public void run() {
        String targetVersion = getMinecraftVersion().get();
        Path assetsRoot = getAssetsDir().get().getAsFile().toPath();
        Path indexesDir = assetsRoot.resolve("indexes");
        Path objectsDir = assetsRoot.resolve("objects");

        try {
            Files.createDirectories(indexesDir);
            Files.createDirectories(objectsDir);
            Jankson jankson = Jankson.builder().build();

            try (HttpClient http = new HttpClient()) {
                JsonObject manifest = jankson.load(http.getString(VERSION_MANIFEST_URL));
                String versionUrl = findVersionUrl(manifest, targetVersion);
                if (versionUrl == null) {
                    throw new GradleException("Minecraft version not found in manifest: " + targetVersion);
                }

                JsonObject versionObj = jankson.load(http.getString(versionUrl));
                JsonObject assetIndex = versionObj.get(JsonObject.class, "assetIndex");
                if (assetIndex == null) {
                    throw new GradleException("No assetIndex in version metadata for " + targetVersion);
                }

                String indexId = assetIndex.get(String.class, "id");
                String indexUrl = assetIndex.get(String.class, "url");
                String indexSha1 = assetIndex.get(String.class, "sha1");

                Path indexFile = indexesDir.resolve(indexId + ".json");
                http.downloadFile(indexUrl, indexFile, indexSha1);

                String indexJson = new String(Files.readAllBytes(indexFile), StandardCharsets.UTF_8);
                JsonObject indexObj = jankson.load(indexJson);
                JsonObject objects = indexObj.get(JsonObject.class, "objects");
                if (objects == null) {
                    throw new GradleException("No objects map in asset index " + indexId);
                }

                int total = objects.size();
                int checked = 0;
                int downloaded = 0;

                for (String name : objects.keySet()) {
                    checked++;
                    JsonObject entry = objects.get(JsonObject.class, name);
                    if (entry == null) {
                        continue;
                    }
                    String hash = entry.get(String.class, "hash");
                    if (hash == null || hash.length() < 2) {
                        continue;
                    }

                    String prefix = hash.substring(0, 2);
                    Path destination = objectsDir.resolve(prefix).resolve(hash);
                    boolean existedBefore = Files.isRegularFile(destination);

                    // The asset hash is the SHA-1 of the file, so downloadFile
                    // verifies it and skips files that are already correct.
                    http.downloadFile(ASSET_BASE_URL + prefix + "/" + hash, destination, hash);

                    if (!existedBefore) {
                        downloaded++;
                    }
                    if (checked % 250 == 0) {
                        getLogger().lifecycle("Assets: {}/{} checked", checked, total);
                    }
                }

                getLogger().lifecycle(
                        "Minecraft {} assets ready in {} (index {}, {} newly downloaded of {}).",
                        targetVersion,
                        assetsRoot,
                        indexId,
                        downloaded,
                        total
                );
            }
        } catch (GradleException e) {
            throw e;
        } catch (Exception e) {
            throw new GradleException("Failed to download Minecraft assets for " + targetVersion, e);
        }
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
}