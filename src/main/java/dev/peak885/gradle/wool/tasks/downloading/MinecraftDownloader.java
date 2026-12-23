
package dev.peak885.gradle.wool.tasks.downloading;

import blue.endless.jankson.Jankson;
import blue.endless.jankson.JsonArray;
import blue.endless.jankson.JsonObject;
import blue.endless.jankson.JsonPrimitive;
import blue.endless.jankson.api.SyntaxError;
import dev.peak885.gradle.wool.http.HttpClient;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

public class MinecraftDownloader {

    public static final String VERSION_MANIFEST_V2_URL =
            "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";

    private final HttpClient httpClient;
    private final Jankson jankson;

    public MinecraftDownloader(
            @NotNull HttpClient httpClient,
            @NotNull Jankson jankson
    ) {
        this.httpClient = Objects.requireNonNull(httpClient);
        this.jankson = Objects.requireNonNull(jankson);
    }

    @NotNull
    public Path downloadClientJar(
            @NotNull String minecraftVersion,
            @NotNull Path cacheDir
    ) throws IOException, SyntaxError {

        Files.createDirectories(cacheDir);

        JsonObject manifest = jankson.load(
                httpClient.getString(VERSION_MANIFEST_V2_URL)
        );

        JsonArray versions = manifest.get(JsonArray.class, "versions");

        if (versions == null) {
            throw new IOException("Minecraft manifest missing versions array");
        }

        String versionJsonUrl = null;

        for (int i = 0; i < versions.size(); i++) {
            JsonObject entry = versions.get(JsonObject.class, i);

            if (entry == null) {
                continue;
            }

            if (minecraftVersion.equals(getString(entry, "id"))) {
                versionJsonUrl = getString(entry, "url");
                break;
            }
        }

        if (versionJsonUrl == null || versionJsonUrl.isEmpty()) {
            throw new IOException(
                    "Minecraft version not found: " + minecraftVersion
            );
        }

        JsonObject versionJson = jankson.load(
                httpClient.getString(versionJsonUrl)
        );

        JsonObject downloads = versionJson.get(JsonObject.class, "downloads");

        JsonObject client = downloads != null
                ? downloads.get(JsonObject.class, "client")
                : null;

        if (client == null) {
            throw new IOException(
                    "Missing downloads.client for " + minecraftVersion
            );
        }

        String clientUrl = getString(client, "url");
        String expectedSha1 = getString(client, "sha1");

        if (clientUrl == null || clientUrl.isEmpty()) {
            throw new IOException("Missing client download URL");
        }

        if (expectedSha1 == null || expectedSha1.isEmpty()) {
            throw new IOException("Missing client SHA-1 checksum");
        }

        Path clientJar = cacheDir.resolve(
                "minecraft-" + minecraftVersion + "-client.jar"
        );

        return httpClient.downloadFile(
                clientUrl,
                clientJar,
                expectedSha1
        );
    }

    @NotNull
    public static String getString(
            @NotNull JsonObject object,
            @NotNull String key
    ) {
        JsonPrimitive primitive = object.get(JsonPrimitive.class, key);

        if (primitive == null || primitive.getValue() == null) {
            return null;
        }

        return primitive.getValue().toString();
    }
}
