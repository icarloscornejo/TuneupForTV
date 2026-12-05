package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.FAST_COM_URL
import com.prototype.tuneupfortv.speedtest.isFastComUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class FastComUrlTest {
    private fun allowed(vararg urls: String): List<String> = urls.filter(::isFastComUrl)

    @Test
    fun httpsPagesOfFastComAreAllowed() {
        val urls = arrayOf(
            FAST_COM_URL,
            "https://fast.com/",
            "https://fast.com/es/#more",
            "https://www.fast.com/path?q=1",
            "https://FAST.COM",
            "https://fast.com:443/",
        )

        assertEquals(urls.toList(), allowed(*urls))
    }

    @Test
    fun everythingElseIsRefused() {
        assertEquals(
            emptyList<String>(),
            allowed(
                "http://fast.com",
                "https://evilfast.com",
                "https://fast.com.evil.com",
                "https://fast.com.",
                "https://evil.com/fast.com",
                "https://evil.com#.fast.com",
                "https://fast.com@evil.com",
                "https://user@fast.com",
                "https://fast.com:8443",
                "https://evil.com\\@fast.com",
                "intent://fast.com#Intent;end",
                "javascript:alert(1)",
                "data:text/html,fast.com",
                "about:blank",
                "https:fast.com",
                "fast.com",
                "not a url",
                "",
            ),
        )
    }
}
