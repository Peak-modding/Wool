package dev.peak885.gradle.wool.tasks.downloading;

import dev.peak885.gradle.wool.http.HttpClient;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

public class MappingsDownloader {

    public static final String LEGACY_FABRIC_MAVEN_URL =
            "https://maven.legacyfabric.net/";

    private final HttpClient httpClient;
    private final String repoUrl;

    public MappingsDownloader(@NotNull HttpClient httpClient) {
        this(httpClient, LEGACY_FABRIC_MAVEN_URL);
    }

    public MappingsDownloader(
            @NotNull HttpClient httpClient,
            @NotNull String repoUrl
    ) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        Objects.requireNonNull(repoUrl, "repoUrl");
        this.repoUrl = repoUrl.endsWith("/") ? repoUrl : repoUrl + "/";
    }

    @NotNull
    public String buildMappingsUrl(
            @NotNull String groupId,
            @NotNull String artifactId,
            @NotNull String version,
            @Nullable String classifier,
            @NotNull String extension
    ) {
        String groupPath = groupId.replace('.', '/');
        String classifierSuffix = (classifier != null && !classifier.trim().isEmpty())
                ? "-" + classifier.trim()
                : "";
        String fileName = artifactId + "-" + version + classifierSuffix + "." + extension;
        return repoUrl + groupPath + "/" + artifactId + "/" + version + "/" + fileName;
    }

    @NotNull
    public Path downloadMappings(
            @NotNull String groupId,
            @NotNull String artifactId,
            @NotNull String version,
            @Nullable String classifier,
            @NotNull Path destination
    ) throws IOException {
        Objects.requireNonNull(groupId, "groupId");
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(version, "version");
        Objects.requireNonNull(destination, "destination");

        String jarUrl = buildMappingsUrl(groupId, artifactId, version, classifier, "jar");
        String expectedSha1 = fetchSha1IfPresent(jarUrl + ".sha1");
        return httpClient.downloadFile(jarUrl, destination, expectedSha1);
    }

    @Nullable
    private String fetchSha1IfPresent(@NotNull String sha1Url) {
        try {
            String content = httpClient.getString(sha1Url).trim();
            if (content.isEmpty()) {
                return null;
            }
            String candidate = content.split("\\s+")[0];
            return candidate.matches("(?i)[0-9a-f]{40}") ? candidate : null;
        } catch (IOException ignored) {
            return null;
        }
    }
}