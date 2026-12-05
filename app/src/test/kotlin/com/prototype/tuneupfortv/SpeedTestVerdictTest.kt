package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.StreamVerdict
import com.prototype.tuneupfortv.speedtest.verdictFor
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedTestVerdictTest {
    @Test
    fun eachVerdictStartsExactlyAtItsDownloadRate() {
        val expected: Map<Double, StreamVerdict> = mapOf(
            20.0 to StreamVerdict.UHD_4K,
            19.99 to StreamVerdict.FULL_HD,
            5.0 to StreamVerdict.FULL_HD,
            4.99 to StreamVerdict.HD,
            3.0 to StreamVerdict.HD,
            2.99 to StreamVerdict.NOT_ENOUGH,
            0.0 to StreamVerdict.NOT_ENOUGH,
        )

        assertEquals(expected, expected.mapValues { (downloadMbps, _) -> verdictFor(downloadMbps) })
    }
}
