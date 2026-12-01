import com.android.build.gradle.BaseExtension
import com.android.build.gradle.internal.errors.MessageReceiverImpl
import com.android.build.gradle.options.SyncOptions.ErrorFormatMode
import com.android.builder.dexing.ClassFileInputs
import com.android.builder.dexing.DexArchiveBuilder
import com.android.builder.dexing.DexParameters
import com.android.builder.dexing.r8.ClassFileProviderFactory
import com.google.common.io.Closer
import groovy.json.JsonBuilder
import groovy.json.JsonGenerator
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Dependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SkipWhenEmpty
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.slf4j.LoggerFactory
import java.io.File
import java.net.URI
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Arrays
import java.util.stream.Collectors
import javax.inject.Inject

/** Configuration DSL matching the CloudStream 3 Gradle plugin metadata fields. */
abstract class CloudstreamExtension @Inject constructor(project: Project) {
    val userCache: File = project.gradle.gradleUserHomeDir.resolve("caches").resolve("cloudstream")
    val apiVersion: Int = 1
    var buildBranch: String = "builds"

    var repoOwnerAndName: String? = null
        internal set
    var repoUrl: String? = null
        internal set
    var rawLinkTemplate: String? = null
        internal set

    var requiresResources: Boolean = false
    var isCrossPlatform: Boolean = false
    var description: String? = null
    var authors: List<String> = emptyList()
    var status: Int = 3
    var language: String? = null
    var tvTypes: List<String>? = null
    var iconUrl: String? = null

    fun setRepo(repo: String) {
        val cleaned = repo
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .trim('/')
        val parts = cleaned.split('/')
        require(parts.size >= 2) { "Expected owner/repo format, got: $repo" }
        val owner = parts[0]
        val name = parts[1]
        repoOwnerAndName = "$owner/$name"
        repoUrl = "https://github.com/$owner/$name"
        rawLinkTemplate = "https://raw.githubusercontent.com/$owner/$name/%branch%/%filename%"
    }

    fun rawLink(filename: String): String? =
        rawLinkTemplate
            ?.replace("%branch%", buildBranch)
            ?.replace("%filename%", filename)
}

@CacheableTask
abstract class CompileDexTask : DefaultTask() {

    @get:InputFiles
    @get:SkipWhenEmpty
    @get:IgnoreEmptyDirectories
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val input: ConfigurableFileCollection = project.objects.fileCollection()

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @get:OutputFile
    abstract val pluginClassFile: RegularFileProperty

    @get:Input
    abstract val minSdk: Property<Int>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bootClasspath: ConfigurableFileCollection

    @TaskAction
    fun compileDex() {
        val dexOutputDir = outputFile.get().asFile.parentFile
        dexOutputDir.mkdirs()

        Closer.create().use { closer ->
            val dexBuilder = DexArchiveBuilder.createD8DexBuilder(
                DexParameters(
                    minSdkVersion = minSdk.get(),
                    debuggable = true,
                    dexPerClass = false,
                    withDesugaring = true,
                    desugarBootclasspath = ClassFileProviderFactory(bootClasspath.files.map(File::toPath))
                        .also { closer.register(it) },
                    desugarClasspath = ClassFileProviderFactory(emptyList<Path>())
                        .also { closer.register(it) },
                    coreLibDesugarConfig = null,
                    messageReceiver = MessageReceiverImpl(
                        ErrorFormatMode.HUMAN_READABLE,
                        LoggerFactory.getLogger(CompileDexTask::class.java),
                    ),
                    enableApiModeling = false,
                )
            )

            val streams = input.map { root ->
                ClassFileInputs.fromPath(root.toPath()).use { it.entries { _, _ -> true } }
            }.toTypedArray()

            Arrays.stream(streams).flatMap { it }.use { entries ->
                val files = entries.collect(Collectors.toList())
                dexBuilder.convert(files.stream(), dexOutputDir.toPath(), null)

                var pluginClass: String? = null
                for (file in files) {
                    val reader = ClassReader(file.readAllBytes())
                    val node = ClassNode()
                    reader.accept(node, 0)
                    val annotations = node.visibleAnnotations.orEmpty() + node.invisibleAnnotations.orEmpty()
                    if (annotations.any { it.desc == "Lcom/lagradost/cloudstream3/plugins/CloudstreamPlugin;" }) {
                        require(pluginClass == null) { "Only one @CloudstreamPlugin class is supported per module" }
                        pluginClass = node.name.replace('/', '.')
                    }
                }

                requireNotNull(pluginClass) { "No @CloudstreamPlugin class found" }
                pluginClassFile.get().asFile.apply {
                    parentFile.mkdirs()
                    writeText(pluginClass)
                }
            }
        }
        logger.lifecycle("Compiled dex to ${outputFile.get().asFile}")
    }
}

@CacheableTask
abstract class GenerateManifestTask : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val pluginClassFile: RegularFileProperty

    @get:Input
    abstract val pluginName: Property<String>

    @get:Input
    abstract val pluginVersion: Property<Int>

    @get:Input
    abstract val requiresResources: Property<Boolean>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val manifest = linkedMapOf(
            "pluginClassName" to pluginClassFile.get().asFile.readText().trim(),
            "name" to pluginName.get(),
            "version" to pluginVersion.get(),
            "requiresResources" to requiresResources.get(),
        )
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(JsonBuilder(manifest).toString())
        }
    }
}

@CacheableTask
abstract class WritePluginEntryTask : DefaultTask() {

    @get:Input abstract val pluginName: Property<String>
    @get:Input abstract val pluginVersion: Property<Int>
    @get:Input @get:Optional abstract val repoUrl: Property<String>
    @get:Input @get:Optional abstract val cs3Url: Property<String>
    @get:Input abstract val status: Property<Int>
    @get:Input abstract val authors: ListProperty<String>
    @get:Input @get:Optional abstract val pluginDescription: Property<String>
    @get:Input @get:Optional abstract val language: Property<String>
    @get:Input @get:Optional abstract val iconUrl: Property<String>
    @get:Input abstract val apiVersion: Property<Int>
    @get:Input @get:Optional abstract val tvTypes: ListProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cs3File: RegularFileProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun write() {
        val cs3 = cs3File.get().asFile
        val entry = linkedMapOf<String, Any?>(
            "url" to (cs3Url.orNull ?: ""),
            "status" to status.get(),
            "version" to pluginVersion.get(),
            "name" to pluginName.get(),
            "internalName" to pluginName.get(),
            "authors" to authors.get(),
            "description" to pluginDescription.orNull,
            "fileSize" to cs3.length(),
            "repositoryUrl" to repoUrl.orNull,
            "language" to language.orNull,
            "tvTypes" to tvTypes.orNull,
            "iconUrl" to iconUrl.orNull,
            "apiVersion" to apiVersion.get(),
            "fileHash" to sha256(cs3),
        )
        val json = JsonBuilder(entry, JsonGenerator.Options().excludeNulls().build()).toPrettyString()
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(json)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                digest.update(buf, 0, read)
            }
        }
        return "sha256-" + digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Self-contained CloudStream 3 build plugin: fetches `cloudstream.jar` from GitHub Releases,
 * builds `classes.dex` via AGP D8, packages `<Plugin>.cs3`, and writes `plugins.json`.
 */
abstract class CloudstreamPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val ext = project.extensions.create("cloudstream", CloudstreamExtension::class.java, project)

        val csConfig = project.configurations.create("cloudstream")
        csConfig.isCanBeResolved = false
        csConfig.dependencies.whenObjectAdded(object : Action<Dependency> {
            override fun execute(dep: Dependency) {
                val tag = dep.version ?: "pre-release"
                val cacheDir = ext.userCache.resolve("cloudstream")
                cacheDir.mkdirs()
                val jarFile = cacheDir.resolve("cloudstream.jar")
                if (!jarFile.exists() || jarFile.length() == 0L) {
                    val url = "https://github.com/recloudstream/cloudstream/releases/download/$tag/classes.jar"
                    project.logger.lifecycle("Downloading CloudStream SDK JAR from $url")
                    val tmp = File(cacheDir, "cloudstream.jar.tmp")
                    URI(url).toURL().openStream().use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (!tmp.renameTo(jarFile)) {
                        tmp.copyTo(jarFile, overwrite = true)
                        tmp.delete()
                    }
                }
                project.dependencies.add("compileOnly", project.files(jarFile))
            }
        })

        val intermediates = project.layout.buildDirectory.dir("intermediates")
        val pluginClassFile = intermediates.map { it.file("pluginClass") }
        val manifestFile = intermediates.map { it.file("manifest.json") }
        val entryFile = project.layout.buildDirectory.file("plugin-entry.json")

        val compileDex = project.tasks.register("compileDex", CompileDexTask::class.java) {
            group = "cloudstream"
            this.pluginClassFile.set(pluginClassFile)
            outputFile.set(intermediates.map { dir -> dir.file("classes.dex") })
            val android = project.extensions.getByName("android") as BaseExtension
            minSdk.set(project.provider { android.defaultConfig.minSdk ?: 21 })
            bootClasspath.from(project.provider { android.bootClasspath })
        }

        project.afterEvaluate {
            val kotlinTask = project.tasks.findByName("compileDebugKotlin") as? KotlinCompile
            if (kotlinTask != null) {
                compileDex.configure {
                    dependsOn(kotlinTask)
                    input.from(kotlinTask.destinationDirectory)
                }
            }
        }

        val generateManifest = project.tasks.register("generateManifest", GenerateManifestTask::class.java) {
            group = "cloudstream"
            dependsOn(compileDex)
            this.pluginClassFile.set(pluginClassFile)
            outputFile.set(manifestFile)
            pluginName.set(project.name)
            pluginVersion.set(project.provider { project.version.toString().toIntOrNull() ?: -1 })
            requiresResources.set(project.provider { ext.requiresResources })
        }

        val make = project.tasks.register("make", Zip::class.java) {
            group = "cloudstream"
            dependsOn(compileDex, generateManifest)
            from(manifestFile)
            from(compileDex.flatMap { it.outputFile })
            isPreserveFileTimestamps = false
            archiveBaseName.set(project.name)
            archiveExtension.set("cs3")
            archiveVersion.set("")
            destinationDirectory.set(project.layout.buildDirectory)
            doLast {
                logger.lifecycle("Made CloudStream package at ${outputs.files.singleFile}")
            }
        }

        val writeEntry = project.tasks.register("writeCacheEntry", WritePluginEntryTask::class.java) {
            group = "cloudstream"
            dependsOn(make)
            pluginName.set(project.name)
            pluginVersion.set(project.provider { project.version.toString().toIntOrNull() ?: -1 })
            repoUrl.set(project.provider { ext.repoUrl })
            cs3Url.set(project.provider { ext.rawLink("${project.name}.cs3") })
            status.set(project.provider { ext.status })
            authors.set(project.provider { ext.authors })
            pluginDescription.set(project.provider { ext.description })
            language.set(project.provider { ext.language })
            iconUrl.set(project.provider { ext.iconUrl })
            apiVersion.set(project.provider { ext.apiVersion })
            tvTypes.set(project.provider { ext.tvTypes })
            cs3File.set(project.layout.buildDirectory.file("${project.name}.cs3"))
            outputFile.set(entryFile)
        }

        val root = project.rootProject
        val makePluginsJson = root.tasks.findByName("makePluginsJson")
            ?: root.tasks.register("makePluginsJson") {
                group = "cloudstream"
                val out = root.layout.buildDirectory.file("plugins.json")
                outputs.file(out)
                outputs.upToDateWhen { false }
                doLast {
                    val slurper = groovy.json.JsonSlurper()
                    val entries = inputs.files.files.filter { it.exists() }.map { slurper.parse(it) }
                    out.get().asFile.apply {
                        parentFile.mkdirs()
                        writeText(JsonBuilder(entries).toPrettyString())
                    }
                    logger.lifecycle("Created ${out.get().asFile}")
                }
            }.get()

        makePluginsJson.dependsOn(writeEntry)
        makePluginsJson.inputs.file(entryFile)
    }
}
