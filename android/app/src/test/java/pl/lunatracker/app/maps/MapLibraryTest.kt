package pl.lunatracker.app.maps

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MapLibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val library get() = MapLibrary(folder.root)

    @Test fun regionSwitchAndRestartKeepLocalAndBundledCopies() {
        val legacy = File(folder.root, "region-234.pmtiles").apply { writeText("legacy") }
        File(folder.root, "active").writeText(legacy.name)
        assertEquals(legacy, library.active())
        val province = File(folder.root, "pomorskie-1-2.pmtiles").apply { createNewFile() }
        val gdansk = library.stage(Region.GDANSK)
        val lodz = library.stage(Region.LODZ)
        library.activate(gdansk)
        library.activate(lodz)
        assertEquals(lodz, library.active())
        library.activate(null)
        library.clean(province)
        assertNull(library.active())
        assertEquals(setOf(gdansk, lodz, legacy), library.saved().toSet())
        assertTrue(province.isFile)
        library.activate(gdansk)
        assertEquals(Region.GDANSK, library.active()?.region)
        assertEquals(3, library.saved().size)
    }

    @Test fun interruptedImportCannotReplaceActiveAndCleanupDiscardsOnlyUnusedFiles() {
        val first = library.stage(Region.WARSAW)
        library.activate(first)
        val interrupted = library.stage(Region.WARSAW)
        val uncommitted = library.stage(null)
        assertEquals(first, library.active())
        assertEquals(listOf(first), library.saved())
        library.clean(null)
        assertFalse(interrupted.exists())
        assertFalse(uncommitted.exists())
        assertTrue(first.exists())
        assertThrows(IllegalArgumentException::class.java) { library.activate(interrupted) }
        assertEquals(first, library.active())
    }

    @Test fun replacingLocalPackRetainsCitiesAndOnlyInactiveCityCanBeRemoved() {
        val old = library.stage(null)
        library.activate(old)
        val gdansk = library.stage(Region.GDANSK)
        library.activate(gdansk)
        assertThrows(IllegalArgumentException::class.java) { library.remove(gdansk) }
        val local = library.stage(null)
        library.activate(local)
        assertFalse(old.exists())
        assertTrue(gdansk.isFile)
        library.remove(gdansk)
        assertEquals(local, library.active())
        assertFalse(gdansk.exists())
        assertEquals(listOf(local), library.saved())
    }
}
