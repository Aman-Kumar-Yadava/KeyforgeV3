package com.example

import android.content.Context
import android.view.KeyEvent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.InstalledAppsRepository
import com.example.data.KeyForgeRepository
import com.example.data.ProfileSerializer
import com.example.data.local.KeyForgeDatabase
import com.example.data.model.AimScopeConfig
import com.example.data.model.AimScopeMode
import com.example.data.model.ComponentType
import com.example.data.model.FireViewConfig
import com.example.data.model.KeyNode
import com.example.data.model.KeymapProfile
import com.example.data.model.MacroConfig
import com.example.data.model.MacroStep
import com.example.data.model.MacroStepCodec
import com.example.data.model.SwipeConfig
import com.example.data.model.TouchBehaviorType
import com.example.data.model.resolveControlConfig
import com.example.data.model.withControlConfig
import com.example.engine.KeyLabelMapper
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
class ProfileSerializerTest {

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
    fun exportAndRepositoryImportPreservesAllControlsAndCustomConfigs() = runTest {
        val fireViewNode = KeyNode(
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire+View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
            hotkeyLabel = "Mouse-L",
            xRatio = 0.85f,
            yRatio = 0.72f
        ).let { base ->
            base.withControlConfig(
                (base.resolveControlConfig() as FireViewConfig).copy(
                    keepFiringAtEdge = true,
                    customDragBounds = true,
                    boundsLeft = 0.12f,
                    boundsRight = 0.92f,
                    sensitivityX = 165,
                    sensitivityY = 140,
                    showVirtualFinger = true
                )
            )
        }

        val swipeNode = KeyNode(
            componentType = ComponentType.SWIPE,
            label = "QuickSwipe",
            hotkeyCode = KeyEvent.KEYCODE_G,
            hotkeyLabel = "G",
            xRatio = 0.32f,
            yRatio = 0.45f,
            endXRatio = 0.74f,
            endYRatio = 0.58f,
            swipeDurationMs = 210,
            swipeSpeed = 2.25f,
            swipeSensitivity = 1.6f
        ).let { base ->
            base.withControlConfig(
                (base.resolveControlConfig() as SwipeConfig).copy(
                    speedMultiplier = 2.25f,
                    sensitivity = 1.6f
                )
            )
        }

        val macroSteps = listOf(
            MacroStep(type = "TAP", xRatio = 0.25f, yRatio = 0.60f, durationMs = 35, delayAfterMs = 90),
            MacroStep(type = "SWIPE", xRatio = 0.40f, yRatio = 0.50f, endXRatio = 0.70f, endYRatio = 0.50f, durationMs = 150, delayAfterMs = 0)
        )
        val macroNode = KeyNode(
            componentType = ComponentType.MACRO,
            label = "Gloo",
            hotkeyCode = KeyEvent.KEYCODE_Q,
            hotkeyLabel = "Q"
        ).let { base ->
            base.withControlConfig(
                (base.resolveControlConfig() as MacroConfig).copy(
                    stepsJson = MacroStepCodec.encode(macroSteps)
                )
            )
        }

        val cooldownNode = KeyNode(
            componentType = ComponentType.TOUCH,
            label = "Sprint",
            hotkeyCode = KeyLabelMapper.CODE_SCROLL_UP,
            hotkeyLabel = "Scroll-U",
            touchType = TouchBehaviorType.COOLDOWN_06,
            xRatio = 0.78f,
            yRatio = 0.32f
        )

        val scopeNode = KeyNode(
            componentType = ComponentType.AIM_SCOPE,
            label = "ADS",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_RIGHT,
            hotkeyLabel = "Mouse-R"
        ).let { base ->
            base.withControlConfig(
                (base.resolveControlConfig() as AimScopeConfig).copy(
                    mode = AimScopeMode.TOGGLE,
                    scopedSensitivityX = 68,
                    scopedSensitivityY = 74
                )
            )
        }

        val freeLookNode = KeyNode(
            componentType = ComponentType.FREE_LOOK,
            label = "Eye",
            hotkeyCode = KeyEvent.KEYCODE_ALT_LEFT,
            hotkeyLabel = "L-Alt",
            xRatio = 0.79f,
            yRatio = 0.27f
        ).let { base ->
            base.withControlConfig(
                (base.resolveControlConfig() as com.example.data.model.FreeLookConfig).copy(
                    mode = com.example.data.model.FreeLookMode.TOGGLE,
                    useViewSensitivity = false,
                    sensitivityX = 148,
                    sensitivityY = 112,
                    keepLookingAtEdge = true
                )
            )
        }

        val wasdNode = KeyNode(
            componentType = ComponentType.JOYSTICK,
            label = "WASD",
            xRatio = 0.16f,
            yRatio = 0.72f
        ).let { base ->
            base.withControlConfig(
                (base.resolveControlConfig() as com.example.data.model.MovementConfig).copy(
                    circularMovementDelayMs = 70
                )
            )
        }

        val profile = KeymapProfile(
            gamePackageName = "com.pubg.imobile",
            name = "BGMI Pro 4-Finger",
            description = "Export round-trip test",
            overlayOpacity = 0.64f,
            showKeyLabels = false,
            nodes = listOf(fireViewNode, swipeNode, macroNode, cooldownNode, scopeNode, freeLookNode, wasdNode)
        )

        val json = ProfileSerializer.exportToJson(profile)
        val importRes = repository.importProfileJson(json, targetPackageName = null)
        assertTrue("Import must succeed: ${importRes.exceptionOrNull()}", importRes.isSuccess)

        val loaded = repository.getProfileWithNodes(importRes.getOrThrow())
        assertNotNull(loaded)
        loaded!!
        assertEquals("com.pubg.imobile", loaded.gamePackageName)
        assertEquals("BGMI Pro 4-Finger", loaded.name)
        assertEquals(0.64f, loaded.overlayOpacity, 0.001f)
        assertFalse(loaded.showKeyLabels)
        assertEquals(7, loaded.nodes.size)

        val loadedFire = loaded.nodes[0].resolveControlConfig() as FireViewConfig
        assertTrue(loadedFire.customDragBounds)
        assertEquals(0.12f, loadedFire.boundsLeft, 0.001f)
        assertEquals(165, loadedFire.sensitivityX)
        assertTrue(loadedFire.showVirtualFinger)

        val loadedSwipe = loaded.nodes[1].resolveControlConfig() as SwipeConfig
        assertEquals(2.25f, loadedSwipe.speedMultiplier, 0.001f)
        assertEquals(1.6f, loadedSwipe.sensitivity, 0.001f)
        assertEquals(210, loadedSwipe.durationMs)

        val loadedMacro = loaded.nodes[2].resolveControlConfig() as MacroConfig
        assertEquals(2, MacroStepCodec.parse(loadedMacro.stepsJson).size)

        assertEquals(TouchBehaviorType.COOLDOWN_06, loaded.nodes[3].touchType)
        assertEquals(KeyLabelMapper.CODE_SCROLL_UP, loaded.nodes[3].hotkeyCode)

        val loadedScope = loaded.nodes[4].resolveControlConfig() as AimScopeConfig
        assertEquals(AimScopeMode.TOGGLE, loadedScope.mode)
        assertEquals(68, loadedScope.scopedSensitivityX)

        val loadedFreeLook = loaded.nodes[5].resolveControlConfig() as com.example.data.model.FreeLookConfig
        assertEquals(com.example.data.model.FreeLookMode.TOGGLE, loadedFreeLook.mode)
        assertFalse(loadedFreeLook.useViewSensitivity)
        assertEquals(148, loadedFreeLook.sensitivityX)
        assertEquals(0.79f, loadedFreeLook.xRatio, 0.001f)

        val loadedWasd = loaded.nodes[6].resolveControlConfig() as com.example.data.model.MovementConfig
        assertEquals(70, loadedWasd.circularMovementDelayMs)
    }

    @Test
    fun importHandlesBomMarkdownFencesWrapperTextAndNullFields() {
        val rawSharedWithBomAndFences = """
            ${"\uFEFF"}KeyForge Profile: Shared Layout
            ```json
            {
              "profile": {
                "name": "Wrapped Layout",
                "gamePackageName": "com.dts.freefiremax",
                "description": null,
                "overlayOpacity": "0.8",
                "nodes": [
                  {
                    "componentType": "fire_view",
                    "label": "Fire",
                    "hotkeyCode": 0,
                    "hotkeyLabel": "Mouse-L",
                    "xRatio": null,
                    "yRatio": 0.71,
                    "swipeSpeed": 1.8,
                    "configJson": {
                      "kind": "FIRE_VIEW",
                      "keepFiringAtEdge": true,
                      "sensitivityX": 150
                    }
                  },
                  {
                    "componentType": "SWIPE",
                    "label": "SwipeTest",
                    "hotkeyLabel": "Space",
                    "swipeSpeed": 2.1,
                    "swipeSensitivity": 1.4
                  }
                ]
              }
            }
            ```
            Sent from Telegram
        """.trimIndent()

        val result = ProfileSerializer.importFromJson(rawSharedWithBomAndFences)
        assertTrue("Wrapped/fenced JSON should parse cleanly: ${result.exceptionOrNull()}", result.isSuccess)
        val parsed = result.getOrThrow()
        assertEquals("Wrapped Layout", parsed.name)
        assertEquals("com.dts.freefiremax", parsed.gamePackageName)
        assertEquals("Imported from KeyForge JSON", parsed.description)
        assertEquals(0.8f, parsed.overlayOpacity, 0.001f)
        assertEquals(2, parsed.nodes.size)

        val first = parsed.nodes[0]
        assertEquals(ComponentType.FIRE_VIEW, first.componentType)
        assertEquals(KeyLabelMapper.CODE_MOUSE_LEFT, first.hotkeyCode)
        assertTrue("Null xRatio must fall back safely without NaN", first.xRatio.isFinite())
        assertEquals(0.5f, first.xRatio, 0.001f)
        val fireCfg = first.resolveControlConfig() as FireViewConfig
        assertEquals(150, fireCfg.sensitivityX)

        val second = parsed.nodes[1]
        assertEquals(KeyEvent.KEYCODE_SPACE, second.hotkeyCode)
        val swipeCfg = second.resolveControlConfig() as SwipeConfig
        assertEquals(2.1f, swipeCfg.speedMultiplier, 0.001f)
        assertEquals(1.4f, swipeCfg.sensitivity, 0.001f)
    }

    @Test
    fun importHandlesBareNodeArrayAndDoubleEncodedStringAndRejectsInvalidJson() {
        val bareArray = """[{"componentType":"TOUCH","label":"Jump","hotkeyLabel":"Space","xRatio":0.9,"yRatio":0.6}]"""
        val bareRes = ProfileSerializer.importFromJson(bareArray, targetPackageName = "com.test.game")
        assertTrue(bareRes.isSuccess)
        assertEquals("com.test.game", bareRes.getOrThrow().gamePackageName)
        assertEquals(KeyEvent.KEYCODE_SPACE, bareRes.getOrThrow().nodes.first().hotkeyCode)

        val exported = ProfileSerializer.exportToJson(bareRes.getOrThrow())
        val doubleEncoded = org.json.JSONObject.quote(exported)
        val doubleRes = ProfileSerializer.importFromJson(doubleEncoded)
        assertTrue(doubleRes.isSuccess)
        assertEquals(1, doubleRes.getOrThrow().nodes.size)

        val emptyRes = ProfileSerializer.importFromJson("   ")
        assertTrue(emptyRes.isFailure)

        val missingNodesRes = ProfileSerializer.importFromJson("""{"name":"Broken"}""")
        assertTrue(missingNodesRes.isFailure)
        assertTrue(missingNodesRes.exceptionOrNull()?.message?.contains("nodes", ignoreCase = true) == true)

        val plainTextRes = ProfileSerializer.importFromJson("hello this is not json")
        assertTrue(plainTextRes.isFailure)
    }
}
