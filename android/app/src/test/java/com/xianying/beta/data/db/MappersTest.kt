package com.xianying.beta.data.db

import com.xianying.beta.domain.model.AssetIndexState
import com.xianying.beta.domain.model.AssetType
import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EdlSource
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EmbeddingRecord
import com.xianying.beta.domain.model.EventCluster
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MappersTest {

    @Test
    fun assetEntityMapsToDomain() {
        val entity = AssetEntity(
            id = "101", sourceUri = "content://media/101", dateModified = 1700000000,
            sizeBytes = 2048, type = "PHOTO", dateMs = 1699999000, latitude = 30.5,
            longitude = 120.25, qualityScore = 0.75f, durationMs = 0, width = 4000,
            height = 3000, fingerprint = "fp-101", eventId = "evt-101",
            indexState = "INDEXED", accessScope = "FULL",
        )
        val asset = entity.toMediaAsset()
        assertEquals("101", asset.id)
        assertEquals(AssetType.PHOTO, asset.type)
        assertEquals(AssetIndexState.INDEXED, asset.indexState)
        assertEquals(30.5, asset.latitude!!, 1e-9)
        assertEquals("evt-101", asset.eventId)
        assertEquals("fp-101", asset.fingerprint)
    }

    @Test
    fun embeddingRoundTripPreservesVector() {
        val vector = FloatArray(512) { (it % 17) / 17f - 0.5f }
        val record = EmbeddingRecord("fp-a", "mobileclip-s0", "pre-v1", vector)
        val entity = record.toEntity()
        assertEquals(512, entity.dim)
        assertEquals(512 * 4, entity.vector.size)
        val restored = entity.toEmbeddingRecord()
        assertEquals(record.id, restored.id)
        assertArrayEquals(vector, restored.vector, 0f)
    }

    @Test
    fun eventRoundTrip() {
        val clusters = listOf(
            EventCluster("evt-a1", 0, 3600000, "30.0000,120.0000", listOf("a1", "a2")),
            EventCluster("evt-a3", 7200000, 7200000, null, listOf("a3")),
        )
        val events = clusters.map { it.toEntity() }
        val refs = clusters.flatMap { it.toRefs() }
        assertEquals(clusters, buildEventClusters(events, refs))
        assertEquals(clusters, buildEventClusters(events.reversed(), refs.reversed()))
    }

    @Test
    fun edlRoundTripWithCaptionsAndEvidence() {
        val evidence = listOf(
            CaptionEvidence(EvidenceSourceType.USER_INPUT, "u1", "毕业旅行", EvidenceStatus.CONFIRMED),
            CaptionEvidence(EvidenceSourceType.LOCAL_METADATA, "m1", "2024年夏天", EvidenceStatus.CONFIRMED),
        )
        val shots = listOf(
            Shot("a1", 0, 5000, 0, ShotRole.OPENING, 5000, Caption("毕业旅行，2024年夏天", evidence), "key-a1"),
            Shot("a2", 0, 5000, 1, ShotRole.SETUP, 5000, null, "key-a2"),
        )
        val edl = EditDecisionList("p1", 3, 30000, shots, EdlSource.LOCAL_TEMPLATE)
        val bundle = edl.toEdlBundle()
        assertEquals(2, bundle.shots.size)
        assertEquals(2, bundle.evidence.size)
        val restored = buildEdl(bundle.edl, bundle.shots, bundle.evidence)
        assertEquals(edl, restored)
    }

    @Test
    fun edlRoundTripWithoutCaptions() {
        val shots = listOf(Shot("a1", 0, 4000, 0, ShotRole.OPENING, 4000, null, "key-a1"))
        val edl = EditDecisionList("p2", 1, 28000, shots, EdlSource.VALIDATED_MODEL_SUGGESTION)
        val bundle = edl.toEdlBundle()
        assertEquals(0, bundle.evidence.size)
        assertNull(bundle.shots[0].captionText)
        assertEquals(edl, buildEdl(bundle.edl, bundle.shots, bundle.evidence))
    }
}
