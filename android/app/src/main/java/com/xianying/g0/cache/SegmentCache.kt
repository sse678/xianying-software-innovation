package com.xianying.g0.cache

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64

/**
 * Deterministic cache key for G0-07 hot replacement. A cached clip may be
 * reused only when the key, file length and SHA-256 all match.
 */
data class SegmentCacheKey(
    val revision: String,
    val assetFingerprint: String,
    val inMs: Long,
    val outMs: Long,
    val segmentSpecHash: String,
    val captionHash: String,
) {
    init {
        require(revision.isNotBlank() && assetFingerprint.isNotBlank()) { "key fields must be non-blank" }
        require(inMs >= 0 && outMs > inMs) { "invalid time range" }
        require(segmentSpecHash.matches(HEX_64) && captionHash.matches(HEX_64)) {
            "spec and caption hashes must be 64 lowercase hex characters"
        }
        listOf(revision, assetFingerprint).forEach {
            require(!it.contains('|') && !it.contains('\n')) { "invalid key field" }
        }
    }

    fun asString(): String = listOf(
        revision,
        assetFingerprint,
        inMs.toString(),
        outMs.toString(),
        segmentSpecHash,
        captionHash,
    ).joinToString("|")

    val safeId: String get() = Hashes.sha256Hex(asString().toByteArray(StandardCharsets.UTF_8))

    companion object {
        private val HEX_64 = Regex("^[0-9a-f]{64}$")
    }
}

data class SegmentCacheEntry(
    val key: SegmentCacheKey,
    val file: File,
    val length: Long,
    val sha256: String,
)

class SegmentCache(private val directory: File) {

    fun verify(key: SegmentCacheKey): SegmentCacheEntry? {
        val metadata = metadataFile(key)
        val clip = clipFile(key)
        if (!metadata.isFile || !clip.isFile) return null
        return try {
            val lines = metadata.readLines(Charsets.UTF_8)
            require(lines.size == 3) { "invalid metadata" }
            val (storedKey, storedLength, storedSha) = lines
            require(
                String(
                    Base64.getDecoder().decode(storedKey.removePrefix("key:")),
                    StandardCharsets.UTF_8,
                ) == key.asString(),
            ) { "cache key mismatch" }
            val length = storedLength.removePrefix("length:").toLong()
            val sha = storedSha.removePrefix("sha256:")
            require(sha.matches(Regex("^[0-9a-f]{64}$"))) { "invalid stored hash" }
            val actualLength = clip.length()
            if (actualLength != length) {
                invalidate(key)
                return null
            }
            val actualSha = Hashes.sha256Hex(clip)
            if (actualSha != sha) {
                invalidate(key)
                return null
            }
            SegmentCacheEntry(key, clip, actualLength, actualSha)
        } catch (_: Exception) {
            invalidate(key)
            null
        }
    }

    @Synchronized
    fun put(key: SegmentCacheKey, source: File): SegmentCacheEntry {
        require(source.isFile) { "source clip does not exist" }
        directory.mkdirs()
        val checksum = Hashes.sha256Hex(source)
        val length = source.length()
        val clip = clipFile(key)
        val metadata = metadataFile(key)
        val suffix = java.util.UUID.randomUUID().toString()
        val tempClip = File(directory, ".${key.safeId}.$suffix.clip.tmp")
        val tempMeta = File(directory, ".${key.safeId}.$suffix.meta.tmp")
        try {
            Files.copy(source.toPath(), tempClip.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val encodedKey = Base64.getEncoder().encodeToString(
                key.asString().toByteArray(StandardCharsets.UTF_8),
            )
            Files.write(
                tempMeta.toPath(),
                listOf("key:$encodedKey", "length:$length", "sha256:$checksum"),
                Charsets.UTF_8,
            )
            Files.move(tempClip.toPath(), clip.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            Files.move(tempMeta.toPath(), metadata.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return SegmentCacheEntry(key, clip, length, checksum)
        } catch (error: Exception) {
            tempClip.delete()
            tempMeta.delete()
            throw error
        }
    }

    @Synchronized
    fun putIfAbsent(key: SegmentCacheKey, producer: (File) -> Unit): SegmentCacheEntry {
        verify(key)?.let { return it }
        val temp = File(directory, ".${key.safeId}.${java.util.UUID.randomUUID()}.produce.tmp")
        try {
            producer(temp)
            return put(key, temp)
        } finally {
            temp.delete()
        }
    }

    fun invalidate(key: SegmentCacheKey) {
        metadataFile(key).delete()
        clipFile(key).delete()
    }

    private fun clipFile(key: SegmentCacheKey): File = File(directory, "${key.safeId}.mp4")
    private fun metadataFile(key: SegmentCacheKey): File = File(directory, "${key.safeId}.meta")
}

object Hashes {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Streams the file in 64 KiB chunks so large clips never load into heap. */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
