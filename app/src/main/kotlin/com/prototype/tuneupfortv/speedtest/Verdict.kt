package com.prototype.tuneupfortv.speedtest

/** The best picture a download rate is enough for. */
enum class StreamVerdict { UHD_4K, FULL_HD, HD, NOT_ENOUGH }

// The stricter figure of the two services for each quality, in Mbps (4K, 1080p, 720p):
// Netflix, https://help.netflix.com/en/node/306: 15, 5, 3.
// YouTube, https://support.google.com/youtube/answer/78358: 20, 5, 2.5.
private const val UHD_4K_MBPS: Double = 20.0
private const val FULL_HD_MBPS: Double = 5.0
private const val HD_MBPS: Double = 3.0

fun verdictFor(downloadMbps: Double): StreamVerdict =
    when {
        downloadMbps >= UHD_4K_MBPS -> StreamVerdict.UHD_4K
        downloadMbps >= FULL_HD_MBPS -> StreamVerdict.FULL_HD
        downloadMbps >= HD_MBPS -> StreamVerdict.HD
        else -> StreamVerdict.NOT_ENOUGH
    }
