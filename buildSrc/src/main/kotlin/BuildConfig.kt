import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.kotlin.dsl.*
import org.gradle.language.jvm.tasks.ProcessResources
import java.io.File
import java.util.Properties

private fun Project.stringProp(name: String) = property(name) as String

val Project.minecraftVersion: String get() = stringProp("minecraft_version")
val Project.neoVersion: String get() = stringProp("neo_version")
val Project.fabricLoaderVersion: String get() = stringProp("fabric_loader_version")
val Project.fabricApiVersion: String get() = stringProp("fabric_api_version")
val Project.sodiumVersion: String get() = stringProp("sodium_version")
/** Sodium for Iris runs where the Iris pin needs an older one than `sodium_version`. */
val Project.irisSodiumVersion: String get() = findProperty("iris_sodium_version") as String? ?: sodiumVersion
val Project.irisVersion: String get() = stringProp("iris_version")
fun Project.irisDependency(loader: String): String = "maven.modrinth:iris:$irisVersion-$loader"
val Project.mixinVersion: String get() = stringProp("mixin_version")
val Project.mixinExtrasVersion: String get() = stringProp("mixinextras_version")
val Project.glslTransformerVersion: String get() = stringProp("glsl_transformer_version")
val Project.antlrRuntimeVersion: String get() = stringProp("antlr_runtime_version")
val Project.voxyCompileVersion: String get() = stringProp("voxy_compile_version")
val Project.distantHorizonsVersion: String get() = stringProp("distant_horizons_version")
val Project.entityCullingVersion: String get() = stringProp("entityculling_version")
val Project.lambDynLightsVersion: String get() = stringProp("lambdynamiclights_version")
val Project.etfVersion: String get() = stringProp("entity_texture_features_version")
val Project.emfVersion: String get() = stringProp("entity_model_features_version")
val Project.polytoneCompileVersion: String get() = stringProp("polytone_compile_version")
val Project.polytoneNeoforgeCompileVersion: String get() = stringProp("polytone_neoforge_compile_version")
val Project.modVersion: String get() = stringProp("mod_version")
val Project.tenonVersion: String get() = stringProp("tenon_version")

fun Project.siblingProjectPath(module: String): String = ":$module:$minecraftVersion"

/** Profiles whose overrides [version] inherits through `source_parent`, nearest first. */
fun versionParents(rootDir: File, version: String): List<String> {
    fun parentOf(profile: String) = Properties().apply {
        rootDir.resolve("versions/$profile/gradle.properties").inputStream().use(::load)
    }.getProperty("source_parent")
    return generateSequence(parentOf(version), ::parentOf).toList()
}

/** This node's version, then the profiles it inherits overrides from, nearest first. */
val Project.versionChain: List<String> get() = listOf(minecraftVersion) + versionParents(rootDir, minecraftVersion)

fun Project.sharedModuleFile(path: String): File = parent!!.file(path)

/** A module path's layers, nearest first: this node's override, inherited overrides, the shared file. */
fun Project.moduleLayers(path: String): List<File> =
    versionChain.map { parent!!.file("versions/$it/$path") } + sharedModuleFile(path)

fun Project.sourceLayers(sourceSet: String, kind: String): List<File> = moduleLayers("src/$sourceSet/$kind")

fun Project.versionedModuleFile(path: String): File = moduleLayers(path).firstOrNull(File::exists) ?: sharedModuleFile(path)

/** [versionedModuleFile] of another module. */
fun Project.versionedRootFile(module: String, path: String): File {
    val layers = versionChain.map { rootProject.file("$module/versions/$it/$path") } + rootProject.file("$module/$path")
    return layers.firstOrNull(File::exists) ?: layers.first()
}

/**
 * Compiles :common's [shared] sources in [target], with this loader's symbols, access rules and Minecraft. Their
 * layering filters stay attached. Requires `evaluationDependsOn` of the :common node.
 */
fun Project.compileShared(target: SourceSet, shared: String = target.name) {
    target.java.source(project(siblingProjectPath("common")).the<SourceSetContainer>()[shared].java)
}

/** Optional-mod APIs the shared sources compile against. */
fun Project.sharedCompileDependencies(polytoneVersion: String) {
    val lambDynLights = "maven.modrinth:lambdynamiclights:$lambDynLightsVersion"
    val polytone = "maven.modrinth:polytone:$polytoneVersion"
    dependencies {
        for (notation in listOf(
            "maven.modrinth:voxy:$voxyCompileVersion",
            "maven.modrinth:distanthorizons:$distantHorizonsVersion",
            "maven.modrinth:entityculling:$entityCullingVersion",
            "maven.modrinth:entitytexturefeatures:$etfVersion",
            "maven.modrinth:entity-model-features:$emfVersion",
            lambDynLights,
            polytone,
        )) {
            "compileOnly"(notation) { isTransitive = false }
        }
        // Jar-in-jar'd libraries their APIs expose: Polytone's content managers -> codecui; LambDynamicLights -> its
        // behavior API, SpruceUI and Yumi supertypes.
        "compileOnly"(nestedModLibraries(polytone, "codecui"))
        "compileOnly"(nestedModLibraries(lambDynLights, "lambdynamiclights-api", "spruceui", "yumi-mc-foundation"))

        "compileOnly"("io.github.llamalad7:mixinextras-common:$mixinExtrasVersion")
        "annotationProcessor"("io.github.llamalad7:mixinextras-common:$mixinExtrasVersion")
    }
}

/** A loader's compiled engine, for the mods nested in its jar. */
fun Project.exportEngineClasses() {
    val engine = configurations.create("engineClasses") {
        isCanBeConsumed = true
        isCanBeResolved = false
    }
    for (name in listOf("api", "lib", "backend", "main")) {
        val compile = tasks.named<JavaCompile>(the<SourceSetContainer>()[name].compileJavaTaskName)
        artifacts.add(engine.name, compile.flatMap { it.destinationDirectory }) { builtBy(compile) }
    }
}

/** The classes [loader] exports with [exportEngineClasses]. */
fun Project.engineClasses(loader: String): FileCollection {
    val engine = configurations.create("engineClasses") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies.add(engine.name, dependencies.project(mapOf("path" to siblingProjectPath(loader),
        "configuration" to "engineClasses")))
    return engine
}

/** Sodium's NeoForge implementation is nested separately from its API. */
fun Project.neoforgeSodiumImplementation(): FileCollection {
    val reference = configurations.create("neoforgeSodiumReference") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies.add(reference.name, "net.caffeinemc:sodium-neoforge:$sodiumVersion")
    return files(provider {
        zipTree(reference.singleFile).matching { include("META-INF/jarjar/*-mod.jar") }.singleFile
    })
}

/** Compile-only libraries nested by an optional mod. */
fun Project.nestedModLibraries(notation: String, vararg names: String): FileCollection {
    val reference = configurations.detachedConfiguration(dependencies.create(notation)).apply { isTransitive = false }
    return files(provider {
        // Fabric nests under META-INF/jars, NeoForge under META-INF/jarjar.
        zipTree(reference.singleFile).matching {
            names.forEach { include("META-INF/jars/$it-*.jar", "META-INF/jarjar/$it-*.jar") }
        }.files
    })
}

private const val MIXIN_CONFIG_SUFFIX = ".mixins.json"

private const val REMOVED_SUFFIX = ".removed"

/**
 * [layers] nearest first: a nearer copy shadows farther ones, except a mixin config, whose nearer copies are fragments
 * merged into the farthest by [mergeMixinConfigs]. An empty `<file>.removed` marker in a nearer layer drops the
 * inherited file.
 */
fun SourceDirectorySet.excludeShadowedSources(layers: List<File>) {
    val roots = layers.map { it.toPath().toAbsolutePath().normalize() }
    exclude { entry ->
        if (entry.isDirectory) return@exclude false
        if (entry.name.endsWith(REMOVED_SUFFIX)) return@exclude true
        val source = entry.file.toPath().toAbsolutePath().normalize()
        val layer = roots.indexOfFirst(source::startsWith)
        if (layer < 0) return@exclude false
        val relative = roots[layer].relativize(source)
        val nearer = roots.take(layer)
        if (nearer.any { it.resolve("$relative$REMOVED_SUFFIX").toFile().isFile }) return@exclude true
        val shadows = if (entry.name.endsWith(MIXIN_CONFIG_SUFFIX)) roots.drop(layer + 1) else nearer
        shadows.any { it.resolve(relative).toFile().isFile }
    }
}

// <module>/versions/<version>/src/<set>/resources -> its farther layers, nearest first
private fun File.fartherResourceLayers(): List<File>? {
    val src = parentFile?.parentFile ?: return null
    val profile = src.parentFile ?: return null
    val versions = profile.parentFile ?: return null
    if (name != "resources" || src.name != "src" || versions.name != "versions") return null
    val module = versions.parentFile
    val path = "src/${parentFile.name}/resources"
    return versionParents(module.parentFile, profile.name).map { module.resolve("versions/$it/$path") } +
            module.resolve(path)
}

// Farthest first, so nearer fragments merge last. Nested sets included: loader suites consume common's resource sets.
private fun SourceDirectorySet.mixinConfigFragments(): List<Pair<File, String>> = srcDirs
    .mapNotNull { root -> root.fartherResourceLayers()?.let { root to it } }
    .sortedBy { (_, farther) -> farther.size }
    .flatMap { (root, farther) ->
        root.walk().filter { it.isFile && it.name.endsWith(MIXIN_CONFIG_SUFFIX) }
            .map { it to it.relativeTo(root).path }
            .filter { (_, path) -> farther.any { it.resolve(path).isFile } }
            .toList()
    }

/**
 * A version mixin config with a farther copy lists only version entries, merged in sorted position; a `-Name` entry
 * drops an inherited one.
 */
fun ProcessResources.mergeMixinConfigs(resources: SourceDirectorySet) {
    inputs.files(project.provider { resources.mixinConfigFragments().map { it.first } })
        .withPropertyName("mixinConfigFragments")
    doLast {
        for ((fragment, path) in resources.mixinConfigFragments()) {
            @Suppress("UNCHECKED_CAST")
            mergeMixinEntries(destinationDir.resolve(path), JsonSlurper().parse(fragment) as Map<String, List<String>>,
                    fragment.toString())
        }
    }
}

private fun mergeMixinEntries(output: File, fragment: Map<String, List<String>>, source: String) {
    @Suppress("UNCHECKED_CAST")
    val config = JsonSlurper().parse(output) as MutableMap<String, Any?>
    for ((key, listed) in fragment) {
        @Suppress("UNCHECKED_CAST")
        val inherited = config[key] as List<String>? ?: emptyList()
        val removed = listed.filter { it.startsWith("-") }.map { it.substring(1) }
        check(removed.all(inherited::contains)) { "$source removes absent $key entries" }
        val shared = inherited - removed.toSet()
        val entries = listed.filter { !it.startsWith("-") }
        check(entries.none(shared::contains)) { "$source repeats shared $key entries" }
        val merged = ArrayList<String>(shared.size + entries.size)
        var next = 0
        for (entry in entries.sorted()) {
            while (next < shared.size && shared[next] < entry) merged += shared[next++]
            merged += entry
        }
        config[key] = merged + shared.drop(next)
    }
    output.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(config)) + "\n")
}

/** Every root compiles in each set naming it, so only the loader projects' own `mainAliases` may use loader APIs. */
fun Project.aliasSourceRoots(sourceSet: String): List<File> {
    val module = parent!!.name
    val layers = when {
        sourceSet == "api" -> emptyList()
        sourceSet == "main" && module in listOf("common", "fabric", "neoforge") -> listOf("lib", "backend", "main")
        sourceSet == "lib" || sourceSet == "vanillin"
                || module in listOf("vanillinFabric", "vanillinNeoForge") -> listOf("lib")

        else -> listOf("lib", "backend")
    }
    return layers.map { rootProject.file("common/src/${it}Aliases/java") }
}

val Project.modMetadataProperties: Map<String, String>
    get() = listOf(
        "minecraft_fabric_range", "minecraft_neoforge_range", "neoforge_range", "fabric_loader_range",
        "fabric_api_range", "sodium_fabric_range", "sodium_minimum", "sodium_maximum", "sodium_neoforge_range",
        "iris_minimum", "iris_neoforge_range", "mixin_behavior_version",
        "resource_pack_format_major", "resource_pack_format_minor"
    ).associateWith { stringProp(it) } + ("version" to version.toString())

val Project.minecraftVersionShort: String
    get() = minecraftVersion.replace("-snapshot-", "s").replace("-pre-", "p").replace("-rc-", "r")

val Project.versionString: String
    get() {
        val release = hasProperty("build.release")
        val base = if (release) modVersion else modVersion.substringBefore('-')
        return "$base+mc$minecraftVersionShort" + if (release) "" else "-SNAPSHOT"
    }
