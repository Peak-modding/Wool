package dev.peak885.gradle.wool;

import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;

import javax.inject.Inject;

public class MappingsSpec {

    private final Property<String> channel;
    private final Property<String> version;

    @Inject
    public MappingsSpec(ObjectFactory objects) {
        this.channel = objects.property(String.class);
        this.version = objects.property(String.class);

        this.channel.convention("yarn");
    }

    public Property<String> getChannel() {
        return channel;
    }

    public Property<String> getVersion() {
        return version;
    }
}