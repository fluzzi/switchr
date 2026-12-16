import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val switchrVersionCodeProp = providers.gradleProperty("switchrVersionCode").orNull
val resolvedVersionCode: Int = if (switchrVersionCodeProp == null) {
    1
} else {
    val trimmedCode = switchrVersionCodeProp.trim()
    val parsedCode = trimmedCode.toIntOrNull()
        ?: throw GradleException("Invalid switchrVersionCode: must be an integer >= 1")
    if (parsedCode < 1) {
        throw GradleException("Invalid switchrVersionCode: must be an integer >= 1")
    }
    parsedCode
}

val switchrVersionNameProp = providers.gradleProperty("switchrVersionName").orNull
val versionNamePattern = Regex("^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$")
val resolvedVersionName: String = if (switchrVersionNameProp == null) {
    "1.0.0"
} else {
    val trimmedName = switchrVersionNameProp.trim()
    if (trimmedName.isEmpty() || !versionNamePattern.matches(trimmedName)) {
        throw GradleException("Invalid switchrVersionName: must match ^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$")
    }
    trimmedName
}

val releaseKeystorePath = System.getenv("SWITCHR_KEYSTORE_PATH")?.trim().orEmpty()
val releaseKeystorePassword = System.getenv("SWITCHR_KEYSTORE_PASSWORD").orEmpty()
val releaseKeyAlias = System.getenv("SWITCHR_KEY_ALIAS")?.trim().orEmpty()
val releaseKeyPassword = System.getenv("SWITCHR_KEY_PASSWORD").orEmpty()
val hasCompleteReleaseSigningEnv = releaseKeystorePath.isNotEmpty() &&
    releaseKeystorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "com.switchr.app"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.switchr.app"
        minSdk = 31
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
    }

    signingConfigs {
        create("release") {
            if (hasCompleteReleaseSigningEnv) {
                storeFile = rootProject.file(releaseKeystorePath)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            if (hasCompleteReleaseSigningEnv) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        checkDependencies = true
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

val releasePackagingTaskNames = setOf(
    "assembleRelease",
    "packageRelease",
    "bundleRelease",
    "packageReleaseBundle",
    "signReleaseBundle",
    "validateSigningRelease",
    "packageReleaseUniversalApk",
    "installRelease",
)

gradle.taskGraph.whenReady {
    val requiresReleaseSigning = !gradle.startParameter.isDryRun && allTasks.any { task ->
        task.project == project && task.name in releasePackagingTaskNames
    }
    if (requiresReleaseSigning) {
        val missingEnvVars = buildList {
            if (releaseKeystorePath.isEmpty()) add("SWITCHR_KEYSTORE_PATH")
            if (releaseKeystorePassword.isEmpty()) add("SWITCHR_KEYSTORE_PASSWORD")
            if (releaseKeyAlias.isEmpty()) add("SWITCHR_KEY_ALIAS")
            if (releaseKeyPassword.isEmpty()) add("SWITCHR_KEY_PASSWORD")
        }
        if (missingEnvVars.isNotEmpty()) {
            throw GradleException(
                "Release signing requires complete environment variables: ${missingEnvVars.joinToString(", ")}",
            )
        }
        val ksFile = rootProject.file(releaseKeystorePath)
        if (!ksFile.isFile || ksFile.length() <= 0L) {
            throw GradleException(
                "Release keystore file specified by SWITCHR_KEYSTORE_PATH is missing or empty",
            )
        }
    }
}

tasks.withType<Test>().configureEach {
    dependsOn("processDebugManifest")
    inputs.files(
        rootProject.file("GEMINI.md"),
        rootProject.file("README.md"),
        rootProject.file(".gitignore"),
        rootProject.file(".github/workflows/release.yml"),
        rootProject.file("Dockerfile.build"),
        rootProject.file("scripts/verify.sh"),
        rootProject.file("scripts/deploy.sh"),
        rootProject.file("scripts/release.sh"),
        project.file("proguard-rules.pro"),
        project.file("src/main/AndroidManifest.xml"),
        project.file("src/main/res/xml/switchr_accessibility_service.xml"),
        project.file("src/main/res/xml/data_extraction_rules.xml"),
        layout.buildDirectory.dir("intermediates/merged_manifests/debug"),
    ).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    systemProperty("switchr.repoRoot", rootProject.projectDir.absolutePath)
    systemProperty(
        "switchr.mergedManifestDir",
        layout.buildDirectory.dir("intermediates/merged_manifests/debug").get().asFile.absolutePath,
    )
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
