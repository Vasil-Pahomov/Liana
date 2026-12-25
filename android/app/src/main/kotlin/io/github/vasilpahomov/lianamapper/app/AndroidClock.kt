package io.github.vasilpahomov.lianamapper.app

import android.os.SystemClock
import io.github.vasilpahomov.lianamapper.base.rig.MapperClock

/**
 * The clock of the real rig. Camera frames are stamped by the sensor in this base (when the camera says its
 * timestamp source is REALTIME), so the acknowledgement of a pattern and the start of an exposure can be compared.
 */
object AndroidClock : MapperClock {
    override fun nowNs(): Long = SystemClock.elapsedRealtimeNanos()
}
