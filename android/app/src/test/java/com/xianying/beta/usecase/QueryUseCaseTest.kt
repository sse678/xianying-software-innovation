package com.xianying.beta.usecase

import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.db.EventAssetRef
import com.xianying.beta.data.db.EventEntity
import com.xianying.beta.data.db.OutputDao
import com.xianying.beta.data.db.OutputEntity
import com.xianying.beta.data.db.SyncStateEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FakeOutputDao : OutputDao {
    val rows = linkedMapOf<String, OutputEntity>()
    override suspend fun upsert(output: OutputEntity) { rows[output.projectRevisionHash] = output }
    override suspend fun byHash(hash: String): OutputEntity? = rows[hash]
    override suspend fun byProject(projectId: String): List<OutputEntity> =
        rows.values.filter { it.projectId == projectId }.sortedByDescending { it.revision }
    override suspend fun updateMediaStoreUri(hash: String, uri: String) {
        rows[hash]?.let { rows[hash] = it.copy(mediaStoreUri = uri) }
    }
}

class QueryUseCaseTest {

    private val assets = FakeAssetDao()
    private val events = FakeEventDao()
    private val projects = FakeProjectDao()
    private val edls = FakeEdlDao()
    private val outputs = FakeOutputDao()
    private val sync = FakeSyncStateDao()
    private val query = QueryUseCase(assets, events, projects, edls, outputs, sync)

    private fun asset(id: String, eventId: String?, type: String = "PHOTO", state: String = "INDEXED") = AssetEntity(
        id, "content://media/$id", 1000, 100, type, 1000, null, null, 0.8f, 0, 4000, 3000,
        "fp-$id", eventId, state, "FULL",
    )

    @Test
    fun syncStatusReportsRealCounts() = runBlocking {
        assertEquals("PENDING", query.syncStatus().state)
        assets.upsert(
            listOf(asset("a1", "e1"), asset("a2", "e1", state = "PENDING"), asset("a3", null, state = "FAILED")),
        )
        sync.upsert(SyncStateEntity(0, 1, 1, 0, 0, null, 0, "SEARCHABLE", null))
        val status = query.syncStatus()
        assertEquals("SEARCHABLE", status.state)
        assertEquals(3, status.total)
        assertEquals(1, status.indexed)
        assertEquals(1, status.pending)
        assertEquals(1, status.failed)
    }

    @Test
    fun replacementCandidatesFilterEventAndTypeAndState() = runBlocking {
        assets.upsert(
            listOf(
                asset("a1", "e1"), asset("a2", "e1", type = "VIDEO"),
                asset("a3", "e1", state = "PENDING"), asset("a4", "e2"),
            ),
        )
        assertEquals(listOf("a1"), query.replacementCandidates("e1").map { it.id })
        assertEquals(emptyList<String>(), query.replacementCandidates(null).map { it.id })
    }

    @Test
    fun eventsAndEdlRoundTrip() = runBlocking {
        events.insertEvents(listOf(EventEntity("e1", 0, 1000, null)))
        events.insertRefs(listOf(EventAssetRef("e1", "a1", 0)))
        assertEquals(listOf(listOf("a1")), query.events().map { it.assetIds })
        assertNull(query.edl("p1", 1))
        assertEquals(0L, query.latestRevision("p1"))
    }
}
