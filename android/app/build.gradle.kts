import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

fun gatewayConfig(name: String): Map<*, *> {
    val file = rootProject.file("../server/$name")
    return if (file.isFile()) JsonSlurper().parse(file) as Map<*, *> else emptyMap<String, Any>()
}

val releaseVersion = JsonSlurper().parseText(
    providers.fileContents(rootProject.layout.projectDirectory.file("release-version.json")).asText.get()
) as Map<*, *>
val releaseName = releaseVersion["versionName"] as String
require(releaseVersion["tag"] == "v$releaseName")
val defaults = gatewayConfig("config.json")
val overrides = gatewayConfig("config.local.json")
val gatewayHost = (overrides["host"] ?: defaults["host"]) as String
val gatewayPort = (overrides["port"] ?: defaults["port"]) as Int
require(gatewayHost.matches(Regex("[a-zA-Z0-9.-]+")) && gatewayPort in 1..65535)
abstract class GenerateNetworkConfig : DefaultTask() {
    @get:InputFile abstract val template: RegularFileProperty
    @get:Input abstract val host: Property<String>
    @get:OutputDirectory abstract val output: DirectoryProperty

    @TaskAction
    fun generate() {
        val resource = output.file("xml/network_security_config.xml").get().asFile
        resource.parentFile.mkdirs()
        resource.writeText(template.get().asFile.readText().replace("@gatewayHost@", host.get()))
    }
}

androidComponents {
    onVariants(selector().withBuildType("preview")) { variant ->
        val generate = tasks.register<GenerateNetworkConfig>("generatePreviewNetworkConfig") {
            template.set(layout.projectDirectory.file("src/previewTemplates/xml/network_security_config.xml"))
            host.set(gatewayHost)
        }
        variant.sources.res?.addGeneratedSourceDirectory(generate, GenerateNetworkConfig::output)
    }
}

val releaseSigningEnabled = providers.gradleProperty("releaseSigning").orNull == "true"

fun requiredSigningEnvironmentVariable(name: String): String =
    providers.environmentVariable(name).orNull
        ?: error("$name must be set when releaseSigning=true")

android {
    namespace = "com.tapmyagent.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.tapmyagent.android"
        buildConfigField("String", "GATEWAY_ENDPOINT", "\"wss://$gatewayHost:$gatewayPort\"")
        minSdk = 26
        targetSdk = 37
        versionCode = releaseVersion["versionCode"] as Int
        versionName = releaseName.substringBefore("-")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningEnabled) {
            create("release") {
                storeFile = file(requiredSigningEnvironmentVariable("ANDROID_KEYSTORE_FILE"))
                storePassword = requiredSigningEnvironmentVariable("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = requiredSigningEnvironmentVariable("ANDROID_KEY_ALIAS")
                keyPassword = requiredSigningEnvironmentVariable("ANDROID_KEY_PASSWORD")
            }
        }
    }

    // Only the opt-in test APK contains the instrumentation entry point.
    if (providers.gradleProperty("deviceQa").orNull == "true") {
        buildTypes.create("deviceQa") {
            initWith(buildTypes.getByName("debug"))
            applicationIdSuffix = ".deviceqa"
            matchingFallbacks += "debug"
        }
        sourceSets.getByName("deviceQa") {
            res.directories.add(file("../../artifacts/device/res").path)
        }
    }

    buildTypes {
        create("preview") {
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".preview"
            versionNameSuffix = "-test.29"
        }

        release {
            versionNameSuffix = releaseName.removePrefix(releaseName.substringBefore("-"))
            // Never ship the build machine’s local gateway as the user default.
            buildConfigField("String", "GATEWAY_ENDPOINT", "\"\"")
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseSigningEnabled) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

room3 {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    implementation(libs.android.svg)
    implementation(libs.androidx.core)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore)
    implementation(libs.highlights)
    implementation(libs.haze)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.java.websocket)
    implementation(libs.jsch)
    implementation(libs.telephoto.subsampling)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.sqlite.framework)
    implementation(libs.material)
    implementation(libs.markdown.renderer.code)
    implementation(libs.markdown.renderer.m3)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    ksp(libs.androidx.room.compiler)
}
