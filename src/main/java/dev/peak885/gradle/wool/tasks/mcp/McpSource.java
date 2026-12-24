package dev.peak885.gradle.wool.tasks.mcp;

import org.gradle.api.GradleException;

/**
 * Where to download MCP data for a Minecraft version. Only 1.8.9 is known so far.
 */
public final class McpSource {

    public final String minecraftVersion;
    public final String stableUrl;
    public final String srgUrl;
    public final String stableFileName;
    public final String srgFileName;

    private McpSource(String minecraftVersion, String stableUrl, String srgUrl,
                      String stableFileName, String srgFileName) {
        this.minecraftVersion = minecraftVersion;
        this.stableUrl = stableUrl;
        this.srgUrl = srgUrl;
        this.stableFileName = stableFileName;
        this.srgFileName = srgFileName;
    }

    public static McpSource forMinecraft(String minecraftVersion) {
        if ("1.8.9".equals(minecraftVersion)) {
            return new McpSource(
                    minecraftVersion,
                    "https://maven.minecraftforge.net/releases/de/oceanlabs/mcp/mcp_stable/22-1.8.9/mcp_stable-22-1.8.9.zip",
                    "http://export.mcpbot.golde.org/mcp/1.8.9/mcp-1.8.9-srg.zip",
                    "mcp_stable-22-1.8.9.zip",
                    "mcp-1.8.9-srg.zip"
            );
        }
        throw new GradleException("No MCP data configured for Minecraft " + minecraftVersion
                + ". Only 1.8.9 is supported so far.");
    }
}
