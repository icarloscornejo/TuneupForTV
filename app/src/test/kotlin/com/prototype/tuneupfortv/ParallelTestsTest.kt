package com.prototype.tuneupfortv

import org.junit.Assert.assertTrue
import org.junit.Test

/** Fails when the suite goes back to one test class at a time; app/build.gradle.kts passes the value of its test task, capped by Gradle's worker limit. */
class ParallelTestsTest {
    @Test
    fun theTestClassesRunInSeveralProcesses() {
        val forks: Int = System.getProperty("testForks")?.toInt() ?: 0
        // Half of the cores is a single process below four cores.
        val least: Int = if (Runtime.getRuntime().availableProcessors() < 4) 1 else 2
        assertTrue(
            "testForks is $forks, expected at least $least: see maxParallelForks in app/build.gradle.kts, or Gradle's worker limit",
            forks >= least,
        )
    }
}
