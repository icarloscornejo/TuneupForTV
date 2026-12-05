package com.prototype.tuneupfortv.speedtest

/** The services a test can run against. The declaration order is the order they are offered in after a failure. */
enum class SpeedTestBackendId { CLOUDFLARE, MLAB, FAST }

enum class SpeedTestPhase { LATENCY, DOWNLOAD, UPLOAD }

/** What a running test reports. The rates are provisional until the result. */
sealed interface SpeedTestProgress {
    /** Sent on entering a phase, before any measurement of it. */
    data class Started(val phase: SpeedTestPhase) : SpeedTestProgress

    /** A null value is not known (yet): jitter needs two samples, and a server may report only one of the two. */
    data class Latency(val pingMillis: Double?, val jitterMillis: Double?) : SpeedTestProgress

    data class Download(val mbps: Double) : SpeedTestProgress

    data class Upload(val mbps: Double) : SpeedTestProgress
}

interface SpeedTestBackend {
    val id: SpeedTestBackendId

    /**
     * [onProgress] may be called from any thread.
     *
     * @throws SpeedTestException when the test cannot complete.
     */
    suspend fun run(onProgress: (SpeedTestProgress) -> Unit = {}): SpeedTestResult
}

/** The backend to offer after [failed], or null when no later one is available. */
fun nextBackend(failed: SpeedTestBackendId, available: List<SpeedTestBackend>): SpeedTestBackendId? =
    available.map { it.id }.filter { it > failed }.minOrNull()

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
    /** How often a transfer phase reports its provisional rate. */
    val progressMillis: Long = 500,
) {
    init {
        require(progressMillis > 0) { "progressMillis must be positive, was $progressMillis" }
        // Jitter is a difference between samples, and a phase without streams measures nothing.
        require(latencySamples >= 2) { "latencySamples must be at least 2, was $latencySamples" }
        require(streams >= 1) { "streams must be at least 1, was $streams" }
    }
}

data class SpeedTestResult(
    val pingMillis: Double?,
    val jitterMillis: Double?,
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
