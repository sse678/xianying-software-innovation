package com.xianying.g0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Build-contract test for model license/notice packaging (BFD/许可条件) and
 * static model asset integrity (runtime-assets.json hashes).
 */
class AssetPackagingTest {
    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun apkGeneratedAssetsCarryModelLicensesAndNotices() {
        val generated = File("build/generated/mobileclipAssets/mobileclip")
        val expected = mapOf(
            "licenses/Apple-ML-Research-Model-License.txt" to
                "d8f5d9dfbdb60dc81b8f1720421699e7811070f0b46f6668f90253d5ac8c0b20",
            "licenses/MobileCLIP-Code-MIT.txt" to
                "e7b09f708a137b12d14656d05dce036353b426f53eebd215106738a00a0a9357",
            "notices/MobileCLIP-Source-Notice.txt" to
                "904ce7a0728947bfc4338710a013c987059aabf2cc0a266728576d75ccced533",
            "notices/MobileCLIP-ONNX-Derivative-Notice.txt" to
                "4110d20a5ebdca3500a55b9d0cbdfa814537c1615088f9959d17db24203c346a",
        )
        expected.forEach { (relative, expectedSha) ->
            val file = File(generated, relative)
            assertTrue("missing packaged legal asset: $relative", file.isFile)
            assertEquals(expectedSha, sha256(file))
        }
        assertTrue(
            "missing packaged runtime-assets.json",
            File(generated, "runtime-assets.json").isFile,
        )
    }

    @Test
    fun staticModelAssetsMatchRuntimeManifestHashes() {
        val assets = File("src/main/assets/mobileclip")
        val expected = mapOf(
            "bpe_simple_vocab_16e6.gzip" to
                "924691ac288e54409236115652ad4aa250f48203de50a9e4722a6ecd48d6804a",
            "prompt_vectors.json" to
                "89285e870f211b28c4f17c7a5610bb7b544c0c61492bd1c24e530b1cbf46a0f5",
        )
        expected.forEach { (name, expectedSha) ->
            val file = File(assets, name)
            assertTrue("missing static model asset: $name", file.isFile)
            assertEquals(expectedSha, sha256(file))
        }
    }
}
