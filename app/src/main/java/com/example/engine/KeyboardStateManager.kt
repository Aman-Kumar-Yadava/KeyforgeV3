package com.example.engine

import android.view.KeyEvent
import kotlin.math.sqrt

enum class CircularMacroDirection {
    NONE,
    CLOCKWISE,
    ANTICLOCKWISE
}

data class WasdKeyEvent(
    val keyCode: Int,
    val isDown: Boolean,
    val isMacro: Boolean
)

data class JoystickVector(
    val active: Boolean,
    val unitX: Float,
    val unitY: Float
)

data class KeyStateChange(
    val accepted: Boolean,
    val keyCode: Int,
    val isDown: Boolean,
    val isWasd: Boolean,
    val joystickVector: JoystickVector,
    val macroDirection: CircularMacroDirection = CircularMacroDirection.NONE,
    val macroActive: Boolean = false
)

data class CircularMacroStepResult(
    val direction: CircularMacroDirection,
    val stepIndex: Int,
    val firstKey: Int,
    val secondKey: Int,
    val joystickVector: JoystickVector
)

/**
 * Pure-Kotlin centralized keyboard & WASD state manager.
 * Guarantees:
 *   - Repeated key-down events are ignored (no double triggers or dropped holds).
 *   - Centralized active WASD key-state tracking enforcing a strict maximum of TWO
 *     simultaneous active WASD keys (releasing the oldest active key first before pressing
 *     a third key, across both normal WASD input and macro-generated input).
 *   - Opposite-key circular movement macro activation:
 *       * W + S held -> Clockwise:     W -> WA -> A -> AS -> S -> SD -> D -> DW -> W ...
 *       * A + D held -> Anticlockwise: W -> WD -> D -> DS -> S -> SA -> A -> AW -> W ...
 *   - Smooth directional transitions releasing only unshared keys while keeping shared keys held.
 *   - Clean physical WASD restoration when the opposite-key pair ends.
 *   - Per-device key ownership so disconnecting a keyboard releases ONLY its held keys.
 *   - SYN_DROPPED recovery clears stale held state cleanly with zero stuck virtual fingers.
 */
class KeyboardStateManager {

    companion object {
        const val DEFAULT_DEVICE_ID = "default"
        const val MAX_ACTIVE_WASD_KEYS = 2
        const val CIRCULAR_STEP_COUNT = 8
    }

    private val lock = Any()
    private val heldKeys = LinkedHashSet<Int>()
    private val keysByDevice = HashMap<String, MutableSet<Int>>()
    private val physicalWasdOrder = ArrayList<Int>(4)
    private val activeWasdKeys = ArrayList<Int>(MAX_ACTIVE_WASD_KEYS)
    private val latchedToggleNodes = HashSet<String>()
    private var synDroppedCount = 0

    private var keyUpCode: Int = KeyEvent.KEYCODE_W
    private var keyLeftCode: Int = KeyEvent.KEYCODE_A
    private var keyDownCode: Int = KeyEvent.KEYCODE_S
    private var keyRightCode: Int = KeyEvent.KEYCODE_D
    private var diagonalScale: Float = 1.0f
    private var deadZone: Float = 0.0f
    private var responseCurve: Float = 1.0f
    private var normalizeDiagonals: Boolean = true
    private var invertHorizontal: Boolean = false
    private var invertVertical: Boolean = false

    private var activeMacroDirection: CircularMacroDirection = CircularMacroDirection.NONE
    private var macroStepIndex: Int = 0

    // Preallocated zero-allocation 8-step circular lookup tables:
    // Clockwise (W+S):     W -> WA -> A -> AS -> S -> SD -> D -> DW
    // Anticlockwise (A+D): W -> WD -> D -> DS -> S -> SA -> A -> AW
    private val cwFirstKeys = IntArray(CIRCULAR_STEP_COUNT)
    private val cwSecondKeys = IntArray(CIRCULAR_STEP_COUNT)
    private val ccwFirstKeys = IntArray(CIRCULAR_STEP_COUNT)
    private val ccwSecondKeys = IntArray(CIRCULAR_STEP_COUNT)

    @Volatile
    private var wasdEventListener: ((WasdKeyEvent) -> Unit)? = null

    init {
        rebuildCircularSequenceTablesLocked()
    }

    fun setWasdEventListener(listener: ((WasdKeyEvent) -> Unit)?) {
        wasdEventListener = listener
    }

    fun configureMovement(config: com.example.data.model.MovementConfig?) = synchronized(lock) {
        val prevUp = keyUpCode
        val prevLeft = keyLeftCode
        val prevDown = keyDownCode
        val prevRight = keyRightCode

        if (config == null) {
            keyUpCode = KeyEvent.KEYCODE_W
            keyLeftCode = KeyEvent.KEYCODE_A
            keyDownCode = KeyEvent.KEYCODE_S
            keyRightCode = KeyEvent.KEYCODE_D
            diagonalScale = 1.0f
            deadZone = 0.0f
            responseCurve = 1.0f
            normalizeDiagonals = true
            invertHorizontal = false
            invertVertical = false
        } else {
            keyUpCode = config.keyUpCode
            keyLeftCode = config.keyLeftCode
            keyDownCode = config.keyDownCode
            keyRightCode = config.keyRightCode
            diagonalScale = config.diagonalScale.coerceIn(0.5f, 1.4f)
            deadZone = config.deadZone.coerceIn(0.0f, 0.45f)
            responseCurve = config.responseCurve.coerceIn(0.5f, 2.5f)
            normalizeDiagonals = config.normalizeDiagonals
            invertHorizontal = config.invertHorizontal
            invertVertical = config.invertVertical
        }

        rebuildCircularSequenceTablesLocked()

        val bindingsChanged = prevUp != keyUpCode ||
            prevLeft != keyLeftCode ||
            prevDown != keyDownCode ||
            prevRight != keyRightCode

        if (bindingsChanged) {
            activeMacroDirection = CircularMacroDirection.NONE
            macroStepIndex = 0
            while (activeWasdKeys.isNotEmpty()) {
                releaseActiveWasdKeyLocked(activeWasdKeys.first(), isMacro = false)
            }
            rebuildPhysicalWasdOrderLocked()
            syncWasdAndMacroOnPhysicalChangeLocked()
        }
    }

    fun isWasdKey(code: Int): Boolean =
        code == keyUpCode || code == keyDownCode ||
            code == keyLeftCode || code == keyRightCode ||
            code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN ||
            code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT

    fun onKeyDown(keyCode: Int, deviceId: String = DEFAULT_DEVICE_ID): KeyStateChange = synchronized(lock) {
        val deviceSet = keysByDevice.getOrPut(deviceId) { LinkedHashSet() }
        val addedGlobally = heldKeys.add(keyCode)
        deviceSet.add(keyCode)

        val wasd = isWasdKey(keyCode)
        if (addedGlobally && wasd) {
            val canon = canonicalWasdKeyLocked(keyCode)
            if (canon != 0) {
                if (!physicalWasdOrder.contains(canon)) {
                    physicalWasdOrder.add(canon)
                }
                val detectedOpp = detectOppositeDirectionLocked()
                if (detectedOpp != CircularMacroDirection.NONE) {
                    if (activeMacroDirection == CircularMacroDirection.NONE) {
                        enterCircularMacroLocked(detectedOpp)
                    }
                    // Preserve active macro direction seamlessly if opposite pair remains held.
                } else {
                    pressActiveWasdKeyLocked(canon, isMacro = false)
                }
            }
        }

        val vector = computeJoystickVectorLocked()
        return KeyStateChange(
            accepted = addedGlobally,
            keyCode = keyCode,
            isDown = true,
            isWasd = wasd,
            joystickVector = vector,
            macroDirection = activeMacroDirection,
            macroActive = activeMacroDirection != CircularMacroDirection.NONE
        )
    }

    fun onKeyUp(keyCode: Int, deviceId: String = DEFAULT_DEVICE_ID): KeyStateChange = synchronized(lock) {
        keysByDevice[deviceId]?.remove(keyCode)
        val stillHeldByAnotherDevice = keysByDevice.values.any { it.contains(keyCode) }
        val removedGlobally = if (!stillHeldByAnotherDevice) {
            heldKeys.remove(keyCode)
        } else {
            false
        }

        val wasd = isWasdKey(keyCode)
        if (removedGlobally && wasd) {
            val canon = canonicalWasdKeyLocked(keyCode)
            if (canon != 0 && !hasPhysicalCanonicalKeyLocked(canon)) {
                physicalWasdOrder.remove(canon)
            }
            syncWasdAndMacroOnPhysicalChangeLocked()
        }

        val vector = computeJoystickVectorLocked()
        return KeyStateChange(
            accepted = removedGlobally,
            keyCode = keyCode,
            isDown = false,
            isWasd = wasd,
            joystickVector = vector,
            macroDirection = activeMacroDirection,
            macroActive = activeMacroDirection != CircularMacroDirection.NONE
        )
    }

    /**
     * Advances the active circular movement macro by one step, applying smooth
     * transitions that keep shared keys held and release only keys no longer needed.
     * Strictly enforces at most 2 active WASD keys at every point.
     */
    fun advanceCircularMacroStep(): CircularMacroStepResult = synchronized(lock) {
        val dir = activeMacroDirection
        if (dir == CircularMacroDirection.NONE) {
            return CircularMacroStepResult(
                direction = CircularMacroDirection.NONE,
                stepIndex = 0,
                firstKey = activeWasdKeys.getOrElse(0) { 0 },
                secondKey = activeWasdKeys.getOrElse(1) { 0 },
                joystickVector = computeJoystickVectorLocked()
            )
        }
        macroStepIndex = (macroStepIndex + 1) % CIRCULAR_STEP_COUNT
        applyMacroStepLocked(dir, macroStepIndex)
        CircularMacroStepResult(
            direction = dir,
            stepIndex = macroStepIndex,
            firstKey = activeWasdKeys.getOrElse(0) { 0 },
            secondKey = activeWasdKeys.getOrElse(1) { 0 },
            joystickVector = computeJoystickVectorLocked()
        )
    }

    /**
     * Explicitly stops any running circular macro and restores physical WASD state
     * (releasing macro-only keys and keeping at most the 2 newest physically held WASD keys).
     */
    fun stopCircularMacro(): JoystickVector = synchronized(lock) {
        if (activeMacroDirection != CircularMacroDirection.NONE) {
            activeMacroDirection = CircularMacroDirection.NONE
            macroStepIndex = 0
            syncActiveWasdFromPhysicalLocked()
        }
        computeJoystickVectorLocked()
    }

    /**
     * Releases every key currently held by a disconnected input device.
     * Returns the exact list of keys that are no longer held by any device.
     */
    fun onDeviceDisconnected(deviceId: String): Pair<List<Int>, JoystickVector> = synchronized(lock) {
        val removedFromDevice = keysByDevice.remove(deviceId).orEmpty()
        val fullyReleased = mutableListOf<Int>()
        var anyWasdReleased = false
        for (code in removedFromDevice) {
            val stillHeldElsewhere = keysByDevice.values.any { it.contains(code) }
            if (!stillHeldElsewhere && heldKeys.remove(code)) {
                fullyReleased.add(code)
                if (isWasdKey(code)) {
                    anyWasdReleased = true
                }
            }
        }
        if (anyWasdReleased) {
            rebuildPhysicalWasdOrderLocked()
            syncWasdAndMacroOnPhysicalChangeLocked()
        }
        return fullyReleased to computeJoystickVectorLocked()
    }

    /**
     * Handles Linux evdev SYN_DROPPED (kernel event ring overflow).
     * Clears uncertain held keys and macro state so no movement or action finger can remain stuck.
     */
    fun onSynDropped(): Pair<List<Int>, JoystickVector> = synchronized(lock) {
        synDroppedCount++
        val cleared = heldKeys.toList()
        heldKeys.clear()
        keysByDevice.clear()
        physicalWasdOrder.clear()
        activeMacroDirection = CircularMacroDirection.NONE
        macroStepIndex = 0
        while (activeWasdKeys.isNotEmpty()) {
            releaseActiveWasdKeyLocked(activeWasdKeys.first(), isMacro = false)
        }
        return cleared to JoystickVector(active = false, unitX = 0f, unitY = 0f)
    }

    fun clearAll(): List<Int> = synchronized(lock) {
        val cleared = heldKeys.toList()
        heldKeys.clear()
        keysByDevice.clear()
        physicalWasdOrder.clear()
        latchedToggleNodes.clear()
        activeMacroDirection = CircularMacroDirection.NONE
        macroStepIndex = 0
        while (activeWasdKeys.isNotEmpty()) {
            releaseActiveWasdKeyLocked(activeWasdKeys.first(), isMacro = false)
        }
        return cleared
    }

    fun toggleLatch(ownerKey: String): Boolean = synchronized(lock) {
        if (latchedToggleNodes.contains(ownerKey)) {
            latchedToggleNodes.remove(ownerKey)
            false
        } else {
            latchedToggleNodes.add(ownerKey)
            true
        }
    }

    fun clearLatch(ownerKey: String): Boolean = synchronized(lock) {
        latchedToggleNodes.remove(ownerKey)
    }

    fun isLatched(ownerKey: String): Boolean = synchronized(lock) {
        latchedToggleNodes.contains(ownerKey)
    }

    fun isHeld(keyCode: Int): Boolean = synchronized(lock) {
        heldKeys.contains(keyCode)
    }

    fun isWasdActive(keyCode: Int): Boolean = synchronized(lock) {
        activeWasdKeys.contains(keyCode)
    }

    fun activeWasdCount(): Int = synchronized(lock) { activeWasdKeys.size }

    fun activeWasdSnapshot(): List<Int> = synchronized(lock) { activeWasdKeys.toList() }

    fun isCircularMacroActive(): Boolean = synchronized(lock) {
        activeMacroDirection != CircularMacroDirection.NONE
    }

    fun circularMacroDirection(): CircularMacroDirection = synchronized(lock) {
        activeMacroDirection
    }

    fun circularMacroStepIndex(): Int = synchronized(lock) {
        macroStepIndex
    }

    fun hasKeysForDevice(deviceId: String): Boolean = synchronized(lock) {
        !keysByDevice[deviceId].isNullOrEmpty()
    }

    fun heldCount(): Int = synchronized(lock) { heldKeys.size }

    fun heldSnapshot(): Set<Int> = synchronized(lock) { heldKeys.toSet() }

    fun synDroppedCount(): Int = synchronized(lock) { synDroppedCount }

    fun currentJoystickVector(): JoystickVector = synchronized(lock) {
        computeJoystickVectorLocked()
    }

    private fun rebuildCircularSequenceTablesLocked() {
        // Clockwise (W + S): W -> WA -> A -> AS -> S -> SD -> D -> DW
        cwFirstKeys[0] = keyUpCode;    cwSecondKeys[0] = 0
        cwFirstKeys[1] = keyUpCode;    cwSecondKeys[1] = keyLeftCode
        cwFirstKeys[2] = keyLeftCode;  cwSecondKeys[2] = 0
        cwFirstKeys[3] = keyLeftCode;  cwSecondKeys[3] = keyDownCode
        cwFirstKeys[4] = keyDownCode;  cwSecondKeys[4] = 0
        cwFirstKeys[5] = keyDownCode;  cwSecondKeys[5] = keyRightCode
        cwFirstKeys[6] = keyRightCode; cwSecondKeys[6] = 0
        cwFirstKeys[7] = keyRightCode; cwSecondKeys[7] = keyUpCode

        // Anticlockwise (A + D): W -> WD -> D -> DS -> S -> SA -> A -> AW
        ccwFirstKeys[0] = keyUpCode;    ccwSecondKeys[0] = 0
        ccwFirstKeys[1] = keyUpCode;    ccwSecondKeys[1] = keyRightCode
        ccwFirstKeys[2] = keyRightCode; ccwSecondKeys[2] = 0
        ccwFirstKeys[3] = keyRightCode; ccwSecondKeys[3] = keyDownCode
        ccwFirstKeys[4] = keyDownCode;  ccwSecondKeys[4] = 0
        ccwFirstKeys[5] = keyDownCode;  ccwSecondKeys[5] = keyLeftCode
        ccwFirstKeys[6] = keyLeftCode;  ccwSecondKeys[6] = 0
        ccwFirstKeys[7] = keyLeftCode;  ccwSecondKeys[7] = keyUpCode
    }

    private fun canonicalWasdKeyLocked(code: Int): Int = when (code) {
        keyUpCode, KeyEvent.KEYCODE_DPAD_UP -> keyUpCode
        keyDownCode, KeyEvent.KEYCODE_DPAD_DOWN -> keyDownCode
        keyLeftCode, KeyEvent.KEYCODE_DPAD_LEFT -> keyLeftCode
        keyRightCode, KeyEvent.KEYCODE_DPAD_RIGHT -> keyRightCode
        else -> 0
    }

    private fun hasPhysicalCanonicalKeyLocked(canonKey: Int): Boolean = when (canonKey) {
        keyUpCode -> heldKeys.contains(keyUpCode) || heldKeys.contains(KeyEvent.KEYCODE_DPAD_UP)
        keyDownCode -> heldKeys.contains(keyDownCode) || heldKeys.contains(KeyEvent.KEYCODE_DPAD_DOWN)
        keyLeftCode -> heldKeys.contains(keyLeftCode) || heldKeys.contains(KeyEvent.KEYCODE_DPAD_LEFT)
        keyRightCode -> heldKeys.contains(keyRightCode) || heldKeys.contains(KeyEvent.KEYCODE_DPAD_RIGHT)
        else -> false
    }

    private fun rebuildPhysicalWasdOrderLocked() {
        physicalWasdOrder.clear()
        for (code in heldKeys) {
            val canon = canonicalWasdKeyLocked(code)
            if (canon != 0 && !physicalWasdOrder.contains(canon)) {
                physicalWasdOrder.add(canon)
            }
        }
    }

    private fun detectOppositeDirectionLocked(): CircularMacroDirection {
        val verticalOpposite = keyUpCode != keyDownCode &&
            hasPhysicalCanonicalKeyLocked(keyUpCode) &&
            hasPhysicalCanonicalKeyLocked(keyDownCode)
        val horizontalOpposite = keyLeftCode != keyRightCode &&
            hasPhysicalCanonicalKeyLocked(keyLeftCode) &&
            hasPhysicalCanonicalKeyLocked(keyRightCode)

        return when {
            !verticalOpposite && !horizontalOpposite -> CircularMacroDirection.NONE
            activeMacroDirection == CircularMacroDirection.CLOCKWISE && verticalOpposite -> CircularMacroDirection.CLOCKWISE
            activeMacroDirection == CircularMacroDirection.ANTICLOCKWISE && horizontalOpposite -> CircularMacroDirection.ANTICLOCKWISE
            verticalOpposite -> CircularMacroDirection.CLOCKWISE
            else -> CircularMacroDirection.ANTICLOCKWISE
        }
    }

    private fun syncWasdAndMacroOnPhysicalChangeLocked() {
        val detectedOpp = detectOppositeDirectionLocked()
        if (detectedOpp != CircularMacroDirection.NONE) {
            if (activeMacroDirection != detectedOpp) {
                enterCircularMacroLocked(detectedOpp)
            }
        } else {
            activeMacroDirection = CircularMacroDirection.NONE
            macroStepIndex = 0
            syncActiveWasdFromPhysicalLocked()
        }
    }

    private fun enterCircularMacroLocked(direction: CircularMacroDirection) {
        activeMacroDirection = direction
        macroStepIndex = 0
        applyMacroStepLocked(direction, 0)
    }

    private fun applyMacroStepLocked(direction: CircularMacroDirection, stepIdx: Int) {
        val target0: Int
        val target1: Int
        if (direction == CircularMacroDirection.CLOCKWISE) {
            target0 = cwFirstKeys[stepIdx]
            target1 = cwSecondKeys[stepIdx]
        } else {
            target0 = ccwFirstKeys[stepIdx]
            target1 = ccwSecondKeys[stepIdx]
        }
        transitionActiveWasdTargetLocked(target0, target1, isMacro = true)
    }

    private fun syncActiveWasdFromPhysicalLocked() {
        val count = physicalWasdOrder.size
        val target0 = when {
            count == 0 -> 0
            count <= MAX_ACTIVE_WASD_KEYS -> physicalWasdOrder[0]
            else -> physicalWasdOrder[count - 2]
        }
        val target1 = when {
            count <= 1 -> 0
            count == 2 -> physicalWasdOrder[1]
            else -> physicalWasdOrder[count - 1]
        }
        transitionActiveWasdTargetLocked(target0, target1, isMacro = false)
    }

    /**
     * Smoothly transitions [activeWasdKeys] to the target 0..2 directional keys:
     * 1. Releases any currently active WASD key NOT present in the target (in FIFO order).
     * 2. Keeps shared keys pressed uninterrupted.
     * 3. Presses any missing target key using [pressActiveWasdKeyLocked] (max-2 invariant).
     */
    private fun transitionActiveWasdTargetLocked(target0: Int, target1: Int, isMacro: Boolean) {
        var i = 0
        while (i < activeWasdKeys.size) {
            val existing = activeWasdKeys[i]
            if (existing != target0 && existing != target1) {
                activeWasdKeys.removeAt(i)
                wasdEventListener?.invoke(WasdKeyEvent(existing, isDown = false, isMacro = isMacro))
            } else {
                i++
            }
        }
        if (target0 != 0) {
            pressActiveWasdKeyLocked(target0, isMacro = isMacro)
        }
        if (target1 != 0 && target1 != target0) {
            pressActiveWasdKeyLocked(target1, isMacro = isMacro)
        }
    }

    private fun releaseActiveWasdKeyLocked(canonKey: Int, isMacro: Boolean) {
        if (activeWasdKeys.remove(canonKey)) {
            wasdEventListener?.invoke(WasdKeyEvent(canonKey, isDown = false, isMacro = isMacro))
        }
    }

    /**
     * Centralized WASD key-down enforcement:
     * Before pressing [canonKey], if [activeWasdKeys] already has 2 keys, releases
     * the oldest active key FIRST, preserving correct UP-then-DOWN ordering and
     * guaranteeing active WASD count never exceeds [MAX_ACTIVE_WASD_KEYS].
     */
    private fun pressActiveWasdKeyLocked(canonKey: Int, isMacro: Boolean) {
        if (activeWasdKeys.contains(canonKey)) return
        while (activeWasdKeys.size >= MAX_ACTIVE_WASD_KEYS) {
            val oldest = activeWasdKeys.removeAt(0)
            wasdEventListener?.invoke(WasdKeyEvent(oldest, isDown = false, isMacro = isMacro))
        }
        activeWasdKeys.add(canonKey)
        wasdEventListener?.invoke(WasdKeyEvent(canonKey, isDown = true, isMacro = isMacro))
    }

    private fun computeJoystickVectorLocked(): JoystickVector {
        var vx = 0f
        var vy = 0f
        for (i in 0 until activeWasdKeys.size) {
            when (activeWasdKeys[i]) {
                keyUpCode -> vy -= 1f
                keyDownCode -> vy += 1f
                keyLeftCode -> vx -= 1f
                keyRightCode -> vx += 1f
            }
        }

        if (vx == 0f && vy == 0f) {
            return JoystickVector(active = false, unitX = 0f, unitY = 0f)
        }
        if (invertHorizontal) vx = -vx
        if (invertVertical) vy = -vy

        val isDiagonal = vx != 0f && vy != 0f
        if (normalizeDiagonals) {
            val mag = sqrt(vx * vx + vy * vy)
            vx /= mag
            vy /= mag
        }
        if (isDiagonal) {
            vx *= diagonalScale
            vy *= diagonalScale
        }
        val rawMag = sqrt(vx * vx + vy * vy)
        if (rawMag <= deadZone) {
            return JoystickVector(active = false, unitX = 0f, unitY = 0f)
        }
        val scaledMag = Math.pow(
            rawMag.coerceIn(0f, 1.4f).toDouble(),
            responseCurve.toDouble()
        ).toFloat()
        val factor = if (rawMag > 0.0001f) scaledMag / rawMag else 0f
        return JoystickVector(
            active = true,
            unitX = vx * factor,
            unitY = vy * factor
        )
    }
}
