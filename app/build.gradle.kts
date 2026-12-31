import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseSigningFile = providers.environmentVariable("HONGGUOTV_KEYSTORE_PROPERTIES").orNull
    ?.let(rootProject::file) ?: rootProject.file("keystore.properties")
val releaseSigning = releaseSigningFile.takeIf { it.isFile }?.let { signingFile ->
    Properties().apply { signingFile.inputStream().use(::load) }
}

val localDistribution = Properties().apply {
    val config = rootProject.file("local.properties")
    if (config.isFile) config.inputStream().use(::load)
}
fun distributionSetting(key: String) = providers.gradleProperty(key)
    .orElse(localDistribution.getProperty(key, "")).get().trim()
val distributionUrl = distributionSetting("tvDistributionUrl")
val distributionSigners = distributionSetting("tvDistributionSigners")
require(distributionUrl.isEmpty() || distributionUrl.matches(Regex("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?/?")))
require(distributionSigners.isEmpty() || distributionSigners.split(',').all { it.matches(Regex("[A-Fa-f0-9]{64}")) })
val testDistribution = providers.gradleProperty("tvLocalTest").orNull == "true"

val episodeServiceUrl = providers.gradleProperty("episodeServiceUrl").orElse("").get().trim()
require(episodeServiceUrl.none { it.isISOControl() || it == '"' || it == '\\' }) {
    "episodeServiceUrl must be a URL"
}
val primaryEpisodeServiceUrl = providers.gradleProperty("primaryEpisodeServiceUrl").orElse("").get().trim()
require(primaryEpisodeServiceUrl.none { it.isISOControl() || it == '"' || it == '\\' }) {
    "primaryEpisodeServiceUrl must be a URL"
}
val xycvipEpisodeServiceUrl = providers.gradleProperty("xycvipEpisodeServiceUrl").orElse("").get().trim()
require(xycvipEpisodeServiceUrl.none { it.isISOControl() || it == '"' || it == '\\' }) {
    "xycvipEpisodeServiceUrl must be a URL"
}

val dualPipeline = providers.gradleProperty("dualPipeline").map(String::toBooleanStrict).orNull
fun pipelineMillis(name: String, default: Int, range: IntRange): Int =
    providers.gradleProperty(name).map(String::toInt).orElse(default).get().also {
        require(it in range) { "$name must be in $range milliseconds" }
    }

android {
    namespace = "com.earthpanda.hongguotv"
    compileSdk = 36
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.earthpanda.hongguotv"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.1.4"
        buildConfigField("String", "DISTRIBUTION_URL", "\"$distributionUrl\"")
        buildConfigField("String", "DISTRIBUTION_SIGNERS", "\"$distributionSigners\"")
        buildConfigField("String", "EPISODE_SERVICE_URL", "\"$episodeServiceUrl\"")
        buildConfigField("String", "PRIMARY_EPISODE_SERVICE_URL", "\"$primaryEpisodeServiceUrl\"")
        buildConfigField("String", "XYCVIP_EPISODE_SERVICE_URL", "\"$xycvipEpisodeServiceUrl\"")
        buildConfigField("boolean", "DUAL_PIPELINE_ENABLED", (dualPipeline == true).toString())
        buildConfigField("boolean", "DUAL_PIPELINE_DEFAULT_ON_A3", (dualPipeline == null).toString())
        buildConfigField("int", "DUAL_PIPELINE_PREPARE_MS", pipelineMillis("dualPipelinePrepareMs", 5_000, 500..15_000).toString())
        buildConfigField("int", "DUAL_PIPELINE_HOLD_MS", pipelineMillis("dualPipelineHoldMs", 8_000, 500..30_000).toString())
        buildConfigField("int", "DUAL_PIPELINE_BUFFER_MS", pipelineMillis("dualPipelineBufferMs", 1_500, 500..12_000).toString())
        buildConfigField("int", "SHORT_VIDEO_BUFFER_MS", pipelineMillis("shortVideoBufferMs", 1_500, 500..12_000).toString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigning != null) {
            create("release") {
                storeFile = releaseSigningFile.parentFile.resolve(
                    requireNotNull(releaseSigning.getProperty("storeFile")) { "Release storeFile is missing" },
                )
                storePassword = requireNotNull(releaseSigning.getProperty("storePassword")) { "Release storePassword is missing" }
                keyAlias = requireNotNull(releaseSigning.getProperty("keyAlias")) { "Release keyAlias is missing" }
                keyPassword = releaseSigning.getProperty("keyPassword") ?: storePassword
            }
        }
    }

    buildTypes {
        debug {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            if (testDistribution) {
                require(releaseSigning != null && distributionSigners.isNotEmpty())
                val localPort = providers.gradleProperty("tvLocalPort").get().toInt()
                require(localPort in 1..65535)
                buildConfigField("String", "DISTRIBUTION_URL", "\"http://127.0.0.1:$localPort\"")
            }
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*",
        )
    }
}

kotlin { jvmToolchain(17) }

if (testDistribution || providers.gradleProperty("tvBaselineTest").orNull == "true") {
    require(releaseSigning != null && distributionSigners.isNotEmpty())
    require(testDistribution || distributionUrl.isNotBlank())
    val baselineCode = providers.gradleProperty("tvTestVersionCode").get().toInt()
    val baselineName = providers.gradleProperty("tvTestVersionName").get().trim()
    require(baselineCode > 0 && baselineCode < requireNotNull(android.defaultConfig.versionCode))
    require(baselineName.matches(Regex("[0-9]+(\\.[0-9]+)*")))
    val baseParts = baselineName.split('.').map(String::toInt)
    val targetParts = requireNotNull(android.defaultConfig.versionName).split('.').map(String::toInt)
    val firstDifference = (0 until maxOf(baseParts.size, targetParts.size)).firstOrNull {
        baseParts.getOrElse(it) { 0 } != targetParts.getOrElse(it) { 0 }
    }
    require(firstDifference != null &&
        baseParts.getOrElse(firstDifference) { 0 } < targetParts.getOrElse(firstDifference) { 0 })
    androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set(baselineCode)
            output.versionName.set(baselineName)
        }
    }
}

dependencies {
    implementation(project(":app-updater"))
    implementation("com.ai.media:playback-android:0.1.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.leanback:leanback:1.2.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.dokar3:quickjs-kt-android:1.0.4")
    implementation("org.brotli:dec:0.1.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.google.zxing:core:3.5.4")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
