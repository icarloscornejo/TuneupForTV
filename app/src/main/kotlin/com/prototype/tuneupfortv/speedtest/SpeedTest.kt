package com.prototype.tuneupfortv.speedtest

data class SpeedTestConfig(
    val baseUrl: String = "https://speed.cloudflare.com",
    val userAgent: String = "TuneupForTV",
    val streams: Int = 6,
    val warmupMillis: Long = 2_000,
    val measureMillis: Long = 8_000,
    val latencySamples: Int = 20,
    val connectTimeoutMillis: Int = 10_000,
    /** Below [measureMillis], so a stalled stream can fail inside its phase. */
    val readTimeoutMillis: Int = 4_000,
    val downloadBytes: Int = 25_000_000,
    val uploadBytes: Int = 10_000_000,
) {
    init {
        // Jitter is a difference between samples, and a phase without streams measures nothing.
        require(latencySamples >= 2) { "latencySamples must be at least 2, was $latencySamples" }
        require(streams >= 1) { "streams must be at least 1, was $streams" }
    }
}

data class SpeedTestResult(
    val pingMillis: Double,
    val jitterMillis: Double,
    val downloadMbps: Double,
    val uploadMbps: Double,
)

sealed interface SpeedTestError {
    /** The server could not be reached at all. */
    data object NoNetwork : SpeedTestError

    data class Refused(val status: Int) : SpeedTestError

    data class RateLimited(val retryAfterSeconds: Long?) : SpeedTestError

    /** Timeout or connection lost after the server had answered. */
    data object Interrupted : SpeedTestError
}

class SpeedTestException(val error: SpeedTestError, cause: Throwable? = null) : Exception(error.toString(), cause)
