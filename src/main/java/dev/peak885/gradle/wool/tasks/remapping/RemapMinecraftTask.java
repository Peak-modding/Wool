package dev.peak885.gradle.wool.tasks.remapping;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Path;

public abstract class RemapMinecraftTask extends DefaultTask {

    @InputFile
    public abstract RegularFileProperty getInputJar();

    @InputFile
    public abstract RegularFileProperty getMappingsJar();

    @OutputFile
    public abstract RegularFileProperty getOutputJar();

    @TaskAction
    public void run() {
        Path inputJar = getInputJar().get().getAsFile().toPath();
        Path mappingsJar = getMappingsJar().get().getAsFile().toPath();
        Path outputJar = getOutputJar().get().getAsFile().toPath();

        try {
            MappingLoader.MappingTables tables = new MappingLoader().loadFromYarnJar(mappingsJar);
            new AsmJarRemapper(tables).remapJar(inputJar, outputJar);
        } catch (IOException e) {
            throw new GradleException("Failed to remap Minecraft JAR using " + mappingsJar, e);
        }
    }
}