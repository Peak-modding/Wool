package dev.peak885.gradle.wool.tasks.run;

import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.Optional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public abstract class RunClientTask extends JavaExec {

    private static final String DEFAULT_UUID = "00000000-0000-0000-0000-000000000000";
    private static final String DEFAULT_ACCESS_TOKEN = "0";
    private static final String DEFAULT_USER_TYPE = "legacy";

    public RunClientTask() {
        getMainClass().convention("net.minecraft.client.main.Main");
        getUsername().convention("Player");
        getUserType().convention(DEFAULT_USER_TYPE);
        getAccessToken().convention(DEFAULT_ACCESS_TOKEN);
        getUuid().convention(DEFAULT_UUID);

        setClasspath(getGameClasspath());

        // Argument providers are resolved when Gradle builds the java command,
        // so values set here reach the process. Values set in doFirst do not.
        getJvmArgumentProviders().add(this::buildJvmArgs);
        getArgumentProviders().add(this::buildGameArgs);

        doFirst(task -> createRunDirectory());
    }

    @Input
    public abstract Property<String> getMinecraftVersion();

    @Input
    @Optional
    public abstract Property<String> getAssetIndex();

    @Input
    @Optional
    public abstract Property<String> getUsername();

    @Input
    @Optional
    public abstract Property<String> getUuid();

    @Input
    @Optional
    public abstract Property<String> getAccessToken();

    @Input
    @Optional
    public abstract Property<String> getUserType();

    @Internal
    public abstract DirectoryProperty getRunDir();

    @Internal
    public abstract DirectoryProperty getAssetsDir();

    @Internal
    public abstract DirectoryProperty getNativesDir();

    @Classpath
    public abstract ConfigurableFileCollection getGameClasspath();

    private void createRunDirectory() {
        Path runPath = getWorkingDir().toPath();
        try {
            Files.createDirectories(runPath);
        } catch (IOException e) {
            throw new GradleException("Failed to create client run directory: " + runPath, e);
        }
    }

    private List<String> buildJvmArgs() {
        List<String> args = new ArrayList<>();
        args.add("-Djava.net.preferIPv4Stack=true");
        args.add("-Dfabric.development=true");
        if (getNativesDir().isPresent()) {
            args.add("-Djava.library.path=" + getNativesDir().get().getAsFile().getAbsolutePath());
        }
        return args;
    }

    private List<String> buildGameArgs() {
        String mcVersion = getMinecraftVersion().get();
        String assetIndex = getAssetIndex().getOrElse(mcVersion);
        Path runPath = getWorkingDir().toPath();
        String assetsPath = getAssetsDir().isPresent()
                ? getAssetsDir().get().getAsFile().getAbsolutePath()
                : runPath.resolve("assets").toAbsolutePath().toString();

        List<String> gameArgs = new ArrayList<>();
        gameArgs.add("--version");
        gameArgs.add(mcVersion);
        gameArgs.add("--username");
        gameArgs.add(getUsername().get());
        gameArgs.add("--uuid");
        gameArgs.add(getUuid().get());
        gameArgs.add("--accessToken");
        gameArgs.add(getAccessToken().get());
        gameArgs.add("--userType");
        gameArgs.add(getUserType().get());
        gameArgs.add("--userProperties");
        gameArgs.add("{}");
        gameArgs.add("--profileProperties");
        gameArgs.add("{}");
        gameArgs.add("--assetIndex");
        gameArgs.add(assetIndex);
        gameArgs.add("--assetsDir");
        gameArgs.add(assetsPath);
        gameArgs.add("--gameDir");
        gameArgs.add(runPath.toAbsolutePath().toString());
        return gameArgs;
    }
}