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
fun nextBackend(failed: SpeedTestBackendId, available: List<SpeedTestBackendId>): SpeedTestBackendId? =
    available.filter { it > failed }.minOrNull()

data class SpeedTestConfig(
    val baseUrl: String = "https://speed.cloudflare.com",
    val userAgent: String = "TuneupForTV",
    val streams: Int = 4,
    val warmupMillis: Long = 1_000,
    val measureMillis: Long = 8_000,
    val latencySamples: Int = 8,
    val connectTimeoutMillis: Int = 10_000,
    /** Below [measureMillis], so a stalled stream can fail inside its phase. */
    val readTimeoutMillis: Int = 4_000,
    // Cloudflare limits how much one address asks for, so each phase has a fixed list of requests, smallest first,
    // and ends with it. It refuses (403) a download of 100 MB or more.
    val downloadPlan: List<Int> = sizes(1 to 4, 10 to 4, 25 to 4, 50 to 8),
    val uploadPlan: List<Int> = sizes(1 to 4, 10 to 4, 25 to 4),
    /** A shorter stretch after the warmup is too little to rate, so the warmup counts too. */
    val minWindowMillis: Long = 500,
    /** How long a size must have been moving before its running rate can be its top one. */
    val minPeakMillis: Long = 250,
    /** How much of a phase makes its rate worth keeping when the server cuts it short. */
    val minPartialMillis: Long = 2_000,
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

/** [count] requests of each size in megabytes, in the order given. */
private fun sizes(vararg groups: Pair<Int, Int>): List<Int> =
    groups.flatMap { (megabytes, count) -> List(count) { megabytes * 1_000_000 } }

/** The top rate reached while requests of [bytes] each were moving. */
data class SizeRate(val bytes: Int, val mbps: Double)

data class SpeedTestResult(
    val pingMillis: Double?,
    val jitterMillis: Double?,
    val downloadMbps: Double,
    /** Null when the server cut the test short before the upload could be measured. */
    val uploadMbps: Double?,
    val downloadSizes: List<SizeRate> = emptyList(),
    val uploadSizes: List<SizeRate> = emptyList(),
    /** Set when the server started limiting requests and the figures are what was measured until then. */
    val cutShort: SpeedTestError.RateLimited? = null,
)

enum class WaitUnit { MINUTES, HOURS }

data class Wait(val amount: Long, val unit: WaitUnit)

/** The server's wait in whole minutes or hours, rounded up, or null when it gave none. */
fun waitFor(seconds: Long?): Wait? {
    if (seconds == null || seconds <= 0) return null
    val minutes: Long = (seconds - 1) / 60 + 1
    return if (minutes < 60) Wait(minutes, WaitUnit.MINUTES) else Wait((minutes - 1) / 60 + 1, WaitUnit.HOURS)
}

enum class LinkKind { WIFI, ETHERNET }

/** The speed the TV's own network link runs at, which no test can go much beyond. */
data class LinkInfo(val kind: LinkKind, val mbps: Int)

sealed interface SpeedTestError {
    /** The server could not be reached at all. */
    data object NoNetwork : SpeedTestError

    data class Refused(val status: Int) : SpeedTestError

    data class RateLimited(val retryAfterSeconds: Long?) : SpeedTestError

    /** Timeout or connection lost after the server had answered. */
    data object Interrupted : SpeedTestError
}

class SpeedTestException(val error: SpeedTestError, cause: Throwable? = null) : Exception(error.toString(), cause)
