package dev.peak885.gradle.wool;

import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

import javax.inject.Inject;

public class RunConfig {

    private final String name;
    private final Property<String> mainClass;
    private final ListProperty<String> jvmArgs;
    private final ListProperty<String> programArgs;

    @Inject
    public RunConfig(String name, ObjectFactory objects) {
        this.name = name;
        this.mainClass = objects.property(String.class);
        this.jvmArgs = objects.listProperty(String.class).empty();
        this.programArgs = objects.listProperty(String.class).empty();
    }

    public String getName() {
        return name;
    }

    public Property<String> getMainClass() {
        return mainClass;
    }

    public ListProperty<String> getJvmArgs() {
        return jvmArgs;
    }

    public ListProperty<String> getProgramArgs() {
        return programArgs;
    }
}