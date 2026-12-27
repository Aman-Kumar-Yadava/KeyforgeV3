package com.example

import android.content.Context
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.ComponentType
import com.example.data.model.FpsViewConfig
import com.example.data.model.KeyNode
import com.example.data.model.MouseControlMode
import com.example.data.model.withControlConfig
import com.example.engine.GameInputBridge
import com.example.engine.InputDispatcher
import com.example.engine.KeyLabelMapper
import com.example.engine.PointerSlotAllocator
import com.example.engine.PrivilegeManager
import com.example.engine.TouchInjectionSink
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class BridgeFakeSink : TouchInjectionSink {
    val commands = mutableListOf<String>()
    override var isReady: Boolean = false
    override var backendLabel: String = "BridgeFakeMultiTouch"

    override fun start(): Boolean {
        isReady = true
        return true
    }

    override fun send(command: String): Boolean {
        if (!isReady) return false
        synchronized(commands) { commands.add(command) }
        return true
    }

    override fun stop() {
        isReady = false
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GameInputBridgeConcurrencyTest {

    private fun createBridge(
        sink: BridgeFakeSink,
        scope: TestScope,
        clockRef: () -> Long
    ): Pair<GameInputBridge, InputDispatcher> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val pm = PrivilegeManager(context)
        val dispatcher = InputDispatcher(
            privilegeManager = pm,
            customSink = sink,
            scope = scope
        )
        dispatcher.startServer()
        val bridge = GameInputBridge(
            privilegeManager = pm,
            dispatcher = dispatcher,
            onMouseModeChanged = {},
            scope = scope,
            commandScope = scope,
            clockMs = clockRef
        )
        return bridge to dispatcher
    }

    @Test
    fun mouseSynDroppedDoesNotInterruptHeldWasd() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val nodes = listOf(
            KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
            KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.72f, yRatio = 0.50f)
        )
        bridge.updateMapping(nodes, 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Hold W on keyboard device /dev/input/event1
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue(bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        // Move mouse on /dev/input/event2 so bridge classifies it as a mouse device
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000028")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Emit SYN_DROPPED on the mouse device only
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_DROPPED 00000000")
        testDispatcher.scheduler.runCurrent()

        // WASD MUST stay held and Slot 0 MUST remain active!
        assertTrue("W must remain held after mouse SYN_DROPPED", bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))
        assertNotNull("Joystick Slot 0 must remain active after mouse SYN_DROPPED", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertFalse(
            "Slot 0 must not receive pointer UP on mouse SYN_DROPPED",
            sink.commands.any { it.startsWith("U ${PointerSlotAllocator.SLOT_JOYSTICK} ") }
        )
        // View Slot 1 was cleanly released/re-anchored
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
    }

    @Test
    fun manualViewButtonBindingActivatesLookOnlyWhileHeldAndPreservesWasd() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val customViewNode = KeyNode(
            id = 2L,
            componentType = ComponentType.FPS_VIEW,
            label = "VIEW",
            xRatio = 0.72f,
            yRatio = 0.50f
        ).withControlConfig(
            FpsViewConfig(
                inputBindingCode = KeyLabelMapper.CODE_MOUSE_RIGHT,
                inputBindingLabel = "Mouse-R",
                sensitivityX = 80,
                sensitivityY = 80
            )
        )
        bridge.updateMapping(
            listOf(
                KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
                customViewNode
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Hold W on keyboard
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        // Move mouse WITHOUT holding Mouse-R -> View must NOT activate
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000030")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull("View must stay inactive until bound Mouse-R is held", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Hold Mouse-R + move mouse -> BOTH Slot 0 (WASD) and Slot 1 (VIEW) active!
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT DOWN")
        nowMs = 140L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000030")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Release Mouse-R -> ONLY Slot 1 releases; WASD Slot 0 remains active
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull("WASD Slot 0 must remain active after releasing View hold button", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertTrue(bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))
    }

    @Test
    fun manualViewButtonBindingDoesNotHijackCursorMode() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val customViewNode = KeyNode(
            id = 2L,
            componentType = ComponentType.FPS_VIEW,
            label = "VIEW",
            xRatio = 0.72f,
            yRatio = 0.50f
        ).withControlConfig(
            FpsViewConfig(
                inputBindingCode = KeyLabelMapper.CODE_MOUSE_SIDE_1,
                inputBindingLabel = "Mouse-4"
            )
        )
        bridge.updateMapping(listOf(customViewNode), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.CURSOR_VISIBLE)

        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_SIDE DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000030")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()

        assertNull("Custom View button must not activate camera look outside VIEW_LOCKED", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
    }

    @Test
    fun leavingForegroundImmediatelyCancelsActiveLoopTapAndBlocksNewTaps() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { 100L }

        val loopNode = KeyNode(
            id = 9L,
            componentType = ComponentType.TOUCH,
            label = "LoopFire",
            hotkeyCode = KeyEvent.KEYCODE_F,
            hotkeyLabel = "F",
            xRatio = 0.80f,
            yRatio = 0.70f
        ).withControlConfig(
            com.example.data.model.RepeatedTapConfig(
                hotkeyCode = KeyEvent.KEYCODE_F,
                hotkeyLabel = "F",
                xRatio = 0.80f,
                yRatio = 0.70f,
                repeatIntervalMs = 40,
                tapDurationMs = 15,
                activationMode = com.example.data.model.RepeatActivationMode.FIXED_DURATION,
                maxDurationMs = 5000
            )
        )
        bridge.updateMapping(listOf(loopNode), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)

        // Trigger fixed-duration loop tap (would otherwise keep tapping for 5 seconds even after key release!)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F DOWN")
        testDispatcher.scheduler.advanceTimeBy(120)
        testDispatcher.scheduler.runCurrent()
        val downsWhileInGame = sink.commands.count { it.startsWith("D ") }
        assertTrue("Loop tap must fire while game is in foreground", downsWhileInGame >= 2)

        // Device locks / user switches away from game
        bridge.setGameInForeground(false)
        assertFalse(dispatcher.isInjectionCurrentlyAllowed())

        // Advance past the rest of the 5-second loop duration and send more key events
        testDispatcher.scheduler.advanceTimeBy(5000)
        testDispatcher.scheduler.runCurrent()
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F DOWN")
        testDispatcher.scheduler.advanceTimeBy(500)
        testDispatcher.scheduler.runCurrent()

        val downsAfterLock = sink.commands.count { it.startsWith("D ") }
        assertEquals("Loop tap MUST stop immediately on lock/background and never tap again", downsWhileInGame, downsAfterLock)
        assertEquals(0, dispatcher.activeSlotCount())
    }

    @Test
    fun customCursorHidesSystemCursorAndRoutesLeftClicksWhenActive() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { 100L }

        bridge.updateCursorPreferences(
            customCursorEnabled = true,
            preventDuplicateCursors = true,
            cursorSpeed = 1.0f,
            startXRatio = 0.5f,
            startYRatio = 0.5f
        )
        bridge.updateMapping(
            listOf(KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW")),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        assertTrue("Entering foreground in custom cursor mode must send PI 0", sink.commands.contains("PI 0"))

        // Simulate daemon confirming OS cursor is hidden
        bridge.customCursorEngine.updateSystemCursorState(
            com.example.data.model.SystemCursorState.HIDDEN_PRIVILEGED,
            "Hidden via setPointerIcon"
        )
        assertTrue(bridge.customCursorEngine.snapshot().shouldShowCustomCursor)

        // Move custom cursor and click left mouse button -> injects tap at custom cursor position!
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000032")
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_CURSOR_CLICK))

        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_CURSOR_CLICK))

        // Enter FPS View Mode -> custom cursor hides while OS cursor stays hidden
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        assertFalse(bridge.customCursorEngine.snapshot().shouldShowCustomCursor)
        assertEquals(
            com.example.data.model.PointerGrabStatus.ACTIVE_ROOT_GRAB,
            bridge.diagnostics.value.grabStatus
        )
    }

    @Test
    fun togglingHidePointerInViewModeImmediatelyEmitsDaemonCommand() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { 100L }

        bridge.updateMapping(
            listOf(KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW")),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE,
            hidePointerInViewMode = true
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        sink.commands.clear()

        bridge.setHidePointerInViewMode(false)
        assertTrue("Disabling hide pointer must send PI 1 immediately", sink.commands.contains("PI 1"))
        assertEquals(
            com.example.data.model.PointerGrabStatus.DISABLED_BY_USER,
            bridge.diagnostics.value.grabStatus
        )

        sink.commands.clear()
        bridge.setHidePointerInViewMode(true)
        assertTrue("Re-enabling hide pointer must send PI 0 immediately", sink.commands.contains("PI 0"))
    }

    @Test
    fun legacyToggleKeyOnFpsViewNodeDoesNotBlockFreeMouseMovement() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        // Simulate an older saved profile where hotkeyCode/hotkeyLabel held the mode-toggle key ("Mouse-M" / "L-Ctrl").
        val legacyViewNode = KeyNode(
            id = 3L,
            componentType = ComponentType.FPS_VIEW,
            label = "View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_MIDDLE,
            hotkeyLabel = "Mouse-M",
            switchMouseHotkey = "Mouse-M",
            xRatio = 0.68f,
            yRatio = 0.44f
        )
        bridge.updateMapping(listOf(legacyViewNode), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event4: EV_REL REL_X 00000014")
        bridge.processEvdevLine("/dev/input/event4: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()

        assertNotNull("Legacy View node must still steer camera on free mouse movement", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
    }

    @Test
    fun comboReceiverSynDroppedDuringViewModePreservesHeldWasd() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val nodes = listOf(
            KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
            KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.72f, yRatio = 0.50f)
        )
        bridge.updateMapping(nodes, 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Both keyboard and mouse events arrive from the same 2.4GHz combo dongle (/dev/input/event5)
        bridge.processEvdevLine("/dev/input/event5: EV_KEY KEY_W DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event5: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event5: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        bridge.processEvdevLine("/dev/input/event5: EV_SYN SYN_DROPPED 00000000")
        testDispatcher.scheduler.runCurrent()

        assertTrue("W must stay held on combo dongle SYN_DROPPED during VIEW_LOCKED", bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))
        assertNotNull("WASD Slot 0 must remain active", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNull("View Slot 1 should cleanly re-anchor", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
    }

    @Test
    fun evAbsAndTrailingFlushDriveViewWithoutWaitingForScreenEdge() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        bridge.updateMapping(
            listOf(KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.72f, yRatio = 0.50f)),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // First ABS sample initializes baseline; second ABS sample moves camera immediately without SYN_REPORT
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event6: EV_ABS ABS_X 00000200")
        bridge.processEvdevLine("/dev/input/event6: EV_ABS ABS_X 00000220")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("EV_ABS delta must drive View slot immediately", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Delta inside 4ms throttle window must flush via trailing timer
        val movesBefore = sink.commands.count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        nowMs = 121L
        bridge.processEvdevLine("/dev/input/event6: EV_REL REL_X 00000018")
        nowMs = 126L
        testDispatcher.scheduler.advanceTimeBy(10L)
        testDispatcher.scheduler.runCurrent()
        val movesAfter = sink.commands.count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertTrue("Trailing flush must deliver delta after throttle window", movesAfter > movesBefore)
    }

    @Test
    fun presetTemplatesAndCatalogDefaultFpsViewToMouseMove() {
        val ffView = com.example.data.PresetTemplates.freeFirePreset.nodes.first { it.componentType == ComponentType.FPS_VIEW }
        val pubgView = com.example.data.PresetTemplates.pubgPreset.nodes.first { it.componentType == ComponentType.FPS_VIEW }
        val codView = com.example.data.PresetTemplates.codPreset.nodes.first { it.componentType == ComponentType.FPS_VIEW }
        val catView = com.example.data.BattlegroundButtonCatalog.items.first { it.componentType == ComponentType.FPS_VIEW }

        assertEquals(KeyLabelMapper.CODE_MOUSE_MOVE, ffView.hotkeyCode)
        assertEquals(KeyLabelMapper.CODE_MOUSE_MOVE, pubgView.hotkeyCode)
        assertEquals(KeyLabelMapper.CODE_MOUSE_MOVE, codView.hotkeyCode)
        assertEquals(KeyLabelMapper.CODE_MOUSE_MOVE, catView.defaultHotkeyCode)
    }

    @Test
    fun wasdCameraAndMultipleButtonsWorkSimultaneouslyWithZeroCollisions() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val nodes = listOf(
            KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
            KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.74f, yRatio = 0.48f),
            KeyNode(
                id = 3L,
                componentType = ComponentType.TOUCH,
                label = "Fire",
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
                hotkeyLabel = "Mouse-L",
                xRatio = 0.85f,
                yRatio = 0.72f,
                touchType = com.example.data.model.TouchBehaviorType.PRESS
            ),
            KeyNode(
                id = 4L,
                componentType = ComponentType.TOUCH,
                label = "Scope",
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_RIGHT,
                hotkeyLabel = "Mouse-R",
                xRatio = 0.88f,
                yRatio = 0.45f,
                touchType = com.example.data.model.TouchBehaviorType.PRESS
            ),
            KeyNode(
                id = 5L,
                componentType = ComponentType.TOUCH,
                label = "Jump",
                hotkeyCode = KeyEvent.KEYCODE_SPACE,
                hotkeyLabel = "Space",
                xRatio = 0.92f,
                yRatio = 0.64f,
                touchType = com.example.data.model.TouchBehaviorType.PRESS
            )
        )
        bridge.updateMapping(nodes, 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE, density = 3.0f)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Hold W + D (also testing numeric EV_KEY 00000001 format)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W 00000001")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_D 00000001")
        // Simultaneously hold Fire + Scope + Jump and burst mouse movement
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_SPACE DOWN")
        nowMs = 120L
        repeat(15) {
            bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000008")
        }
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()

        // All 5 distinct inputs MUST be active simultaneously on unique slots!
        assertEquals(5, dispatcher.activeSlotCount())
        val slots = dispatcher.slotAllocator.snapshot().map { it.slot }
        assertEquals("Every active input must occupy a unique multitouch slot", 5, slots.toSet().size)
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull(dispatcher.slotAllocator.get("node_3"))
        assertNotNull(dispatcher.slotAllocator.get("node_4"))
        assertNotNull(dispatcher.slotAllocator.get("node_5"))

        // Release only Fire & D; W, Scope, Jump, and View MUST stay down!
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_D 00000000")
        testDispatcher.scheduler.runCurrent()

        assertEquals(4, dispatcher.activeSlotCount())
        assertNull(dispatcher.slotAllocator.get("node_3"))
        assertNotNull(dispatcher.slotAllocator.get("node_4"))
        assertNotNull(dispatcher.slotAllocator.get("node_5"))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertTrue(bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))
        assertFalse(bridge.keyboardState.isHeld(KeyEvent.KEYCODE_D))
    }

    @Test
    fun highFrequencyMouseBurstDoesNotDuplicateInFlightViewCommands() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { nowMs }

        bridge.updateMapping(
            listOf(KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.74f, yRatio = 0.48f)),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Fire 20 rapid mouse packets within the same millisecond without running queued jobs yet
        nowMs = 120L
        repeat(20) {
            bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000005")
            bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        }
        testDispatcher.scheduler.runCurrent()

        val viewMoves = sink.commands.count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertTrue("Coalesced mouse burst should emit compact smooth steps (got $viewMoves)", viewMoves in 1..4)
    }

    @Test
    fun evdevPathValidationRejectsUnsafePaths() {
        assertTrue(GameInputBridge.isValidEvdevPath("/dev/input/event0"))
        assertTrue(GameInputBridge.isValidEvdevPath("/dev/input/event12"))
        assertFalse(GameInputBridge.isValidEvdevPath(null))
        assertFalse(GameInputBridge.isValidEvdevPath(""))
        assertFalse(GameInputBridge.isValidEvdevPath("/dev/input/event"))
        assertFalse(GameInputBridge.isValidEvdevPath("/dev/input/event2; id"))
        assertFalse(GameInputBridge.isValidEvdevPath("/dev/input/event2' && rm -rf /"))
        assertFalse(GameInputBridge.isValidEvdevPath("/dev/input/mouse0"))
    }

    @Test
    fun mousegrabOutputFormatDrivesNegativeRelativeDeltaAndKeepsWasdHeld() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        bridge.updateMapping(
            listOf(
                KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
                KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.74f, yRatio = 0.48f)
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Hold W while receiving exact mousegrab.c formatted negative REL_X (-10 = fffffff6)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X fffffff6")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()

        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        val viewSlot = dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW)
        assertNotNull("Negative hex REL_X from mousegrab must activate View slot", viewSlot)
        val moveCmd = sink.commands.lastOrNull { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertNotNull("Expected View move command", moveCmd)
        val moveX = moveCmd!!.split(' ')[2].toFloat()
        assertTrue("Negative REL_X must move camera touch left of anchor (got $moveX)", moveX < 0.74f * 2400f)
    }

    @Test
    fun fireViewSeamlessHandoffFromViewAndBackWhileWasdHeld() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val fireViewNode = KeyNode(
            id = 3L,
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire + View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
            hotkeyLabel = "Mouse-L",
            xRatio = 0.16f,
            yRatio = 0.44f
        ).withControlConfig(
            com.example.data.model.FireViewConfig(
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
                hotkeyLabel = "Mouse-L",
                xRatio = 0.16f,
                yRatio = 0.44f,
                useViewSensitivity = true,
                keepFiringAtEdge = true
            )
        )
        bridge.updateMapping(
            listOf(
                KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
                KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.74f, yRatio = 0.48f),
                fireViewNode
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // 1) Hold W on keyboard + steer camera on OWNER_VIEW
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        // 2) Press Mouse-L (Fire + View) -> OWNER_VIEW must release and OWNER_FIRE_VIEW must press at (384, 475)
        nowMs = 135L
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNull("VIEW must stop while Fire + View is held", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        val fireSlot = dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW)
        assertNotNull("Fire + View must hold Slot 1 while pressed", fireSlot)
        assertEquals(PointerSlotAllocator.SLOT_VIEW, fireSlot!!.slot)
        assertNotNull("WASD Slot 0 must remain active during Fire + View", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        // Verify fire finger landed at the placed Fire + View button position
        val fireDown = sink.commands.last { it.startsWith("D ${PointerSlotAllocator.SLOT_VIEW} ") }
        val fx = fireDown.split(' ')[2].toFloat()
        val fy = fireDown.split(' ')[3].toFloat()
        assertEquals(0.16f * 2400f, fx, 1.5f)
        assertEquals(0.44f * 1080f, fy, 1.5f)

        // 3) Move mouse while holding fire -> drags OWNER_FIRE_VIEW smoothly from (fx, fy)
        val cmdCountBeforeDrag = sink.commands.size
        nowMs = 150L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        val dragCmds = sink.commands.subList(cmdCountBeforeDrag, sink.commands.size)
        assertTrue("Expected drag move on Slot 1 during Fire + View", dragCmds.any { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") })
        assertFalse("Fire + View must not lift during normal drag", dragCmds.any { it.startsWith("U ${PointerSlotAllocator.SLOT_VIEW} ") })
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // 4) Large flick past edge with keepFiringAtEdge=true must NOT lift the firing finger
        val cmdCountBeforeEdge = sink.commands.size
        nowMs = 165L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000900")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        val edgeCmds = sink.commands.subList(cmdCountBeforeEdge, sink.commands.size)
        assertFalse("keepFiringAtEdge must prevent lifting Slot 1", edgeCmds.any { it.startsWith("U ${PointerSlotAllocator.SLOT_VIEW} ") })
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        // 5) Hold fire with NO mouse movement past normal idle timeout (1200ms) -> must NOT idle-lift
        testDispatcher.scheduler.advanceTimeBy(1200L)
        testDispatcher.scheduler.runCurrent()
        assertNotNull("Fire + View must stay held down even when mouse is stationary", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        // 6) Release Mouse-L -> OWNER_FIRE_VIEW lifts, next mouse move smoothly resumes OWNER_VIEW, WASD stays held
        nowMs = 1400L
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull("OWNER_FIRE_VIEW must release on Mouse-L UP", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertFalse(bridge.viewAimEngine.isFireViewHandoffActive())

        nowMs = 1416L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("OWNER_VIEW must resume seamlessly after releasing Fire + View", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull("WASD Slot 0 must remain held throughout full cycle", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
    }

    @Test
    fun fireViewAppliesIndependentSensitivityAndCleansUpOnForegroundExit() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val fireViewNode = KeyNode(
            id = 4L,
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire + View",
            hotkeyCode = KeyEvent.KEYCODE_F,
            hotkeyLabel = "F",
            xRatio = 0.84f,
            yRatio = 0.70f
        ).withControlConfig(
            com.example.data.model.FireViewConfig(
                hotkeyCode = KeyEvent.KEYCODE_F,
                hotkeyLabel = "F",
                xRatio = 0.84f,
                yRatio = 0.70f,
                useViewSensitivity = false,
                sensitivityX = 160,
                sensitivityY = 120,
                invertX = true,
                smoothAimCurve = false
            )
        )
        bridge.updateMapping(listOf(fireViewNode), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.CURSOR_VISIBLE)

        // Keyboard trigger F works cleanly and applies inverted X drag
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000010")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        val moveCmd = sink.commands.last { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        val moveX = moveCmd.split(' ')[2].toFloat()
        assertTrue("invertX=true must move fire finger left on positive REL_X (got $moveX)", moveX < 0.84f * 2400f)

        // Leaving foreground while holding Fire + View must release pointer and reset handoff state
        bridge.setGameInForeground(false)
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertFalse(bridge.viewAimEngine.isFireViewHandoffActive())
    }

    @Test
    fun fireViewAloneReplacesDeletedViewButtonWithDualInputs() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        // Notice: NO FPS_VIEW node in this profile — player deleted it and uses Fire + View alone!
        val fireViewOnlyNode = KeyNode(
            id = 5L,
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire + View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
            hotkeyLabel = "Mouse-L",
            xRatio = 0.85f,
            yRatio = 0.70f,
            switchMouseHotkey = "Mouse-M"
        ).withControlConfig(
            com.example.data.model.FireViewConfig(
                viewInputCode = KeyLabelMapper.CODE_MOUSE_MOVE,
                viewInputLabel = "Mouse-Move",
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
                hotkeyLabel = "Mouse-L",
                xRatio = 0.85f,
                yRatio = 0.70f,
                sensitivityX = 120,
                sensitivityY = 120,
                smoothAimCurve = false,
                switchMouseHotkey = "Mouse-M",
                keepFiringAtEdge = true
            )
        )
        bridge.updateMapping(
            listOf(
                KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
                fireViewOnlyNode
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)

        // Toggle into VIEW_LOCKED via Fire + View's mode hotkey even without an FPS_VIEW node
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_MIDDLE DOWN")
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_MIDDLE UP")
        testDispatcher.scheduler.runCurrent()
        assertEquals(MouseControlMode.VIEW_LOCKED, bridge.mouseModeMachine.mode)

        // 1) Normal look without Fire trigger pressed: drives OWNER_VIEW cleanly (NOT touching Fire button)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull("Fire + View must steer normal camera View when FPS_VIEW is deleted", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        val normalViewDown = sink.commands.last { it.startsWith("D ${PointerSlotAllocator.SLOT_VIEW} ") }
        val vx = normalViewDown.split(' ')[2].toFloat()
        val vy = normalViewDown.split(' ')[3].toFloat()
        assertTrue("Normal View touch must NOT land on top of Fire button", kotlin.math.abs(vx - 0.85f * 2400f) > 50f || kotlin.math.abs(vy - 0.70f * 1080f) > 50f)

        // 2) Press Fire Trigger (Mouse-L): holds Fire at (0.85, 0.70) and drags with mouse without lifting
        nowMs = 140L
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        val fireDown = sink.commands.last { it.startsWith("D ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertEquals(0.85f * 2400f, fireDown.split(' ')[2].toFloat(), 1.5f)
        assertEquals(0.70f * 1080f, fireDown.split(' ')[3].toFloat(), 1.5f)
        val fireDrag = sink.commands.last { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertTrue("Fire drag must move right from fire anchor", fireDrag.split(' ')[2].toFloat() > 0.85f * 2400f)

        // 3) Release Fire Trigger (Mouse-L UP): returns immediately to simple View behavior
        nowMs = 160L
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertNotNull("Simple View must resume automatically after Fire trigger release", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull("WASD must stay uninterrupted throughout", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
    }

    @Test
    fun fireViewWithManualViewInputBindingSupportsSeparateLookAndFire() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        // Standalone Fire + View where View Input = Mouse-R and Fire Trigger = Mouse-L
        val dualManualNode = KeyNode(
            id = 6L,
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire + View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
            hotkeyLabel = "Mouse-L",
            xRatio = 0.85f,
            yRatio = 0.70f
        ).withControlConfig(
            com.example.data.model.FireViewConfig(
                viewInputCode = KeyLabelMapper.CODE_MOUSE_RIGHT,
                viewInputLabel = "Mouse-R",
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
                hotkeyLabel = "Mouse-L",
                xRatio = 0.85f,
                yRatio = 0.70f
            )
        )
        bridge.updateMapping(listOf(dualManualNode), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Mouse move alone without Mouse-R or Mouse-L must NOT move camera
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        // Hold View Input (Mouse-R) -> steers normal camera View
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT DOWN")
        nowMs = 140L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Press Fire Trigger (Mouse-L) while holding Mouse-R -> switches to Fire + Drag
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        nowMs = 160L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        // Release Fire Trigger while STILL holding Mouse-R -> smoothly resumes OWNER_VIEW
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        nowMs = 180L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Release Mouse-R -> stops camera cleanly
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // Holding Fire Trigger ALONE (without Mouse-R) still holds Fire and drags camera
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        nowMs = 200L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
    }

    @Test
    fun cooldown06ModeFiresOncePer600MsOnRapidMouseScrollUp() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 1000L
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { nowMs }

        val sprintNode = KeyNode(
            id = 77L,
            componentType = ComponentType.TOUCH,
            label = "Sprint",
            hotkeyCode = KeyLabelMapper.CODE_SCROLL_UP,
            hotkeyLabel = "Scroll-Up",
            touchType = com.example.data.model.TouchBehaviorType.COOLDOWN_06,
            xRatio = 0.80f,
            yRatio = 0.30f
        ).withControlConfig(
            com.example.data.model.TapConfig(
                hotkeyCode = KeyLabelMapper.CODE_SCROLL_UP,
                hotkeyLabel = "Scroll-Up",
                xRatio = 0.80f,
                yRatio = 0.30f,
                tapBehavior = com.example.data.model.TouchBehaviorType.COOLDOWN_06
            )
        )
        bridge.updateMapping(listOf(sprintNode), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)

        // First scroll-up tick at t=1000ms -> MUST trigger tap #1
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL 00000001")
        testDispatcher.scheduler.advanceTimeBy(30L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, sink.commands.count { it.startsWith("D ") })

        // Multiple extra scroll ticks inside 600ms window (1040ms, 1200ms, 1599ms) -> MUST all be ignored!
        nowMs = 1040L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL 00000001")
        nowMs = 1200L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL_HI_RES 00000078")
        nowMs = 1599L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL 00000001")
        testDispatcher.scheduler.advanceTimeBy(30L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Rapid extra scroll ticks within 0.6s must not double-toggle Sprint", 1, sink.commands.count { it.startsWith("D ") })

        // Next scroll-up tick at t=1600ms (exactly 600ms after first trigger) -> MUST trigger tap #2
        nowMs = 1600L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL 00000001")
        testDispatcher.scheduler.advanceTimeBy(30L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Scroll tick at >=600ms must trigger Sprint again", 2, sink.commands.count { it.startsWith("D ") })
    }

    @Test
    fun editOverlayKeepsCursorActiveRoutesClicksAndCapturesTriggerWithoutMouseMoveDrift() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { 100L }

        val gameFire = KeyNode(
            id = 88L,
            componentType = ComponentType.TOUCH,
            label = "Skill",
            hotkeyCode = KeyEvent.KEYCODE_F,
            hotkeyLabel = "F",
            xRatio = 0.85f,
            yRatio = 0.72f
        )
        bridge.updateMapping(listOf(gameFire), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        assertFalse(bridge.customCursorEngine.snapshot().shouldShowCustomCursor)

        // Enter Edit Mapping overlay -> custom cursor appears & mode shifts out of VIEW_LOCKED
        bridge.setEditOverlayActive(true)
        assertTrue(bridge.customCursorEngine.snapshot().shouldShowCustomCursor)
        assertEquals(MouseControlMode.CURSOR_VISIBLE, bridge.mouseModeMachine.mode)

        // Game hotkeys must NOT inject taps into node_88 while Edit Mapping overlay is open
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNull("Game hotkey F must not fire behind Edit Mapping overlay", dispatcher.slotAllocator.get("node_88"))

        // Left-click at cursor routes through OWNER_CURSOR_CLICK (simulating press-and-hold on canvas)
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_CURSOR_CLICK))

        // Long-press adds empty button and opens next-input capture with allowMouseMove = false
        var capturedCode = 0
        var capturedLabel = ""
        bridge.setNextInputCaptureListener({ code, label ->
            capturedCode = code
            capturedLabel = label
        }, allowMouseMove = false)
        testDispatcher.scheduler.runCurrent()
        assertNull("Starting capture must release OWNER_CURSOR_CLICK so pointer isn't stuck", dispatcher.slotAllocator.get(InputDispatcher.OWNER_CURSOR_CLICK))

        // Releasing Mouse-L UP from the press-and-hold must NOT accidentally bind Mouse-L, and small mouse movement must steer cursor without binding Mouse-Move!
        val beforeX = bridge.customCursorEngine.snapshot().xPx
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        assertEquals(0, capturedCode)
        assertTrue("Mouse drift during trigger capture must still move the native cursor", bridge.customCursorEngine.snapshot().xPx > beforeX)

        // User scrolls up -> immediately saved as the button's trigger!
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL 00000001")
        assertEquals(KeyLabelMapper.CODE_SCROLL_UP, capturedCode)
        assertEquals("Scroll-U", capturedLabel)

        bridge.setEditOverlayActive(false)
    }

    @Test
    fun swipeTriggerScalesDistanceBySensitivityAndDurationBySpeedWithoutStoppingWasd() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { 100L }

        val wasd = KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f)
        val swipeNode = KeyNode(
            id = 90L,
            componentType = ComponentType.SWIPE,
            label = "Swipe",
            hotkeyCode = KeyLabelMapper.CODE_SCROLL_UP,
            hotkeyLabel = "Scroll-U",
            xRatio = 0.40f,
            yRatio = 0.50f,
            endXRatio = 0.60f,
            endYRatio = 0.50f,
            swipeDurationMs = 200,
            swipeSpeed = 2.0f,
            swipeSensitivity = 1.5f
        ).withControlConfig(
            com.example.data.model.SwipeConfig(
                hotkeyCode = KeyLabelMapper.CODE_SCROLL_UP,
                hotkeyLabel = "Scroll-U",
                startXRatio = 0.40f,
                startYRatio = 0.50f,
                endXRatio = 0.60f,
                endYRatio = 0.50f,
                durationMs = 200,
                speedMultiplier = 2.0f,
                sensitivity = 1.5f
            )
        )
        bridge.updateMapping(listOf(wasd, swipeNode), 2000, 1000, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)

        // Hold W on WASD while triggering swipe via Scroll-Up
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_WHEEL 00000001")
        testDispatcher.scheduler.runCurrent()

        val swipeSlot = dispatcher.slotAllocator.get("${InputDispatcher.OWNER_SWIPE_PREFIX}node_90")
        assertNotNull("Swipe must start on its own slot without interfering with WASD", swipeSlot)
        assertNotNull("WASD must remain active during swipe", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        // duration = 200ms / 2.0x = 100ms total; advance 120ms to complete swipe cleanly
        testDispatcher.scheduler.advanceTimeBy(120L)
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get("${InputDispatcher.OWNER_SWIPE_PREFIX}node_90"))

        // Start = 0.40 * 2000 = 800. Base delta = 0.20 -> scaled by 1.5x = 0.30 -> end = 0.70 * 2000 = 1400!
        val swipeUp = sink.commands.last { it.startsWith("U ${swipeSlot!!.slot} ") }
        val upX = swipeUp.split(' ')[2].toFloat()
        assertEquals(1400f, upX, 3f)
        val swipeMoves = sink.commands.count { it.startsWith("M ${swipeSlot!!.slot} ") }
        assertTrue("Swipe must emit smooth intermediate moves (got $swipeMoves)", swipeMoves >= 4)
        assertNotNull("WASD must remain held after swipe finishes", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
    }

    @Test
    fun macroExecutesMultipleClicksAndSwipesWithCustomDelaysAndSafeRetrigger() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { 100L }

        val steps = listOf(
            com.example.data.model.MacroStep(
                type = "TAP",
                xRatio = 0.25f,
                yRatio = 0.50f,
                durationMs = 40,
                delayAfterMs = 150
            ),
            com.example.data.model.MacroStep(
                type = "SWIPE",
                xRatio = 0.50f,
                yRatio = 0.50f,
                endXRatio = 0.80f,
                endYRatio = 0.50f,
                durationMs = 100,
                delayAfterMs = 80
            ),
            com.example.data.model.MacroStep(
                type = "TAP",
                xRatio = 0.90f,
                yRatio = 0.75f,
                durationMs = 30,
                delayAfterMs = 0
            )
        )
        val macroNode = KeyNode(
            id = 91L,
            componentType = ComponentType.MACRO,
            label = "Combo",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_SIDE_1,
            hotkeyLabel = "Mouse-4",
            xRatio = 0.50f,
            yRatio = 0.50f,
            macroStepsJson = com.example.data.model.MacroStepCodec.encode(steps)
        ).withControlConfig(
            com.example.data.model.MacroConfig(
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_SIDE_1,
                hotkeyLabel = "Mouse-4",
                xRatio = 0.50f,
                yRatio = 0.50f,
                stepsJson = com.example.data.model.MacroStepCodec.encode(steps)
            )
        )
        bridge.updateMapping(listOf(macroNode), 1000, 1000, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)

        // Trigger macro with Mouse-4
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_SIDE DOWN")
        testDispatcher.scheduler.runCurrent()

        // t=0..40ms: Step 1 TAP is down at (250, 500)
        assertNotNull("Step 1 click must press down immediately", dispatcher.slotAllocator.get("${InputDispatcher.OWNER_MACRO_PREFIX}node_91"))
        val down1 = sink.commands.last { it.startsWith("D ") }
        assertEquals(250f, down1.split(' ')[2].toFloat(), 1f)

        // Advance to t=50ms: Step 1 lifted, now sitting inside 150ms custom delay BEFORE Step 2 swipe
        testDispatcher.scheduler.advanceTimeBy(50L)
        testDispatcher.scheduler.runCurrent()
        assertNull("Step 1 must lift before custom delay completes", dispatcher.slotAllocator.get("${InputDispatcher.OWNER_MACRO_PREFIX}node_91"))
        val downsBeforeSwipe = sink.commands.count { it.startsWith("D ") }
        assertEquals(1, downsBeforeSwipe)

        // Advance another 100ms (total 150ms -> still 40ms short of 40+150=190ms): Step 2 must NOT start early
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Custom delay between Click and Swipe must be respected", 1, sink.commands.count { it.startsWith("D ") })

        // Advance 50ms (total 200ms -> past 190ms): Step 2 SWIPE starts at (500, 500)
        testDispatcher.scheduler.advanceTimeBy(50L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Step 2 swipe must start after custom delay", 2, sink.commands.count { it.startsWith("D ") })
        assertNotNull(dispatcher.slotAllocator.get("${InputDispatcher.OWNER_MACRO_PREFIX}node_91"))

        // Finish swipe + 80ms delay + final click (100 + 80 + 30 + buffer = 240ms)
        testDispatcher.scheduler.advanceTimeBy(240L)
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get("${InputDispatcher.OWNER_MACRO_PREFIX}node_91"))
        val totalDowns = sink.commands.count { it.startsWith("D ") }
        assertEquals("All 3 macro actions (Click -> Swipe -> Click) must execute", 3, totalDowns)
        val lastDown = sink.commands.last { it.startsWith("D ") }
        assertEquals(900f, lastDown.split(' ')[2].toFloat(), 1f)

        // Release Mouse-4, then verify rapid double-retrigger does NOT orphan or cancel the second run's pointer
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_SIDE UP")
        sink.commands.clear()
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_SIDE DOWN")
        testDispatcher.scheduler.advanceTimeBy(10L)
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_SIDE UP")
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_SIDE DOWN")
        testDispatcher.scheduler.advanceTimeBy(15L)
        testDispatcher.scheduler.runCurrent()
        assertNotNull("Retriggered macro pointer must stay active and not be killed by first run's cancellation", dispatcher.slotAllocator.get("${InputDispatcher.OWNER_MACRO_PREFIX}node_91"))
    }

    @Test
    fun mouseGrabRetryCapStopsAfterThreeFailuresAndResetsOnDeviceConnect() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { 100L }

        assertEquals(3, bridge.remainingMouseGrabRetries())
        repeat(3) {
            bridge.updateMouseGrab(true)
        }
        assertEquals(0, bridge.remainingMouseGrabRetries())
        assertFalse(bridge.isMouseGrabLost)

        // Plugging in a mouse resets the retry counter.
        bridge.onDeviceConnected(
            com.example.data.model.InputDeviceInfo(
                id = 9,
                descriptor = "usb-mouse-1",
                name = "Gaming Mouse",
                vendorId = 1,
                productId = 2,
                isExternal = true,
                isKeyboard = false,
                isMouse = true,
                hasRelativeMotion = true,
                isVirtual = false,
                evdevPath = "/dev/input/event4"
            )
        )
        assertEquals(3, bridge.remainingMouseGrabRetries())
    }

    @Test
    fun keyboardGrabRetryAndAutoFallbackBehavior() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val context: Context = ApplicationProvider.getApplicationContext()
        val pm = PrivilegeManager(context)
        val sink = BridgeFakeSink()
        val dispatcher = InputDispatcher(privilegeManager = pm, customSink = sink, scope = testScope)
        dispatcher.startServer()

        var autoKeyboardPath: String? = "/dev/input/event3"
        val bridge = GameInputBridge(
            privilegeManager = pm,
            dispatcher = dispatcher,
            onMouseModeChanged = {},
            scope = testScope,
            commandScope = testScope,
            clockMs = { 100L },
            autoMousePathProvider = { "/dev/input/event4" },
            autoKeyboardPathProvider = { autoKeyboardPath }
        )

        bridge.updateMapping(
            listOf(KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f)),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)

        // Hold W before grab update: switching/retrying same auto keyboard path must preserve held W!
        bridge.processEvdevLine("/dev/input/event3: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue(bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))

        assertEquals(3, bridge.remainingKeyboardGrabRetries())
        repeat(3) {
            bridge.updateKeyboardGrab(true)
        }
        assertEquals(0, bridge.remainingKeyboardGrabRetries())
        assertFalse(bridge.isKeyboardGrabLost)
        assertTrue("Held W must remain intact during same-keyboard grab retries", bridge.keyboardState.isHeld(KeyEvent.KEYCODE_W))

        // Combo dongle fallback: if keyboard and mouse resolve to the same evdev path, skip keyboard grab cleanly without crashing.
        autoKeyboardPath = "/dev/input/event4"
        bridge.onDeviceConnected(
            com.example.data.model.InputDeviceInfo(
                id = 10,
                descriptor = "usb-kbd-1",
                name = "Mechanical Keyboard",
                vendorId = 1,
                productId = 3,
                isExternal = true,
                isKeyboard = true,
                isMouse = false,
                hasRelativeMotion = false,
                isVirtual = false,
                evdevPath = "/dev/input/event4"
            )
        )
        assertEquals(3, bridge.remainingKeyboardGrabRetries())
        bridge.updateKeyboardGrab(true)
        assertEquals(2, bridge.remainingKeyboardGrabRetries())
    }

    @Test
    fun freeLookHoldsEyeTouchDragsWithoutDroppingAndArbitratesSeamlesslyWithViewAndFireView() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val wasd = KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f)
        val view = KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.72f, yRatio = 0.46f)
            .withControlConfig(FpsViewConfig(sensitivityX = 100, sensitivityY = 100, smoothAimCurve = false))
        val fireView = KeyNode(
            id = 3L,
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire+View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
            hotkeyLabel = "Mouse-L",
            xRatio = 0.16f,
            yRatio = 0.44f
        ).withControlConfig(
            com.example.data.model.FireViewConfig(
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
                hotkeyLabel = "Mouse-L",
                xRatio = 0.16f,
                yRatio = 0.44f,
                keepFiringAtEdge = true
            )
        )
        val eye = KeyNode(
            id = 4L,
            componentType = ComponentType.FREE_LOOK,
            label = "Eye",
            hotkeyCode = KeyEvent.KEYCODE_ALT_LEFT,
            hotkeyLabel = "L-Alt",
            xRatio = 0.78f,
            yRatio = 0.28f
        ).withControlConfig(
            com.example.data.model.FreeLookConfig(
                hotkeyCode = KeyEvent.KEYCODE_ALT_LEFT,
                hotkeyLabel = "L-Alt",
                xRatio = 0.78f,
                yRatio = 0.28f,
                mode = com.example.data.model.FreeLookMode.HOLD,
                keepLookingAtEdge = true,
                smoothAimCurve = false
            )
        )

        bridge.updateMapping(listOf(wasd, view, fireView, eye), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // 1) Hold W on WASD (Slot 0) and steer normal FPS View (Slot 1).
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // 2) Press Free Look (L-Alt): MUST immediately lift OWNER_VIEW and press DOWN at Eye coordinates BEFORE any mouse move!
        sink.commands.clear()
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        val freeSlot = dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK)
        assertNotNull("Free Look must hold Slot 1 immediately on key down", freeSlot)
        assertNotNull("WASD on Slot 0 must remain active during Free Look", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        val eyeDown = sink.commands.last { it.startsWith("D ${PointerSlotAllocator.SLOT_VIEW} ") }
        val eyeDownX = eyeDown.split(' ')[2].toFloat()
        val eyeDownY = eyeDown.split(' ')[3].toFloat()
        assertEquals(0.78f * 2400f, eyeDownX, 2f)
        assertEquals(0.28f * 1080f, eyeDownY, 2f)
        val viewUpIdx = sink.commands.indexOfFirst { it.startsWith("U ${PointerSlotAllocator.SLOT_VIEW} ") }
        val eyeDownIdx = sink.commands.indexOfLast { it.startsWith("D ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertTrue("Previous camera owner must lift before Eye presses down", viewUpIdx in 0 until eyeDownIdx)

        // 3) Drag mouse while holding L-Alt -> emits M events on Slot 1 without leaving Eye!
        sink.commands.clear()
        nowMs = 140L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000028")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertTrue("Mouse move during Free Look must emit Slot 1 M drags", sink.commands.any { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") })
        assertFalse("Free Look drag must NOT emit U on Slot 1", sink.commands.any { it.startsWith("U ${PointerSlotAllocator.SLOT_VIEW} ") })

        // Stationary pause >1200ms while holding Free Look MUST keep Eye held down.
        nowMs = 1600L
        testDispatcher.scheduler.advanceTimeBy(1200L)
        testDispatcher.scheduler.runCurrent()
        assertNotNull("Free Look must never idle-lift while L-Alt is still held", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // Extreme horizontal flick while Free Look is active with keepLookingAtEdge=true must keep holding Slot 1!
        sink.commands.clear()
        nowMs = 1620L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 000007d0")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertFalse("Edge clamp with keepLookingAtEdge=true must NOT lift Free Look", sink.commands.any { it.startsWith("U ${PointerSlotAllocator.SLOT_VIEW} ") })
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // 4) Press Fire+View (Mouse-L) WHILE still holding Free Look (L-Alt) -> Fire+View preempts Slot 1!
        sink.commands.clear()
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))
        assertNotNull("Fire+View must strictly preempt Free Look on Slot 1", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        val fireDown = sink.commands.last { it.startsWith("D ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertEquals(0.16f * 2400f, fireDown.split(' ')[2].toFloat(), 2f)

        // Release Fire+View while L-Alt is STILL held -> MUST seamlessly hand Slot 1 back to Free Look!
        sink.commands.clear()
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertNotNull("Releasing Fire while L-Alt is still held must immediately resume Free Look", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // 5) Release Free Look (L-Alt) -> lifts Eye cleanly; next mouse move resumes right-side FPS View.
        sink.commands.clear()
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))
        assertTrue(sink.commands.any { it.startsWith("U ${PointerSlotAllocator.SLOT_VIEW} ") })

        nowMs = 1700L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("After releasing Free Look in VIEW_LOCKED, mouse resumes normal FPS View", dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))
        assertNotNull("WASD on Slot 0 must remain untouched throughout entire sequence", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        // 6) Reverse arbitration: hold Fire+View first, then press & hold Free Look (does NOT interrupt Fire!), then release Fire -> Free Look takes over!
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))

        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("Pressing Free Look while firing must NOT interrupt active Fire+View", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FIRE_VIEW))
        assertNotNull("Releasing Fire while Free Look is still held must engage staged Free Look", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W UP")
        testDispatcher.scheduler.runCurrent()
    }

    @Test
    fun freeLookIgnoredInCursorModesAndToggleWorksSafelyInViewMode() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        val wasd = KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f)
        val toggleEye = KeyNode(
            id = 5L,
            componentType = ComponentType.FREE_LOOK,
            label = "Eye",
            hotkeyCode = KeyEvent.KEYCODE_ALT_LEFT,
            hotkeyLabel = "L-Alt",
            xRatio = 0.80f,
            yRatio = 0.25f
        ).withControlConfig(
            com.example.data.model.FreeLookConfig(
                hotkeyCode = KeyEvent.KEYCODE_ALT_LEFT,
                hotkeyLabel = "L-Alt",
                xRatio = 0.80f,
                yRatio = 0.25f,
                mode = com.example.data.model.FreeLookMode.TOGGLE,
                smoothAimCurve = false
            )
        )

        bridge.updateMapping(listOf(wasd, toggleEye), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)

        // 1) In CURSOR_VISIBLE (inventory / map), pressing Free Look key MUST NOT drag from Eye or hide cursor!
        bridge.setMouseMode(MouseControlMode.CURSOR_VISIBLE)
        assertTrue(bridge.customCursorEngine.snapshot().shouldShowCustomCursor)
        val cursorStartX = bridge.customCursorEngine.snapshot().xPx

        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        nowMs = 116L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNull("Free Look MUST NOT trigger in CURSOR_VISIBLE mode", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))
        assertTrue("Cursor must keep moving normally in CURSOR_VISIBLE", bridge.customCursorEngine.snapshot().xPx > cursorStartX)
        assertTrue("Custom cursor must remain visible", bridge.customCursorEngine.snapshot().shouldShowCustomCursor)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        testDispatcher.scheduler.runCurrent()

        // In MOUSE_PICK mode too, Free Look MUST NOT trigger!
        bridge.setMouseMode(MouseControlMode.MOUSE_PICK)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull("Free Look MUST NOT trigger in MOUSE_PICK mode", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // 2) Switch to VIEW_LOCKED -> Free Look toggle works normally alongside WASD
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        assertFalse(bridge.customCursorEngine.snapshot().shouldShowCustomCursor)

        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("Free Look activates cleanly in VIEW_LOCKED", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // Releasing L-Alt in TOGGLE mode MUST keep Free Look active!
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("TOGGLE mode must keep Free Look latched after Key Up", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        nowMs = 150L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 0000001c")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertTrue(sink.commands.any { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") })

        // SYN_DROPPED on mouse device must re-anchor OWNER_FREE_LOOK without dropping WASD (Slot 0)
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_DROPPED 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull("WASD on Slot 0 must remain held across mouse SYN_DROPPED", dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull("Toggled Free Look must re-anchor cleanly on mouse SYN_DROPPED", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // Second press toggles Free Look OFF cleanly
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        testDispatcher.scheduler.runCurrent()
        assertNull("Second toggle press must release Free Look", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        // Re-toggle Free Look ON, then switch to CURSOR_VISIBLE -> Free Look releases & cursor restores!
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT UP")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))

        bridge.setMouseMode(MouseControlMode.CURSOR_VISIBLE)
        testDispatcher.scheduler.runCurrent()
        assertNull("Switching to CURSOR_VISIBLE must release active Free Look", dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))
        assertTrue("Custom cursor must restore cleanly after switching to CURSOR_VISIBLE", bridge.customCursorEngine.snapshot().shouldShowCustomCursor)

        // Foreground loss cleanly releases any active Free Look in VIEW_LOCKED too
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_LEFTALT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))
        bridge.setGameInForeground(false)
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_FREE_LOOK))
    }

    @Test
    fun processingRate1000HzDelivers1MsUpdatesWhile125HzCoalescesWithoutLosingDelta() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { nowMs }

        val viewNode = KeyNode(
            id = 2L,
            componentType = ComponentType.FPS_VIEW,
            label = "VIEW",
            xRatio = 0.72f,
            yRatio = 0.50f
        ).withControlConfig(
            FpsViewConfig(
                sensitivityX = 100,
                sensitivityY = 100,
                smoothAimCurve = false,
                counterAcceleration = 0f
            )
        )
        bridge.updateMapping(
            newNodes = listOf(viewNode),
            width = 2400,
            height = 1080,
            toggleKeyCode = KeyLabelMapper.CODE_MOUSE_MIDDLE,
            processingRateHz = 1000
        )
        assertEquals(1000, bridge.diagnostics.value.processingRateHz)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Establish SYN-delimited mouse stream and send 12 packets spaced 1 ms apart (1000 Hz hardware)
        sink.commands.clear()
        for (i in 0 until 12) {
            nowMs = 110L + i
            bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000006")
            bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
            testDispatcher.scheduler.runCurrent()
        }

        val movesAt1000Hz = sink.commands.count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertTrue(
            "At 1000 Hz processing rate, 1 ms packets must flush immediately (got $movesAt1000Hz)",
            movesAt1000Hz >= 10
        )
        val finalXAt1000 = sink.commands.last { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
            .split(' ')[2].toFloat()

        // Switch live to 125 Hz (~8 ms interval) and replay identical 12x 1 ms packets
        bridge.setProcessingRateHz(125)
        assertEquals(125, bridge.diagnostics.value.processingRateHz)
        // Reset pointer cleanly
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_DROPPED 00000000")
        testDispatcher.scheduler.runCurrent()
        sink.commands.clear()

        for (i in 0 until 12) {
            nowMs = 200L + i
            bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000006")
            bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
            testDispatcher.scheduler.runCurrent()
        }
        testDispatcher.scheduler.advanceTimeBy(20L)
        testDispatcher.scheduler.runCurrent()

        val movesAt125Hz = sink.commands.count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertTrue(
            "At 125 Hz, 1 ms packets must coalesce cleanly without saturating injector (got $movesAt125Hz)",
            movesAt125Hz in 2..4
        )
        val finalXAt125 = sink.commands.last { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
            .split(' ')[2].toFloat()
        assertEquals(
            "Coalescing must preserve cumulative aim displacement without dropping deltas",
            finalXAt1000,
            finalXAt125,
            2.0f
        )
    }

    @Test
    fun synReportFusesRelativeXAndYIntoSingleDiagonalMoveAndKeepsExactCounters() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { nowMs }

        val viewNode = KeyNode(
            id = 2L,
            componentType = ComponentType.FPS_VIEW,
            label = "VIEW",
            xRatio = 0.72f,
            yRatio = 0.50f
        ).withControlConfig(
            FpsViewConfig(
                sensitivityX = 100,
                sensitivityY = 100,
                smoothAimCurve = false,
                counterAcceleration = 0f
            )
        )
        bridge.updateMapping(
            newNodes = listOf(viewNode),
            width = 2400,
            height = 1080,
            toggleKeyCode = KeyLabelMapper.CODE_MOUSE_MIDDLE,
            processingRateHz = 1000
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Prime device as SYN-delimited
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000004")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()

        val baseX = sink.commands.last { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
            .split(' ')[2].toFloat()
        val baseY = sink.commands.last { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
            .split(' ')[3].toFloat()
        val sinkBeforeFused = sink.commands.size

        // Next hardware packet contains both REL_X and REL_Y separated until SYN_REPORT
        nowMs = 125L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000010")
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_Y 00000010")
        testDispatcher.scheduler.runCurrent()
        assertEquals(
            "REL_X alone must wait for SYN_REPORT before flushing when mouse is SYN-delimited",
            0,
            sink.commands.subList(sinkBeforeFused, sink.commands.size)
                .count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        )

        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        val fusedMoves = sink.commands.subList(sinkBeforeFused, sink.commands.size)
            .filter { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertEquals("SYN_REPORT must emit a single fused diagonal move", 1, fusedMoves.size)
        val parts = fusedMoves.first().split(' ')
        assertTrue("Fused move X must advance", parts[2].toFloat() > baseX)
        assertTrue("Fused move Y must advance", parts[3].toFloat() > baseY)

        // Send burst inside 66 ms telemetry window, then send one packet after 80 ms so counters flush completely
        for (i in 1..10) {
            nowMs = 125L + i
            bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000004")
            bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
            testDispatcher.scheduler.runCurrent()
        }
        nowMs = 380L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000004")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()

        val diag = bridge.diagnostics.value
        val expectedMoves = sink.commands.count { it.startsWith("M ${PointerSlotAllocator.SLOT_VIEW} ") }
        assertEquals(
            "Throttled diagnostics must preserve exact injectionsSent count across 1000 Hz bursts",
            expectedMoves,
            diag.injectionsSent
        )
        assertTrue("Observed mouse rate should be tracked when high-frequency SYN packets arrive", diag.observedMouseHz > 0)
    }

    @Test
    fun quickActionHotkeysTriggerResetPointersAndRestartBridgeCleanly() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 1500L
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { nowMs }

        var restartCount = 0
        bridge.setRestartBridgeHandler { restartCount++ }

        val nodes = listOf(
            KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
            KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.72f, yRatio = 0.50f),
            KeyNode(
                id = 3L,
                componentType = ComponentType.TOUCH,
                label = "Scope",
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_RIGHT,
                hotkeyLabel = "Mouse-R",
                xRatio = 0.88f,
                yRatio = 0.45f,
                touchType = com.example.data.model.TouchBehaviorType.HOLD
            )
        )
        bridge.updateMapping(
            newNodes = nodes,
            width = 2400,
            height = 1080,
            toggleKeyCode = KeyLabelMapper.CODE_MOUSE_MIDDLE,
            resetAllPointersHotkeyCode = KeyEvent.KEYCODE_F8,
            resetAllPointersHotkeyLabel = "F8",
            restartInputBridgeHotkeyCode = KeyEvent.KEYCODE_F9,
            restartInputBridgeHotkeyLabel = "F9"
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // Hold W, Mouse-R, and move camera so multiple pointers are active.
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT DOWN")
        nowMs = 1520L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000024")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertEquals(3, dispatcher.activeSlotCount())

        // Press F8 (Reset Aim / Release Pointers) while in VIEW_LOCKED -> all pointers & held keys clear immediately!
        sink.commands.clear()
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 UP")
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, dispatcher.activeSlotCount())
        assertEquals(0, bridge.keyboardState.heldCount())
        assertTrue(sink.commands.contains("R"))
        assertEquals(0, restartCount)

        // Switch to CURSOR_VISIBLE and verify F8 still releases held pointers (works in ALL modes, no mode toggle needed)
        bridge.setMouseMode(MouseControlMode.CURSOR_VISIBLE)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, dispatcher.activeSlotCount())
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 UP")
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, dispatcher.activeSlotCount())

        // Hold W again, press F9 (Restart Input Bridge) -> clears pointers & invokes restart handler once (debounced 1200ms)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, dispatcher.activeSlotCount())

        nowMs = 2000L
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 UP")
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, dispatcher.activeSlotCount())
        assertEquals(1, restartCount)

        // Immediate double-press within 1200ms is debounced; after 1200ms triggers cleanly again
        nowMs = 2300L
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 UP")
        assertEquals(1, restartCount)

        nowMs = 3500L
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 UP")
        assertEquals(2, restartCount)

        // Clearing hotkeys disables both triggers cleanly
        bridge.updateQuickActionHotkeys(0, "", 0, "")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 DOWN")
        nowMs = 5000L
        assertEquals(2, restartCount)
    }

    @Test
    fun fireViewVirtualFingerStreamsCoordinatesOnlyWhenEnabled() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        var nowMs = 100L
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { nowMs }

        val emitted = mutableListOf<com.example.engine.VirtualFingerState>()
        bridge.setFireViewFingerListener { emitted.add(it) }
        emitted.clear()

        fun buildFireNode(showDot: Boolean): KeyNode = KeyNode(
            id = 11L,
            componentType = ComponentType.FIRE_VIEW,
            label = "Fire + View",
            hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
            hotkeyLabel = "Mouse-L",
            xRatio = 0.84f,
            yRatio = 0.70f
        ).withControlConfig(
            com.example.data.model.FireViewConfig(
                hotkeyCode = KeyLabelMapper.CODE_MOUSE_LEFT,
                hotkeyLabel = "Mouse-L",
                xRatio = 0.84f,
                yRatio = 0.70f,
                smoothAimCurve = false,
                showVirtualFinger = showDot
            )
        )

        // 1) Disabled: neither moving mouse nor holding Fire+View & dragging emits visible finger events
        bridge.updateMapping(listOf(buildFireNode(false)), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        nowMs = 110L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        nowMs = 120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertTrue("No visible finger events should emit when showVirtualFinger=false", emitted.none { it.visible })

        // 2) Enabled: normal mouse movement (View) shows dot, idle lifts/hides it
        emitted.clear()
        bridge.updateMapping(listOf(buildFireNode(true)), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        nowMs = 130L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertTrue("Moving mouse in View mode must emit visible finger dot", emitted.isNotEmpty() && emitted.last().visible)
        val viewX1 = emitted.last().xPx
        nowMs = 140L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000020")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertTrue("Continuing mouse move in View mode must update finger X coordinate", emitted.last().visible && emitted.last().xPx > viewX1)

        // Idle timeout lifts View pointer and hides virtual finger dot
        testDispatcher.scheduler.advanceTimeBy(900L)
        testDispatcher.scheduler.runCurrent()
        assertFalse("Idle View release must hide virtual finger dot", emitted.last().visible)

        // 3) Enabled + Fire pressed: press emits Fire anchor, drag streams updated coordinates, release hides dot
        emitted.clear()
        nowMs = 1100L
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue("Pressing Fire+View must emit visible finger dot", emitted.isNotEmpty())
        assertTrue(emitted.last().visible)
        assertEquals(0.84f * 2400f, emitted.last().xPx, 1.5f)
        assertEquals(0.70f * 1080f, emitted.last().yPx, 1.5f)

        val anchorX = emitted.last().xPx
        nowMs = 1120L
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000024")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertTrue("Dragging Fire+View must move virtual finger X coordinate", emitted.last().visible && emitted.last().xPx > anchorX)

        // Turning option OFF mid-hold immediately hides dot
        bridge.updateMapping(listOf(buildFireNode(false)), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        assertFalse("Turning showVirtualFinger OFF must immediately emit visible=false", emitted.last().visible)

        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()

        // Re-enable, press, release -> release hides dot
        emitted.clear()
        bridge.updateMapping(listOf(buildFireNode(true)), 2400, 1080, KeyLabelMapper.CODE_MOUSE_MIDDLE)
        nowMs = 1180L
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue(emitted.last().visible)

        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_LEFT UP")
        testDispatcher.scheduler.runCurrent()
        assertFalse("Releasing Fire+View must hide virtual finger dot", emitted.last().visible)
    }

    @Test
    fun aribModeRestartsAfterThreeSecondsOfNoInputAndResetsOnAnyInput() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { 1000L + testDispatcher.scheduler.currentTime }

        var restartCount = 0
        bridge.setRestartBridgeHandler { restartCount++ }

        bridge.updateMapping(
            listOf(
                KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f),
                KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.72f, yRatio = 0.50f)
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)
        bridge.setAribModeEnabled(true)

        // 1) Keyboard input after 2s resets the 3s countdown -> total 4s without 3s gap triggers 0 restarts
        testDispatcher.scheduler.advanceTimeBy(2000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, restartCount)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        testDispatcher.scheduler.advanceTimeBy(2000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Keyboard input must reset ARIB 3s timer", 0, restartCount)

        // 2) Mouse button input resets the 3s countdown
        bridge.processEvdevLine("/dev/input/event2: EV_KEY BTN_RIGHT DOWN")
        testDispatcher.scheduler.advanceTimeBy(2000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Mouse button input must reset ARIB 3s timer", 0, restartCount)

        // 3) Mouse movement input resets the 3s countdown
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000010")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.advanceTimeBy(2000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Mouse movement must reset ARIB 3s timer", 0, restartCount)

        // 4) Wait another 1000ms (total 3000ms with no new input) -> ARIB triggers restart!
        testDispatcher.scheduler.advanceTimeBy(1100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("ARIB Mode must restart bridge after 3s with no input", 1, restartCount)

        // 5) Entering edit mode pauses ARIB timer cleanly
        bridge.setEditOverlayActive(true)
        testDispatcher.scheduler.advanceTimeBy(5000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("ARIB Mode must pause while editing overlay", 1, restartCount)
        bridge.setEditOverlayActive(false)

        // 6) Leaving foreground pauses ARIB timer
        bridge.setGameInForeground(false)
        testDispatcher.scheduler.advanceTimeBy(5000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("ARIB Mode must pause in background", 1, restartCount)

        // 7) Returning to foreground gives a fresh 3s grace period, then restarts after 3s idle
        bridge.setGameInForeground(true)
        testDispatcher.scheduler.advanceTimeBy(2000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, restartCount)
        testDispatcher.scheduler.advanceTimeBy(1100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(2, restartCount)

        // 8) Turning ARIB Mode OFF stops any future automatic restarts
        bridge.setAribModeEnabled(false)
        testDispatcher.scheduler.advanceTimeBy(6000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("Turning ARIB Mode OFF must stop auto-restarts", 2, restartCount)
    }

    @Test
    fun statusNotificationsEmitForPointerResetAndIgnoreSilentClears() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, _) = createBridge(sink, testScope) { 2000L + testDispatcher.scheduler.currentTime }

        val notices = mutableListOf<com.example.engine.BridgeStatusNotification>()
        bridge.setStatusNotificationListener { notices.add(it) }

        var restartTriggered = 0
        bridge.setRestartBridgeHandler { restartTriggered++ }

        bridge.updateMapping(
            newNodes = listOf(KeyNode(id = 1L, componentType = ComponentType.JOYSTICK, label = "WASD", xRatio = 0.16f, yRatio = 0.72f)),
            width = 2400,
            height = 1080,
            toggleKeyCode = KeyLabelMapper.CODE_MOUSE_MIDDLE,
            resetAllPointersHotkeyCode = KeyEvent.KEYCODE_F8,
            resetAllPointersHotkeyLabel = "F8",
            restartInputBridgeHotkeyCode = KeyEvent.KEYCODE_F9,
            restartInputBridgeHotkeyLabel = "F9"
        )
        bridge.setGameInForeground(true)

        // Internal/silent safeReleaseAllPointers & Edit Mode must NOT emit pointer-reset popup
        bridge.safeReleaseAllPointers()
        bridge.setEditOverlayActive(true)
        bridge.setEditOverlayActive(false)
        assertTrue("Silent resets must not emit status notifications", notices.isEmpty())

        // User quick-hotkey Reset Aim / Release Pointers MUST emit POINTERS_RESET notice
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F8 UP")
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, notices.size)
        assertEquals(com.example.engine.BridgeStatusNotificationKind.POINTERS_RESET, notices.first().kind)

        // Explicit user menu release (notifyUser = true) also emits POINTERS_RESET
        bridge.safeReleaseAllPointers(notifyUser = true)
        assertEquals(2, notices.size)
        assertEquals(com.example.engine.BridgeStatusNotificationKind.POINTERS_RESET, notices.last().kind)

        // Manual Restart hotkey (F9) performs silent pointer clear and invokes restart handler without false POINTERS_RESET notice
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_F9 UP")
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, restartTriggered)
        assertEquals("Restart hotkey must not trigger a duplicate pointer-reset notice", 2, notices.size)
    }

    @Test
    fun wasdCircularMacroDrivesClockwiseAndAnticlockwiseSequencesAndStopsCleanly() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val testScope = TestScope(testDispatcher)
        val sink = BridgeFakeSink()
        val (bridge, dispatcher) = createBridge(sink, testScope) { 5000L + testDispatcher.scheduler.currentTime }

        fun makeWasdNode(delayMs: Int) = KeyNode(
            id = 1L,
            componentType = ComponentType.JOYSTICK,
            label = "WASD",
            xRatio = 0.16f,
            yRatio = 0.72f
        ).withControlConfig(
            com.example.data.model.MovementConfig(circularMovementDelayMs = delayMs)
        )

        bridge.updateMapping(
            listOf(
                makeWasdNode(100),
                KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.74f, yRatio = 0.48f)
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        bridge.setGameInForeground(true)
        bridge.setMouseMode(MouseControlMode.VIEW_LOCKED)

        // 1) Hold W + S -> Clockwise macro starts at W (step 0)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_S DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue(bridge.keyboardState.isCircularMacroActive())
        assertEquals(com.example.engine.CircularMacroDirection.CLOCKWISE, bridge.keyboardState.circularMacroDirection())
        assertEquals(listOf(KeyEvent.KEYCODE_W), bridge.keyboardState.activeWasdSnapshot())

        // Step across 8 intervals of 100ms and record active WASD key combinations
        val observedCw = mutableListOf(bridge.keyboardState.activeWasdSnapshot())
        repeat(8) {
            testDispatcher.scheduler.advanceTimeBy(100L)
            testDispatcher.scheduler.runCurrent()
            observedCw.add(bridge.keyboardState.activeWasdSnapshot())
            assertTrue("Never >2 active WASD keys", bridge.keyboardState.activeWasdCount() <= 2)
        }
        assertEquals(
            listOf(
                listOf(KeyEvent.KEYCODE_W),
                listOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A),
                listOf(KeyEvent.KEYCODE_A),
                listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S),
                listOf(KeyEvent.KEYCODE_S),
                listOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D),
                listOf(KeyEvent.KEYCODE_D),
                listOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_W),
                listOf(KeyEvent.KEYCODE_W)
            ),
            observedCw
        )

        // 2) Dynamically change Circular Movement Delay to 50ms WITHOUT restarting service/bridge!
        bridge.updateMapping(
            listOf(
                makeWasdNode(50),
                KeyNode(id = 2L, componentType = ComponentType.FPS_VIEW, label = "VIEW", xRatio = 0.74f, yRatio = 0.48f)
            ),
            2400,
            1080,
            KeyLabelMapper.CODE_MOUSE_MIDDLE
        )
        assertTrue("Updating delay must preserve running macro", bridge.keyboardState.isCircularMacroActive())
        testDispatcher.scheduler.advanceTimeBy(50L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(listOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A), bridge.keyboardState.activeWasdSnapshot())

        // Advance to step 2 (A) and simultaneously steer camera look on Slot 1 -> zero slot conflict
        testDispatcher.scheduler.advanceTimeBy(50L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(listOf(KeyEvent.KEYCODE_A), bridge.keyboardState.activeWasdSnapshot())
        bridge.processEvdevLine("/dev/input/event2: EV_REL REL_X 00000018")
        bridge.processEvdevLine("/dev/input/event2: EV_SYN SYN_REPORT 00000000")
        testDispatcher.scheduler.runCurrent()
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_VIEW))

        // 3) Release S while holding W -> macro stops immediately and resumes forward W
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_S UP")
        testDispatcher.scheduler.runCurrent()
        assertFalse(bridge.keyboardState.isCircularMacroActive())
        assertEquals(listOf(KeyEvent.KEYCODE_W), bridge.keyboardState.activeWasdSnapshot())
        assertNotNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))

        // Wait 500ms more -> step does not advance because macro stopped
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(listOf(KeyEvent.KEYCODE_W), bridge.keyboardState.activeWasdSnapshot())

        // Release W -> joystick slot stops cleanly
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W UP")
        testDispatcher.scheduler.runCurrent()
        assertNull(dispatcher.slotAllocator.get(InputDispatcher.OWNER_JOYSTICK))
        assertEquals(0, bridge.keyboardState.activeWasdCount())

        // 4) Hold A + D -> Anticlockwise cycle (W -> WD -> D -> DS -> S -> SA -> A -> AW -> W)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_A DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_D DOWN")
        testDispatcher.scheduler.runCurrent()
        assertEquals(com.example.engine.CircularMacroDirection.ANTICLOCKWISE, bridge.keyboardState.circularMacroDirection())
        val observedCcw = mutableListOf(bridge.keyboardState.activeWasdSnapshot())
        repeat(8) {
            testDispatcher.scheduler.advanceTimeBy(50L)
            testDispatcher.scheduler.runCurrent()
            observedCcw.add(bridge.keyboardState.activeWasdSnapshot())
            assertTrue(bridge.keyboardState.activeWasdCount() <= 2)
        }
        assertEquals(
            listOf(
                listOf(KeyEvent.KEYCODE_W),
                listOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_D),
                listOf(KeyEvent.KEYCODE_D),
                listOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_S),
                listOf(KeyEvent.KEYCODE_S),
                listOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_A),
                listOf(KeyEvent.KEYCODE_A),
                listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_W),
                listOf(KeyEvent.KEYCODE_W)
            ),
            observedCcw
        )

        // 5) Focus loss (setGameInForeground(false)) immediately cancels macro and releases all fingers/keys
        bridge.setGameInForeground(false)
        testDispatcher.scheduler.advanceTimeBy(500L)
        testDispatcher.scheduler.runCurrent()
        assertFalse(bridge.keyboardState.isCircularMacroActive())
        assertEquals(0, bridge.keyboardState.activeWasdCount())
        assertEquals(0, bridge.keyboardState.heldCount())
        assertEquals(0, dispatcher.activeSlotCount())

        // 6) Edit overlay activation & stopCapture also stop macro with zero stuck keys
        bridge.setGameInForeground(true)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_W DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_S DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue(bridge.keyboardState.isCircularMacroActive())

        bridge.setEditOverlayActive(true)
        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        assertFalse(bridge.keyboardState.isCircularMacroActive())
        assertEquals(0, bridge.keyboardState.activeWasdCount())
        assertEquals(0, dispatcher.activeSlotCount())

        bridge.setEditOverlayActive(false)
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_A DOWN")
        bridge.processEvdevLine("/dev/input/event1: EV_KEY KEY_D DOWN")
        testDispatcher.scheduler.runCurrent()
        assertTrue(bridge.keyboardState.isCircularMacroActive())
        bridge.stopCapture()
        testDispatcher.scheduler.advanceTimeBy(300L)
        testDispatcher.scheduler.runCurrent()
        assertFalse(bridge.keyboardState.isCircularMacroActive())
        assertEquals(0, bridge.keyboardState.activeWasdCount())
        assertEquals(0, dispatcher.activeSlotCount())
    }
}
