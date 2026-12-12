import java.util.Properties
import java.util.UUID
import java.util.zip.ZipFile
import java.security.MessageDigest
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    jvmToolchain(21)
}

val resolvedSdkDir = (rootProject.extra["opalDeskAndroidSdkDir"] as? String).orEmpty()
val hasAndroid37Minor2 = resolvedSdkDir.isNotBlank() &&
    file("$resolvedSdkDir/platforms/android-37.2/android.jar").isFile
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) {
        f.inputStream().use { load(it) }
    }
}
fun resolveBuildSecret(propName: String, localKey: String, vararg envNames: String): String {
    val fromProp = project.findProperty(propName)?.toString()?.trim().orEmpty()
    if (fromProp.isNotEmpty()) return fromProp
    val fromLocal = localProps.getProperty(localKey)?.trim().orEmpty()
    if (fromLocal.isNotEmpty()) return fromLocal
    for (envName in envNames) {
        val fromEnv = System.getenv(envName)?.trim().orEmpty()
        if (fromEnv.isNotEmpty()) return fromEnv
    }
    return ""
}
fun escapeBuildConfigString(raw: String): String =
    "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val resolvedSentryDsn = resolveBuildSecret("sentryDsn", "opaldesk.sentry.dsn", "OPALDESK_SENTRY_DSN", "SENTRY_DSN")
val resolvedSentryTunnelUrl = resolveBuildSecret(
    "sentryTunnelUrl",
    "opaldesk.sentry.tunnelUrl",
    "OPALDESK_SENTRY_TUNNEL_URL",
    "SENTRY_TUNNEL_URL",
)
val resolvedFeedbackStatusUrl = resolveBuildSecret(
    "feedbackStatusUrl",
    "opaldesk.feedback.statusUrl",
    "OPALDESK_FEEDBACK_STATUS_URL",
    "FEEDBACK_STATUS_URL",
)

val officialPluginBuild = rootProject.extra["opalDeskPluginMode"] == "official"
val officialPluginKey = rootProject.extra["opalDeskPluginPublicKey"] as String
require(officialPluginBuild == officialPluginKey.isNotEmpty()) { "Plugin trust key and build mode must agree" }
val generatedSentryMetadata = layout.buildDirectory.dir("generated/sentryReleaseAssets")

@Suppress("UnstableApiUsage")
android {
    namespace = "io.github.lengsukq.opaldesk"
    buildToolsVersion = "37.0.0"
    compileSdk {
        version = release(37) {
            minorApiLevel = if (hasAndroid37Minor2) 2 else 0
        }
    }

    defaultConfig {
        applicationId = "io.github.lengsukq.opaldesk"
        minSdk = 30
        targetSdk = 37
        versionCode = 10039
        versionName = "1.0.39"
        providers.gradleProperty("gameStreamPreviewVersion").orNull?.let { versionName = it }
        buildConfigField("String", "OFFICIAL_PLUGIN_PUBLIC_KEY", escapeBuildConfigString(officialPluginKey))
        buildConfigField("String", "SENTRY_DSN", escapeBuildConfigString(resolvedSentryDsn))
        buildConfigField("String", "OPAL_BUILD_BATCH", escapeBuildConfigString(providers.gradleProperty("opalBuildBatch").orNull.orEmpty()))
        buildConfigField("String", "SENTRY_TUNNEL_URL", escapeBuildConfigString(resolvedSentryTunnelUrl))
        buildConfigField("String", "FEEDBACK_STATUS_URL", escapeBuildConfigString(resolvedFeedbackStatusUrl))
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    sourceSets {
        named("main") {
            manifest.srcFile("AndroidManifest.xml")
            java.directories.clear()
            java.directories.add("src")
            java.directories.add("../shared/input/src")
            java.directories.add("../shared/network/src")
            java.directories.add("../shared/plugins/src")
            if (!officialPluginBuild) java.directories.add("../plugins/ipv6/helper/src")
            kotlin.directories.clear()
            kotlin.directories.add("src")
            kotlin.directories.add("../shared/feedback/src")
            res.directories.clear()
            res.directories.add("res")
            jniLibs.directories.clear()
            jniLibs.directories.add("jniLibs")
            assets.directories.clear()
            assets.directories.add(layout.buildDirectory.dir("generated/opaldeskAssets").get().asFile.absolutePath)
        }
        named("test") {
            java.directories.clear()
            java.directories.add("test")
            if (officialPluginBuild) java.directories.add("../plugins/ipv6/helper/src")
            kotlin.directories.clear()
            kotlin.directories.add("test")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        noCompress += "jar"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    val activeKsPath = (rootProject.extra["opalDeskSigningKeystorePath"] as? String).orEmpty()
    val activeKs = activeKsPath.takeIf { it.isNotBlank() }?.let { file(it) }
    val signingPass = (rootProject.extra["opalDeskSigningPassword"] as? String).orEmpty()
    val signingAlias = (rootProject.extra["opalDeskSigningAlias"] as? String).orEmpty().ifBlank { "opaldesk" }

    val isHelperReleaseTaskRequested = gradle.startParameter.taskNames.any { task ->
        val clean = task.trim()
        clean.contains("Release", ignoreCase = true) &&
            (clean.startsWith(":helper:", ignoreCase = true) || !clean.startsWith(":"))
    }
    val requireReleaseKey = (System.getenv("OPALDESK_REQUIRE_RELEASE_KEY") == "1")
        || (project.findProperty("requireReleaseKey")?.toString()?.equals("true", ignoreCase = true) == true)
        || (isHelperReleaseTaskRequested && System.getenv("GITHUB_REF")?.startsWith("refs/tags/v") == true)
    val allowUnsignedRelease = !requireReleaseKey && (
        (System.getenv("OPALDESK_ALLOW_UNSIGNED_RELEASE") == "1")
            || (project.findProperty("allowUnsignedRelease")?.toString()?.equals("true", ignoreCase = true) == true)
        )

    if ((requireReleaseKey || (isHelperReleaseTaskRequested && !allowUnsignedRelease)) && activeKs == null) {
        throw GradleException(
            "Release build requires OPALDESK_KEYSTORE (or local opaldesk.p12). " +
                "Run ./scripts/init-signing.sh to generate a local signing certificate, or for keyless CI verification " +
                "pass -PallowUnsignedRelease=true (or OPALDESK_ALLOW_UNSIGNED_RELEASE=1)."
        )
    }

    signingConfigs {
        if (activeKs != null) {
            create("extrelease") {
                storeFile = activeKs
                storeType = "PKCS12"
                storePassword = signingPass
                keyAlias = signingAlias
                keyPassword = signingPass
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Never fall back to debug keystore for release builds: if no release keystore is configured
            // (e.g. keyless CI verification), emit an unsigned APK instead of a debug-signed APK.
            signingConfig = if (activeKs != null) {
                signingConfigs.getByName("extrelease")
            } else {
                null
            }
        }
        debug {
            // If a release keystore is configured, sign debug with it too so upgrade/daemon trust stays unified.
            // Otherwise AGP uses standard ~/.android/debug.keystore, which :bridge:generateBridgeBuildConfig auto-matches.
            if (activeKs != null) {
                signingConfig = signingConfigs.getByName("extrelease")
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.compose.foundation:foundation:1.12.0")
    implementation("org.jetbrains.compose.ui:ui:1.12.0")
    // Window and Window Core are already supplied transitively by Compose/Miuix.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("top.yukonga.miuix.kmp:miuix-ui:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-preference:0.9.4")
    implementation("top.yukonga.miuix.kmp:miuix-icons:0.9.4")
    // Squircle is a transitive dependency of miuix-ui.
    implementation("dev.rikka.shizuku:aidl:13.1.5")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("io.sentry:sentry-android:8.64.0") {
        // OpalDesk reports crashes, ANRs and user-submitted logs, not session recordings.
        // Keep core and NDK crash reporting; omit the optional Replay implementation.
        exclude(group = "io.sentry", module = "sentry-android-replay")
    }

    testImplementation("junit:junit:4.13.2")
    // Real JSON implementation for JVM-only mocked DNS provider tests; not shipped in the APK.
    testImplementation("org.json:json:20240303")
}

val generatedOpalAssets = layout.buildDirectory.dir("generated/opaldeskAssets")
val syncBridgeDaemonAsset = tasks.register<Sync>("syncBridgeDaemonAsset") {
    group = "build"
    description = "Stages the daemon and static assets in the current build directory."
    val dexTask = project(":bridge").tasks.named("dexBridgeJar")
    dependsOn(dexTask)
    from(project(":bridge").layout.buildDirectory.file("libs/opaldesk.jar"))
    from(layout.projectDirectory.dir("assets")) { exclude("opaldesk.jar") }
    into(generatedOpalAssets)
}

val helperAssetsJar = generatedOpalAssets.map { it.file("opaldesk.jar") }

tasks.named("preBuild") {
    dependsOn(syncBridgeDaemonAsset)
    doFirst {
        val jar = helperAssetsJar.get().asFile
        if (!jar.exists() || jar.length() < 4096L) {
            throw GradleException(
                "Missing or empty generated opaldesk.jar after :helper:syncBridgeDaemonAsset!"
            )
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(syncBridgeDaemonAsset)
}

// Generate a fresh ID at execution time (including configuration-cache reuse).
// A repeated version/batch must never accidentally resolve to a different mapping.
abstract class SentryReleaseMetadataTask : DefaultTask() {
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty
    @TaskAction
    fun generate() {
        val file = outputDirectory.file("sentry-debug-meta.properties").get().asFile
        file.parentFile.mkdirs()
        file.writeText("io.sentry.ProguardUuids=${UUID.randomUUID()}\n")
    }
}
val generateSentryReleaseMetadata = tasks.register<SentryReleaseMetadataTask>("generateSentryReleaseMetadata") {
    outputDirectory.set(generatedSentryMetadata)
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
}
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(generateSentryReleaseMetadata, SentryReleaseMetadataTask::outputDirectory)
}

// Keep an immutable mapping archive outside helper/build (survives module clean).
// Official verification has a separate archive so temporary keys cannot leak into releases.
val releaseApkDirectory = layout.buildDirectory.dir("outputs/apk/release")
val releaseMapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
val mappingArchive = rootProject.layout.projectDirectory.dir(
    if (providers.gradleProperty("opalPluginVerification").orNull == "true")
        "build/official-verification/r8-mappings" else ".opaldesk-r8-mappings"
)
val archiveReleaseMapping = tasks.register("archiveReleaseMapping") {
    dependsOn("packageRelease")
    inputs.dir(releaseApkDirectory)
    inputs.file(releaseMapping)
    // No caching: this is an archival side effect, not an intermediate build output.
    doLast {
        val apkDir = releaseApkDirectory.get().asFile
        val metadata = JsonSlurper().parse(apkDir.resolve("output-metadata.json")) as Map<*, *>
        val element = (metadata["elements"] as List<*>).single() as Map<*, *>
        val apk = apkDir.resolve(element["outputFile"] as String)
        val properties = Properties().apply {
            ZipFile(apk).use { zip ->
                zip.getInputStream(requireNotNull(zip.getEntry("assets/sentry-debug-meta.properties"))).use { load(it) }
            }
        }
        val uuid = UUID.fromString(properties.getProperty("io.sentry.ProguardUuids")).toString()
        val mapping = releaseMapping.get().asFile
        require(mapping.length() > 0) { "Empty R8 mapping" }
        fun digest(file: File): String {
            val sha = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { stream ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    sha.update(buffer, 0, count)
                }
            }
            return sha.digest().joinToString("") { "%02x".format(it) }
        }
        val record = "uuid=$uuid\napkSha256=${digest(apk)}\nmappingSha256=${digest(mapping)}\n"
        val folder = mappingArchive.dir(uuid).asFile
        val archived = folder.resolve("mapping.txt")
        val association = folder.resolve("association.properties")
        if (association.exists()) {
            require(association.readText() == record && digest(archived) == digest(mapping)) { "R8 mapping UUID collision" }
        } else {
            folder.mkdirs()
            mapping.copyTo(archived, overwrite = true)
            association.writeText(record)
        }
        logger.lifecycle("R8 mapping archived: $uuid")
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn(archiveReleaseMapping)
}
