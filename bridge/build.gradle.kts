import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
    `java-library`
}

// Builds the native extension independently of the core daemon DEX.
tasks.register<Copy>("stageMoonlightPluginPayload") {
    group = "build"
    description = "Stages the arm64 Moonlight native extension for official plugin signing."
    dependsOn(compileGameStreamEnetAndroid)
    from(gameStreamAndroidLibrary)
    into(layout.buildDirectory.dir("plugins/moonlight"))
}

// Full opt-in soak is ten minutes; ordinary builds run neither this nor its
// capture-vs-timer benchmark. Use -PgameStreamSoakSeconds=10 for a smoke run.
tasks.register<Test>("testGameStreamAudioSoak") {
    dependsOn(tasks.named("testClasses"), compileGameStreamEnetHost)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("*GameStreamAudioLoadTest") }
    systemProperty("opal.gamestream.enet.lib", gameStreamHostLibrary.get().asFile.absolutePath)
    systemProperty("opal.gamestream.soak.seconds", providers.gradleProperty("gameStreamSoakSeconds").orElse("600").get())
    outputs.upToDateWhen { false }
}

val gameStreamTestPeer = layout.buildDirectory.file("gamestream/enet-test-peer")
val compileGameStreamEnetTestPeer = tasks.register<Exec>("compileGameStreamEnetTestPeer") {
    inputs.dir(gameStreamNativeDir)
    outputs.file(gameStreamTestPeer)
    val out = gameStreamTestPeer.get().asFile
    doFirst { out.parentFile.mkdirs() }
    commandLine(listOf("clang", "-O2", "-I${gameStreamNativeDir.resolve("enet/include").absolutePath}")
        + enetDefines + gameStreamEnetSources.filter { it.name != "enet_transport.c" }.map { it.absolutePath }
        + listOf(gameStreamNativeDir.resolve("enet_test_peer.c").absolutePath, "-o", out.absolutePath))
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(11)
}

fun resolveSdkDir(): File {
    val fromRoot = (rootProject.extra["opalDeskAndroidSdkDir"] as? String).orEmpty()
    if (fromRoot.isNotBlank()) {
        val f = File(fromRoot)
        if (f.isDirectory) return f
    }
    throw GradleException(
        "Android SDK directory not found. Set sdk.dir in local.properties or ANDROID_HOME / ANDROID_SDK_ROOT."
    )
}

fun parsePlatformApiVersion(dirName: String): Double? {
    val match = Regex("^android-(\\d+(?:\\.\\d+)?)").find(dirName) ?: return null
    return match.groupValues[1].toDoubleOrNull()
}

fun resolveAndroidJar(sdkDir: File): File {
    val preferred372 = File(sdkDir, "platforms/android-37.2/android.jar")
    if (preferred372.isFile) return preferred372
    val preferred = File(sdkDir, "platforms/android-37.0/android.jar")
    if (preferred.isFile) return preferred

    val platformsDir = File(sdkDir, "platforms")
    val candidates = platformsDir.listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { dir ->
            val api = parsePlatformApiVersion(dir.name)
            val jar = File(dir, "android.jar")
            if (api != null && api >= 30.0 && jar.isFile) api to jar else null
        }
        ?.sortedByDescending { it.first }
        .orEmpty()

    return candidates.firstOrNull()?.second ?: throw GradleException(
        "No Android platform android.jar (API >= 30) found under ${platformsDir.absolutePath}."
    )
}

fun parseVersionTuple(dirName: String): List<Int> =
    dirName.substringBefore('-')
        .split('.')
        .map { it.toIntOrNull() ?: 0 }

fun resolveD8Executable(sdkDir: File): File {
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val d8Name = if (isWindows) "d8.bat" else "d8"

    val preferred = File(sdkDir, "build-tools/37.0.0/$d8Name")
    if (preferred.isFile) return preferred

    val buildToolsDir = File(sdkDir, "build-tools")
    val candidates = buildToolsDir.listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { dir ->
            val exe = File(dir, d8Name)
            if (exe.isFile) dir to exe else null
        }
        ?.sortedWith(
            compareByDescending<Pair<File, File>> { parseVersionTuple(it.first.name).getOrElse(0) { 0 } }
                .thenByDescending { parseVersionTuple(it.first.name).getOrElse(1) { 0 } }
                .thenByDescending { parseVersionTuple(it.first.name).getOrElse(2) { 0 } }
        )
        .orEmpty()

    return candidates.firstOrNull()?.second ?: throw GradleException(
        "Android SDK build-tools ($d8Name) not found under ${buildToolsDir.absolutePath}. " +
            "Install build-tools;37.0.0 via sdkmanager."
    )
}

val sdkDir = resolveSdkDir()
val androidJar = resolveAndroidJar(sdkDir)
val d8Executable = resolveD8Executable(sdkDir)

// Moonlight's MIT-licensed ENet fork is vendored and revision-pinned. Native
// compilation is isolated from the ordinary Java build until the host is wired.
val gameStreamNativeDir = file("native")
val opusSource = gameStreamNativeDir.resolve("opus-1.6.1")
val opusHostDir = layout.buildDirectory.dir("gamestream/opus-host")
val opusAndroidDir = layout.buildDirectory.dir("gamestream/opus-android")
fun gameStreamAndroidClang(): File {
    return sdkDir.resolve("ndk").listFiles()?.filter { it.isDirectory }.orEmpty()
        .sortedByDescending { it.name }.flatMap { it.resolve("toolchains/llvm/prebuilt").listFiles()?.filter { it.isDirectory }.orEmpty() }
        .map { it.resolve("bin/aarch64-linux-android30-clang") }.firstOrNull { it.isFile }
        ?: throw GradleException("GameStream requires Android NDK arm64 API 30 clang")
}
val compileGameStreamOpusHost = tasks.register<Exec>("compileGameStreamOpusHost") {
    inputs.dir(opusSource)
    inputs.file(gameStreamNativeDir.resolve("build-opus.sh"))
    outputs.file(opusHostDir.map { it.file(".libs/libopus.a") })
    commandLine("bash", gameStreamNativeDir.resolve("build-opus.sh").absolutePath, opusSource.absolutePath,
        opusHostDir.get().asFile.absolutePath, "clang")
}
val compileGameStreamOpusAndroid = tasks.register<Exec>("compileGameStreamOpusAndroid") {
    inputs.dir(opusSource)
    inputs.file(gameStreamNativeDir.resolve("build-opus.sh"))
    outputs.file(opusAndroidDir.map { it.file(".libs/libopus.a") })
    doFirst {
        commandLine("bash", gameStreamNativeDir.resolve("build-opus.sh").absolutePath, opusSource.absolutePath,
            opusAndroidDir.get().asFile.absolutePath, gameStreamAndroidClang().absolutePath)
    }
}
val gameStreamEnetSources = listOf("callbacks", "compress", "host", "list", "packet", "peer", "protocol", "unix")
    .map { gameStreamNativeDir.resolve("enet/$it.c") } + gameStreamNativeDir.resolve("enet_transport.c")
val gameStreamFecSources = listOf("gamestream_fec.c","nanors/rs.c","nanors/deps/obl/oblas_common.c",
    "nanors/deps/obl/oblas_lite.c").map { gameStreamNativeDir.resolve(it) }
val gameStreamFecIncludes = listOf("-I${gameStreamNativeDir.resolve("nanors").absolutePath}",
    "-I${gameStreamNativeDir.resolve("nanors/deps/obl").absolutePath}")
val gameStreamHostLibrary = layout.buildDirectory.file(
    "gamestream/" + if (System.getProperty("os.name").contains("Mac", true)) "libopal_enet.dylib" else "libopal_enet.so"
)
val gameStreamAndroidLibrary = layout.buildDirectory.file("gamestream/android/arm64-v8a/libopal_enet.so")
val enetDefines = listOf("HAS_FCNTL", "HAS_IOCTL", "HAS_POLL", "HAS_GETADDRINFO",
    "HAS_GETNAMEINFO", "HAS_INET_PTON", "HAS_INET_NTOP", "HAS_MSGHDR_FLAGS", "HAS_SOCKLEN_T")
    .map { "-D$it=1" }

val compileGameStreamEnetHost = tasks.register<Exec>("compileGameStreamEnetHost") {
    dependsOn(compileGameStreamOpusHost)
    inputs.file(opusHostDir.map { it.file(".libs/libopus.a") })
    inputs.dir(gameStreamNativeDir)
    outputs.file(gameStreamHostLibrary)
    val mac = System.getProperty("os.name").contains("Mac", true)
    val javaInclude = File(System.getProperty("java.home"), "include")
    val out = gameStreamHostLibrary.get().asFile
    doFirst { out.parentFile.mkdirs() }
    commandLine(listOf("clang", if (mac) "-dynamiclib" else "-shared", "-fPIC", "-O2",
        "-I${javaInclude.absolutePath}", "-I${javaInclude.resolve(if (mac) "darwin" else "linux").absolutePath}",
        "-I${gameStreamNativeDir.resolve("enet/include").absolutePath}") + enetDefines +
        gameStreamFecIncludes + (gameStreamEnetSources + gameStreamFecSources).map { it.absolutePath } +
        listOf("-I${opusSource.resolve("include").absolutePath}", gameStreamNativeDir.resolve("gamestream_opus.c").absolutePath,
            opusHostDir.get().file(".libs/libopus.a").asFile.absolutePath, "-lm", "-o", out.absolutePath))
}

val compileGameStreamEnetAndroid = tasks.register<Exec>("compileGameStreamEnetAndroid") {
    dependsOn(compileGameStreamOpusAndroid)
    inputs.file(opusAndroidDir.map { it.file(".libs/libopus.a") })
    inputs.dir(gameStreamNativeDir)
    outputs.file(gameStreamAndroidLibrary)
    doFirst {
        val out = gameStreamAndroidLibrary.get().asFile
        val ndks = sdkDir.resolve("ndk").listFiles()?.filter { it.isDirectory }.orEmpty()
        val hosts = ndks.sortedByDescending { it.name }.flatMap { ndk ->
            ndk.resolve("toolchains/llvm/prebuilt").listFiles()?.filter { it.isDirectory }.orEmpty()
        }
        val clang = hosts.map { it.resolve("bin/aarch64-linux-android30-clang") }.firstOrNull { it.isFile }
            ?: throw GradleException("GameStream ENet requires Android NDK with arm64 API 30 clang")
        out.parentFile.mkdirs()
        commandLine(listOf(clang.absolutePath, "-shared", "-fPIC", "-O2",
            "-Wl,-z,max-page-size=16384", "-Wl,-z,relro", "-Wl,-z,now",
            "-I${gameStreamNativeDir.resolve("enet/include").absolutePath}") + enetDefines +
            gameStreamFecIncludes + (gameStreamEnetSources + gameStreamFecSources).map { it.absolutePath } +
            listOf("-I${opusSource.resolve("include").absolutePath}", gameStreamNativeDir.resolve("gamestream_opus.c").absolutePath,
                opusAndroidDir.get().file(".libs/libopus.a").asFile.absolutePath, "-lm", "-Wl,--exclude-libs,ALL", "-o", out.absolutePath))
    }
}

abstract class GenerateBridgeBuildConfigTask : DefaultTask() {
    @get:Input
    abstract val expectedHelperCertSha256: Property<String>

    @get:Input
    abstract val helperPackage: Property<String>

    @get:Input
    abstract val opalCastProtocolVersion: Property<Int>

    @get:Input
    abstract val signingSource: Property<String>

    @get:Input
    abstract val pluginPublicKey: Property<String>

    @get:Input
    abstract val pluginMode: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val pluginKey = pluginPublicKey.get()
        val mode = pluginMode.get()
        if (mode !in setOf("preview", "official") || (mode == "official") != pluginKey.isNotBlank()) {
            throw GradleException("Use officialPluginMode=official with a configured plugin public key, or preview without a key")
        }
        if (pluginKey.isNotEmpty()) {
            try {
                KeyFactory.getInstance("EC").generatePublic(
                    X509EncodedKeySpec(Base64.getDecoder().decode(pluginKey))
                )
            } catch (e: Exception) {
                throw GradleException("Invalid official plugin EC public key", e)
            }
        }
        val pkgDir = outputDir.get().asFile.resolve("io/github/lengsukq/opaldesk/daemon")
        pkgDir.mkdirs()
        val outFile = pkgDir.resolve("BridgeBuildConfig.java")
        val content = """
            package io.github.lengsukq.opaldesk.daemon;

            /**
             * Auto-generated by :bridge:generateBridgeBuildConfig (signing source: ${signingSource.get()}).
             * Do not edit manually.
             */
            public final class BridgeBuildConfig {
                public static final String EXPECTED_HELPER_CERT_SHA256 = "${expectedHelperCertSha256.get()}";
                public static final String HELPER_PACKAGE = "${helperPackage.get()}";
                public static final int OPALCAST_PROTOCOL_VERSION = ${opalCastProtocolVersion.get()};
                public static final String OFFICIAL_PLUGIN_PUBLIC_KEY = "${pluginKey}";

                private BridgeBuildConfig() {
                }
            }
        """.trimIndent() + "\n"
        if (!outFile.exists() || outFile.readText(Charsets.UTF_8) != content) {
            outFile.writeText(content, Charsets.UTF_8)
        }
    }
}

abstract class DexBridgeJarTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classesDir: DirectoryProperty

    @get:Classpath
    abstract val runtimeJars: ConfigurableFileCollection

    @get:Classpath
    abstract val gameStreamNativeLibraries: ConfigurableFileCollection

    @get:Input
    abstract val d8ExecutablePath: Property<String>

    @get:Input
    abstract val javaHomePath: Property<String>

    @get:OutputFile
    abstract val outputJar: RegularFileProperty

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun dex() {
        val classesRoot = classesDir.get().asFile
        val relClassFiles = classesRoot.walkTopDown()
            .filter { it.isFile && it.extension == "class" }
            .map { it.relativeTo(classesRoot).invariantSeparatorsPath }
            .sorted()
            .toList()

        if (relClassFiles.isEmpty()) {
            throw GradleException("No compiled .class files found under ${classesRoot.absolutePath}")
        }

        val outFile = outputJar.get().asFile
        outFile.parentFile.mkdirs()
        if (outFile.exists()) {
            outFile.delete()
        }

        val command = mutableListOf(
            d8ExecutablePath.get(),
            "--release",
            "--min-api",
            "30",
            "--output",
            outFile.absolutePath,
        )
        command.addAll(relClassFiles)
        command.addAll(runtimeJars.files.sortedBy { it.name }.map { it.absolutePath })

        execOperations.exec {
            workingDir(classesRoot)
            environment("JAVA_HOME", javaHomePath.get())
            commandLine(command)
        }

        if (!outFile.isFile || outFile.length() == 0L) {
            throw GradleException("d8 completed without producing non-empty ${outFile.absolutePath}")
        }

        // Normalize ZIP headers (clear streaming Data Descriptor flag 0x0008 and pin deterministic timestamp)
        // for full compatibility with older Android Toybox unzip implementations and reproducible builds.
        normalizeZipArchive(outFile)
    }

    private fun normalizeZipArchive(zipPath: File) {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipFile(zipPath).use { zf ->
            val enum = zf.entries()
            while (enum.hasMoreElements()) {
                val entry = enum.nextElement()
                if (!entry.isDirectory) {
                    entries.add(entry.name to zf.getInputStream(entry).readBytes())
                }
            }
        }
        val nativeLibraries = gameStreamNativeLibraries.files
        if (nativeLibraries.isNotEmpty()) {
            require(nativeLibraries.size == 1) { "Expected one arm64 GameStream native library" }
            val library = nativeLibraries.single()
            require(library.isFile && library.length() in 1..4_194_304) { "Invalid GameStream library" }
            entries.add("native/arm64-v8a/libopal_enet.so" to library.readBytes())
        }
        entries.sortBy { it.first }
        // Deterministic DOS date/time: 2026-01-01 00:00:00
        val dosTime = 0
        val dosDate = ((2026 - 1980) shl 9) or (1 shl 5) or 1

        fun putU16(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun putU32(out: ByteArrayOutputStream, v: Long) {
            out.write((v and 0xFF).toInt())
            out.write(((v ushr 8) and 0xFF).toInt())
            out.write(((v ushr 16) and 0xFF).toInt())
            out.write(((v ushr 24) and 0xFF).toInt())
        }

        data class WrittenEntry(
            val nameBytes: ByteArray,
            val method: Int,
            val crc: Long,
            val compSize: Long,
            val uncompSize: Long,
            val localHeaderOffset: Long,
        )

        val archive = ByteArrayOutputStream()
        val cdRecords = mutableListOf<WrittenEntry>()
        for ((name, rawBytes) in entries) {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val crc = CRC32().apply { update(rawBytes) }.value
            // Only affects build-time compression; keep the deterministic ZIP layout
            // and legacy Toybox-compatible headers unchanged.
            val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
            deflater.setInput(rawBytes)
            deflater.finish()
            val compBuf = ByteArray(maxOf(rawBytes.size + 64, 128))
            val compOut = ByteArrayOutputStream()
            while (!deflater.finished()) {
                val count = deflater.deflate(compBuf)
                if (count > 0) compOut.write(compBuf, 0, count)
            }
            deflater.end()
            val deflated = compOut.toByteArray()
            val useStored = deflated.size >= rawBytes.size
            val payload = if (useStored) rawBytes else deflated
            val method = if (useStored) ZipEntry.STORED else ZipEntry.DEFLATED

            val offset = archive.size().toLong()
            // Local File Header with general purpose bit flag = 0x0000 (no bit 3 streaming descriptor)
            putU32(archive, 0x04034B50L)
            putU16(archive, 20)
            putU16(archive, 0)
            putU16(archive, method)
            putU16(archive, dosTime)
            putU16(archive, dosDate)
            putU32(archive, crc)
            putU32(archive, payload.size.toLong())
            putU32(archive, rawBytes.size.toLong())
            putU16(archive, nameBytes.size)
            putU16(archive, 0)
            archive.write(nameBytes)
            archive.write(payload)

            cdRecords.add(WrittenEntry(nameBytes, method, crc, payload.size.toLong(), rawBytes.size.toLong(), offset))
        }

        val cdOffset = archive.size().toLong()
        for (rec in cdRecords) {
            putU32(archive, 0x02014B50L)
            putU16(archive, 20)
            putU16(archive, 20)
            putU16(archive, 0)
            putU16(archive, rec.method)
            putU16(archive, dosTime)
            putU16(archive, dosDate)
            putU32(archive, rec.crc)
            putU32(archive, rec.compSize)
            putU32(archive, rec.uncompSize)
            putU16(archive, rec.nameBytes.size)
            putU16(archive, 0)
            putU16(archive, 0)
            putU16(archive, 0)
            putU16(archive, 0)
            putU32(archive, 0)
            putU32(archive, rec.localHeaderOffset)
            archive.write(rec.nameBytes)
        }
        val cdSize = archive.size().toLong() - cdOffset
        // End of Central Directory
        putU32(archive, 0x06054B50L)
        putU16(archive, 0)
        putU16(archive, 0)
        putU16(archive, cdRecords.size)
        putU16(archive, cdRecords.size)
        putU32(archive, cdSize)
        putU32(archive, cdOffset)
        putU16(archive, 0)

        val tmpFile = File(zipPath.parentFile, "${zipPath.name}.norm.tmp")
        FileOutputStream(tmpFile).use { it.write(archive.toByteArray()) }
        if (!tmpFile.renameTo(zipPath)) {
            tmpFile.copyTo(zipPath, overwrite = true)
            tmpFile.delete()
        }
    }
}

val generateBridgeBuildConfig = tasks.register<GenerateBridgeBuildConfigTask>("generateBridgeBuildConfig") {
    group = "build"
    description = "Generates BridgeBuildConfig.java with the resolved helper certificate SHA-256."
    expectedHelperCertSha256.set(rootProject.extra["opalDeskCertSha256"] as String)
    helperPackage.set("io.github.lengsukq.opaldesk")
    opalCastProtocolVersion.set(2)
    signingSource.set(rootProject.extra["opalDeskSigningSource"] as String)
    pluginPublicKey.set(providers.gradleProperty("officialPluginPublicKey").orElse(""))
    pluginMode.set(providers.gradleProperty("officialPluginMode").orElse("preview"))
    outputDir.set(layout.buildDirectory.dir("generated/bridgeConfig"))
}

val officialPluginBuild = providers.gradleProperty("officialPluginMode").orNull == "official"
val moonlightPluginSources = rootProject.file("plugins/moonlight/src")
val ipv6PluginSources = rootProject.file("plugins/ipv6/src")

sourceSets {
    named("main") {
        java.setSrcDirs(listOf("src"))
        java.srcDir(rootProject.file("shared/input/src"))
        java.srcDir(rootProject.file("shared/plugins/src"))
        java.srcDir(generateBridgeBuildConfig.map { it.outputDir })
        if (!officialPluginBuild) {
            java.srcDir(moonlightPluginSources)
            java.srcDir(ipv6PluginSources)
        }
    }
    named("test") {
        java.setSrcDirs(listOf("test"))
        // Official core excludes implementation code. JVM tests compile the real
        // plugin sources as test fixtures, never as part of the official daemon.
        if (officialPluginBuild) {
            java.srcDir(moonlightPluginSources)
            java.srcDir(ipv6PluginSources)
        }
        resources.srcDir(rootProject.file("shared/input/test-vectors"))
    }
}

val moonlightPluginRuntime by configurations.creating
val moonlightCodec = "io.github.jaredmdobson:concentus:1.0.2"
dependencies {
    compileOnly(files(androidJar))
    add(moonlightPluginRuntime.name, moonlightCodec)
    if (!officialPluginBuild) implementation(moonlightCodec)
    testImplementation(moonlightCodec)
    testCompileOnly(files(androidJar))
    testImplementation("junit:junit:4.13.2")
}

val compileJavaTask = tasks.named<JavaCompile>("compileJava")

val pluginHostClasspath = tasks.register<Jar>("pluginHostClasspath") {
    dependsOn(compileJavaTask)
    archiveFileName.set("plugin-host-classpath.jar")
    destinationDirectory.set(layout.buildDirectory.dir("plugins/host"))
    from(compileJavaTask.flatMap { it.destinationDirectory })
    exclude("io/github/lengsukq/opaldesk/extensions/**")
}

fun registerPluginDex(name: String, sources: File): TaskProvider<Exec> {
    val suffix = name.replaceFirstChar { it.uppercaseChar() }
    val compile = tasks.register<JavaCompile>("compile${suffix}PluginJava") {
        dependsOn(pluginHostClasspath)
        source(fileTree(sources) { include("**/*.java") })
        if (name == "ipv6") source(fileTree(rootProject.file("plugins/ipv6/helper/src")) { include("**/*.java") })
        classpath = files(pluginHostClasspath.flatMap { it.archiveFile }, androidJar)
        if (name == "moonlight") classpath += moonlightPluginRuntime
        destinationDirectory.set(layout.buildDirectory.dir("plugins/$name/classes"))
    }
    val jar = tasks.register<Jar>("jar${suffix}Plugin") {
        dependsOn(compile)
        from(compile.flatMap { it.destinationDirectory })
        archiveFileName.set("plugin.jar")
        destinationDirectory.set(layout.buildDirectory.dir("plugins/$name/jar"))
    }
    val output = layout.buildDirectory.dir("plugins/$name/dex")
    return tasks.register<Exec>("dex${suffix}Plugin") {
        dependsOn(jar, pluginHostClasspath)
        inputs.file(jar.flatMap { it.archiveFile })
        inputs.file(pluginHostClasspath.flatMap { it.archiveFile })
        inputs.file(androidJar)
        if (name == "moonlight") inputs.files(moonlightPluginRuntime)
        outputs.file(output.map { it.file("classes.dex") })
        doFirst {
            val dir = output.get().asFile
            dir.mkdirs()
            val arguments = mutableListOf(d8Executable.absolutePath, "--min-api", "30", "--lib", androidJar.absolutePath,
                "--classpath", pluginHostClasspath.get().archiveFile.get().asFile.absolutePath,
                "--output", dir.absolutePath, jar.get().archiveFile.get().asFile.absolutePath)
            if (name == "moonlight") arguments += moonlightPluginRuntime.files.map { it.absolutePath }.sorted()
            commandLine(arguments)
            environment("JAVA_HOME", System.getProperty("java.home"))
        }
        doLast {
            val files = output.get().asFile.listFiles()?.filter { it.name.endsWith(".dex") }.orEmpty()
            check(files.size == 1 && files[0].name == "classes.dex" && files[0].length() > 112) {
                "Plugin must produce exactly one nonempty DEX"
            }
        }
    }
}

val moonlightPluginDex = registerPluginDex("moonlight", moonlightPluginSources)
val ipv6PluginDex = registerPluginDex("ipv6", ipv6PluginSources)
tasks.named<Copy>("stageMoonlightPluginPayload") {
    dependsOn(moonlightPluginDex)
    from(layout.buildDirectory.file("plugins/moonlight/dex/classes.dex")) { rename { "plugin.dex" } }
}
tasks.register<Copy>("stageIpv6PluginPayload") {
    dependsOn(ipv6PluginDex)
    from(layout.buildDirectory.file("plugins/ipv6/dex/classes.dex")) { rename { "plugin.dex" } }
    into(layout.buildDirectory.dir("plugins/ipv6"))
}

tasks.register<Test>("testGameStreamEnetNative") {
    dependsOn(tasks.named("testClasses"), compileGameStreamEnetHost, compileGameStreamEnetTestPeer)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("*GameStreamEnetNativeTest"); includeTestsMatching("*GameStreamFecNativeTest"); includeTestsMatching("*GameStreamOpusNativeTest") }
    systemProperty("opal.gamestream.enet.lib", gameStreamHostLibrary.get().asFile.absolutePath)
    systemProperty("opal.gamestream.enet.peer", gameStreamTestPeer.get().asFile.absolutePath)
}

tasks.register<Test>("testGameStreamMoonlightCore") {
    dependsOn(tasks.named("testClasses"), compileGameStreamEnetHost)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("*GameStreamMoonlightCoreTest") }
    systemProperty("opal.gamestream.enet.lib", gameStreamHostLibrary.get().asFile.absolutePath)
    systemProperty("opal.gamestream.core.client", layout.buildDirectory.file("gamestream/moonlight-core-test").get().asFile.absolutePath)
    outputs.upToDateWhen { false }
}

val dexBridgeJar = tasks.register<DexBridgeJarTask>("dexBridgeJar") {
    group = "build"
    description = "Packages compiled :bridge classes into a DEX opaldesk.jar via Android SDK d8."
    dependsOn(compileJavaTask)
    classesDir.set(compileJavaTask.flatMap { it.destinationDirectory })
    runtimeJars.from(configurations.runtimeClasspath)
    // Opt-in only until device interoperability has been verified; legacy builds
    // must not acquire an NDK dependency merely to use the original cast protocol.
    if (providers.gradleProperty("gameStreamNative").orNull == "true") {
        if (providers.gradleProperty("officialPluginMode").orNull == "official") {
            throw GradleException("Official plugin distributions must not bundle Moonlight native libraries")
        }
        dependsOn(compileGameStreamEnetAndroid)
        gameStreamNativeLibraries.from(gameStreamAndroidLibrary)
    }
    d8ExecutablePath.set(d8Executable.absolutePath)
    javaHomePath.set(System.getProperty("java.home"))
    outputJar.set(layout.buildDirectory.file("libs/opaldesk.jar"))
}
