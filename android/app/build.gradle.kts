import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.xianying.beta"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.xianying.beta"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0-g0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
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
            val actualSha = MessageDigest.getInstance("SHA-256")
                .digest(input.readBytes())
                .joinToString("") { "%02x".format(it) }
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
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
