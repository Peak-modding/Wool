package dev.peak885.gradle.wool.tasks.mcp;

import dev.peak885.gradle.wool.http.HttpClient;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Downloads the MCP stable name data (fields.csv, methods.csv) and the SRG zip (joined.srg).
 * Files already in the cache are reused by {@link HttpClient}.
 */
public abstract class DownloadMcpTask extends DefaultTask {

    @Input
    public abstract Property<String> getMinecraftVersion();

    @OutputFile
    public abstract RegularFileProperty getStableZip();

    @OutputFile
    public abstract RegularFileProperty getSrgZip();

    @TaskAction
    public void run() {
        McpSource source = McpSource.forMinecraft(getMinecraftVersion().get());
        Path stable = getStableZip().get().getAsFile().toPath();
        Path srg = getSrgZip().get().getAsFile().toPath();

        try (HttpClient http = new HttpClient()) {
            http.downloadFile(source.stableUrl, stable, null);
            http.downloadFile(source.srgUrl, srg, null);
        } catch (IOException e) {
            throw new GradleException("Failed to download MCP data for " + source.minecraftVersion, e);
        }

        getLogger().lifecycle("MCP data for {} ready: {}, {}", source.minecraftVersion, stable, srg);
    }
}
