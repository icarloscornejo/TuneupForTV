package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.device.DeviceSerial
import com.prototype.tuneupfortv.device.Epoch
import com.prototype.tuneupfortv.device.PackageName
import com.prototype.tuneupfortv.device.ProcessName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ValidatedTypesTest {
    private fun assertRejected(values: List<String>, make: (String) -> Any) = values.forEach {
        assertThrows("'$it' must be rejected", IllegalArgumentException::class.java) { make(it) }
    }

    @Test
    fun realIdsAreAccepted() {
        listOf("com.sony.dtv.timers", "android", "tv.samba.ssm", "com.mediatek.tv.keyevent", "a_b.c1").forEach {
            assertEquals(it, PackageName(it).value)
        }
        listOf(
            "com.sony.dtv.airplayapp:airplayserver",
            "com.sony.dtv.sonysystemservice",
            "airplayptp",
            "android.hardware.drm@1.4-service.widevine",
        ).forEach { assertEquals(it, ProcessName(it).value) }
        assertEquals("1792316037", Epoch("1792316037").value)
        assertEquals("ABC123.x_y-z", DeviceSerial("ABC123.x_y-z").value)
    }

    @Test
    fun anythingThatCouldInjectACommandOrWalkAPathIsRejected() {
        assertRejected(listOf("", "a b", "a;b", "a&&b", "a|b", "\$(id)", "a`b`", "a'b", "a\"b", "a\nb", "a/b", "a:b", "-rf")) { PackageName(it) }
        assertRejected(listOf("", "a;b", "a b", "a:b:c", "a:", ":a", "a'b", "\$(id)", "a\nb")) { ProcessName(it) }
        assertRejected(listOf("", "12a", "-1", "1.5", "1 2", "1;2")) { Epoch(it) }
        assertRejected(listOf("", "../x", "a/b", "a b", "a;b", "a'b")) { DeviceSerial(it) }
    }
}
