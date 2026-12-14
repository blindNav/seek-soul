import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuiltArtifactsLoader
import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// One signing key for all builds so every new APK installs as an update and keeps app data.
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}

android {
    namespace = "dev.seeksoul"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "dev.seeksoul"
        minSdk = 29
        targetSdk = 37
        // Bump versionCode for every APK you hand out: Android refuses to install a lower one over a higher one.
        versionCode = 10
        versionName = "0.10.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // GitHub repository whose Releases the in-app update check reads. Override with -PupdateRepo=owner/name.
        buildConfigField("String", "UPDATE_REPO", "\"${providers.gradleProperty("updateRepo").getOrElse("blindNav/seek-soul")}\"")
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("seeksoul") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        val signing = signingConfigs.findByName("seeksoul") ?: signingConfigs.getByName("debug")
        debug {
            signingConfig = signing
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signing
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Device tests reuse the real libFLAC fixtures of the core tests.
    sourceSets["androidTest"].resources.directories.add("../core/src/test/resources")
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
}

dependencies {
    implementation(project(":core"))
    implementation(libs.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.documentfile)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)

    androidTestImplementation(testFixtures(project(":core")))
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// ---------------------------------------------------------------------------------------------
// Key rotation signing.
//
// AGP signs every APK with the original key. When keystore.properties lists a rotated key and a
// lineage file, this re-signs the APK in place with APK Signature Scheme v3 key rotation
// (original key -> rotated key). Android 9+ then accepts it as an update to copies signed with
// either key, so installed apps keep their data. Without those entries (e.g. CI without
// secrets) the APK keeps AGP's signature.
// ---------------------------------------------------------------------------------------------

abstract class RotateSignApk : DefaultTask() {
    @get:InputFiles abstract val apkFolder: DirectoryProperty
    @get:Internal abstract val loader: Property<BuiltArtifactsLoader>
    @get:InputFiles abstract val apksignerJar: ConfigurableFileCollection
    @get:InputFile abstract val oldKeystore: RegularFileProperty
    @get:InputFile abstract val newKeystore: RegularFileProperty
    @get:InputFile abstract val lineage: RegularFileProperty
    @get:Input abstract val oldAlias: Property<String>
    @get:Input abstract val newAlias: Property<String>
    @get:Internal abstract val oldStorePass: Property<String>
    @get:Internal abstract val oldKeyPass: Property<String>
    @get:Internal abstract val newStorePass: Property<String>
    @get:Internal abstract val newKeyPass: Property<String>
    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun sign() {
        val artifacts = loader.get().load(apkFolder.get()) ?: error("No APK found in ${apkFolder.get()}")
        for (element in artifacts.elements) {
            val apk = File(element.outputFile)
            val signed = File(apk.parentFile, apk.nameWithoutExtension + "-rotated.apk")
            exec.javaexec {
                classpath(apksignerJar)
                mainClass.set("com.android.apksigner.ApkSignerTool")
                args(
                    "sign",
                    "--ks", oldKeystore.get().asFile.path, "--ks-key-alias", oldAlias.get(),
                    "--ks-pass", "env:SS_OLD_STORE", "--key-pass", "env:SS_OLD_KEY",
                    "--next-signer",
                    "--ks", newKeystore.get().asFile.path, "--ks-key-alias", newAlias.get(),
                    "--ks-pass", "env:SS_NEW_STORE", "--key-pass", "env:SS_NEW_KEY",
                    "--lineage", lineage.get().asFile.path,
                    // Use the new key on every supported Android version (v3 rotation works from API 28).
                    "--rotation-min-sdk-version", "28",
                    "--out", signed.path,
                    apk.path,
                )
                environment("SS_OLD_STORE", oldStorePass.get())
                environment("SS_OLD_KEY", oldKeyPass.get())
                environment("SS_NEW_STORE", newStorePass.get())
                environment("SS_NEW_KEY", newKeyPass.get())
            }
            signed.copyTo(apk, overwrite = true)
            signed.delete()
            File(apk.path + ".idsig").delete()
            logger.lifecycle("Signed with key rotation: ${apk.path}")
        }
    }
}

val rotation = keystoreProps.getProperty("rotatedStoreFile")?.let { keystoreProps }
if (rotation != null) {
    fun registerRotation(name: String, component: com.android.build.api.variant.Component) =
        tasks.register<RotateSignApk>(name) {
            apkFolder.set(component.artifacts.get(SingleArtifact.APK))
            loader.set(component.artifacts.getBuiltArtifactsLoader())
            apksignerJar.from(
                androidComponents.sdkComponents.sdkDirectory.map {
                    it.file("build-tools/${android.buildToolsVersion}/lib/apksigner.jar")
                },
            )
            oldKeystore.set(rootProject.file(rotation.getProperty("storeFile")))
            oldAlias.set(rotation.getProperty("keyAlias"))
            oldStorePass.set(rotation.getProperty("storePassword"))
            oldKeyPass.set(rotation.getProperty("keyPassword"))
            newKeystore.set(rootProject.file(rotation.getProperty("rotatedStoreFile")))
            newAlias.set(rotation.getProperty("rotatedKeyAlias"))
            newStorePass.set(rotation.getProperty("rotatedStorePassword"))
            newKeyPass.set(rotation.getProperty("rotatedKeyPassword"))
            lineage.set(rootProject.file(rotation.getProperty("lineageFile")))
            outputs.upToDateWhen { false }
        }

    androidComponents.onVariants { variant ->
        val cap = variant.name.replaceFirstChar(Char::uppercase)
        val task = registerRotation("rotateSign$cap", variant)
        // The instrumented-test APK must carry the same signature as the app it tests.
        val testTask = variant.androidTest?.let { registerRotation("rotateSign${cap}AndroidTest", it) }
        // Make `assembleX` (and `installX`) always produce the rotation-signed APK.
        afterEvaluate {
            tasks.named("assemble$cap") { finalizedBy(task) }
            tasks.matching { it.name == "install$cap" }.configureEach { dependsOn(task) }
            if (testTask != null) {
                tasks.matching { it.name == "assemble${cap}AndroidTest" }.configureEach { finalizedBy(testTask) }
                tasks.matching { it.name == "connected${cap}AndroidTest" || it.name == "install${cap}AndroidTest" }
                    .configureEach { dependsOn(task, testTask) }
            }
        }
    }
}
