package dev.peak885.gradle.wool.remapping;

import net.fabricmc.accesswidener.AccessWidenerReader;
import net.fabricmc.accesswidener.AccessWidenerVisitor;
import net.fabricmc.accesswidener.AccessWidenerWriter;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.UnaryOperator;

public class AccessWidenerRemapper {

    @FunctionalInterface
    public interface MemberRemapper {
        String remap(String ownerInternalName, String memberName, String descriptor);
    }

    public byte[] remap(
            Path inputFile,
            String expectedNamespace,
            String targetNamespace,
            UnaryOperator<String> classRemapper,
            MemberRemapper fieldRemapper,
            MemberRemapper methodRemapper,
            UnaryOperator<String> descriptorRemapper
    ) throws IOException {
        AccessWidenerWriter writer = new AccessWidenerWriter();
        AccessWidenerReader reader = new AccessWidenerReader(new AccessWidenerVisitor() {
            @Override
            public void visitHeader(String namespace) {
                writer.visitHeader(targetNamespace);
            }

            @Override
            public void visitClass(String name, AccessWidenerReader.AccessType access, boolean transitive) {
                String remappedClass = classRemapper.apply(name);
                writer.visitClass(remappedClass, access, transitive);
            }

            @Override
            public void visitField(
                    String owner,
                    String name,
                    String descriptor,
                    AccessWidenerReader.AccessType access,
                    boolean transitive
            ) {
                String remappedOwner = classRemapper.apply(owner);
                String remappedDesc = descriptorRemapper.apply(descriptor);
                String remappedName = fieldRemapper.remap(owner, name, descriptor);
                writer.visitField(remappedOwner, remappedName, remappedDesc, access, transitive);
            }

            @Override
            public void visitMethod(
                    String owner,
                    String name,
                    String descriptor,
                    AccessWidenerReader.AccessType access,
                    boolean transitive
            ) {
                String remappedOwner = classRemapper.apply(owner);
                String remappedDesc = descriptorRemapper.apply(descriptor);
                String remappedName = methodRemapper.remap(owner, name, descriptor);
                writer.visitMethod(remappedOwner, remappedName, remappedDesc, access, transitive);
            }
        });

        try (BufferedReader bufferedReader = Files.newBufferedReader(inputFile, StandardCharsets.UTF_8)) {
            reader.read(bufferedReader, expectedNamespace);
        }

        return writer.write();
    }
}