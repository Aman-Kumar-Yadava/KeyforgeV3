package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.InstalledAppsRepository
import com.example.data.KeyForgeRepository
import com.example.data.PresetTemplates
import com.example.data.ProfileSerializer
import com.example.data.local.KeyForgeDatabase
import com.example.data.model.ComponentType
import com.example.data.model.KeyNode
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeyForgeRepositoryTransactionTest {

    private lateinit var db: KeyForgeDatabase
    private lateinit var repository: KeyForgeRepository

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, KeyForgeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = KeyForgeRepository(
            dao = db.keyForgeDao(),
            appsRepository = InstalledAppsRepository(context)
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun addGameWithDefaultProfileCreatesGameProfileAndNodesAtomically() = runTest {
        val pkg = "com.dts.freefiremax"
        val profileId = repository.addGameWithDefaultProfile(pkg, "Free Fire MAX")
        assertTrue(profileId > 0L)

        // Calling again for an existing game must reuse the active profile without creating duplicates.
        val secondId = repository.addGameWithDefaultProfile(pkg, "Free Fire MAX")
        assertEquals(profileId, secondId)

        val active = repository.getActiveProfileForGame(pkg)
        assertNotNull(active)
        assertEquals(profileId, active!!.id)
        assertTrue(active.nodes.isNotEmpty())
        assertTrue(db.keyForgeDao().getNodesForProfile(profileId).isNotEmpty())
    }

    @Test
    fun importSaveAndSwitchActiveProfileKeepNodesConsistent() = runTest {
        val pkg = "com.example.shooter"
        val initialId = repository.addGameWithDefaultProfile(pkg, "Shooter")
        val template = PresetTemplates.bestTemplateForPackage(pkg)

        val exportedJson = ProfileSerializer.exportToJson(
            repository.getProfileWithNodes(initialId)!!.copy(name = "Imported Layout")
        )
        val importedResult = repository.importProfileJson(exportedJson, pkg)
        assertTrue(importedResult.isSuccess)
        val importedId = importedResult.getOrThrow()

        val imported = repository.getProfileWithNodes(importedId)
        assertNotNull(imported)
        assertEquals(template.nodes.size, imported!!.nodes.size)

        val customNode = KeyNode(
            componentType = ComponentType.TOUCH,
            label = "Reload",
            hotkeyCode = android.view.KeyEvent.KEYCODE_R,
            hotkeyLabel = "R",
            xRatio = 0.8f,
            yRatio = 0.6f
        )
        repository.saveProfileNodes(
            profileId = importedId,
            nodes = listOf(customNode),
            overlayOpacity = 0.65f,
            showKeyLabels = false
        )
        repository.setActiveProfile(pkg, importedId)

        val activeAfterSwitch = repository.getActiveProfileForGame(pkg)
        assertNotNull(activeAfterSwitch)
        assertEquals(importedId, activeAfterSwitch!!.id)
        assertTrue(activeAfterSwitch.isActive)
        assertFalse(repository.getProfileWithNodes(initialId)!!.isActive)
        assertEquals(1, activeAfterSwitch.nodes.size)
        assertEquals("Reload", activeAfterSwitch.nodes.first().label)
        assertEquals(0.65f, activeAfterSwitch.overlayOpacity, 0.001f)
    }
}
