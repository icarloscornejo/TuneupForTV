package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.ExecutorHarness.Companion.DISABLED_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.SECOND_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.USER_APP
import com.prototype.tuneupfortv.adb.AdbHealthWatch
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.Epoch
import com.prototype.tuneupfortv.safety.ActionKind
import com.prototype.tuneupfortv.safety.ActionOutcome
import com.prototype.tuneupfortv.safety.EntryStatus
import com.prototype.tuneupfortv.safety.JournalEntry
import com.prototype.tuneupfortv.safety.WatchBaseline
import com.prototype.tuneupfortv.safety.WatchState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The post-change watch and the barrier it raises. */
class ExecutorWatchTest {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private fun harness(): ExecutorHarness = ExecutorHarness(File(folder.newFolder(), "journal"))

    private fun ExecutorHarness.perform(packageId: String, kind: ActionKind): ActionOutcome = runBlocking { executor.perform(packageId, kind) }

    private fun ExecutorHarness.entryOf(outcome: ActionOutcome): JournalEntry = (outcome as ActionOutcome.Finished).entry

    private fun shakeTheSystem(harness: ExecutorHarness, pid: Int = 4242) {
        harness.fake.onMutation = { _, _ -> harness.fake.pids["com.sony.dtv.sonysystemservice"] = listOf(pid) }
    }

    @Test
    fun aChangedPidANewCrashOrACriticalProcessThatStoppedIsAnAnomalyAndNothingIsUndoneAutomatically() {
        val pid = harness()
        shakeTheSystem(pid)
        val entry = pid.entryOf(pid.perform(USER_APP, ActionKind.DISABLE))
        assertEquals(EntryStatus.DONE, entry.status)
        assertEquals(WatchState.ANOMALY, entry.watch?.state)
        assertTrue(entry.watch?.detail.orEmpty(), entry.watch?.detail.orEmpty().contains("sonysystemservice"))
        // Nobody undid it behind the user's back.
        assertEquals(3, pid.fake.state(USER_APP).enabled)
        assertEquals(listOf("disable-user $USER_APP"), pid.fake.mutations)

        val airplay = harness()
        airplay.fake.onMutation = { _, _ -> airplay.fake.pids["com.sony.dtv.airplayapp:airplayserver"] = listOf(9999) }
        val airplayEntry = airplay.entryOf(airplay.perform(USER_APP, ActionKind.DISABLE))
        assertEquals(WatchState.ANOMALY, airplayEntry.watch?.state)
        assertTrue(airplayEntry.watch?.detail.orEmpty().contains("airplayserver"))

        val crash = harness()
        crash.fake.crashes += (crash.fake.clockSeconds - 500) to "E AndroidRuntime: FATAL EXCEPTION: old one"
        crash.fake.onMutation = { _, _ -> crash.fake.crashes += (crash.fake.clockSeconds + 1) to "E AndroidRuntime: FATAL EXCEPTION: main" }
        val crashEntry = crash.entryOf(crash.perform(USER_APP, ActionKind.DISABLE))
        assertEquals(WatchState.ANOMALY, crashEntry.watch?.state)
        assertTrue(crashEntry.watch?.detail.orEmpty().contains("new crash"))
        assertFalse(crashEntry.watch?.detail.orEmpty().contains("old one"))

        val stopped = harness()
        stopped.fake.onMutation = { _, _ -> stopped.fake.pids.remove("com.sony.dtv.airplayapp") }
        val stoppedEntry = stopped.entryOf(stopped.perform(USER_APP, ActionKind.DISABLE))
        assertEquals(WatchState.ANOMALY, stoppedEntry.watch?.state)
        assertTrue(stoppedEntry.watch?.detail.orEmpty().contains("stopped running"))

        val afterRestore = harness()
        shakeTheSystem(afterRestore, pid = 5252)
        assertEquals(WatchState.ANOMALY, afterRestore.entryOf(afterRestore.perform(DISABLED_USER_APP, ActionKind.RESTORE)).watch?.state)
    }

    @Test
    fun anOpenAnomalyBlocksNewDisablesButNotRepairsAndAcceptingTheCurrentStateLiftsTheBarrierWithoutSendingAnything() {
        val harness = harness()
        shakeTheSystem(harness)
        val anomaly = harness.entryOf(harness.perform(USER_APP, ActionKind.DISABLE))
        harness.fake.onMutation = null

        assertTrue(harness.perform(SECOND_USER_APP, ActionKind.DISABLE) is ActionOutcome.Blocked)
        // A repair goes through even while blocked.
        assertEquals(EntryStatus.DONE, harness.entryOf(harness.perform(DISABLED_USER_APP, ActionKind.RESTORE)).status)

        val mutationsBefore = harness.fake.mutations.size
        runBlocking { harness.executor.accept(anomaly.id) }
        assertEquals(EntryStatus.ACCEPTED, harness.journal.entry(anomaly.id)?.status)
        assertEquals(mutationsBefore, harness.fake.mutations.size)
        assertTrue(harness.journal.blocking().isEmpty())
        assertEquals(EntryStatus.DONE, harness.entryOf(harness.perform(SECOND_USER_APP, ActionKind.DISABLE)).status)
    }

    @Test
    fun aCriticalProcessNotRunningBeforeADisableBlocksItButNotARestoreAndAnIdleHomeLauncherIsNotWatched() {
        val harness = harness()
        harness.fake.pids.remove("com.sony.dtv.airplayapp")
        val outcome = harness.perform(USER_APP, ActionKind.DISABLE)
        assertTrue("$outcome", outcome is ActionOutcome.WatchUnavailable)
        assertTrue(harness.fake.mutations.isEmpty())
        assertTrue(harness.journal.entries.isEmpty())

        harness.fake.onMutation = { _, _ -> harness.fake.pids["com.sony.dtv.airplayapp"] = listOf(777) }
        val restore = harness.entryOf(harness.perform(DISABLED_USER_APP, ActionKind.RESTORE))
        assertEquals(EntryStatus.DONE, restore.status)
        assertEquals(WatchState.OK, restore.watch?.state)

        val idleHome = harness()
        idleHome.fake.pids.remove(FakeAdbClient.HOME_PACKAGE)
        val entry = idleHome.entryOf(idleHome.perform(USER_APP, ActionKind.DISABLE))
        assertEquals(WatchState.OK, entry.watch?.state)
        assertFalse(entry.watch!!.baselinePids.containsKey(FakeAdbClient.HOME_PACKAGE))
    }

    @Test
    fun aWatchThatCannotReadIsInconclusiveAndBlocksLikeAnAnomalyAndAnAnomalyWinsOverIt() {
        val logcat = harness()
        logcat.fake.crashLogFails = true
        val entry = logcat.entryOf(logcat.perform(USER_APP, ActionKind.DISABLE))
        assertEquals(EntryStatus.DONE, entry.status)
        assertEquals(WatchState.INCONCLUSIVE, entry.watch?.state)
        assertTrue(logcat.perform(SECOND_USER_APP, ActionKind.DISABLE) is ActionOutcome.Blocked)

        val pidof = harness()
        pidof.fake.onMutation = { _, _ -> pidof.fake.pidofExitOverrides["airplayptp"] = 2 }
        assertEquals(WatchState.INCONCLUSIVE, pidof.entryOf(pidof.perform(USER_APP, ActionKind.DISABLE)).watch?.state)

        val both = harness()
        both.fake.crashLogFails = true
        shakeTheSystem(both)
        assertEquals(WatchState.ANOMALY, both.entryOf(both.perform(USER_APP, ActionKind.DISABLE)).watch?.state)
    }

    @Test
    fun theWatchLastsAsLongAsConfiguredAndReadsTheCrashLogFromTheDeviceClock() {
        val harness = harness().also { it.watchSeconds = 5 }
        val before = harness.fake.clockSeconds
        val entry = harness.entryOf(harness.perform(USER_APP, ActionKind.DISABLE))
        assertTrue(harness.fake.clockSeconds - before >= 5)
        val crashRead = harness.fake.sent.single { it.contains("logcat -d -b crash") }
        assertTrue(crashRead, crashRead.contains("-T ${entry.watch?.baselineEpoch}.000"))
    }

    @Test
    fun theWindowIsWallClockTimeEvenWhenEveryReadTakesAWhileAndAllProcessesAreReadInOneRoundTripPerPoll() {
        // Regression: the window used to be "N polls", so reads that took a second each made 10 seconds last 17.
        val slow = FakeAdbClient(FixtureSnapshot::read)
        slow.secondsPerCall = 1
        val watch = AdbHealthWatch(slow, slow.identity.serial, pause = { slow.advance(it) }, clock = { slow.clockSeconds * 1000 })
        val baseline = WatchBaseline(
            Epoch("1"),
            mapOf("com.sony.dtv.sonysystemservice" to listOf(1329), "airplayptp" to listOf(613)),
        )
        val start = slow.clockSeconds
        val outcome = runBlocking { watch.observe(baseline, seconds = 6) }
        val elapsed = slow.clockSeconds - start
        assertEquals(WatchState.OK, outcome.state)
        // 6 seconds of window plus at most one poll and the final crash read, not 6 polls of 2 seconds each.
        assertTrue("the watch took $elapsed s for a 6 s window", elapsed <= 6 + 2 + 1)
        assertTrue("polls", slow.sent.count { it.contains("for n in") } in 2..4)

        val fake = FakeAdbClient(FixtureSnapshot::read)
        val quick = AdbHealthWatch(fake, fake.identity.serial, pause = { fake.advance(it) }, clock = { fake.clockSeconds * 1000 })
        val names = listOf("com.sony.dtv.sonysystemservice", "com.sony.dtv.airplayapp", "airplayptp")
        runBlocking { quick.observe(WatchBaseline(Epoch("1"), names.associateWith { fake.pids.getValue(it) }), seconds = 3) }
        assertEquals(3, fake.sent.count { it.contains("for n in") })
        assertTrue(fake.sent.none { it.contains("pidof com.") })
    }
}
