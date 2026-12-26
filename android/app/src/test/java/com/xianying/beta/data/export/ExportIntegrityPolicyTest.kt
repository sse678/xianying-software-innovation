package com.xianying.beta.data.export

import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.SegmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExportIntegrityPolicyTest {

    private fun segment(key: String, status: String = "DONE") =
        SegmentEntity(key, "/clips/$key.mp4", 128L, "sha-$key", status, 100L)

    private fun output(revision: Long = 3L, size: Long = 2048L, uri: String? = "content://media/external/video/media/9") =
        OutputEntity("hash-$revision", "p1", revision, "/exports/film.mp4", size, "film-sha", uri, 1234L)

    @Test
    fun readBackMatchingSizeAndShaPasses() {
        assertTrue(ExportIntegrityPolicy.isReadBackMatching(12L, "abc123", 12L, "ABC123"))
    }

    @Test
    fun readBackTruncatedLengthRejected() {
        assertFalse(ExportIntegrityPolicy.isReadBackMatching(12L, "abc123", 10L, "abc123"))
    }

    @Test
    fun readBackDifferentShaRejectedEvenWithSameSize() {
        assertFalse(ExportIntegrityPolicy.isReadBackMatching(12L, "abc123", 12L, "def456"))
    }

    @Test
    fun readBackEmptyOrNonPositiveExpectedSizeRejected() {
        assertFalse(ExportIntegrityPolicy.isReadBackMatching(0L, "", 0L, ""))
    }

    @Test
    fun publishUpdateReturningOneAcceptedAndZeroRejected() {
        assertTrue(ExportIntegrityPolicy.isPublishSuccessful(1))
        assertFalse(ExportIntegrityPolicy.isPublishSuccessful(0))
        assertFalse(ExportIntegrityPolicy.isPublishSuccessful(2))
        assertEquals("EXPORT_PUBLISH_FAILED", ExportIntegrityPolicy.EXPORT_PUBLISH_FAILED)
    }

    @Test
    fun completedOutputWithSameRevisionAndValidFileIsReused() {
        assertTrue(ExportIntegrityPolicy.canReuseOutput(output(revision = 3, size = 2048), "p1", 3, true, 2048))
    }

    @Test
    fun outputWithDifferentRevisionIsNotReused() {
        assertFalse(ExportIntegrityPolicy.canReuseOutput(output(revision = 2, size = 2048), "p1", 3, true, 2048))
        assertFalse(ExportIntegrityPolicy.canReuseOutput(output(revision = 3, size = 2048), "p2", 3, true, 2048))
    }

    @Test
    fun outputWithMissingUriMissingFileOrWrongSizeIsNotReused() {
        assertFalse(ExportIntegrityPolicy.canReuseOutput(null, "p1", 3, true, 2048))
        assertFalse(ExportIntegrityPolicy.canReuseOutput(output(uri = null), "p1", 3, true, 2048))
        assertFalse(ExportIntegrityPolicy.canReuseOutput(output(uri = ""), "p1", 3, true, 2048))
        assertFalse(ExportIntegrityPolicy.canReuseOutput(output(), "p1", 3, false, 0))
        assertFalse(ExportIntegrityPolicy.canReuseOutput(output(size = 2048), "p1", 3, true, 1024))
    }

    @Test
    fun successfulRenderWithoutFallbackPersistsAllNewSegments() {
        val rendered = listOf(segment("a"), segment("b"))
        val toPersist = ExportIntegrityPolicy.segmentsToPersist(rendered, filmCompleted = true, usedCompositionFallback = false)
        assertEquals(rendered, toPersist)
    }

    @Test
    fun compositionFallbackPersistsNoNewDoneSegments() {
        val rendered = listOf(segment("a"), segment("b"))
        val toPersist = ExportIntegrityPolicy.segmentsToPersist(rendered, filmCompleted = true, usedCompositionFallback = true)
        assertTrue(toPersist.isEmpty())
    }

    @Test
    fun renderFilmExceptionPathWritesNothingAndPropagatesFailure() {
        val rendered = listOf(segment("a"))
        val persisted = mutableListOf<SegmentEntity>()
        var caught: Exception? = null
        try {
            // Simulates renderFilm throwing before segment commit runs.
            val film = run {
                throw IllegalStateException("CONCAT_FAILED")
            }
            persisted += ExportIntegrityPolicy.segmentsToPersist(rendered, filmCompleted = true, usedCompositionFallback = film)
        } catch (error: IllegalStateException) {
            caught = error
            persisted += ExportIntegrityPolicy.segmentsToPersist(rendered, filmCompleted = false, usedCompositionFallback = false)
        }
        assertEquals("CONCAT_FAILED", caught?.message)
        assertTrue(persisted.isEmpty())
        assertTrue(ExportIntegrityPolicy.segmentsToPersist(rendered, filmCompleted = false, usedCompositionFallback = false).isEmpty())
    }

    @Test
    fun preExistingVerifiedCacheRowsAreUntouchedBySegmentCommitDecision() {
        val cachedDone = segment("cached", status = "DONE")
        val newlyRendered = listOf(segment("fresh"))
        // Only newly rendered rows are passed into the policy; cached DONE rows are never passed or rewritten.
        val toPersist = ExportIntegrityPolicy.segmentsToPersist(newlyRendered, filmCompleted = true, usedCompositionFallback = false)
        assertEquals(listOf("fresh"), toPersist.map { it.cacheKey })
        assertFalse(toPersist.contains(cachedDone))
        assertEquals("DONE", cachedDone.status)
    }

    @Test
    fun emptyRenderedListPersistsNothing() {
        assertTrue(ExportIntegrityPolicy.segmentsToPersist(emptyList(), filmCompleted = true, usedCompositionFallback = false).isEmpty())
    }
}
