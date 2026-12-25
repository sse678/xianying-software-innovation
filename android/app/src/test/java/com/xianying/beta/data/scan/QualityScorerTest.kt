package com.xianying.beta.data.scan

import org.junit.Assert.assertEquals
import org.junit.Test

class QualityScorerTest {

    @Test
    fun twelveMegapixelsScoresFull() {
        assertEquals(1.0f, QualityScorer.score(4000, 3000), 1e-6f)
    }

    @Test
    fun threeMegapixelsScoresQuarter() {
        assertEquals(0.25f, QualityScorer.score(2000, 1500), 1e-6f)
    }

    @Test
    fun largePhotosClampToOne() {
        assertEquals(1.0f, QualityScorer.score(8000, 6000), 1e-6f)
    }

    @Test
    fun smallPhotoScoresProportionally() {
        assertEquals(0.0256f, QualityScorer.score(640, 480), 1e-6f)
    }

    @Test
    fun invalidDimensionsScoreZero() {
        assertEquals(0f, QualityScorer.score(0, 100), 0f)
        assertEquals(0f, QualityScorer.score(100, 0), 0f)
        assertEquals(0f, QualityScorer.score(-1, 100), 0f)
    }
}
