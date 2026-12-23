package dev.peak885.gradle.wool.tasks.downloading;

import blue.endless.jankson.Jankson;
import blue.endless.jankson.api.SyntaxError;
import dev.peak885.gradle.wool.http.HttpClient;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public abstract class DownloadMinecraftTask extends DefaultTask {

    @Input
    public abstract Property<String> getMinecraftVersion();

    @OutputFile
    public abstract RegularFileProperty getClientJar();

    @TaskAction
    public void run() {
        String version = getMinecraftVersion().get();
        Path outputPath = getClientJar().get().getAsFile().toPath();
        Path cacheDir = outputPath.getParent();

        Jankson jankson = Jankson.builder().build();

        try (HttpClient httpClient = new HttpClient()) {
            MinecraftDownloader downloader = new MinecraftDownloader(httpClient, jankson);
            Path downloaded = downloader.downloadClientJar(version, cacheDir);
            if (!downloaded.equals(outputPath)) {
                Files.copy(downloaded, outputPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | SyntaxError e) {
            throw new GradleException("Failed to download Minecraft " + version + " client jar", e);
        }
    }
}