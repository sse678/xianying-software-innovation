import java.security.MessageDigest

/** Pinned SHA-256 of models/runtime-assets.json (the model hash manifest). */
val RUNTIME_ASSETS_SHA256 = "f1a27967279bf074428cc6f3e5c0b06cb434ed861eca0514c6d770253544ccf5"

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

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val prepareMobileClipAssets = tasks.register("prepareMobileClipAssets") {
    outputs.dir(generatedMobileClipAssets)
    outputs.upToDateWhen { false }
    inputs.property(
        "xianyingModelDir",
        providers.environmentVariable("XIANYING_MODEL_DIR").orElse(""),
    )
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
            require(sha256Hex(input) == expectedSha) { "model SHA-256 mismatch: $name" }
            input.copyTo(File(target, name), overwrite = true)
        }
        val staticAssets = mapOf(
            "bpe_simple_vocab_16e6.gzip" to "924691ac288e54409236115652ad4aa250f48203de50a9e4722a6ecd48d6804a",
            "prompt_vectors.json" to "89285e870f211b28c4f17c7a5610bb7b544c0c61492bd1c24e530b1cbf46a0f5",
        )
        staticAssets.forEach { (name, expectedSha) ->
            val input = File(projectDir, "src/main/assets/mobileclip/$name")
            require(input.isFile) { "missing static model asset: $name" }
            require(sha256Hex(input) == expectedSha) { "static model asset SHA-256 mismatch: $name" }
        }
        val legalFiles = mapOf(
            "licenses/Apple-ML-Research-Model-License.txt" to "d8f5d9dfbdb60dc81b8f1720421699e7811070f0b46f6668f90253d5ac8c0b20",
            "licenses/MobileCLIP-Code-MIT.txt" to "e7b09f708a137b12d14656d05dce036353b426f53eebd215106738a00a0a9357",
            "notices/MobileCLIP-Source-Notice.txt" to "904ce7a0728947bfc4338710a013c987059aabf2cc0a266728576d75ccced533",
            "notices/MobileCLIP-ONNX-Derivative-Notice.txt" to "4110d20a5ebdca3500a55b9d0cbdfa814537c1615088f9959d17db24203c346a",
            "licenses/Apache-2.0.txt" to "50e6751797c50dedd75ef1b8a0d9e42f5f8472e9fbce91f34718e9f97b0c780a",
            "licenses/MIT.txt" to "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c",
        )
        val repoRoot = rootProject.projectDir.parentFile
        legalFiles.forEach { (relative, expectedSha) ->
            val input = File(repoRoot, relative)
            require(input.isFile) { "missing model/component license or notice: $relative" }
            require(sha256Hex(input) == expectedSha) { "legal file SHA-256 mismatch: $relative" }
            val destination = File(target, relative)
            destination.parentFile.mkdirs()
            input.copyTo(destination, overwrite = true)
        }
        val runtimeManifest = repoRoot.resolve("models/runtime-assets.json")
        require(runtimeManifest.isFile) { "missing models/runtime-assets.json" }
        require(sha256Hex(runtimeManifest) == RUNTIME_ASSETS_SHA256) {
            "runtime-assets.json SHA-256 mismatch"
        }
        runtimeManifest.copyTo(File(target, "runtime-assets.json"), overwrite = true)
    }
}

android.sourceSets.getByName("main").assets.srcDir(generatedMobileClipAssets)
tasks.named("preBuild").configure {
    dependsOn(prepareMobileClipAssets)
}
tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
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
