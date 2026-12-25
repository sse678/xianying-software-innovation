package com.xianying.beta.domain

import com.xianying.beta.domain.model.AssetIndexState
import com.xianying.beta.domain.model.AssetType
import com.xianying.beta.domain.model.MediaAsset

fun testAsset(
    id: String,
    dateMs: Long,
    quality: Float = 0.8f,
    latitude: Double? = null,
    longitude: Double? = null,
    eventId: String? = null,
    type: AssetType = AssetType.PHOTO,
    durationMs: Long = 0L,
): MediaAsset = MediaAsset(
    id = id,
    uri = "content://media/$id",
    type = type,
    dateMs = dateMs,
    latitude = latitude,
    longitude = longitude,
    qualityScore = quality,
    durationMs = durationMs,
    width = 4000,
    height = 3000,
    fingerprint = "fp-$id",
    eventId = eventId,
    indexState = AssetIndexState.INDEXED,
)
