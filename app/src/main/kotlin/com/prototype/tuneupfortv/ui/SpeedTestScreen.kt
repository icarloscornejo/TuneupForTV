package com.prototype.tuneupfortv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import com.prototype.tuneupfortv.R
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId
import com.prototype.tuneupfortv.speedtest.SpeedTestError
import com.prototype.tuneupfortv.speedtest.SpeedTestPhase
import com.prototype.tuneupfortv.speedtest.StreamVerdict
import com.prototype.tuneupfortv.speedtest.verdictFor

/** Needs no connection to the TV's ADB, so it also opens from the screens shown while there is none. */
@Composable
fun SpeedTestScreen(state: AppUiState, actions: AppActions) {
    val ui: SpeedTestUi = state.speedTest
    if (ui.webOpen) {
        FastComScreen(actions)
        return
    }
    val isFastCom: Boolean = ui.backend == SpeedTestBackendId.FAST
    val primaryFocus = remember { FocusRequester() }
    var hadOffer by remember { mutableStateOf(false) }
    // The focused offer button goes away when it is accepted: the focus moves to the primary one. An offer that a
    // pick clears leaves the focus where it is, and the consent question takes it by itself.
    LaunchedEffect(ui.offer, ui.consent) {
        if (ui.consent != null) return@LaunchedEffect
        if (ui.offer == null && hadOffer && ui.running) primaryFocus.requestFocus()
        hadOffer = ui.offer != null
    }
    var hadConsent by remember { mutableStateOf(false) }
    // The question's buttons go away with it.
    LaunchedEffect(ui.consent) {
        if (ui.consent == null && hadConsent) primaryFocus.requestFocus()
        hadConsent = ui.consent != null
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(24.vp)) {
        ScreenHeader(
            stringResource(R.string.speed_title),
            if (isFastCom) stringResource(R.string.speed_fast_subtitle) else stringResource(R.string.speed_subtitle, backendName(ui.backend)),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.vp), horizontalArrangement = Arrangement.spacedBy(24.vp)) {
            SpeedMetric(R.string.speed_download, ui.downloadMbps, R.string.speed_mbps, Modifier.weight(1f))
            SpeedMetric(R.string.speed_upload, ui.uploadMbps, R.string.speed_mbps, Modifier.weight(1f))
            SpeedMetric(R.string.speed_ping, ui.pingMillis, R.string.speed_ms, Modifier.weight(1f))
            SpeedMetric(R.string.speed_jitter, ui.jitterMillis, R.string.speed_ms, Modifier.weight(1f))
        }
        // One box for whatever the run has to say, so the buttons below do not move.
        Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 6.vp), contentAlignment = Alignment.CenterStart) {
            val error: SpeedTestError? = ui.error
            val downloadMbps: Double? = ui.downloadMbps
            when {
                ui.consent != null -> ConsentPanel(ui.consentSaveFailed, actions)
                ui.running -> LoadingRow(phaseLabel(ui.phase))
                error != null -> Banner(errorMessage(error), Tone.DANGER)
                ui.finished && downloadMbps != null -> Text(verdictLabel(verdictFor(downloadMbps)), style = MaterialTheme.typography.titleLarge)
                isFastCom -> Text(stringResource(R.string.speed_fast_info), style = MaterialTheme.typography.titleLarge)
            }
        }
        Row(Modifier.padding(horizontal = 6.vp, vertical = 12.vp), horizontalArrangement = Arrangement.spacedBy(24.vp)) {
            // Always composed, whatever its label, so the D-pad never loses the focus.
            FocusButton(
                stringResource(
                    when {
                        ui.running -> R.string.cancel
                        isFastCom -> R.string.speed_fast_open
                        ui.finished || ui.error != null -> R.string.speed_again
                        else -> R.string.speed_start
                    },
                ),
                onClick = { if (ui.running) actions.cancelSpeedTest() else actions.startSpeedTest(ui.backend) },
                modifier = Modifier.focusRequester(primaryFocus),
                requestInitialFocus = ui.consent == null,
                style = ButtonStyle.PRIMARY,
            )
            ui.offer?.let { offer ->
                FocusButton(stringResource(R.string.speed_try_with, backendName(offer)), onClick = { actions.startSpeedTest(offer) })
            }
            if (!ui.running && state.speedTestChoices.size > 1) {
                FocusButton(stringResource(R.string.speed_service, backendName(ui.backend)), onClick = actions::pickSpeedTestBackend)
            }
            val consent: Boolean? = state.settings.mlabConsent
            if (!ui.running && consent != null) {
                FocusButton(
                    stringResource(if (consent) R.string.speed_consent_yes else R.string.speed_consent_no),
                    onClick = actions::askMlabConsent,
                )
            }
        }
    }
}

/** Declining is the focused, safe choice. */
@Composable
private fun ConsentPanel(saveFailed: Boolean, actions: AppActions) {
    Panel(Modifier.fillMaxWidth(), padding = 28.vp, scrollable = true) {
        Column(verticalArrangement = Arrangement.spacedBy(16.vp)) {
            Text(stringResource(R.string.speed_consent_text), style = MaterialTheme.typography.bodyMedium)
            if (saveFailed) Banner(stringResource(R.string.speed_consent_not_saved), Tone.DANGER)
            Row(horizontalArrangement = Arrangement.spacedBy(24.vp)) {
                FocusButton(stringResource(R.string.speed_consent_accept), onClick = { actions.answerMlabConsent(true) })
                FocusButton(
                    stringResource(R.string.speed_consent_decline),
                    onClick = { actions.answerMlabConsent(false) },
                    requestInitialFocus = true,
                )
            }
        }
    }
}

@Composable
private fun SpeedMetric(name: Int, value: Double?, unit: Int, modifier: Modifier) {
    val palette = TuneupTheme.colors
    Panel(modifier.height(240.vp), padding = 28.vp) {
        Text(stringResource(name), style = MaterialTheme.typography.titleSmall, color = palette.muted)
        Text(if (value == null) "-" else stringResource(R.string.speed_value, value), style = MaterialTheme.typography.displaySmall)
        Text(stringResource(unit), style = MaterialTheme.typography.bodyMedium, color = palette.muted)
    }
}

@Composable
private fun backendName(backend: SpeedTestBackendId): String =
    stringResource(
        when (backend) {
            SpeedTestBackendId.CLOUDFLARE -> R.string.speed_backend_cloudflare
            SpeedTestBackendId.MLAB -> R.string.speed_backend_mlab
            SpeedTestBackendId.FAST -> R.string.speed_backend_fast
        },
    )

@Composable
private fun phaseLabel(phase: SpeedTestPhase?): String =
    stringResource(
        when (phase) {
            null -> R.string.speed_phase_starting
            SpeedTestPhase.LATENCY -> R.string.speed_phase_latency
            SpeedTestPhase.DOWNLOAD -> R.string.speed_phase_download
            SpeedTestPhase.UPLOAD -> R.string.speed_phase_upload
        },
    )

@Composable
private fun verdictLabel(verdict: StreamVerdict): String =
    stringResource(
        when (verdict) {
            StreamVerdict.UHD_4K -> R.string.speed_verdict_4k
            StreamVerdict.FULL_HD -> R.string.speed_verdict_1080p
            StreamVerdict.HD -> R.string.speed_verdict_720p
            StreamVerdict.NOT_ENOUGH -> R.string.speed_verdict_not_enough
        },
    )

@Composable
private fun errorMessage(error: SpeedTestError): String =
    when (error) {
        SpeedTestError.NoNetwork -> stringResource(R.string.speed_error_no_network)
        is SpeedTestError.Refused -> stringResource(R.string.speed_error_refused, error.status)
        is SpeedTestError.RateLimited -> {
            val seconds: Long? = error.retryAfterSeconds
            if (seconds == null) stringResource(R.string.speed_error_rate_limited) else stringResource(R.string.speed_error_rate_limited_wait, seconds)
        }
        SpeedTestError.Interrupted -> stringResource(R.string.speed_error_interrupted)
    }
