package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.store.AppSettings
import com.prototype.tuneupfortv.store.JsonStore
import com.prototype.tuneupfortv.store.JsonStoreException
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JsonStoreTest {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun aMissingFileReadsAsNullAWriteRoundTripsLeavesNoTemporaryFileAndOverwrites() {
        assertNull(JsonStore(folder.root).read("settings.json", AppSettings.serializer()))

        val store = JsonStore(File(folder.root, "nested"))
        store.write("settings.json", AppSettings.serializer(), AppSettings(language = "es"))
        assertEquals(AppSettings(language = "es"), store.read("settings.json", AppSettings.serializer()))
        assertFalse(File(folder.root, "nested/settings.json.tmp").exists())
        store.write("settings.json", AppSettings.serializer(), AppSettings(language = "en"))
        assertEquals("en", store.read("settings.json", AppSettings.serializer())?.language)

        File(folder.root, "newer.json").writeText("""{"language":"en","somethingNew":42}""")
        assertEquals("en", JsonStore(folder.root).read("newer.json", AppSettings.serializer())?.language)
    }

    @Test
    fun aCorruptFileThrowsInsteadOfSilentlyReturningDefaults() {
        File(folder.root, "settings.json").writeText("{ not json")
        assertThrows(JsonStoreException::class.java) { JsonStore(folder.root).read("settings.json", AppSettings.serializer()) }
    }
}
