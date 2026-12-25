package com.xianying.beta.data.scan

import com.xianying.beta.data.db.AssetEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanReconcilerTest {

    private fun entity(
        id: String,
        dateModified: Long = 1000,
        size: Long = 2048,
        scope: String = "FULL",
    ) = AssetEntity(
        id = id, sourceUri = "content://media/$id", dateModified = dateModified,
        sizeBytes = size, type = "PHOTO", dateMs = dateModified, latitude = null,
        longitude = null, qualityScore = 0.8f, durationMs = 0, width = 4000, height = 3000,
        fingerprint = ScanReconciler.fingerprint("content://media/$id", dateModified, size),
        eventId = null, indexState = "PENDING", accessScope = scope,
    )

    @Test
    fun windowLowerBoundOverlapsSixtySeconds() {
        assertEquals(0L, ScanWindow.lowerBound(0))
        assertEquals(100_000L - 60_000L, ScanWindow.lowerBound(100_000L))
    }

    @Test
    fun fullReconcileEverySevenDays() {
        val day = 86_400_000L
        assertTrue(ScanWindow.needsFullReconcile(0, day))
        assertFalse(ScanWindow.needsFullReconcile(day, 6 * day))
        assertTrue(ScanWindow.needsFullReconcile(day, 8 * day))
    }

    @Test
    fun coordinatorContinuesUntilGenerationsMatch() {
        assertTrue(CoordinatorPolicy.shouldContinue(3, 2))
        assertFalse(CoordinatorPolicy.shouldContinue(3, 3))
    }

    @Test
    fun fingerprintChangesWithKey() {
        val a = ScanReconciler.fingerprint("content://media/1", 1000, 2048)
        assertEquals(a, ScanReconciler.fingerprint("content://media/1", 1000, 2048))
        assertNotEquals(a, ScanReconciler.fingerprint("content://media/1", 1000, 4096))
        assertNotEquals(a, ScanReconciler.fingerprint("content://media/1", 2000, 2048))
    }

    @Test
    fun classifiesNewChangedUnchanged() {
        val existing = listOf(entity("1"), entity("2"))
        val scanned = listOf(entity("1"), entity("2", dateModified = 5000), entity("3"))
        val result = ScanReconciler.reconcile(scanned, existing, fullReconcile = false)
        assertEquals(listOf("2", "3"), result.toUpsert.map { it.id })
        assertEquals(1, result.unchangedCount)
        assertTrue(result.toDeleteIds.isEmpty())
    }

    @Test
    fun deletesOnlyFullScopeAfterFullReconcile() {
        val existing = listOf(
            entity("1"),
            entity("2"),
            entity("3", scope = "SELECTED"),
            entity("4", scope = "IMPORTED"),
        )
        val scanned = listOf(entity("1"))
        val full = ScanReconciler.reconcile(scanned, existing, fullReconcile = true)
        assertEquals(listOf("2"), full.toDeleteIds)
        val incremental = ScanReconciler.reconcile(scanned, existing, fullReconcile = false)
        assertTrue(incremental.toDeleteIds.isEmpty())
    }
}

