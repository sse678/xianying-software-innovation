package com.xianying.g0

import android.os.SystemClock
import java.time.Instant

interface MonotonicClock {
    fun elapsedNanos(): Long
}

object AndroidMonotonicClock : MonotonicClock {
    override fun elapsedNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

interface WallClock {
    fun nowUtc(): Instant
}

object SystemWallClock : WallClock {
    override fun nowUtc(): Instant = Instant.now()
}
