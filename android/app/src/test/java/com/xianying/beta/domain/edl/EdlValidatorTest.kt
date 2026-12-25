package com.xianying.beta.domain.edl

import com.xianying.beta.domain.model.Caption
import com.xianying.beta.domain.model.CaptionEvidence
import com.xianying.beta.domain.model.EdlSource
import com.xianying.beta.domain.model.EditDecisionList
import com.xianying.beta.domain.model.EvidenceSourceType
import com.xianying.beta.domain.model.EvidenceStatus
import com.xianying.beta.domain.model.OutputSpec
import com.xianying.beta.domain.model.Shot
import com.xianying.beta.domain.model.ShotRole
import com.xianying.beta.domain.narrative.ShotCacheKey
import com.xianying.beta.domain.testAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EdlValidatorTest {
    private val validator = EdlValidator()

    private val assets = (1..7).map {
        testAsset("a$it", it * 1000L, eventId = if (it <= 4) "e1" else "e2")
    }

    private fun shot(
        id: String,
        order: Int,
        role: ShotRole,
        duration: Long = 5000,
        caption: Caption? = null,
        inMs: Long = 0,
    ) = Shot(id, inMs, inMs + duration, order, role, duration, caption,
        ShotCacheKey.compute("fp-$id", inMs, inMs + duration, caption?.text))

    private fun validShots() = listOf(
        shot("a1", 0, ShotRole.OPENING),
        shot("a2", 1, ShotRole.SETUP),
        shot("a3", 2, ShotRole.SETUP),
        shot("a5", 3, ShotRole.DEVELOPMENT),
        shot("a6", 4, ShotRole.CLIMAX),
        shot("a7", 5, ShotRole.CLOSING),
    )

    private fun edl(
        shots: List<Shot> = validShots(),
        source: EdlSource = EdlSource.LOCAL_TEMPLATE,
        audioPolicy: String = OutputSpec.AUDIO_POLICY_VERSION,
    ) = EditDecisionList("p1", 1, 30_000, shots, source, audioPolicy)

    private fun codes(edl: EditDecisionList): List<String> =
        validator.validate(edl, assets).map { it.code }

    private fun confirmed(text: String) = CaptionEvidence(
        EvidenceSourceType.LOCAL_METADATA, "m1", text, EvidenceStatus.CONFIRMED,
    )

    @Test
    fun validEdlHasNoViolations() {
        assertTrue(validator.validate(edl(), assets).isEmpty())
    }

    @Test
    fun shotCountOutOfRange() {
        assertTrue("SHOT_COUNT" in codes(edl(shots = validShots().take(5))))
    }

    @Test
    fun totalDurationOutOfRange() {
        val shots = validShots().map { it.copy(durationMs = 3333, outMs = 3333) }
        assertTrue("TOTAL_DURATION" in codes(edl(shots)))
    }

    @Test
    fun shotDurationOutOfRange() {
        val shots = validShots().toMutableList()
        shots[2] = shots[2].copy(durationMs = 9000, outMs = 9000)
        assertTrue("SHOT_DURATION" in codes(edl(shots)))
    }

    @Test
    fun negativeInMsRejected() {
        val shots = validShots().toMutableList()
        shots[1] = shot("a2", 1, ShotRole.SETUP, inMs = -1)
        assertTrue("SHOT_RANGE" in codes(edl(shots)))
    }

    @Test
    fun inconsistentRangeRejected() {
        val shots = validShots().toMutableList()
        shots[1] = shots[1].copy(outMs = 4000)
        assertTrue("SHOT_RANGE" in codes(edl(shots)))
    }

    @Test
    fun orderMustBeContiguous() {
        val shots = validShots().toMutableList()
        shots[3] = shots[3].copy(order = 9)
        assertTrue("ORDER" in codes(edl(shots)))
    }

    @Test
    fun duplicateAssetRejected() {
        val shots = validShots().toMutableList()
        shots[2] = shot("a1", 2, ShotRole.SETUP)
        assertTrue("DUPLICATE_ASSET" in codes(edl(shots)))
    }

    @Test
    fun unknownAssetRejected() {
        val shots = validShots().toMutableList()
        shots[2] = shot("ghost", 2, ShotRole.SETUP)
        assertTrue("UNKNOWN_ASSET" in codes(edl(shots)))
    }

    @Test
    fun roleStructureEnforced() {
        val shots = validShots().toMutableList()
        shots[0] = shot("a1", 0, ShotRole.SETUP)
        assertTrue("ROLE_STRUCTURE" in codes(edl(shots)))
        val noClimax = validShots().toMutableList()
        noClimax[4] = shot("a6", 4, ShotRole.DEVELOPMENT)
        assertTrue("ROLE_STRUCTURE" in codes(edl(noClimax)))
    }

    @Test
    fun eventLimitEnforced() {
        val shots = listOf(
            shot("a1", 0, ShotRole.OPENING, 4000),
            shot("a2", 1, ShotRole.SETUP, 4000),
            shot("a3", 2, ShotRole.SETUP, 4000),
            shot("a4", 3, ShotRole.DEVELOPMENT, 4000),
            shot("a5", 4, ShotRole.DEVELOPMENT, 4000),
            shot("a6", 5, ShotRole.CLIMAX, 4000),
            shot("a7", 6, ShotRole.CLOSING, 4000),
        )
        assertTrue("EVENT_LIMIT" in codes(edl(shots)))
    }

    @Test
    fun captionLengthEnforced() {
        val caption = Caption("字".repeat(25), listOf(confirmed("字".repeat(25))))
        val shots = validShots().toMutableList()
        shots[1] = shot("a2", 1, ShotRole.SETUP, caption = caption)
        assertTrue("CAPTION_LENGTH" in codes(edl(shots)))
    }

    @Test
    fun captionEvidenceMustBeConfirmed() {
        val pending = CaptionEvidence(
            EvidenceSourceType.MODEL_SUGGESTION, "s1", "待确认", EvidenceStatus.PENDING,
        )
        val shots = validShots().toMutableList()
        shots[1] = shot("a2", 1, ShotRole.SETUP, caption = Caption("待确认", listOf(pending)))
        assertTrue("CAPTION_EVIDENCE" in codes(edl(shots)))
        val empty = validShots().toMutableList()
        empty[1] = shot("a2", 1, ShotRole.SETUP, caption = Caption("无证据", emptyList()))
        assertTrue("CAPTION_EVIDENCE" in codes(edl(empty)))
    }

    @Test
    fun audioPolicyVersionEnforced() {
        assertTrue("AUDIO_POLICY" in codes(edl(audioPolicy = "other-v0")))
    }

    @Test
    fun validPrimarySkipsFallback() {
        var calls = 0
        val result = validator.validateWithFallback(edl(source = EdlSource.VALIDATED_MODEL_SUGGESTION), assets) {
            calls++
            edl()
        }
        assertTrue(result is EdlValidationResult.Valid)
        assertEquals(0, calls)
    }

    @Test
    fun invalidModelEdlFallsBackOnce() {
        var calls = 0
        val invalid = edl(shots = validShots().take(5), source = EdlSource.VALIDATED_MODEL_SUGGESTION)
        val result = validator.validateWithFallback(invalid, assets) {
            calls++
            edl()
        }
        assertTrue(result is EdlValidationResult.Valid)
        assertEquals(EdlSource.LOCAL_TEMPLATE, (result as EdlValidationResult.Valid).edl.source)
        assertEquals(1, calls)
    }

    @Test
    fun invalidTemplateFailsWithoutRetry() {
        var calls = 0
        val invalid = edl(shots = validShots().take(5), source = EdlSource.VALIDATED_MODEL_SUGGESTION)
        val result = validator.validateWithFallback(invalid, assets) {
            calls++
            edl(shots = validShots().take(5))
        }
        assertTrue(result is EdlValidationResult.Failed)
        assertEquals(1, calls)
    }

    @Test
    fun invalidTemplatePrimaryNeverFallsBack() {
        var calls = 0
        val invalid = edl(shots = validShots().take(5))
        val result = validator.validateWithFallback(invalid, assets) {
            calls++
            edl()
        }
        assertTrue(result is EdlValidationResult.Failed)
        assertEquals(0, calls)
    }
}
