package dev.peak885.gradle.wool.tasks.mcp;

import dev.peak885.gradle.wool.tasks.remapping.McpMappingsImporter;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Joins Yarn, SRG and MCP into a tiny v2 file, and packages it as a mappings jar that the
 * existing loader reads. The named column holds MCP names.
 */
public abstract class McpToTinyTask extends DefaultTask {

    @InputFile
    public abstract RegularFileProperty getYarnJar();

    @InputFile
    public abstract RegularFileProperty getStableZip();

    @InputFile
    public abstract RegularFileProperty getSrgZip();

    @OutputFile
    public abstract RegularFileProperty getTinyFile();

    @OutputFile
    public abstract RegularFileProperty getMappingsJar();

    @TaskAction
    public void run() {
        try {
            McpMappingsImporter.Stats stats = McpMappingsImporter.generate(
                    getYarnJar().get().getAsFile().toPath(),
                    getStableZip().get().getAsFile().toPath(),
                    getSrgZip().get().getAsFile().toPath(),
                    getTinyFile().get().getAsFile().toPath(),
                    getMappingsJar().get().getAsFile().toPath()
            );
            getLogger().lifecycle("MCP mappings written to {} ({})", getMappingsJar().get().getAsFile(), stats);
        } catch (IOException e) {
            throw new GradleException("Failed to convert MCP data to tiny mappings", e);
        }
    }
}
