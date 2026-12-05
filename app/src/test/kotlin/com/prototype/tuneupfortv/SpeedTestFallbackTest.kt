package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.SpeedTestBackend
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.CLOUDFLARE
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.FAST
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.MLAB
import com.prototype.tuneupfortv.speedtest.SpeedTestProgress
import com.prototype.tuneupfortv.speedtest.SpeedTestResult
import com.prototype.tuneupfortv.speedtest.nextBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedTestFallbackTest {
    private fun backends(vararg ids: SpeedTestBackendId): List<SpeedTestBackend> = ids.map { backendId ->
        object : SpeedTestBackend {
            override val id: SpeedTestBackendId = backendId
            override suspend fun run(onProgress: (SpeedTestProgress) -> Unit): SpeedTestResult = error("never run")
        }
    }

    @Test
    fun theNextBackendFollowsTheDeclaredOrderNotTheListOrder() {
        val available = backends(FAST, CLOUDFLARE, MLAB)

        assertEquals(MLAB, nextBackend(CLOUDFLARE, available))
        assertEquals(FAST, nextBackend(MLAB, available))
        assertNull(nextBackend(FAST, available))
    }

    @Test
    fun aMissingBackendIsSkipped() {
        assertEquals(FAST, nextBackend(CLOUDFLARE, backends(CLOUDFLARE, FAST)))
    }

    @Test
    fun theOnlyBackendHasNoFallback() {
        assertNull(nextBackend(CLOUDFLARE, backends(CLOUDFLARE)))
    }
}
