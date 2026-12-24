package dev.peak885.gradle.wool;

import dev.peak885.gradle.wool.extensions.MixinExtension;
import dev.peak885.gradle.wool.extensions.WoolExtension;
import dev.peak885.gradle.wool.tasks.downloading.*;
import dev.peak885.gradle.wool.tasks.remapping.*;
import dev.peak885.gradle.wool.tasks.run.RunClientTask;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.jvm.tasks.Jar;
import org.tinylog.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.stream.Stream;

public class WoolPlugin implements Plugin<Project> {

    public static final String VERSION = "0.1.0-dev";

    private static final String VANILLA_MAIN_CLASS =
            "net.minecraft.client.main.Main";

    private static final String FABRIC_MAIN_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClient";

    @Override
    public void apply(Project project) {
        project.getLogger().lifecycle("Wool " + VERSION + " initializing...");

        WoolExtension extension = project.getExtensions().create(
                "wool",
                WoolExtension.class,
                project,
                project.getObjects()
        );

        MixinExtension mixinExtension = project.getExtensions().create(
                "mixin",
                MixinExtension.class,
                project,
                project.getObjects()
        );

        extension.getRuns().configureEach(run -> {
            if ("client".equals(run.getName())) {
                run.getMainClass().convention(FABRIC_MAIN_CLASS);
            }
        });

        Path woolCache = project.getGradle()
                .getGradleUserHomeDir()
                .toPath()
                .resolve("caches/wool");

        Path flatLibsDir = woolCache.resolve("flat-libs");
        Path assetsDir = woolCache.resolve("assets");

        Provider<Path> librariesDirProvider = extension.getMinecraftVersion()
                .map(mcVer -> woolCache.resolve("libraries-" + mcVer));

        // MCP channels still need the Yarn jar (for intermediary names), so Yarn is always fetched.
        Provider<String> yarnChannel = extension.getMappings().getChannel()
                .map(c -> "mcp".equalsIgnoreCase(c) ? "yarn" : c);
        Provider<Boolean> usesMcp = extension.getMappings().getChannel()
                .map(c -> "mcp".equalsIgnoreCase(c));
        // Cache-name tag: Yarn keeps its plain version, so existing caches stay valid.
        Provider<String> mappingsTag = extension.getMappings().getChannel()
                .zip(extension.getMappings().getVersion(),
                        (c, v) -> "mcp".equalsIgnoreCase(c) ? "mcp-" + v : v);
        Provider<Path> yarnJarProvider = yarnChannel
                .zip(extension.getMappings().getVersion(),
                        (c, v) -> woolCache.resolve(c + "-" + v + ".jar"));

        Provider<Path> mappingsJarProvider = extension.getMappings()
                .getChannel()
                .zip(
                        extension.getMappings().getVersion(),
                        (channel, version) ->
                                "mcp".equalsIgnoreCase(channel)
                                        ? woolCache.resolve("mcp-" + extension.getMinecraftVersion().get() + "-mappings.jar")
                                        : woolCache.resolve(channel + "-" + version + ".jar")
                );

        Provider<Path> remappedMinecraftJarProvider = extension.getMinecraftVersion()
                .zip(
                        mappingsTag,
                        (mcVer, mapVer) ->
                                woolCache.resolve(
                                        "minecraft-" + mcVer +
                                                "-remapped-" + mapVer + ".jar"
                                )
                );

        Provider<Path> flatMinecraftJarProvider = mappingsTag
                .map(mapVer ->
                        flatLibsDir.resolve("minecraft-" + mapVer + ".jar")
                );

        Provider<Path> nativesDirProvider = extension.getMinecraftVersion()
                .map(mcVer -> woolCache.resolve("natives-" + mcVer));

        Provider<Path> fabricLibsDirProvider = extension.getFabricVersion()
                .orElse("none")
                .map(version ->
                        woolCache.resolve("fabric-libs-" + version)
                );

        Provider<Path> remappedModsDirProvider = extension.getMinecraftVersion()
                .zip(
                        mappingsTag,
                        (mcVer, mapVer) ->
                                woolCache.resolve(
                                        "remapped-mods-" + mcVer + "-" + mapVer
                                )
                );

        // Access-widened game jar. Compile and runtime use it when wool.accessWidener is set,
        // otherwise they use the plain remapped jar.
        Provider<Path> widenedMinecraftJarProvider = extension.getMinecraftVersion()
                .zip(
                        mappingsTag,
                        (mcVer, mapVer) -> woolCache.resolve(
                                "minecraft-" + mcVer + "-remapped-" + mapVer + "-widened.jar"
                        )
                );

        TaskProvider<ApplyAccessWidenerTask> applyAccessWidenerProvider = project.getTasks().register(
                "applyAccessWidener",
                ApplyAccessWidenerTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription("Applies the access widener to the remapped Minecraft JAR when one is configured.");
                    task.onlyIf(t -> extension.getAccessWidener().isPresent());
                    task.dependsOn("remapMinecraft");

                    task.getInputJar().fileProvider(remappedMinecraftJarProvider.map(Path::toFile));
                    task.getAccessWidenerFile().set(extension.getAccessWidener());
                    task.getNamespace().set(MappingLoader.NAMED);
                    task.getOutputJar().fileProvider(widenedMinecraftJarProvider.map(Path::toFile));
                }
        );

        Provider<java.io.File> gameJarProvider = project.provider(() ->
                extension.getAccessWidener().isPresent()
                        ? widenedMinecraftJarProvider.get().toFile()
                        : flatMinecraftJarProvider.get().toFile()
        );

        ConfigurableFileCollection mcLibraryJars = project.files(
                librariesDirProvider.map(dir ->
                        project.fileTree(dir, tree ->
                                tree.include("**/*.jar")
                        )
                )
        );

        ConfigurableFileCollection fabricLibraryJars = project.files(
                fabricLibsDirProvider.map(dir ->
                        project.fileTree(dir, tree ->
                                tree.include("**/*.jar")
                        )
                )
        );

        ConfigurableFileCollection remappedModJars = project.files(
                remappedModsDirProvider.map(dir ->
                        project.fileTree(dir, tree ->
                                tree.include("**/*.jar")
                        )
                )
        );

        Configuration modImplementation = project.getConfigurations()
                .maybeCreate("modImplementation");

        modImplementation.setCanBeConsumed(false);
        modImplementation.setCanBeResolved(true);

        project.getTasks().register(
                "downloadMinecraft",
                DownloadMinecraftTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription(
                            "Downloads and caches the target Minecraft client JAR."
                    );

                    task.getMinecraftVersion().set(extension.getMinecraftVersion());

                    task.getClientJar().fileProvider(
                            extension.getMinecraftVersion()
                                    .map(version ->
                                            woolCache.resolve(
                                                    "minecraft-" + version + "-client.jar"
                                            ).toFile()
                                    )
                    );
                }
        );

        project.getTasks().register(
                "downloadMappings",
                DownloadMappingsTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription(
                            "Downloads Legacy Fabric mappings for the configured version."
                    );

                    task.getGroupId().set(
                            yarnChannel
                                    .map(channel ->
                                            "yarn".equalsIgnoreCase(channel)
                                                    ? "net.legacyfabric"
                                                    : "net.legacyfabric." + channel
                                    )
                    );

                    task.getArtifactId().set(
                            yarnChannel
                    );

                    task.getMappingsVersion().set(
                            extension.getMappings().getVersion()
                    );

                    task.getClassifier().set(
                            yarnChannel
                                    .map(channel ->
                                            "yarn".equalsIgnoreCase(channel)
                                                    ? "mergedv2"
                                                    : null
                                    )
                    );

                    task.getMappingsJar().fileProvider(
                            yarnJarProvider.map(Path::toFile)
                    );
                }
        );

        dev.peak885.gradle.wool.tasks.mcp.McpTasks.register(
                project,
                extension.getMinecraftVersion(),
                yarnJarProvider.map(Path::toFile),
                woolCache
        );

        project.getTasks().register(
                "downloadMinecraftLibraries",
                DownloadMinecraftLibrariesTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription(
                            "Downloads Minecraft library and native JAR dependencies with SHA-1 verification."
                    );

                    task.getMinecraftVersion().set(
                            extension.getMinecraftVersion()
                    );

                    task.getLibrariesDir().fileProvider(
                            librariesDirProvider.map(Path::toFile)
                    );
                }
        );

        project.getTasks().register(
                "downloadMinecraftAssets",
                DownloadMinecraftAssetsTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription(
                            "Downloads the Minecraft asset index and asset objects with SHA-1 verification."
                    );

                    task.getMinecraftVersion().set(
                            extension.getMinecraftVersion()
                    );

                    task.getAssetsDir().set(assetsDir.toFile());
                }
        );

        project.getTasks().register(
                "downloadFabricLoader",
                DownloadFabricLoaderTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription(
                            "Downloads the Legacy Fabric loader and its libraries from the Legacy Fabric meta API."
                    );

                    task.getMinecraftVersion().set(
                            extension.getMinecraftVersion()
                    );

                    task.getFabricVersion().set(
                            extension.getFabricVersion()
                    );

                    task.getLibrariesDir().fileProvider(
                            fabricLibsDirProvider.map(Path::toFile)
                    );
                }
        );

        project.getTasks().register(
                "remapMinecraft",
                RemapMinecraftTask.class,
                task -> {
                    task.setGroup("wool");
                    task.setDescription(
                            "Remaps the Minecraft client JAR using downloaded mappings."
                    );

                    task.dependsOn(
                            "downloadMinecraft",
                            "downloadMappings"
                    );
                    task.dependsOn(mcpDependency(usesMcp));

                    task.getInputJar().fileProvider(
                            extension.getMinecraftVersion()
                                    .map(version ->
                                            woolCache.resolve(
                                                    "minecraft-" + version + "-client.jar"
                                            ).toFile()
                                    )
                    );

                    task.getMappingsJar().fileProvider(
                            mappingsJarProvider.map(Path::toFile)
                    );

                    task.getOutputJar().fileProvider(
                            remappedMinecraftJarProvider.map(Path::toFile)
                    );
                }
        );

        TaskProvider<RemapModsTask> remapModsProvider =
                project.getTasks().register(
                        "remapMods",
                        RemapModsTask.class,
                        task -> {
                            task.setGroup("wool");
                            task.setDescription(
                                    "Remaps modImplementation JARs to the configured workspace mappings."
                            );

                            task.dependsOn(
                                    "remapMinecraft",
                                    "downloadMappings",
                                    "downloadMinecraftLibraries",
                                    "downloadFabricLoader"
                            );

                            task.getInputMods().from(modImplementation);

                            task.getMappingsJar().fileProvider(
                                    mappingsJarProvider.map(Path::toFile)
                            );

                            task.getMappedMinecraftJar().fileProvider(
                                    remappedMinecraftJarProvider.map(Path::toFile)
                            );

                            task.getClasspathEntries().from(
                                    mcLibraryJars,
                                    fabricLibraryJars
                            );

                            task.getOutputDir().fileProvider(
                                    remappedModsDirProvider.map(Path::toFile)
                            );
                        }
                );

        TaskProvider<Task> setupDecompWorkspaceProvider =
                project.getTasks().register(
                        "setupDecompWorkspace",
                        task -> {
                            task.setGroup("wool");
                            task.setDescription(
                                    "Sets up the full workspace: libraries, natives, assets, Fabric loader, mappings, remapping, and run folders."
                            );

                            task.dependsOn(
                                    "downloadMinecraftLibraries",
                                    "downloadMinecraftAssets",
                                    "downloadFabricLoader",
                                    "remapMinecraft"
                            );

                            task.doLast(t -> {
                                Path libsDir = librariesDirProvider.get();
                                Path targetNativesDir = nativesDirProvider.get();
                                Path remappedJar = remappedMinecraftJarProvider.get();
                                Path targetFlatJar = flatMinecraftJarProvider.get();

                                Path clientRunDir = project.getLayout()
                                        .getProjectDirectory()
                                        .dir("run/client")
                                        .getAsFile()
                                        .toPath();

                                try {
                                    Files.createDirectories(flatLibsDir);
                                    Files.createDirectories(targetNativesDir);
                                    Files.createDirectories(clientRunDir);

                                    extractNatives(libsDir, targetNativesDir);

                                    Files.copy(
                                            remappedJar,
                                            targetFlatJar,
                                            StandardCopyOption.REPLACE_EXISTING
                                    );
                                } catch (IOException e) {
                                    throw new GradleException(
                                            "Failed to complete workspace setup",
                                            e
                                    );
                                }

                                project.getLogger().lifecycle("Workspace ready.");
                                project.getLogger().lifecycle(
                                        "  Minecraft JAR: {}",
                                        targetFlatJar
                                );
                                project.getLogger().lifecycle(
                                        "  Natives dir:   {}",
                                        targetNativesDir
                                );
                                project.getLogger().lifecycle(
                                        "  Assets dir:    {}",
                                        assetsDir
                                );
                                project.getLogger().lifecycle(
                                        "  Fabric libs:   {}",
                                        fabricLibsDirProvider.get()
                                );
                                project.getLogger().lifecycle(
                                        "  Run dir:       {}",
                                        clientRunDir
                                );
                            });
                        }
                );

        TaskProvider<RunClientTask> runClientProvider =
                project.getTasks().register(
                        "runClient",
                        RunClientTask.class,
                        task -> {
                            task.setGroup("wool");
                            task.setDescription(
                                    "Runs the Minecraft 1.8.9 client, launched through Legacy Fabric when fabricVersion is set."
                            );

                            task.getMinecraftVersion().set(
                                    extension.getMinecraftVersion()
                            );

                            task.getAssetIndex().set(
                                    extension.getMinecraftVersion()
                                            .map(mcVer ->
                                                    findAssetIndexId(
                                                            assetsDir.resolve("indexes"),
                                                            mcVer
                                                    )
                                            )
                            );

                            task.getAssetsDir().set(assetsDir.toFile());

                            Path clientRunDir = project.getLayout()
                                    .getProjectDirectory()
                                    .dir("run/client")
                                    .getAsFile()
                                    .toPath();

                            task.getRunDir().set(clientRunDir.toFile());
                            task.setWorkingDir(clientRunDir.toFile());

                            task.getNativesDir().fileProvider(
                                    nativesDirProvider.map(Path::toFile)
                            );

                            task.getMainClass().set(
                                    extension.getFabricVersion()
                                            .map(version -> FABRIC_MAIN_CLASS)
                                            .orElse(VANILLA_MAIN_CLASS)
                            );

                            ConfigurableFileCollection classpath = project.files(
                                    gameJarProvider,
                                    mappingsJarProvider.map(Path::toFile),
                                    mcLibraryJars,
                                    fabricLibraryJars,
                                    remappedModJars
                            );

                            project.getPlugins().withId("java", javaPlugin ->
                                    classpath.from(
                                            project.getExtensions()
                                                    .getByType(JavaPluginExtension.class)
                                                    .getSourceSets()
                                                    .getByName("main")
                                                    .getOutput()
                                    )
                            );

                            task.dependsOn(
                    applyAccessWidenerProvider,
                    "downloadFabricLoader",
                    "downloadMinecraftLibraries",
                    "downloadMappings"
            );
            task.getGameClasspath().from(classpath);

                            task.doFirst(t -> {
                                try {
                                    Files.createDirectories(clientRunDir);
                                } catch (IOException e) {
                                    throw new GradleException(
                                            "Failed creating client run directory: " + clientRunDir,
                                            e
                                    );
                                }
                                logModImplementationDependencies(modImplementation);
                            });
                        }
                );

        modImplementation.getDependencies().whenObjectAdded(dependency -> {
            Logger.info(
                    "modImplementation dependency declared: {}:{}:{}",
                    dependency.getGroup(),
                    dependency.getName(),
                    dependency.getVersion()
            );

            remapModsProvider.configure(remapTask ->
                    remapTask.getInputMods().from(modImplementation)
            );

            setupDecompWorkspaceProvider.configure(
                    workspaceTask -> workspaceTask.dependsOn(remapModsProvider)
            );

            runClientProvider.configure(
                    clientTask -> clientTask.dependsOn(remapModsProvider)
            );
        });

        Map<String, Object> flatDirArgs = new HashMap<>();
        flatDirArgs.put("dirs", flatLibsDir.toFile());

        project.getRepositories().flatDir(flatDirArgs);

        Provider<String> minecraftDepNotation =
                extension.getMappings().getVersion()
                        .map(mapVer -> "wool:minecraft:" + mapVer);

        project.getPlugins().withId("java", javaPlugin -> {
            project.getConfigurations()
                    .getByName("compileOnly")
                    .extendsFrom(modImplementation);

            project.getConfigurations()
                    .getByName("runtimeOnly")
                    .extendsFrom(modImplementation);

            project.getDependencies().add(
                    "compileOnly",
                    project.files(gameJarProvider).builtBy(applyAccessWidenerProvider)
            );

            project.getDependencies().add(
                    "runtimeOnly",
                    project.files(gameJarProvider).builtBy(applyAccessWidenerProvider)
            );

            // Compiling depends on the widener task, so a build always reflects the current widener file.
            project.getTasks().named("compileJava").configure(t -> t.dependsOn(
                    applyAccessWidenerProvider,
                    "downloadFabricLoader",
                    "downloadMinecraftLibraries"
            ));

            project.getDependencies().add("compileOnly", mcLibraryJars);
            project.getDependencies().add("runtimeOnly", mcLibraryJars);

            project.getDependencies().add("compileOnly", fabricLibraryJars);
            project.getDependencies().add("runtimeOnly", fabricLibraryJars);

            TaskProvider<Task> generateMixinRefmapsProvider = project.getTasks()
                    .register("generateMixinRefmaps", task -> {
                        task.setGroup("wool");
                        task.setDescription("Generates Mixin refmaps for source sets registered in mixin { ... }.");
                        task.onlyIf(t -> mixinExtension.hasEntries());
                    });

            project.afterEvaluate(p -> {
                if (!mixinExtension.hasEntries()) {
                    return;
                }

                int index = 0;
                for (MixinExtension.RefmapEntry entry : mixinExtension.getOrderedEntries()) {
                    SourceSet ss = entry.getSourceSet().getOrNull();
                    String refmapName = entry.getRefmapFileName().getOrNull();
                    if (ss == null || refmapName == null || refmapName.isEmpty()) {
                        continue;
                    }

                    String taskName = "generateMixinRefmap"
                            + Character.toUpperCase(ss.getName().charAt(0))
                            + ss.getName().substring(1)
                            + (index++);

                    Path generatedDir = project.getLayout()
                            .getBuildDirectory()
                            .dir("generated/wool/refmaps/" + ss.getName())
                            .get()
                            .getAsFile()
                            .toPath();

                    Path outRefmapPath = generatedDir.resolve(refmapName);

                    TaskProvider<GenerateMixinRefmapTask> entryTask = project.getTasks()
                            .register(taskName, GenerateMixinRefmapTask.class, refTask -> {
                                refTask.setGroup("wool");
                                refTask.setDescription(
                                        "Generates " + refmapName + " for source set '" + ss.getName() + "'."
                                );

                                // Always regenerate the refmap.
                                refTask.getOutputs().upToDateWhen(task -> false);

                                refTask.dependsOn(ss.getClassesTaskName());
            refTask.dependsOn(mcpDependency(usesMcp));

                                refTask.getCompiledClassesDirs().from(ss.getOutput().getClassesDirs());
                                refTask.getMappingsJar().fileProvider(mappingsJarProvider.map(Path::toFile));
                                refTask.getMappedMinecraftJar().fileProvider(remappedMinecraftJarProvider.map(Path::toFile));
                                refTask.getClasspathEntries().from(mcLibraryJars, fabricLibraryJars);

                                refTask.getSourceNamespace().set(MappingLoader.NAMED);

                                refTask.getOutputRefmapFile().set(outRefmapPath.toFile());
                            });

                    generateMixinRefmapsProvider.configure(parentTask -> parentTask.dependsOn(entryTask));

                    project.getTasks().named(ss.getJarTaskName(), Jar.class, jarTask -> {
                        jarTask.dependsOn(entryTask);
                        jarTask.from(generatedDir, copySpec -> copySpec.include(refmapName));
                    });
                }
            });
        });

        TaskProvider<Jar> jarTaskProvider = project.getTasks()
                .named("jar", Jar.class, jar -> {
                    jar.getArchiveClassifier().set("dev");
                });

        TaskProvider<RemapJarTask> remapJarProvider = project.getTasks()
                .register("remapJar", RemapJarTask.class, task -> {
                    task.dependsOn(mcpDependency(usesMcp));
                    task.setGroup("wool");
                    task.setDescription("Remaps the compiled mod JAR to target mappings (named -> intermediary).");

                    task.dependsOn(jarTaskProvider);

                    task.getInputJar().set(
                            jarTaskProvider.flatMap(Jar::getArchiveFile)
                    );

                    task.getMappingsJar().fileProvider(
                            mappingsJarProvider.map(Path::toFile)
                    );

                    task.getMappedMinecraftJar().fileProvider(
                            remappedMinecraftJarProvider.map(Path::toFile)
                    );

                    task.getClasspathEntries().from(
                            mcLibraryJars,
                            fabricLibraryJars
                    );

                    task.getSourceNamespace().set(MappingLoader.NAMED);
                    task.getTargetNamespace().set(MappingLoader.INTERMEDIARY);

                    task.getOutputJar().set(
                            jarTaskProvider.flatMap(jar ->
                                    jar.getArchiveBaseName().zip(
                                            jar.getArchiveVersion().orElse("unspecified"),
                                            (baseName, ver) ->
                                                    project.getLayout()
                                                            .getBuildDirectory()
                                                            .file("libs/" + baseName + "-" + ver + ".jar")
                                                            .get()
                                    )
                            )
                    );
                });

        project.getTasks().named("assemble", assembleTask ->
                assembleTask.dependsOn(remapJarProvider)
        );


        project.getLogger().lifecycle("Wool initialized successfully.");
    }

    private static void logModImplementationDependencies(
            Configuration modImplementation
    ) {
        Set<File> resolvedFiles = modImplementation.resolve();

        Logger.info(
                "Resolved modImplementation artifacts ({}):",
                resolvedFiles.size()
        );

        for (File file : resolvedFiles) {
            boolean exists = file.isFile();
            boolean hasFabricModJson = false;

            if (exists && file.getName().endsWith(".jar")) {
                try (JarFile jar = new JarFile(file)) {
                    hasFabricModJson =
                            jar.getEntry("fabric.mod.json") != null;
                } catch (IOException e) {
                    Logger.warn(
                            e,
                            "Failed reading modImplementation JAR {}",
                            file.getAbsolutePath()
                    );
                    continue;
                }
            }

            Logger.info(
                    "  {} (exists={}, fabric.mod.json={})",
                    file.getAbsolutePath(),
                    exists,
                    hasFabricModJson
            );
        }
    }

    /** Depends on the MCP conversion only when the mappings channel is mcp. */
    private static java.util.concurrent.Callable<java.util.List<String>> mcpDependency(Provider<Boolean> usesMcp) {
        return () -> usesMcp.get()
                ? java.util.Collections.singletonList(dev.peak885.gradle.wool.tasks.mcp.McpTasks.CONVERT_TASK)
                : java.util.Collections.<String>emptyList();
    }

    private static String findAssetIndexId(
            Path indexesDir,
            String fallbackVersion
    ) {
        if (!Files.isDirectory(indexesDir)) {
            return fallbackVersion;
        }

        try (Stream<Path> files = Files.list(indexesDir)) {
            return files
                    .map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".json"))
                    .map(name ->
                            name.substring(
                                    0,
                                    name.length() - ".json".length()
                            )
                    )
                    .findFirst()
                    .orElse(fallbackVersion);
        } catch (IOException e) {
            throw new GradleException(
                    "Could not read asset indexes from " + indexesDir +
                            ". Run setupDecompWorkspace first.",
                    e
            );
        }
    }

    private static void extractNatives(
            Path librariesDir,
            Path nativesDir
    ) throws IOException {
        if (!Files.isDirectory(librariesDir)) {
            return;
        }

        try (Stream<Path> stream = Files.walk(librariesDir)) {
            stream
                    .filter(Files::isRegularFile)
                    .filter(path ->
                            path.getFileName().toString().endsWith(".jar")
                    )
                    .forEach(jarPath -> {
                        try (JarInputStream jis = new JarInputStream(
                                Files.newInputStream(jarPath)
                        )) {
                            JarEntry entry;

                            while ((entry = jis.getNextJarEntry()) != null) {
                                if (entry.isDirectory()) {
                                    continue;
                                }

                                String name = entry.getName();

                                if (name.startsWith("META-INF/")) {
                                    continue;
                                }

                                if (name.endsWith(".dll")
                                        || name.endsWith(".so")
                                        || name.endsWith(".dylib")
                                        || name.endsWith(".jnilib")) {

                                    Path fileName = Paths.get(name).getFileName();

                                    if (fileName != null) {
                                        Path outputFile =
                                                nativesDir.resolve(fileName.toString());

                                        Files.copy(
                                                jis,
                                                outputFile,
                                                StandardCopyOption.REPLACE_EXISTING
                                        );
                                    }
                                }
                            }
                        } catch (IOException e) {
                            throw new GradleException(
                                    "Failed extracting natives from " + jarPath,
                                    e
                            );
                        }
                    });
        }
    }
}