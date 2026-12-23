package dev.peak885.gradle.wool.tasks.downloading;

import dev.peak885.gradle.wool.http.HttpClient;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Path;

public abstract class DownloadMappingsTask extends DefaultTask {

    @Input
    public abstract Property<String> getGroupId();

    @Input
    public abstract Property<String> getArtifactId();

    @Input
    public abstract Property<String> getMappingsVersion();

    @Input
    @Optional
    public abstract Property<String> getClassifier();

    @OutputFile
    public abstract RegularFileProperty getMappingsJar();

    @TaskAction
    public void run() {
        String group = getGroupId().get();
        String artifact = getArtifactId().get();
        String version = getMappingsVersion().get();
        String classifier = getClassifier().getOrNull();
        Path outputPath = getMappingsJar().get().getAsFile().toPath();

        try (HttpClient httpClient = new HttpClient()) {
            MappingsDownloader downloader = new MappingsDownloader(httpClient);
            downloader.downloadMappings(group, artifact, version, classifier, outputPath);
        } catch (IOException e) {
            throw new GradleException(
                    "Failed to download mappings " + group + ":" + artifact + ":" + version, e
            );
        }
    }
}