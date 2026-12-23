<p>
  <img src="logolingo.png" alt="Wool Logo">
</p>

# Wool

A [Gradle](https://gradle.org/) plugin to set up a development environment for Legacy Fabric Minecraft mods.

- Downloads and caches Minecraft client JARs, libraries, natives, assets, and Legacy Fabric loader dependencies
- Supports Legacy Fabric Yarn mappings (`mergedv2`) and remapping between namespaces (`named` and `intermediary`)
- Generates Mixin refmaps (`generateMixinRefmaps`) via the `mixin { ... }` extension
- Includes a `runClient` task (`tasks.run.RunClientTask`) configured for Legacy Fabric (`net.fabricmc.loader.impl.launch.knot.KnotClient`) or vanilla launch
- Targets Java 8 (`JavaVersion.VERSION_1_8`) and Gradle 8 (`gradlePlugin` / `shadowJar` setup)

## Use Wool to develop mods

Configure the plugin in your `build.gradle` using the `wool` and `mixin` extensions, set your Minecraft, Fabric, and mapping versions in `gradle.properties`, and use tasks such as `setupDecompWorkspace`, `runClient`, and `assemble` to build and test your mod.

## Debugging Wool (Only needed if you want to work on Wool itself)

_This guide assumes you are using IntelliJ IDEA; other IDEs have not been tested and your experience may vary._

1. Import `Wool` as a Gradle project by opening its `build.gradle`.
2. Build the plugin JAR (for example with `shadowJar` or `assemble`) so your local `Wool-<version>.jar` artifact is up to date.
3. Point a test MDK project to your local Wool build:
    - Use a local MDK project (such as `WoolMDK`) targeting your Minecraft and mapping versions (for example `1.8.9` with `yarn` `1.8.9+build.604`).
    - Reference the built Wool JAR in your MDK's `buildscript` dependencies and apply plugin `dev.peak885.gradle.wool`.
4. Create a Gradle run configuration in the MDK project:
    - Set the Gradle project path to your MDK project directory.
    - Choose tasks to run, such as `setupDecompWorkspace`, `runClient`, or `assemble`.
    - Add a "Before Launch" step to rebuild Wool first when iterating on plugin changes.
5. Run the configuration in debug mode to hit breakpoints in `WoolPlugin` and your tasks.

This gradle plugin is licensed under [LGPL 3.0](lgpl-3.0.txt).