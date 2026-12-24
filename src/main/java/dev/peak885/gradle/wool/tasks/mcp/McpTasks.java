package dev.peak885.gradle.wool.tasks.mcp;

import org.gradle.api.Project;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;

import java.io.File;
import java.nio.file.Path;

/**
 * Registers the MCP tasks. Outputs live under the Wool cache:
 * {@code mcp/} for the downloaded zips, and {@code mcp-<version>-mappings.jar} for the result.
 */
public final class McpTasks {

    public static final String DOWNLOAD_TASK = "downloadMcp";
    public static final String CONVERT_TASK = "mcpToTiny";

    private McpTasks() {
    }

    /**
     * @param yarnJar provider for the Yarn mappings jar, e.g. {@code woolCache/yarn-1.8.9+build.604.jar}
     */
    public static void register(
            Project project,
            Provider<String> minecraftVersion,
            Provider<File> yarnJar,
            Path woolCache
    ) {
        Path mcpDir = woolCache.resolve("mcp");

        Provider<File> stableZip = minecraftVersion.map(v ->
                mcpDir.resolve(McpSource.forMinecraft(v).stableFileName).toFile());
        Provider<File> srgZip = minecraftVersion.map(v ->
                mcpDir.resolve(McpSource.forMinecraft(v).srgFileName).toFile());
        Provider<File> tinyFile = minecraftVersion.map(v ->
                mcpDir.resolve("mcp-" + v + ".tiny").toFile());
        Provider<File> mappingsJar = minecraftVersion.map(v ->
                woolCache.resolve("mcp-" + v + "-mappings.jar").toFile());

        project.getTasks().register(DOWNLOAD_TASK, DownloadMcpTask.class, task -> {
            task.setGroup("wool");
            task.setDescription("Downloads MCP stable data and SRG for the configured Minecraft version.");
            task.getMinecraftVersion().set(minecraftVersion);
            task.getStableZip().fileProvider(stableZip);
            task.getSrgZip().fileProvider(srgZip);
        });

        project.getTasks().register(CONVERT_TASK, McpToTinyTask.class, task -> {
            task.setGroup("wool");
            task.setDescription("Converts Yarn, SRG and MCP data into an MCP mappings jar.");
            task.dependsOn(DOWNLOAD_TASK, "downloadMappings");
            task.getYarnJar().fileProvider(yarnJar);
            task.getStableZip().fileProvider(stableZip);
            task.getSrgZip().fileProvider(srgZip);
            task.getTinyFile().fileProvider(tinyFile);
            task.getMappingsJar().fileProvider(mappingsJar);
        });
    }
}
