package dev.peak885.gradle.wool.extensions;

import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Project;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.SourceSet;

import javax.inject.Inject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MixinExtension {

    public static class RefmapEntry {
        private final String name;
        private final Property<SourceSet> sourceSet;
        private final Property<String> refmapFileName;

        @Inject
        public RefmapEntry(String name, ObjectFactory objects) {
            this.name = name;
            this.sourceSet = objects.property(SourceSet.class);
            this.refmapFileName = objects.property(String.class);
        }

        public String getName() {
            return name;
        }

        public Property<SourceSet> getSourceSet() {
            return sourceSet;
        }

        public Property<String> getRefmapFileName() {
            return refmapFileName;
        }
    }

    private final Project project;
    private final NamedDomainObjectContainer<RefmapEntry> entries;
    private final List<RefmapEntry> orderedEntries = new ArrayList<>();

    @Inject
    public MixinExtension(Project project, ObjectFactory objects) {
        this.project = project;
        this.entries = objects.domainObjectContainer(RefmapEntry.class);
    }

    public NamedDomainObjectContainer<RefmapEntry> getEntries() {
        return entries;
    }

    public List<RefmapEntry> getOrderedEntries() {
        return Collections.unmodifiableList(orderedEntries);
    }

    public boolean hasEntries() {
        return !orderedEntries.isEmpty();
    }

    public void entries(Action<? super NamedDomainObjectContainer<RefmapEntry>> action) {
        action.execute(entries);
    }

    public RefmapEntry add(Object sourceSetObj, Object refmapFile) {
        SourceSet resolvedSourceSet = resolveSourceSet(sourceSetObj);
        String resolvedFileName = resolveRefmapFileName(resolvedSourceSet, refmapFile);

        String entryKey = resolvedSourceSet.getName() + "_" + orderedEntries.size();
        RefmapEntry entry = entries.create(entryKey, e -> {
            e.getSourceSet().set(resolvedSourceSet);
            e.getRefmapFileName().set(resolvedFileName);
        });
        orderedEntries.add(entry);
        return entry;
    }

    private SourceSet resolveSourceSet(Object sourceSetObj) {
        if (sourceSetObj instanceof SourceSet) {
            return (SourceSet) sourceSetObj;
        }
        if (sourceSetObj instanceof CharSequence) {
            String name = sourceSetObj.toString();
            SourceSet found = project.getExtensions()
                    .getByType(org.gradle.api.plugins.JavaPluginExtension.class)
                    .getSourceSets()
                    .findByName(name);
            if (found != null) {
                return found;
            }
        }
        throw new GradleException("Unsupported sourceSet argument in mixin.add(...): " + sourceSetObj);
    }

    private static String resolveRefmapFileName(SourceSet sourceSet, Object refmapFile) {
        if (refmapFile instanceof CharSequence) {
            String value = refmapFile.toString().trim();
            if (!value.isEmpty()) {
                return value.endsWith(".json") ? value : value + ".json";
            }
        }
        return sourceSet.getName() + ".refmap.json";
    }
}