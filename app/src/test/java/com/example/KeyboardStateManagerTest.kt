package com.example

import android.view.KeyEvent
import com.example.engine.KeyboardStateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeyboardStateManagerTest {

    @Test
    fun continuousWHoldIgnoresRepeatsAndRemainsUninterrupted() {
        val manager = KeyboardStateManager()

        val initial = manager.onKeyDown(KeyEvent.KEYCODE_W, "kb1")
        assertTrue(initial.accepted)
        assertTrue(initial.joystickVector.active)
        assertEquals(0f, initial.joystickVector.unitX, 0.001f)
        assertEquals(-1f, initial.joystickVector.unitY, 0.001f)

        // Simulate 30 seconds of OS/evdev repeat events (e.g., 30 Hz = 900 repeats)
        repeat(900) {
            val rep = manager.onKeyDown(KeyEvent.KEYCODE_W, "kb1")
            assertFalse("Repeat keyDown should be deduplicated", rep.accepted)
            assertTrue(rep.joystickVector.active)
            assertEquals(0f, rep.joystickVector.unitX, 0.001f)
            assertEquals(-1f, rep.joystickVector.unitY, 0.001f)
        }

        assertEquals(1, manager.heldCount())
        val release = manager.onKeyUp(KeyEvent.KEYCODE_W, "kb1")
        assertTrue(release.accepted)
        assertFalse(release.joystickVector.active)
        assertEquals(0, manager.heldCount())
    }

    @Test
    fun diagonalVectorsAreNormalized() {
        val manager = KeyboardStateManager()
        val expected = 1f / sqrt(2f)

        manager.onKeyDown(KeyEvent.KEYCODE_W)
        val wa = manager.onKeyDown(KeyEvent.KEYCODE_A).joystickVector
        assertTrue(wa.active)
        assertEquals(-expected, wa.unitX, 0.001f)
        assertEquals(-expected, wa.unitY, 0.001f)

        manager.onKeyUp(KeyEvent.KEYCODE_A)
        val wd = manager.onKeyDown(KeyEvent.KEYCODE_D).joystickVector
        assertEquals(expected, wd.unitX, 0.001f)
        assertEquals(-expected, wd.unitY, 0.001f)

        manager.onKeyUp(KeyEvent.KEYCODE_W)
        val sd = manager.onKeyDown(KeyEvent.KEYCODE_S).joystickVector
        assertEquals(expected, sd.unitX, 0.001f)
        assertEquals(expected, sd.unitY, 0.001f)

        manager.onKeyUp(KeyEvent.KEYCODE_D)
        val sa = manager.onKeyDown(KeyEvent.KEYCODE_A).joystickVector
        assertEquals(-expected, sa.unitX, 0.001f)
        assertEquals(expected, sa.unitY, 0.001f)
    }

    @Test
    fun oppositeKeysActivateCircularMacroAndPartialReleaseResumesNormalMovement() {
        val manager = KeyboardStateManager()

        // W down -> normal forward
        val wDown = manager.onKeyDown(KeyEvent.KEYCODE_W)
        assertFalse(wDown.macroActive)
        assertEquals(listOf(KeyEvent.KEYCODE_W), manager.activeWasdSnapshot())

        // W + S held -> activates CLOCKWISE circular macro starting at W
        val wsDown = manager.onKeyDown(KeyEvent.KEYCODE_S)
        assertTrue(wsDown.macroActive)
        assertEquals(com.example.engine.CircularMacroDirection.CLOCKWISE, wsDown.macroDirection)
        assertEquals(listOf(KeyEvent.KEYCODE_W), manager.activeWasdSnapshot())
        assertTrue("Max 2 active WASD keys invariant", manager.activeWasdCount() <= 2)

        // Advance macro to step 2 ([A]), then press A physically too
        manager.advanceCircularMacroStep() // WA
        manager.advanceCircularMacroStep() // A
        assertEquals(listOf(KeyEvent.KEYCODE_A), manager.activeWasdSnapshot())

        val extraA = manager.onKeyDown(KeyEvent.KEYCODE_A)
        assertTrue("W+S still held -> macro stays active", extraA.macroActive)
        assertTrue("Never allow > 2 active WASD keys", manager.activeWasdCount() <= 2)

        // Releasing S stops circular macro and restores physically held W + A diagonal
        val afterS = manager.onKeyUp(KeyEvent.KEYCODE_S)
        assertFalse(afterS.macroActive)
        assertEquals(com.example.engine.CircularMacroDirection.NONE, afterS.macroDirection)
        val expectedDiag = 1f / sqrt(2f)
        assertTrue(afterS.joystickVector.active)
        assertEquals(-expectedDiag, afterS.joystickVector.unitX, 0.001f)
        assertEquals(-expectedDiag, afterS.joystickVector.unitY, 0.001f)

        // Releasing A leaves only physical W moving straight forward
        val afterA = manager.onKeyUp(KeyEvent.KEYCODE_A)
        assertTrue(afterA.joystickVector.active)
        assertEquals(0f, afterA.joystickVector.unitX, 0.001f)
        assertEquals(-1f, afterA.joystickVector.unitY, 0.001f)

        // Releasing W stops joystick cleanly
        val afterW = manager.onKeyUp(KeyEvent.KEYCODE_W)
        assertFalse(afterW.joystickVector.active)
        assertEquals(0, manager.activeWasdCount())
    }

    @Test
    fun wPlusSGeneratesClockwiseCircularSequenceWithSmoothTransitions() {
        val manager = KeyboardStateManager()
        val events = mutableListOf<com.example.engine.WasdKeyEvent>()
        val activeAtEveryEvent = mutableListOf<Int>()
        manager.setWasdEventListener { evt ->
            events.add(evt)
            activeAtEveryEvent.add(manager.activeWasdCount())
        }

        // Hold W then S
        manager.onKeyDown(KeyEvent.KEYCODE_W)
        val start = manager.onKeyDown(KeyEvent.KEYCODE_S)
        assertEquals(com.example.engine.CircularMacroDirection.CLOCKWISE, start.macroDirection)
        assertEquals(listOf(KeyEvent.KEYCODE_W), manager.activeWasdSnapshot())

        events.clear()
        // Expected Clockwise cycle after step 0 (W):
        // WA -> A -> AS -> S -> SD -> D -> DW -> W
        val expectedSteps = listOf(
            listOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_A),
            listOf(KeyEvent.KEYCODE_A),
            listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S),
            listOf(KeyEvent.KEYCODE_S),
            listOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D),
            listOf(KeyEvent.KEYCODE_D),
            listOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_W),
            listOf(KeyEvent.KEYCODE_W)
        )

        val observedSteps = expectedSteps.map {
            manager.advanceCircularMacroStep()
            manager.activeWasdSnapshot()
        }
        assertEquals(expectedSteps, observedSteps)

        // Verify smooth single-key transitions (zero release-all between steps):
        // W->WA: only A down; WA->A: only W up; ... total 16 single-key transitions for 8 steps
        assertEquals(
            listOf(
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_A, isDown = true, isMacro = true),  // W -> WA
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_W, isDown = false, isMacro = true), // WA -> A
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_S, isDown = true, isMacro = true),  // A -> AS
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_A, isDown = false, isMacro = true), // AS -> S
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_D, isDown = true, isMacro = true),  // S -> SD
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_S, isDown = false, isMacro = true), // SD -> D
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_W, isDown = true, isMacro = true),  // D -> DW
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_D, isDown = false, isMacro = true)  // DW -> W
            ),
            events
        )
        assertTrue("Active WASD key count must never exceed 2", activeAtEveryEvent.all { it <= 2 })
    }

    @Test
    fun aPlusDGeneratesAnticlockwiseCircularSequenceWithSmoothTransitions() {
        val manager = KeyboardStateManager()
        val events = mutableListOf<com.example.engine.WasdKeyEvent>()
        val activeAtEveryEvent = mutableListOf<Int>()
        manager.setWasdEventListener { evt ->
            events.add(evt)
            activeAtEveryEvent.add(manager.activeWasdCount())
        }

        manager.onKeyDown(KeyEvent.KEYCODE_A)
        val start = manager.onKeyDown(KeyEvent.KEYCODE_D)
        assertEquals(com.example.engine.CircularMacroDirection.ANTICLOCKWISE, start.macroDirection)
        assertEquals(listOf(KeyEvent.KEYCODE_W), manager.activeWasdSnapshot())

        events.clear()
        // Expected Anticlockwise cycle after step 0 (W):
        // WD -> D -> DS -> S -> SA -> A -> AW -> W
        val expectedSteps = listOf(
            listOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_D),
            listOf(KeyEvent.KEYCODE_D),
            listOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_S),
            listOf(KeyEvent.KEYCODE_S),
            listOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_A),
            listOf(KeyEvent.KEYCODE_A),
            listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_W),
            listOf(KeyEvent.KEYCODE_W)
        )
        val observedSteps = expectedSteps.map {
            manager.advanceCircularMacroStep()
            manager.activeWasdSnapshot()
        }
        assertEquals(expectedSteps, observedSteps)
        assertEquals(
            listOf(
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_D, isDown = true, isMacro = true),  // W -> WD
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_W, isDown = false, isMacro = true), // WD -> D
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_S, isDown = true, isMacro = true),  // D -> DS
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_D, isDown = false, isMacro = true), // DS -> S
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_A, isDown = true, isMacro = true),  // S -> SA
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_S, isDown = false, isMacro = true), // SA -> A
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_W, isDown = true, isMacro = true),  // A -> AW
                com.example.engine.WasdKeyEvent(KeyEvent.KEYCODE_A, isDown = false, isMacro = true)  // AW -> W
            ),
            events
        )
        assertTrue("Active WASD key count must never exceed 2", activeAtEveryEvent.all { it <= 2 })
    }

    @Test
    fun maxTwoActiveWasdKeysAndOldestEvictionOrderingEnforcedEverywhere() {
        val manager = KeyboardStateManager()
        val events = mutableListOf<com.example.engine.WasdKeyEvent>()
        val maxCounts = mutableListOf<Int>()
        manager.setWasdEventListener { evt ->
            events.add(evt)
            maxCounts.add(manager.activeWasdCount())
        }

        // Hold S, then D -> active is [S, D]
        manager.onKeyDown(KeyEvent.KEYCODE_S)
        manager.onKeyDown(KeyEvent.KEYCODE_D)
        assertEquals(listOf(KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D), manager.activeWasdSnapshot())

        // Pressing W (now S + D + W physically held -> W+S clockwise macro at [W])
        // Must release S and D FIRST before pressing W so active count NEVER hits 3!
        events.clear()
        manager.onKeyDown(KeyEvent.KEYCODE_W)
        assertEquals(listOf(KeyEvent.KEYCODE_W), manager.activeWasdSnapshot())
        assertTrue(events.indexOfFirst { !it.isDown && it.keyCode == KeyEvent.KEYCODE_S } < events.indexOfFirst { it.isDown && it.keyCode == KeyEvent.KEYCODE_W })
        assertTrue(events.indexOfFirst { !it.isDown && it.keyCode == KeyEvent.KEYCODE_D } < events.indexOfFirst { it.isDown && it.keyCode == KeyEvent.KEYCODE_W })
        assertTrue("Active WASD count must NEVER exceed 2 at any event", maxCounts.all { it <= 2 })

        // Releasing S stops macro, keeps shared W held uninterrupted, and restores D -> {W, D}
        manager.onKeyUp(KeyEvent.KEYCODE_S)
        assertFalse(manager.isCircularMacroActive())
        assertEquals(2, manager.activeWasdCount())
        assertEquals(setOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_D), manager.activeWasdSnapshot().toSet())
        manager.onKeyUp(KeyEvent.KEYCODE_W)
        manager.onKeyUp(KeyEvent.KEYCODE_D)
        assertEquals(0, manager.activeWasdCount())
        assertEquals(0, manager.heldCount())
    }

    @Test
    fun rapidPressesDisconnectAndSynDroppedLeaveZeroStuckWasdKeys() {
        val manager = KeyboardStateManager()
        val directionSamples = mutableListOf<com.example.engine.CircularMacroDirection>()

        // Rapidly alternate pressing W+S from kb1 and kb2
        repeat(15) {
            val res = manager.onKeyDown(KeyEvent.KEYCODE_W, "kb1")
            assertTrue(res.accepted)
            // Repeat W on same device must be deduplicated without spawning extra state
            assertFalse(manager.onKeyDown(KeyEvent.KEYCODE_W, "kb1").accepted)
            val opp = manager.onKeyDown(KeyEvent.KEYCODE_S, "kb1")
            assertTrue(opp.macroActive)
            directionSamples.add(opp.macroDirection)
            manager.advanceCircularMacroStep()
            manager.onKeyUp(KeyEvent.KEYCODE_S, "kb1")
            manager.onKeyUp(KeyEvent.KEYCODE_W, "kb1")
            assertFalse(manager.isCircularMacroActive())
            assertEquals(0, manager.activeWasdCount())
            assertEquals(0, manager.heldCount())
        }
        assertTrue(directionSamples.all { it == com.example.engine.CircularMacroDirection.CLOCKWISE })

        // Disconnect device holding opposite key S -> macro stops immediately while kb_other keeps W
        manager.onKeyDown(KeyEvent.KEYCODE_W, "kb_keep")
        manager.onKeyDown(KeyEvent.KEYCODE_S, "kb_drop")
        assertTrue(manager.isCircularMacroActive())
        manager.advanceCircularMacroStep() // WA
        manager.advanceCircularMacroStep() // A
        val (_, vecAfterDisc) = manager.onDeviceDisconnected("kb_drop")
        assertFalse(manager.isCircularMacroActive())
        assertEquals(listOf(KeyEvent.KEYCODE_W), manager.activeWasdSnapshot())
        assertEquals(0f, vecAfterDisc.unitX, 0.001f)
        assertEquals(-1f, vecAfterDisc.unitY, 0.001f)

        // Re-enter A+D macro and hit SYN_DROPPED -> everything cleared with zero stuck keys
        manager.onKeyDown(KeyEvent.KEYCODE_A, "kb_keep")
        manager.onKeyDown(KeyEvent.KEYCODE_D, "kb_keep")
        assertTrue(manager.isCircularMacroActive())
        val (_, vecSyn) = manager.onSynDropped()
        assertFalse(manager.isCircularMacroActive())
        assertFalse(vecSyn.active)
        assertEquals(0, manager.activeWasdCount())
        assertEquals(0, manager.heldCount())
    }

    @Test
    fun rapidDirectionTransitionsLeaveZeroStuckKeys() {
        val manager = KeyboardStateManager()
        val seq = listOf(
            KeyEvent.KEYCODE_W,
            KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_S,
            KeyEvent.KEYCODE_D
        )
        repeat(20) {
            for (code in seq) {
                val down = manager.onKeyDown(code)
                assertTrue(down.joystickVector.active)
                val up = manager.onKeyUp(code)
                assertFalse(up.joystickVector.active)
            }
        }
        assertEquals(0, manager.heldCount())
    }

    @Test
    fun deviceDisconnectReleasesOnlyThatDevicesKeys() {
        val manager = KeyboardStateManager()

        manager.onKeyDown(KeyEvent.KEYCODE_W, "kb_usb")
        manager.onKeyDown(KeyEvent.KEYCODE_SPACE, "kb_usb")
        manager.onKeyDown(KeyEvent.KEYCODE_W, "kb_bt")
        manager.onKeyDown(KeyEvent.KEYCODE_D, "kb_bt")

        val (released, vectorAfter) = manager.onDeviceDisconnected("kb_usb")
        // SPACE was owned solely by kb_usb -> released; W is still held by kb_bt -> kept
        assertTrue(released.contains(KeyEvent.KEYCODE_SPACE))
        assertFalse(released.contains(KeyEvent.KEYCODE_W))
        assertTrue(manager.isHeld(KeyEvent.KEYCODE_W))
        assertTrue(manager.isHeld(KeyEvent.KEYCODE_D))
        assertFalse(manager.isHeld(KeyEvent.KEYCODE_SPACE))

        val expected = 1f / sqrt(2f)
        assertTrue(vectorAfter.active)
        assertEquals(expected, vectorAfter.unitX, 0.001f)
        assertEquals(-expected, vectorAfter.unitY, 0.001f)
    }

    @Test
    fun synDroppedClearsAllHeldKeysAndIncrementsCounter() {
        val manager = KeyboardStateManager()
        manager.onKeyDown(KeyEvent.KEYCODE_W, "kb1")
        manager.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, "kb1")
        manager.onKeyDown(KeyEvent.KEYCODE_R, "kb1")

        val (cleared, vec) = manager.onSynDropped()
        assertEquals(3, cleared.size)
        assertFalse(vec.active)
        assertEquals(0, manager.heldCount())
        assertEquals(1, manager.synDroppedCount())
    }

    @Test
    fun toggleLatchTracksIndependentOwners() {
        val manager = KeyboardStateManager()
        assertFalse(manager.isLatched("node_sprint"))
        assertTrue(manager.toggleLatch("node_sprint"))
        assertTrue(manager.isLatched("node_sprint"))
        assertFalse(manager.toggleLatch("node_sprint"))
        assertFalse(manager.isLatched("node_sprint"))

        assertTrue(manager.toggleLatch("node_crouch"))
        assertTrue(manager.clearLatch("node_crouch"))
        assertFalse(manager.isLatched("node_crouch"))
    }

    @Test
    fun evdevBackAndForwardMapToMouseSideButtons() {
        assertEquals(
            com.example.engine.KeyLabelMapper.CODE_MOUSE_SIDE_1,
            com.example.engine.EvdevKeyMap.keyCodeFromEvdevName("BTN_SIDE")
        )
        assertEquals(
            com.example.engine.KeyLabelMapper.CODE_MOUSE_SIDE_1,
            com.example.engine.EvdevKeyMap.keyCodeFromEvdevName("BTN_BACK")
        )
        assertEquals(
            com.example.engine.KeyLabelMapper.CODE_MOUSE_SIDE_2,
            com.example.engine.EvdevKeyMap.keyCodeFromEvdevName("BTN_EXTRA")
        )
        assertEquals(
            com.example.engine.KeyLabelMapper.CODE_MOUSE_SIDE_2,
            com.example.engine.EvdevKeyMap.keyCodeFromEvdevName("BTN_FORWARD")
        )
    }
}
