package com.xianying.g0

import android.os.SystemClock

interface MonotonicClock {
    fun elapsedNanos(): Long
}

object AndroidMonotonicClock : MonotonicClock {
    override fun elapsedNanos(): Long = SystemClock.elapsedRealtimeNanos()
}
