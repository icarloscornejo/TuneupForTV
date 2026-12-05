package com.prototype.tuneupfortv.speedtest

import java.net.URI
import java.net.URISyntaxException

const val FAST_COM_URL: String = "https://fast.com"

/** Whether the web view may navigate to [url]: https on fast.com or a subdomain of it, nothing else. */
fun isFastComUrl(url: String): Boolean {
    val uri: URI = try {
        URI(url)
    } catch (invalid: URISyntaxException) {
        return false
    }
    val host: String = uri.host?.lowercase() ?: return false
    return uri.scheme.equals("https", ignoreCase = true) &&
        uri.userInfo == null &&
        (uri.port == -1 || uri.port == 443) &&
        (host == "fast.com" || host.endsWith(".fast.com"))
}
