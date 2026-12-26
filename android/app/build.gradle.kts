import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.xianying.beta"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.xianying.beta"
        minSdk = 29
        targetSdk = 34
        versionCode = 2
        versionName = "0.2.0-alpha"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

val generatedMobileClipAssets = layout.buildDirectory.dir("generated/mobileclipAssets")
val prepareMobileClipAssets = tasks.register("prepareMobileClipAssets") {
    outputs.dir(generatedMobileClipAssets)
    doLast {
        val source = providers.environmentVariable("XIANYING_MODEL_DIR").orNull
            ?: error("XIANYING_MODEL_DIR must point to the checked model asset directory")
        val expected = mapOf(
            "mobileclip_s0_image_int8.onnx" to "28e5f6d9d1b0bc9aa37addfa2cc0d681e991034ee346e5c3bab28276e60cf232",
            "mobileclip_s0_image_fp32.onnx" to "2b495164886b9074a922bff814d23af0aec019b95cfc823f700d5d7291992bd2",
            "mobileclip_s0_text_int8.onnx" to "51872c212858d60ddaa56de0151774a4f0c96b161c54e359774d02176d73ec2b",
        )
        val target = generatedMobileClipAssets.get().asFile.resolve("mobileclip")
        target.mkdirs()
        expected.forEach { (name, expectedSha) ->
            val input = File(source, name)
            require(input.isFile) { "missing model asset: $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            input.inputStream().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            require(actualSha == expectedSha) { "model SHA-256 mismatch: $name" }
            input.copyTo(File(target, name), overwrite = true)
        }
        val runtimeManifest = rootProject.projectDir.parentFile
            .resolve("models/runtime-assets.json")
        require(runtimeManifest.isFile) { "missing models/runtime-assets.json" }
        runtimeManifest.copyTo(File(target, "runtime-assets.json"), overwrite = true)
    }
}

android.sourceSets.getByName("main").assets.srcDir(generatedMobileClipAssets)
tasks.named("preBuild").configure {
    dependsOn(prepareMobileClipAssets)
}

dependencies {
    implementation(libs.onnxruntime.android)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.navigation.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coil.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.work.runtime.ktx)

    implementation(libs.media3.common)
    implementation(libs.media3.transformer)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.muxer)
    implementation(libs.media3.ui)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)

    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.coroutines.test)
    androidTestImplementation(libs.room.testing)
    androidTestImplementation(libs.work.testing)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
}
