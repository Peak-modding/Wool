package dev.peak885.gradle.wool.extensions;

import dev.peak885.gradle.wool.MappingsSpec;
import dev.peak885.gradle.wool.RunConfig;
import org.gradle.api.Action;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Project;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;

import javax.inject.Inject;

public class WoolExtension {

    private final Property<String> minecraftVersion;
    private final Property<String> loaderVersion;
    private final Property<String> fabricVersion;
    private final RegularFileProperty accessWidener;
    private final MappingsSpec mappings;
    private final NamedDomainObjectContainer<RunConfig> runs;

    @Inject
    public WoolExtension(Project project, ObjectFactory objects) {
        this.minecraftVersion = objects.property(String.class);
        this.loaderVersion = objects.property(String.class);
        this.fabricVersion = objects.property(String.class);
        this.accessWidener = objects.fileProperty();
        this.mappings = objects.newInstance(MappingsSpec.class, objects);
        this.runs = project.container(RunConfig.class, name -> objects.newInstance(RunConfig.class, name, objects));

        this.minecraftVersion.convention("1.8.9");
    }

    public Property<String> getMinecraftVersion() {
        return minecraftVersion;
    }

    public Property<String> getLoaderVersion() {
        return loaderVersion;
    }

    public Property<String> getFabricVersion() {
        return fabricVersion;
    }

    public RegularFileProperty getAccessWidener() {
        return accessWidener;
    }

    public MappingsSpec getMappings() {
        return mappings;
    }

    public void mappings(Action<? super MappingsSpec> action) {
        action.execute(this.mappings);
    }

    public NamedDomainObjectContainer<RunConfig> getRuns() {
        return runs;
    }

    public void runs(Action<? super NamedDomainObjectContainer<RunConfig>> action) {
        action.execute(this.runs);
    }
}