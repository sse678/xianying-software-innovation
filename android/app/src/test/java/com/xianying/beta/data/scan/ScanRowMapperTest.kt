package com.xianying.beta.data.scan

import com.xianying.beta.data.db.AccessScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ScanRowMapperTest {

    private fun photoRow() = ScanRowMapper.map(
        mediaStoreId = 42,
        mediaType = 1,
        dateModifiedSec = 1_700_000_000L,
        sizeBytes = 2_000_000L,
        dateTakenMs = 1_699_000_000_000L,
        width = 4000,
        height = 3000,
        durationMs = 0,
        latitude = 30.5,
        longitude = 114.4,
        accessScope = AccessScope.FULL,
    )

    @Test
    fun photoRowMapsIdentityAndUri() {
        val asset = photoRow()
        assertEquals("ms-42", asset.id)
        assertEquals("content://media/external/images/media/42", asset.sourceUri)
        assertEquals("PHOTO", asset.type)
        assertEquals(1_699_000_000_000L, asset.dateMs)
        assertEquals(1_700_000_000_000L, asset.dateModified)
        assertEquals(2_000_000L, asset.sizeBytes)
        assertEquals("FULL", asset.accessScope)
        assertEquals("PENDING", asset.indexState)
        assertNull(asset.eventId)
    }

    @Test
    fun fingerprintMatchesReconcilerFormula() {
        val asset = photoRow()
        assertEquals(
            ScanReconciler.fingerprint(asset.sourceUri, asset.dateModified, asset.sizeBytes),
            asset.fingerprint,
        )
    }

    @Test
    fun qualityUsesResolutionProxy() {
        assertEquals(1.0f, photoRow().qualityScore, 1e-6f)
    }

    @Test
    fun videoRowMapsVideoUriAndDuration() {
        val asset = ScanRowMapper.map(7, 3, 100, 5000, 0, 1920, 1080, 8000, null, null, AccessScope.SELECTED)
        assertEquals("content://media/external/video/media/7", asset.sourceUri)
        assertEquals("VIDEO", asset.type)
        assertEquals(8000L, asset.durationMs)
        assertEquals("SELECTED", asset.accessScope)
        assertNull(asset.latitude)
    }

    @Test
    fun missingDateTakenFallsBackToModified() {
        val asset = ScanRowMapper.map(7, 1, 100, 5000, 0, 100, 100, 0, null, null, AccessScope.FULL)
        assertEquals(100_000L, asset.dateMs)
    }

    @Test
    fun unknownMediaTypeIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanRowMapper.map(7, 2, 100, 5000, 0, 100, 100, 0, null, null, AccessScope.FULL)
        }
    }
}
