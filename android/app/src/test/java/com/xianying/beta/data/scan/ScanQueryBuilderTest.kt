package com.xianying.beta.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanQueryBuilderTest {

    @Test
    fun incrementalQueryUsesIdBreakpointAndModifiedWindow() {
        val query = ScanQueryBuilder.build(
            lastMediaStoreId = 100,
            modifiedLowerBoundMs = 1_699_999_940_000L,
            fullReconcile = false,
            includeVideo = true,
        )
        assertTrue(query.selection.contains("_ID > ?"))
        assertTrue(query.selection.contains("DATE_MODIFIED >= ?"))
        assertEquals(listOf("100", "1699999940"), query.args)
        assertEquals("_ID ASC", query.sortOrder)
    }

    @Test
    fun fullReconcileDropsModifiedWindow() {
        val query = ScanQueryBuilder.build(
            lastMediaStoreId = 0,
            modifiedLowerBoundMs = 1_699_999_940_000L,
            fullReconcile = true,
            includeVideo = true,
        )
        assertFalse(query.selection.contains("DATE_MODIFIED"))
        assertEquals(listOf("0"), query.args)
    }

    @Test
    fun imageOnlyQueryFiltersSingleMediaType() {
        val query = ScanQueryBuilder.build(0, 0, fullReconcile = true, includeVideo = false)
        assertTrue(query.selection.contains("MEDIA_TYPE = 1"))
        assertFalse(query.selection.contains("MEDIA_TYPE IN"))
    }

    @Test
    fun videoQueryIncludesBothMediaTypes() {
        val query = ScanQueryBuilder.build(0, 0, fullReconcile = true, includeVideo = true)
        assertTrue(query.selection.contains("MEDIA_TYPE IN (1, 3)"))
    }

    @Test
    fun modifiedWindowRoundsDownToSeconds() {
        val query = ScanQueryBuilder.build(0, 61_999L, fullReconcile = false, includeVideo = true)
        assertEquals(listOf("0", "61"), query.args)
    }

    @Test
    fun rejectsInvalidPaging() {
        assertThrows(IllegalArgumentException::class.java) {
            ScanQueryBuilder.build(-1, 0, fullReconcile = true, includeVideo = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanQueryBuilder.build(0, 0, fullReconcile = true, includeVideo = true, pageSize = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScanQueryBuilder.build(0, 0, fullReconcile = true, includeVideo = true, pageSize = 1001)
        }
    }
}
