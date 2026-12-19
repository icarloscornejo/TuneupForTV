package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.CLOUDFLARE
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.FAST
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.MLAB
import com.prototype.tuneupfortv.speedtest.nextBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedTestFallbackTest {
    @Test
    fun theNextBackendFollowsTheDeclaredOrderSkipsMissingOnesAndTheLastHasNoFallback() {
        val available = listOf(FAST, CLOUDFLARE, MLAB)

        assertEquals(MLAB, nextBackend(CLOUDFLARE, available))
        assertEquals(FAST, nextBackend(MLAB, available))
        assertNull(nextBackend(FAST, available))
        assertEquals(FAST, nextBackend(CLOUDFLARE, listOf(CLOUDFLARE, FAST)))
        assertNull(nextBackend(CLOUDFLARE, listOf(CLOUDFLARE)))
    }
}
