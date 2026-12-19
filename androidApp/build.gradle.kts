import com.android.build.api.variant.impl.VariantOutputImpl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.time.Instant

val buildVersionCode = (Instant.now().epochSecond / 60).toInt()

fun String.asApkFileNamePart(): String =
    replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "unknown" }

fun apkFileName(versionName: String, versionCode: Int, buildType: String): String =
    "${rootProject.name.asApkFileNamePart()}-v${versionName.asApkFileNamePart()}-$versionCode-${buildType.asApkFileNamePart()}.apk"

plugins {
    alias(libs.plugins.kotlinAndroid)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

val rnnoiseNative by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

val prepareRnnoiseJni by tasks.registering(Sync::class) {
    from(zipTree(rnnoiseNative.elements.map { it.single().asFile })) {
        include("jni/*/librnnoise_jni.so")
        eachFile { path = path.removePrefix("jni/") }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("generated/rnnoise/jniLibs"))
}

android {
    namespace = "org.debs.kalog"
    sourceSets.getByName("main").jniLibs.srcDir(prepareRnnoiseJni)
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    ndkVersion = "30.0.16248370"
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }

    defaultConfig {
        externalNativeBuild.cmake.arguments += "-DANDROID_STL=c++_static"
        applicationId = "org.debs.kalog"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = buildVersionCode
        versionName = "1.0.0"
    }
    packaging {
        resources {
            excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            merges += "/META-INF/LICENSE.md"
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

androidComponents {
    onVariants { variant ->
        variant.lifecycleTasks.registerPreBuild(prepareRnnoiseJni)
        variant.outputs.forEach { output ->
            val variantOutput = output as VariantOutputImpl
            variantOutput.outputFileName.set(
                output.versionName.zip(output.versionCode) { versionName, versionCode ->
                    apkFileName(
                        versionName = versionName,
                        versionCode = versionCode,
                        buildType = variant.buildType.orEmpty(),
                    )
                }
            )
        }
    }
}

dependencies {
    rnnoiseNative("cn.enaium.rnnoise:rnnoise-kmp-android:${libs.versions.rnnoise.get()}@aar")
    coreLibraryDesugaring(libs.desugar.jdk)
    implementation(projects.composeApp)
    implementation(projects.feature.chat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.koin.android)

    debugImplementation(libs.androidx.ui.tooling)
}
