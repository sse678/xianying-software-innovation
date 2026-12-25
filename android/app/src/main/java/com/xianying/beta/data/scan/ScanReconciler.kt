package com.xianying.beta.data.scan

import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity
import java.security.MessageDigest

object ScanWindow {
    const val OVERLAP_MS = 60_000L
    const val FULL_RECONCILE_INTERVAL_MS = 7 * 86_400_000L

    fun lowerBound(lastScanModifiedMs: Long): Long =
        if (lastScanModifiedMs <= 0) 0 else lastScanModifiedMs - OVERLAP_MS

    fun needsFullReconcile(lastFullReconcileMs: Long, nowMs: Long): Boolean =
        lastFullReconcileMs <= 0 || nowMs - lastFullReconcileMs >= FULL_RECONCILE_INTERVAL_MS
}

object CoordinatorPolicy {
    fun shouldContinue(desiredGeneration: Long, completedGeneration: Long): Boolean =
        desiredGeneration != completedGeneration
}

data class ReconcileResult(
    val toUpsert: List<AssetEntity>,
    val toDeleteIds: List<String>,
    val unchangedCount: Int,
)

object ScanReconciler {

    fun fingerprint(sourceUri: String, dateModified: Long, sizeBytes: Long): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$sourceUri|$dateModified|$sizeBytes".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun reconcile(
        scanned: List<AssetEntity>,
        existing: List<AssetEntity>,
        fullReconcile: Boolean,
    ): ReconcileResult {
        val existingByUri = existing.associateBy { it.sourceUri }
        val scannedUris = scanned.map { it.sourceUri }.toSet()
        val toUpsert = mutableListOf<AssetEntity>()
        var unchanged = 0
        for (asset in scanned.sortedBy { it.id }) {
            val previous = existingByUri[asset.sourceUri]
            if (previous == null ||
                previous.dateModified != asset.dateModified ||
                previous.sizeBytes != asset.sizeBytes
            ) {
                toUpsert.add(asset)
            } else {
                unchanged++
            }
        }
        val toDelete = if (fullReconcile) {
            existing
                .filter { it.accessScope == AccessScope.FULL.name && it.sourceUri !in scannedUris }
                .map { it.id }
                .sorted()
        } else {
            emptyList()
        }
        return ReconcileResult(toUpsert, toDelete, unchanged)
    }
}

