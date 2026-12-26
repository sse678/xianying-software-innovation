package com.xianying.g0

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Build-contract test for model license/notice packaging (BFD/许可条件),
 * static model asset integrity, and the pinned runtime-assets.json trust root.
 * The packaged generated assets are produced by prepareMobileClipAssets, which
 * is re-run on every testDebugUnitTest (outputs.upToDateWhen { false }).
 */
class AssetPackagingTest {
    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun generatedAssetsCarryModelLicensesAndNotices() {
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
            "licenses/Apache-2.0.txt" to
                "50e6751797c50dedd75ef1b8a0d9e42f5f8472e9fbce91f34718e9f97b0c780a",
            "licenses/MIT.txt" to
                "2f07c72751aed99790b8a4869cf2311df85a860b22ded05fa22803587a48922c",
        )
        expected.forEach { (relative, expectedSha) ->
            val file = File(generated, relative)
            assertTrue("missing packaged legal asset: $relative", file.isFile)
            assertEquals(expectedSha, sha256(file))
        }
    }

    @Test
    fun runtimeAssetsManifestIsPinnedAndCopiedVerbatim() {
        val repoManifest = File("../../models/runtime-assets.json")
        assertTrue("missing models/runtime-assets.json", repoManifest.isFile)
        assertEquals(
            "runtime-assets.json pinned hash mismatch",
            "f1a27967279bf074428cc6f3e5c0b06cb434ed861eca0514c6d770253544ccf5",
            sha256(repoManifest),
        )
        val generated = File("build/generated/mobileclipAssets/mobileclip/runtime-assets.json")
        assertTrue("missing packaged runtime-assets.json", generated.isFile)
        assertEquals(sha256(repoManifest), sha256(generated))
    }

    @Test
    fun staticModelAssetsMatchRuntimeManifestHashes() {
        val manifestText = File("../../models/runtime-assets.json").readText()
        val pairs = Regex(
            "\"fileName\"\\s*:\\s*\"([^\"]+)\"[\\s\\S]*?\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"",
        ).findAll(manifestText).associate { it.groupValues[1] to it.groupValues[2] }
        assertTrue("runtime-assets.json carries no asset hashes", pairs.isNotEmpty())

        val assets = File("src/main/assets/mobileclip")
        listOf("bpe_simple_vocab_16e6.gzip", "prompt_vectors.json").forEach { name ->
            val file = File(assets, name)
            assertTrue("missing static model asset: $name", file.isFile)
            assertEquals("hash mismatch for $name", pairs.getValue(name), sha256(file))
        }
    }
}
