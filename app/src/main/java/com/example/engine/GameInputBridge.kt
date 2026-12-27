package com.example.engine

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import com.example.data.model.ActiveEngineState
import com.example.data.model.AimScopeConfig
import com.example.data.model.AimScopeMode
import com.example.data.model.ComponentType
import com.example.data.model.FireViewConfig
import com.example.data.model.FpsViewConfig
import com.example.data.model.FreeLookConfig
import com.example.data.model.FreeLookMode
import com.example.data.model.HoldBehavior
import com.example.data.model.HoldConfig
import com.example.data.model.InputBridgeDiagnostics
import com.example.data.model.InputDeviceInfo
import com.example.data.model.KeyNode
import com.example.data.model.MouseControlMode
import com.example.data.model.MouseDisplayPosition
import com.example.data.model.MousePickActivation
import com.example.data.model.MousePickConfig
import com.example.data.model.MovementConfig
import com.example.data.model.PointerGrabStatus
import com.example.data.model.ReleaseBehavior
import com.example.data.model.RepeatActivationMode
import com.example.data.model.RepeatCancelBehavior
import com.example.data.model.RepeatedTapConfig
import com.example.data.model.SensitivitySwitchMode
import com.example.data.model.SystemCursorState
import com.example.data.model.TapConfig
import com.example.data.model.TouchBehaviorType
import com.example.data.model.resolveControlConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Orchestrates physical keyboard/mouse input -> pure-Kotlin state machines -> persistent
 * multitouch injection via InputDispatcher.
 *
 * Key upgrades:
 *   - Default launch mode: CURSOR_VISIBLE (pointer visible, mouse-look paused).
 *   - 3-state MouseModeMachine (CURSOR_VISIBLE <-> MOUSE_PICK <-> VIEW_LOCKED) with debounced toggles.
 *   - Centralized KeyboardStateManager with SYN_DROPPED recovery & per-device disconnect cleanup.
 *   - ViewAimEngine wiring ALL FPS View settings (X/Y sens, ADS switch, accel, counter-accel,
 *     smoothing, custom view frame, preventViewFreeze, resetViewHotkey, press/release delay).
 *   - Node settings wired: enabled, resetViewFinger, resetJoystick, switchMouseDisplay,
 *     switchSensitivityHotkey + mode (LONG_PRESS / CLICK).
 *   - Device filtering by preferred evdev paths when configured (Auto = all connected).
 */
data class VirtualFingerState(
    val visible: Boolean = false,
    val xPx: Float = 0f,
    val yPx: Float = 0f
)

enum class BridgeStatusNotificationKind {
    ARIB_RESTARTED,
    MANUAL_RESTARTED,
    POINTERS_RESET
}

data class BridgeStatusNotification(
    val kind: BridgeStatusNotificationKind,
    val message: String
)

class GameInputBridge(
    private val privilegeManager: PrivilegeManager,
    private val dispatcher: InputDispatcher,
    private val onMouseModeChanged: (MouseControlMode) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val commandScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val appContext: Context? = null,
    private val autoMousePathProvider: (() -> String?)? = null,
    private val autoKeyboardPathProvider: (() -> String?)? = null
) {
    val keyboardState = KeyboardStateManager()
    val mouseModeMachine = MouseModeMachine(initialMode = MouseControlMode.CURSOR_VISIBLE)
    val viewAimEngine = ViewAimEngine()
    val customCursorEngine = CustomCursorEngine()

    private val _diagnostics = MutableStateFlow(InputBridgeDiagnostics())
    val diagnostics: StateFlow<InputBridgeDiagnostics> = _diagnostics.asStateFlow()

    private var captureProcess: Process? = null
    private var captureJob: Job? = null
    @Volatile
    private var grabProcess: Process? = null
    private var grabJob: Job? = null
    @Volatile
    private var keyboardGrab: Process? = null
    @Volatile
    private var requestedKeyboardPath: String? = null
    private val evdevLock = Any()
    @Volatile
    private var activeGrabbedPath: String? = null
    @Volatile
    private var activeKeyboardGrabbedPath: String? = null
    @Volatile
    private var isCaptureRunning: Boolean = false
    private val grabFailureCount = AtomicInteger(0)
    private val kbGrabFailureCount = AtomicInteger(0)
    val isCaptureActive: Boolean
        get() = captureJob?.isActive == true
    val isMouseGrabLost: Boolean
        get() = isCaptureRunning &&
            isGameInForeground &&
            grabProcess == null &&
            grabFailureCount.get() < MAX_GRAB_RETRIES
    val isKeyboardGrabLost: Boolean
        get() = isCaptureRunning &&
            isGameInForeground &&
            keyboardGrab == null &&
            kbGrabFailureCount.get() < MAX_GRAB_RETRIES

    internal fun remainingMouseGrabRetries(): Int =
        (MAX_GRAB_RETRIES - grabFailureCount.get()).coerceAtLeast(0)

    internal fun remainingKeyboardGrabRetries(): Int =
        (MAX_GRAB_RETRIES - kbGrabFailureCount.get()).coerceAtLeast(0)
    private var viewIdleJob: Job? = null
    private var viewTrailingFlushJob: Job? = null
    private val lastAbsXByDevice = ConcurrentHashMap<String, Int>()
    private val lastAbsYByDevice = ConcurrentHashMap<String, Int>()

    @Volatile
    private var nodes: List<KeyNode> = emptyList()
    @Volatile
    private var screenWidth: Int = 2400
    @Volatile
    private var screenHeight: Int = 1080
    @Volatile
    private var screenDensity: Float = 0f
    @Volatile
    private var modeToggleKeyCode: Int = KeyLabelMapper.CODE_MOUSE_MIDDLE
    @Volatile
    private var resetAllPointersHotkeyCode: Int = 0
    @Volatile
    private var resetAllPointersHotkeyLabel: String = ""
    @Volatile
    private var restartInputBridgeHotkeyCode: Int = 0
    @Volatile
    private var restartInputBridgeHotkeyLabel: String = ""
    @Volatile
    private var restartBridgeHandler: (() -> Unit)? = null
    @Volatile
    private var statusNotificationListener: ((BridgeStatusNotification) -> Unit)? = null
    @Volatile
    private var pendingRestartNoticeKind: BridgeStatusNotificationKind? = null
    @Volatile
    private var lastQuickRestartMs: Long = 0L
    @Volatile
    private var aribModeEnabled: Boolean = false
    @Volatile
    private var lastPhysicalInputMs: Long = 0L
    @Volatile
    private var lastAribRestartMs: Long = 0L
    private var aribWatcherJob: Job? = null
    @Volatile
    private var hidePointerInViewMode: Boolean = true
    @Volatile
    private var highPollingMode: Boolean = true
    @Volatile
    private var mouseProcessingRateHz: Int = com.example.data.model.AppPreferences().mouseProcessingRateHz
    @Volatile
    private var isGameInForeground: Boolean = false
    @Volatile
    private var preferredKeyboardPath: String? = null
    @Volatile
    private var preferredMousePath: String? = null

    @Volatile
    private var nextInputCaptureListener: ((Int, String) -> Unit)? = null
    @Volatile
    private var captureAllowMouseMove: Boolean = true
    @Volatile
    private var isEditOverlayActive: Boolean = false
    private var captureMoveAccum = 0

    private val lastCooldownTriggerMsByOwner = ConcurrentHashMap<String, Long>()

    private val usesWallClock: Boolean = clockMs === DEFAULT_CLOCK_MS
    private var lastLookFlushNs = 0L
    @Volatile
    private var viewIdleDeadlineNs = 0L
    @Volatile
    private var lastViewIdleSeq = 0L
    private var isScopeSwitched = false
    private var scopeToggleLatched = false
    private var viewPressDelaySatisfied = false
    private var viewPressDownAtMs = 0L

    @Volatile
    private var customCursorListener: ((CursorSnapshot) -> Unit)? = null
    @Volatile
    private var activeScopedOverrideX: Int? = null
    @Volatile
    private var activeScopedOverrideY: Int? = null
    @Volatile
    private var customCursorEnabledPref: Boolean = true
    @Volatile
    private var preventDuplicateCursorsPref: Boolean = false
    @Volatile
    private var customCursorSpeedPref: Float = 1.0f
    @Volatile
    private var customCursorStartXRatioPref: Float = 0.5f
    @Volatile
    private var customCursorStartYRatioPref: Float = 0.5f
    @Volatile
    private var activeMovementConfig: MovementConfig? = null
    private val mouseDevicePaths = ConcurrentHashMap.newKeySet<String>()
    private val synDelimitedDevices = ConcurrentHashMap.newKeySet<String>()
    private var pendingCursorFrameSync: Boolean = false
    private val cursorDragInFlight = AtomicBoolean(false)
    private val pendingTelemetryEvents = AtomicInteger(0)
    private val pendingTelemetryInjections = AtomicInteger(0)
    @Volatile
    private var lastDiagnosticsEmitNs: Long = 0L
    private var rateWindowStartNs: Long = 0L
    private var rateWindowPackets: Int = 0
    @Volatile
    private var measuredMouseHz: Int = 0
    private val viewMoveSeq = AtomicLong(0L)
    private val lookFlushLock = Any()
    private val viewDispatchInFlight = AtomicBoolean(false)
    private val wasdMacroLock = Any()
    private var wasdMacroJob: Job? = null
    private var wasdMacroEpoch: Long = 0L
    @Volatile
    private var viewHoldKeyActive: Boolean = false
    @Volatile
    private var fireViewActive: Boolean = false
    @Volatile
    private var fireViewTriggerCode: Int = 0
    @Volatile
    private var fireViewTriggerLabel: String = ""
    @Volatile
    private var fireViewOwnerNode: KeyNode? = null
    private val fireViewSeq = AtomicLong(0L)
    @Volatile
    private var fireViewFingerListener: ((VirtualFingerState) -> Unit)? = null
    @Volatile
    private var showFireViewFinger: Boolean = false
    @Volatile
    private var activeFireViewShowsFinger: Boolean = false
    @Volatile
    private var lastFireViewFingerVisible: Boolean = false
    @Volatile
    private var freeLookDesired: Boolean = false
    @Volatile
    private var freeLookToggleLatched: Boolean = false
    @Volatile
    private var freeLookActive: Boolean = false
    @Volatile
    private var freeLookTriggerCode: Int = 0
    @Volatile
    private var freeLookTriggerLabel: String = ""
    @Volatile
    private var freeLookOwnerNode: KeyNode? = null
    private val freeLookSeq = AtomicLong(0L)

    init {
        dispatcher.setInjectionAllowed(false)
        dispatcher.setErrorListener { errMsg ->
            if (!dispatcher.isServerReady && activeGrabbedPath != null) {
                updateMouseGrab(false)
            }
            if (errMsg.contains("ERR:STATE_RESET")) {
                activeFireViewShowsFinger = false
                emitFireViewFinger(false)
            }
            updateDiagnostics {
                it.copy(
                    isMultiTouchReady = dispatcher.isServerReady,
                    backendName = dispatcher.activeBackendLabel,
                    failedInjections = it.failedInjections + 1,
                    lastError = errMsg
                )
            }
        }
        dispatcher.setCursorStateListener { state, msg ->
            val snap = customCursorEngine.updateSystemCursorState(state, msg)
            customCursorListener?.invoke(snap)
            updateDiagnostics {
                it.copy(
                    systemCursorState = snap.systemCursorState,
                    customCursorVisible = snap.shouldShowCustomCursor,
                    cursorStatusMessage = snap.statusMessage,
                    lastCursorXRatio = snap.xRatio,
                    lastCursorYRatio = snap.yRatio
                )
            }
        }
    }

    fun setRestartBridgeHandler(handler: (() -> Unit)?) {
        restartBridgeHandler = handler
    }

    fun setStatusNotificationListener(listener: ((BridgeStatusNotification) -> Unit)?) {
        statusNotificationListener = listener
    }

    private fun emitStatusNotification(kind: BridgeStatusNotificationKind) {
        val msg = when (kind) {
            BridgeStatusNotificationKind.ARIB_RESTARTED -> "✓ ARIB restarted Input Bridge"
            BridgeStatusNotificationKind.MANUAL_RESTARTED -> "↻ Input Bridge restarted"
            BridgeStatusNotificationKind.POINTERS_RESET -> "⌖ Aim & pointers released"
        }
        statusNotificationListener?.invoke(BridgeStatusNotification(kind = kind, message = msg))
    }

    fun setAribModeEnabled(enabled: Boolean) {
        val changed = aribModeEnabled != enabled
        aribModeEnabled = enabled
        if (enabled) {
            lastPhysicalInputMs = clockMs()
            if (changed) {
                lastAribRestartMs = 0L
                recordEvent("ARIB MODE ON (3s auto-restart)")
            }
        } else {
            aribWatcherJob?.cancel()
            aribWatcherJob = null
            if (changed) {
                recordEvent("ARIB MODE OFF")
            }
        }
        syncAribWatcher()
    }

    fun isAribModeEnabled(): Boolean = aribModeEnabled

    private fun markPhysicalInputActivity() {
        if (aribModeEnabled) {
            lastPhysicalInputMs = clockMs()
        }
    }

    private fun syncAribWatcher() {
        val shouldRun = aribModeEnabled && isGameInForeground && !isEditOverlayActive
        if (!shouldRun) {
            aribWatcherJob?.cancel()
            aribWatcherJob = null
            return
        }
        if (aribWatcherJob?.isActive == true) return
        if (lastPhysicalInputMs <= 0L) {
            lastPhysicalInputMs = clockMs()
        }
        aribWatcherJob = scope.launch {
            while (isActive && aribModeEnabled && isGameInForeground && !isEditOverlayActive) {
                val now = clockMs()
                val lastActivity = lastPhysicalInputMs.let { if (it > 0L) it else now }
                val elapsed = (now - lastActivity).coerceAtLeast(0L)
                if (elapsed >= ARIB_IDLE_TIMEOUT_MS) {
                    if (nextInputCaptureListener == null &&
                        (now - lastAribRestartMs) >= ARIB_IDLE_TIMEOUT_MS
                    ) {
                        val engine = privilegeManager.status.value.activeEngine
                        val canRestart = engine == ActiveEngineState.ROOT_READY ||
                            engine == ActiveEngineState.SHIZUKU_READY ||
                            dispatcher.isServerReady
                        if (canRestart) {
                            lastAribRestartMs = now
                            lastPhysicalInputMs = now
                            pendingRestartNoticeKind = BridgeStatusNotificationKind.ARIB_RESTARTED
                            recordEvent("ARIB AUTO-RESTART (3s no input)")
                            val handler = restartBridgeHandler
                            if (handler != null) {
                                handler()
                            } else {
                                scope.launch { startCapture() }
                            }
                        } else {
                            lastPhysicalInputMs = now
                        }
                    }
                    delay(500L)
                } else {
                    val waitMs = (ARIB_IDLE_TIMEOUT_MS - elapsed).coerceIn(100L, 1000L)
                    delay(waitMs)
                }
            }
        }
    }

    fun updateQuickActionHotkeys(
        resetPointersCode: Int,
        resetPointersLabel: String,
        restartBridgeCode: Int,
        restartBridgeLabel: String
    ) {
        resetAllPointersHotkeyCode = resetPointersCode
        resetAllPointersHotkeyLabel = resetPointersLabel.trim()
        restartInputBridgeHotkeyCode = restartBridgeCode
        restartInputBridgeHotkeyLabel = restartBridgeLabel.trim()
    }

    fun setCustomCursorListener(listener: ((CursorSnapshot) -> Unit)?) {
        customCursorListener = listener
        if (listener != null) {
            listener(customCursorEngine.snapshot())
        }
    }

    fun setFireViewFingerListener(listener: ((VirtualFingerState) -> Unit)?) {
        fireViewFingerListener = listener
        if (listener == null) {
            lastFireViewFingerVisible = false
        } else {
            val activeNow = isGameInForeground && (
                (fireViewActive && activeFireViewShowsFinger) ||
                    (!fireViewActive && showFireViewFinger && isViewAimTriggeredNow())
                )
            if (!activeNow) {
                lastFireViewFingerVisible = false
                listener(VirtualFingerState(visible = false))
            }
        }
    }

    private fun emitFireViewFinger(
        visible: Boolean,
        xPx: Float = 0f,
        yPx: Float = 0f,
        forFireHold: Boolean = false
    ) {
        val enabled = if (forFireHold) activeFireViewShowsFinger else showFireViewFinger
        if (visible && (!enabled || !isGameInForeground)) return
        if (!visible && !lastFireViewFingerVisible) return
        lastFireViewFingerVisible = visible
        fireViewFingerListener?.invoke(
            VirtualFingerState(visible = visible, xPx = xPx, yPx = yPx)
        )
    }

    fun updateCursorPreferences(
        customCursorEnabled: Boolean,
        preventDuplicateCursors: Boolean,
        cursorSpeed: Float,
        startXRatio: Float,
        startYRatio: Float
    ) {
        customCursorEnabledPref = customCursorEnabled
        preventDuplicateCursorsPref = preventDuplicateCursors
        customCursorSpeedPref = cursorSpeed
        customCursorStartXRatioPref = startXRatio
        customCursorStartYRatioPref = startYRatio
        mouseModeMachine.updateCustomCursorPosition(startXRatio, startYRatio)
        customCursorEngine.configure(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            customCursorEnabled = customCursorEnabled,
            preventDuplicateCursors = preventDuplicateCursors,
            cursorSpeed = cursorSpeed,
            customStartXRatio = startXRatio,
            customStartYRatio = startYRatio
        )
        syncSystemCursorVisibility()
        emitCursorSnapshot()
    }

    private fun emitCursorSnapshot() {
        val snap = customCursorEngine.snapshot()
        customCursorListener?.invoke(snap)
        updateDiagnostics {
            it.copy(
                systemCursorState = snap.systemCursorState,
                customCursorVisible = snap.shouldShowCustomCursor,
                cursorStatusMessage = snap.statusMessage,
                lastCursorXRatio = snap.xRatio,
                lastCursorYRatio = snap.yRatio
            )
        }
    }

    private fun syncSystemCursorVisibility() {
        val viewCfg = activeViewConfig()
        val effectiveHideInView = hidePointerInViewMode && (viewCfg?.hidePointerInViewMode ?: true)
        val shouldHide = isGameInForeground && customCursorEngine.shouldHideSystemCursor(effectiveHideInView)
        if (dispatcher.isServerReady) {
            dispatcher.setSystemCursorHidden(shouldHide)
        } else {
            val fallbackState = if (shouldHide) SystemCursorState.UNAVAILABLE else SystemCursorState.VISIBLE
            customCursorEngine.updateSystemCursorState(fallbackState, null)
        }
    }

    fun updateMapping(
        newNodes: List<KeyNode>,
        width: Int,
        height: Int,
        toggleKeyCode: Int,
        hidePointerInViewMode: Boolean = this.hidePointerInViewMode,
        highPollingMode: Boolean = this.highPollingMode,
        density: Float = this.screenDensity,
        processingRateHz: Int? = null,
        resetAllPointersHotkeyCode: Int = this.resetAllPointersHotkeyCode,
        resetAllPointersHotkeyLabel: String = this.resetAllPointersHotkeyLabel,
        restartInputBridgeHotkeyCode: Int = this.restartInputBridgeHotkeyCode,
        restartInputBridgeHotkeyLabel: String = this.restartInputBridgeHotkeyLabel
    ) {
        nodes = newNodes
        synchronized(lastCooldownTriggerMsByOwner) {
            lastCooldownTriggerMsByOwner.clear()
        }
        screenWidth = width.coerceAtLeast(100)
        screenHeight = height.coerceAtLeast(100)
        screenDensity = density
        modeToggleKeyCode = toggleKeyCode
        this.resetAllPointersHotkeyCode = resetAllPointersHotkeyCode
        this.resetAllPointersHotkeyLabel = resetAllPointersHotkeyLabel.trim()
        this.restartInputBridgeHotkeyCode = restartInputBridgeHotkeyCode
        this.restartInputBridgeHotkeyLabel = restartInputBridgeHotkeyLabel.trim()
        this.hidePointerInViewMode = hidePointerInViewMode
        val effectiveRate = (processingRateHz ?: if (highPollingMode) this.mouseProcessingRateHz.coerceAtLeast(250) else 125)
            .coerceIn(com.example.data.model.AppPreferences.MIN_PROCESSING_RATE_HZ, com.example.data.model.AppPreferences.MAX_PROCESSING_RATE_HZ)
        this.mouseProcessingRateHz = effectiveRate
        this.highPollingMode = effectiveRate >= 250

        val viewCfg = activeViewConfig()
        viewAimEngine.configureFromConfig(screenWidth, screenHeight, viewCfg)
        showFireViewFinger = newNodes.any {
            it.enabled &&
                it.componentType == ComponentType.FIRE_VIEW &&
                (it.resolveControlConfig() as? FireViewConfig)?.showVirtualFinger == true
        }
        val currentFvOwner = fireViewOwnerNode
        val refreshedFvCfg = if (fireViewActive) {
            val matched = if (currentFvOwner != null) {
                newNodes.firstOrNull {
                    it.id == currentFvOwner.id &&
                        it.enabled &&
                        it.componentType == ComponentType.FIRE_VIEW
                } ?: newNodes.firstOrNull { it.enabled && it.componentType == ComponentType.FIRE_VIEW }
            } else {
                newNodes.firstOrNull { it.enabled && it.componentType == ComponentType.FIRE_VIEW }
            }
            matched?.resolveControlConfig() as? FireViewConfig
        } else null
        activeFireViewShowsFinger = fireViewActive && (refreshedFvCfg?.showVirtualFinger == true)
        val shouldKeepFingerVisible = isGameInForeground && (
            (fireViewActive && activeFireViewShowsFinger) ||
                (!fireViewActive && showFireViewFinger && isViewAimTriggeredNow())
            )
        if (!shouldKeepFingerVisible) {
            emitFireViewFinger(false)
        }
        if ((freeLookDesired || freeLookActive) &&
            newNodes.none { it.enabled && it.componentType == ComponentType.FREE_LOOK }
        ) {
            deactivateFreeLook(resumeView = isGameInForeground && mouseModeMachine.isViewAimActive)
        }
        val prevMoveCfg = activeMovementConfig
        val moveCfg = activeMovementNode()?.resolveControlConfig() as? MovementConfig
        activeMovementConfig = moveCfg
        keyboardState.configureMovement(moveCfg)
        if (moveCfg == null) {
            stopWasdMacroLoop()
            keyboardState.stopCircularMacro()
            commandScope.launch { dispatcher.stopJoystick() }
        } else {
            val delayChanged = prevMoveCfg != null &&
                prevMoveCfg.circularMovementDelayMs != moveCfg.circularMovementDelayMs
            syncWasdMacroLoop(restartTimerIfRunning = delayChanged)
        }
        customCursorEngine.configure(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            customCursorEnabled = customCursorEnabledPref,
            preventDuplicateCursors = preventDuplicateCursorsPref,
            cursorSpeed = customCursorSpeedPref,
            customStartXRatio = customCursorStartXRatioPref,
            customStartYRatio = customCursorStartYRatioPref
        )
        syncSystemCursorVisibility()
        refreshGrabDiagnostics()
        emitCursorSnapshot()
        updateDiagnostics { it.copy(processingRateHz = effectiveRate) }
    }

    fun setProcessingRateHz(rateHz: Int) {
        val clamped = rateHz.coerceIn(
            com.example.data.model.AppPreferences.MIN_PROCESSING_RATE_HZ,
            com.example.data.model.AppPreferences.MAX_PROCESSING_RATE_HZ
        )
        mouseProcessingRateHz = clamped
        highPollingMode = clamped >= 250
        updateDiagnostics { it.copy(processingRateHz = clamped) }
    }

    fun getProcessingRateHz(): Int = mouseProcessingRateHz

    fun setHidePointerInViewMode(enabled: Boolean) {
        hidePointerInViewMode = enabled
        syncSystemCursorVisibility()
        refreshGrabDiagnostics()
        emitCursorSnapshot()
    }

    fun updateDeviceFilters(keyboardEvdevPath: String?, mouseEvdevPath: String?) {
        val prevKb = preferredKeyboardPath
        val prevMouse = preferredMousePath
        preferredKeyboardPath = keyboardEvdevPath?.takeIf { it.isNotBlank() }
        preferredMousePath = mouseEvdevPath?.takeIf { it.isNotBlank() }
        if (prevMouse != preferredMousePath || prevKb != preferredKeyboardPath) {
            grabFailureCount.set(0)
            kbGrabFailureCount.set(0)
            if (isCaptureRunning && isGameInForeground) {
                updateMouseGrab(true)
            }
        }
    }

    fun updateConnectionStatus(keyboardConnected: Boolean, mouseConnected: Boolean) {
        updateDiagnostics {
            it.copy(
                keyboardConnected = keyboardConnected,
                mouseConnected = mouseConnected
            )
        }
    }

    fun setNextInputCaptureListener(
        listener: ((Int, String) -> Unit)?,
        allowMouseMove: Boolean = true
    ) {
        captureMoveAccum = 0
        captureAllowMouseMove = allowMouseMove
        nextInputCaptureListener = listener
        if (listener != null) {
            stopWasdMacroLoop()
            keyboardState.clearAll()
            commandScope.launch {
                dispatcher.pointerUp(InputDispatcher.OWNER_CURSOR_CLICK)
            }
            if (captureJob?.isActive != true && dispatcher.canInjectLive) {
                startEvdevReaderOnly()
            }
        }
    }

    fun setEditOverlayActive(active: Boolean) {
        isEditOverlayActive = active
        if (active) {
            safeReleaseAllPointers()
            customCursorEngine.setEditOverlayActive(true)
            setMouseMode(MouseControlMode.CURSOR_VISIBLE)
            syncAribWatcher()
        } else {
            captureAllowMouseMove = true
            nextInputCaptureListener = null
            commandScope.launch {
                dispatcher.pointerUp(InputDispatcher.OWNER_CURSOR_CLICK)
            }
            customCursorEngine.setEditOverlayActive(false)
            syncSystemCursorVisibility()
            emitCursorSnapshot()
            lastPhysicalInputMs = clockMs()
            syncAribWatcher()
        }
    }

    fun setGameInForeground(inForeground: Boolean) {
        val prev = isGameInForeground
        isGameInForeground = inForeground
        // Flip the hard safety gate FIRST so no queued coroutine or active loop can fire another tap.
        dispatcher.setInjectionAllowed(inForeground)
        if (!inForeground && prev) {
            syncAribWatcher()
            stopWasdMacroLoop()
            updateMouseGrab(false)
            keyboardState.clearAll()
            synchronized(lastCooldownTriggerMsByOwner) { lastCooldownTriggerMsByOwner.clear() }
            viewAimEngine.clearPendingDeltas()
            isScopeSwitched = false
            scopeToggleLatched = false
            viewPressDelaySatisfied = false
            viewHoldKeyActive = false
            clearFireViewStateLocked()
            clearFreeLookStateLocked()
            viewMoveSeq.incrementAndGet()
            viewIdleJob?.cancel()
            viewTrailingFlushJob?.cancel()
            dispatcher.stopAll()
            viewAimEngine.resetAnchor()
            syncSystemCursorVisibility()
            emitCursorSnapshot()
            updateDiagnostics {
                it.copy(
                    activeSlots = dispatcher.activeSlotCount(),
                    heldKeyCount = 0,
                    lastRawEvent = "Paused — outside selected game"
                )
            }
        } else if (!inForeground) {
            // Even on repeated false calls (e.g., screen off while already transitioning), ensure all loops are stopped.
            syncAribWatcher()
            stopWasdMacroLoop()
            updateMouseGrab(false)
            viewIdleJob?.cancel()
            viewTrailingFlushJob?.cancel()
            viewHoldKeyActive = false
            clearFireViewStateLocked()
            clearFreeLookStateLocked()
            viewMoveSeq.incrementAndGet()
            keyboardState.clearAll()
            dispatcher.stopAll()
        } else if (inForeground && !prev) {
            grabFailureCount.set(0)
            kbGrabFailureCount.set(0)
            viewAimEngine.resetAnchor()
            lastPhysicalInputMs = clockMs()
            if (isCaptureRunning) {
                updateMouseGrab(true)
            }
            syncSystemCursorVisibility()
            refreshGrabDiagnostics()
            emitCursorSnapshot()
            syncAribWatcher()
            updateDiagnostics {
                it.copy(lastRawEvent = "Active — selected game in foreground")
            }
        }
    }

    fun onDeviceDisconnected(device: InputDeviceInfo) {
        val devKey = device.evdevPath ?: device.descriptor
        synDelimitedDevices.remove(devKey)
        val (releasedKeys, joyVec) = keyboardState.onDeviceDisconnected(devKey)
        // Also clear default bucket if key events came without device path (direct KeyEvent path)
        val (defaultReleased, finalVec) = if (releasedKeys.isEmpty()) {
            keyboardState.onDeviceDisconnected(KeyboardStateManager.DEFAULT_DEVICE_ID)
        } else {
            emptyList<Int>() to joyVec
        }
        val allReleased = releasedKeys + defaultReleased
        allReleased.forEach { code ->
            releaseMappingsForKeyCode(code)
        }
        if (device.isKeyboard) {
            applyJoystickVector(finalVec)
            syncWasdMacroLoop()
        }
        val viewCfgDisc = activeViewConfig()
        val viewBindCodeDisc = viewCfgDisc?.inputBindingCode ?: KeyLabelMapper.CODE_MOUSE_MOVE
        val fireViewCodeDisc = fireViewTriggerCode
        if (fireViewActive && (device.isMouse || (fireViewCodeDisc != 0 && allReleased.contains(fireViewCodeDisc)))) {
            deactivateFireView(resumeView = false)
        }
        val freeLookCodeDisc = freeLookTriggerCode
        if ((freeLookActive || freeLookDesired) &&
            (device.isMouse || (freeLookCodeDisc != 0 && allReleased.contains(freeLookCodeDisc)))
        ) {
            deactivateFreeLook(resumeView = false)
        }
        if (device.isMouse || (viewBindCodeDisc != 0 && viewBindCodeDisc != KeyLabelMapper.CODE_MOUSE_MOVE && allReleased.contains(viewBindCodeDisc))) {
            viewHoldKeyActive = false
            viewMoveSeq.incrementAndGet()
            viewIdleJob?.cancel()
            viewTrailingFlushJob?.cancel()
            viewAimEngine.clearPendingDeltas()
            commandScope.launch {
                dispatcher.releaseViewPointer()
                if (!fireViewActive) {
                    emitFireViewFinger(false)
                }
            }
            viewPressDelaySatisfied = false
        }
        updateDiagnostics {
            it.copy(
                activeSlots = dispatcher.activeSlotCount(),
                heldKeyCount = keyboardState.heldCount(),
                lastRawEvent = "Device disconnected: ${device.name} (released ${allReleased.size} keys)"
            )
        }
    }

    fun onDeviceConnected(device: InputDeviceInfo) {
        grabFailureCount.set(0)
        kbGrabFailureCount.set(0)
        if (device.isMouse && isGameInForeground) {
            syncSystemCursorVisibility()
        }
        updateDiagnostics {
            it.copy(
                keyboardConnected = it.keyboardConnected || device.isKeyboard,
                mouseConnected = it.mouseConnected || device.isMouse,
                lastRawEvent = "Device connected: ${device.name}"
            )
        }
    }

    fun safeReleaseAllPointers(notifyUser: Boolean = false) {
        stopWasdMacroLoop()
        keyboardState.clearAll()
        synchronized(lastCooldownTriggerMsByOwner) { lastCooldownTriggerMsByOwner.clear() }
        viewAimEngine.clearPendingDeltas()
        isScopeSwitched = false
        scopeToggleLatched = false
        viewPressDelaySatisfied = false
        viewHoldKeyActive = false
        clearFireViewStateLocked()
        clearFreeLookStateLocked()
        viewMoveSeq.incrementAndGet()
        viewIdleJob?.cancel()
        viewTrailingFlushJob?.cancel()
        dispatcher.stopAll()
        viewAimEngine.resetAnchor()
        updateDiagnostics {
            it.copy(
                activeSlots = 0,
                heldKeyCount = 0,
                lastRawEvent = "All virtual pointers safely released"
            )
        }
        if (notifyUser) {
            emitStatusNotification(BridgeStatusNotificationKind.POINTERS_RESET)
        }
    }

    fun setMouseMode(mode: MouseControlMode) {
        val viewNode = activeViewNode()
        val displayPos = viewNode?.mouseDisplayPosition ?: MouseDisplayPosition.CENTER
        val res = mouseModeMachine.transitionTo(mode, displayPos)
        applyModeTransition(res)
    }

    fun toggleMouseMode(bypassDebounce: Boolean = false) {
        val viewNode = activeViewNode()
        val displayPos = viewNode?.mouseDisplayPosition ?: MouseDisplayPosition.CENTER
        val res = mouseModeMachine.toggleViewAndCursor(clockMs(), displayPos, bypassDebounce)
        applyModeTransition(res)
    }

    fun toggleMousePickMode(bypassDebounce: Boolean = false) {
        val viewNode = activeViewNode()
        val displayPos = viewNode?.mouseDisplayPosition ?: MouseDisplayPosition.CENTER
        val res = mouseModeMachine.toggleMousePick(clockMs(), displayPos, bypassDebounce)
        applyModeTransition(res)
    }

    private fun applyModeTransition(res: ModeTransitionResult) {
        if (res.clearPendingDeltas) {
            clearFireViewStateLocked()
            clearFreeLookStateLocked()
            viewAimEngine.clearPendingDeltas()
            viewPressDelaySatisfied = false
        }
        if (res.releaseViewPointer) {
            viewIdleJob?.cancel()
            clearFireViewStateLocked()
            clearFreeLookStateLocked()
            dispatcher.releaseFireView()
            dispatcher.releaseFreeLook()
            dispatcher.releaseViewPointer()
        }
        if (res.resetViewAnchor) {
            viewAimEngine.resetAnchor()
        }
        val viewCfg = activeViewConfig()
        val displayPos = viewCfg?.mouseDisplayPosition ?: MouseDisplayPosition.CENTER
        val snap = customCursorEngine.onModeChanged(
            newMode = res.newMode,
            restorePosition = displayPos,
            lastHiddenX = res.cursorRestoreXRatio,
            lastHiddenY = res.cursorRestoreYRatio
        )
        syncSystemCursorVisibility()
        customCursorListener?.invoke(snap)
        refreshGrabDiagnostics(res)
        if (res.changed) {
            onMouseModeChanged(res.newMode)
        }
    }

    private fun refreshGrabDiagnostics(transition: ModeTransitionResult? = null) {
        val mode = mouseModeMachine.mode
        val osCursorHidden = customCursorEngine.snapshot().systemCursorState.isHiddenConfirmed
        val grabStatus = if (mode == MouseControlMode.VIEW_LOCKED) {
            if (!hidePointerInViewMode) {
                PointerGrabStatus.DISABLED_BY_USER
            } else if (osCursorHidden) {
                PointerGrabStatus.ACTIVE_ROOT_GRAB
            } else {
                privilegeManager.evaluatePointerGrabStatus(hidePointerInViewMode)
            }
        } else {
            PointerGrabStatus.IDLE
        }
        val grabBinaryMissing = hasMissingMouseGrabBinary()
        val warning = when {
            grabBinaryMissing ->
                "libmousegrab.so missing — APK lacks NDK mouse grab; mouse conflict will persist."
            mode == MouseControlMode.VIEW_LOCKED && grabStatus.isWarning -> when (grabStatus) {
                PointerGrabStatus.UNAVAILABLE_SHIZUKU ->
                    "Cursor hiding blocked under Shizuku — game stays focused."
                PointerGrabStatus.UNAVAILABLE_PERMISSION ->
                    "Exclusive grab unavailable — game stays focused."
                else -> null
            }
            else -> null
        }
        updateDiagnostics { cur ->
            cur.copy(
                mouseMode = mode,
                grabStatus = grabStatus,
                grabWarning = warning,
                isMouseGrabBinaryMissing = grabBinaryMissing,
                isMultiTouchReady = dispatcher.isServerReady,
                backendName = dispatcher.activeBackendLabel,
                activeSlots = dispatcher.activeSlotCount(),
                heldKeyCount = keyboardState.heldCount(),
                lastCursorXRatio = transition?.cursorRestoreXRatio ?: cur.lastCursorXRatio,
                lastCursorYRatio = transition?.cursorRestoreYRatio ?: cur.lastCursorYRatio
            )
        }
    }

    private fun hasMissingMouseGrabBinary(): Boolean {
        val ctx = appContext ?: return false
        val nativeDir = ctx.applicationInfo?.nativeLibraryDir ?: return true
        val binFile = File(nativeDir, "libmousegrab.so")
        return !binFile.exists() || !binFile.canExecute()
    }

    fun startCapture(restartNotice: BridgeStatusNotificationKind? = null) {
        val noticeToDeliver = restartNotice ?: pendingRestartNoticeKind
        pendingRestartNoticeKind = null
        grabFailureCount.set(0)
        kbGrabFailureCount.set(0)
        lastPhysicalInputMs = clockMs()
        stopCaptureInternal(keepForeground = isGameInForeground)
        syncAribWatcher()
        val engine = privilegeManager.status.value.activeEngine
        if (engine != ActiveEngineState.ROOT_READY && engine != ActiveEngineState.SHIZUKU_READY) {
            updateDiagnostics {
                InputBridgeDiagnostics(
                    isCapturing = false,
                    isMultiTouchReady = false,
                    backendName = "Unavailable",
                    mouseMode = mouseModeMachine.mode,
                    grabStatus = PointerGrabStatus.UNAVAILABLE_PERMISSION,
                    grabWarning = "Enable Root or Shizuku for live input injection.",
                    keyboardConnected = it.keyboardConnected,
                    mouseConnected = it.mouseConnected,
                    lastRawEvent = "Engine not active — enable Root or Shizuku",
                    lastError = "No privileged backend available."
                )
            }
            return
        }

        captureJob = scope.launch {
            val serverOk = dispatcher.startServer()
            ensureActive()
            val backend = dispatcher.activeBackendLabel
            if (!serverOk) {
                updateDiagnostics {
                    it.copy(
                        isCapturing = false,
                        isMultiTouchReady = false,
                        backendName = backend,
                        lastError = dispatcher.lastError ?: "MultiTouch daemon failed to start."
                    )
                }
                return@launch
            }

            val proc = privilegeManager.openPrivilegedStreamProcess("getevent -l")
            if (proc == null) {
                updateDiagnostics {
                    it.copy(
                        isCapturing = false,
                        isMultiTouchReady = true,
                        backendName = backend,
                        lastError = "Failed to launch getevent stream."
                    )
                }
                return@launch
            }
            if (!isActive) {
                runCatching { proc.destroy() }
                return@launch
            }
            captureProcess = proc
            isCaptureRunning = true
            if (isGameInForeground) {
                updateMouseGrab(true)
            }
            syncSystemCursorVisibility()
            refreshGrabDiagnostics()
            emitCursorSnapshot()
            updateDiagnostics {
                it.copy(
                    isCapturing = true,
                    isMultiTouchReady = true,
                    backendName = backend,
                    lastRawEvent = "Ready on $backend",
                    lastError = null
                )
            }
            if (noticeToDeliver != null) {
                emitStatusNotification(noticeToDeliver)
            }

            readEvdevStream(proc).onFailure { err ->
                updateDiagnostics {
                    it.copy(
                        isCapturing = false,
                        lastError = err.message ?: "Stream stopped"
                    )
                }
            }
            if (captureProcess === proc) {
                isCaptureRunning = false
                updateMouseGrab(false)
            }
            updateDiagnostics { it.copy(isCapturing = false) }
        }
    }

    private fun startEvdevReaderOnly() {
        captureJob = scope.launch {
            val proc = privilegeManager.openPrivilegedStreamProcess("getevent -l") ?: return@launch
            if (!isActive) {
                runCatching { proc.destroy() }
                return@launch
            }
            captureProcess = proc
            readEvdevStream(proc)
        }
    }

    private fun readEvdevStream(proc: Process): Result<Unit> = runCatching {
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                synchronized(evdevLock) {
                    if (!shouldSkipObservedLine(line)) {
                        processEvdevLine(line)
                    }
                }
            }
        }
    }

    private fun shouldSkipObservedLine(line: String): Boolean {
        val grabbed = activeGrabbedPath
        if (grabbed != null && line.startsWith("$grabbed:")) return true
        val kbGrabbed = activeKeyboardGrabbedPath
        if (kbGrabbed != null && line.startsWith("$kbGrabbed:")) return true
        return false
    }

    @Synchronized
    internal fun updateKeyboardGrab(grab: Boolean) {
        val path = if (grab) {
            preferredKeyboardPath?.takeIf { it.isNotBlank() }
                ?: autoKeyboardPathProvider?.invoke()?.takeIf { it.isNotBlank() }
        } else null
        // Already grabbing this keyboard: leave it alone so held keys are never dropped or stuck on mouse restarts.
        if (path != null && keyboardGrab != null && path == requestedKeyboardPath) return
        val prevRequestedPath = requestedKeyboardPath
        requestedKeyboardPath = path

        val oldProc = keyboardGrab
        keyboardGrab = null
        activeKeyboardGrabbedPath = null
        runCatching { oldProc?.outputStream?.close() }
        runCatching { oldProc?.destroy() }
        if (prevRequestedPath != null && prevRequestedPath != path && grab) {
            synchronized(evdevLock) {
                if (keyboardState.hasKeysForDevice(prevRequestedPath)) {
                    handleSynDropped(prevRequestedPath)
                }
            }
        }
        if (path == null) {
            if (grab) kbGrabFailureCount.incrementAndGet()
            return
        }

        val resolvedMouse = preferredMousePath?.takeIf { it.isNotBlank() }
            ?: autoMousePathProvider?.invoke()?.takeIf { it.isNotBlank() }
        if (!isValidEvdevPath(path) || path == preferredMousePath || path == resolvedMouse) {
            kbGrabFailureCount.incrementAndGet()
            return
        }

        val dir = appContext?.applicationInfo?.nativeLibraryDir ?: run {
            kbGrabFailureCount.incrementAndGet()
            return
        }
        val binFile = File(dir, "libmousegrab.so")
        if (!binFile.exists() || !binFile.canExecute()) {
            kbGrabFailureCount.incrementAndGet()
            return
        }

        val proc = privilegeManager.openPrivilegedStreamProcess(
            "exec '${binFile.absolutePath}' '$path'"
        ) ?: run {
            kbGrabFailureCount.incrementAndGet()
            return
        }
        keyboardGrab = proc
        scope.launch(Dispatchers.IO) {
            var kbGrabConfirmed = false
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    reader.forEachLine { line ->
                        when {
                            line.startsWith("GRABBED:") -> {
                                val confirmed = line.removePrefix("GRABBED:").trim()
                                if (confirmed == path) {
                                    kbGrabConfirmed = true
                                    kbGrabFailureCount.set(0)
                                    activeKeyboardGrabbedPath = confirmed
                                    Log.i(TAG, "Exclusive keyboard EVIOCGRAB active on $confirmed")
                                }
                            }
                            line.startsWith("open:") || line.startsWith("grab:") -> {
                                Log.w(TAG, "keyboard grab error: ${line.trim()}")
                            }
                            else -> {
                                synchronized(evdevLock) { processEvdevLine(line) }
                            }
                        }
                    }
                }
            }
            if (keyboardGrab === proc) {
                keyboardGrab = null
                activeKeyboardGrabbedPath = null
                requestedKeyboardPath = null
                if (!kbGrabConfirmed) {
                    kbGrabFailureCount.incrementAndGet()
                }
                synchronized(evdevLock) {
                    if (keyboardState.hasKeysForDevice(path)) handleSynDropped(path)
                }
            }
        }
    }

    @Synchronized
    internal fun updateMouseGrab(grab: Boolean) {
        updateKeyboardGrab(grab)
        grabJob?.cancel()
        grabJob = null
        val oldProc = grabProcess
        grabProcess = null
        runCatching { oldProc?.outputStream?.close() }
        runCatching { oldProc?.destroy() }
        val wasGrabbed = activeGrabbedPath != null
        activeGrabbedPath = null

        if (!grab) {
            if (wasGrabbed && isGameInForeground) {
                syncSystemCursorVisibility()
                refreshGrabDiagnostics()
                emitCursorSnapshot()
            }
            return
        }

        val mouse = preferredMousePath?.takeIf { it.isNotBlank() }
            ?: autoMousePathProvider?.invoke()?.takeIf { it.isNotBlank() }
        if (mouse == null) {
            grabFailureCount.incrementAndGet()
            Log.w(TAG, "mousegrab skipped: no mouse evdev path resolved")
            updateDiagnostics {
                it.copy(lastError = "No mouse evdev device selected for exclusive grab.")
            }
            return
        }
        if (!isValidEvdevPath(mouse)) {
            grabFailureCount.incrementAndGet()
            Log.w(TAG, "mousegrab skipped: invalid evdev path '$mouse'")
            return
        }
        val ctx = appContext ?: run {
            grabFailureCount.incrementAndGet()
            return
        }
        val nativeDir = ctx.applicationInfo?.nativeLibraryDir ?: run {
            grabFailureCount.incrementAndGet()
            return
        }
        val binFile = File(nativeDir, "libmousegrab.so")
        if (!binFile.exists() || !binFile.canExecute()) {
            grabFailureCount.incrementAndGet()
            Log.w(TAG, "libmousegrab.so not bundled at ${binFile.absolutePath}; using getevent observer")
            updateDiagnostics {
                it.copy(
                    isMouseGrabBinaryMissing = true,
                    grabWarning = "libmousegrab.so missing — APK lacks NDK mouse grab; mouse conflict will persist.",
                    cursorStatusMessage = "libmousegrab.so not bundled in this build — build with NDK/CMake for EVIOCGRAB."
                )
            }
            return
        }

        val binPath = binFile.absolutePath
        val proc = privilegeManager.openPrivilegedStreamProcess("exec '$binPath' '$mouse'")
        if (proc == null) {
            grabFailureCount.incrementAndGet()
            Log.w(TAG, "mousegrab failed to launch privileged process")
            updateDiagnostics {
                it.copy(lastError = "Failed to launch mousegrab process.")
            }
            return
        }
        grabProcess = proc
        grabJob = scope.launch(Dispatchers.IO) {
            val errReaderJob = launch(Dispatchers.IO) {
                runCatching {
                    BufferedReader(InputStreamReader(proc.errorStream)).use { errReader ->
                        while (true) {
                            val errLine = errReader.readLine() ?: break
                            if (errLine.isNotBlank()) {
                                Log.w(TAG, "mousegrab stderr: $errLine")
                            }
                        }
                    }
                }
            }
            var grabError: String? = null
            var grabConfirmed = false
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        when {
                            line.startsWith("GRABBED:") -> {
                                val confirmed = line.removePrefix("GRABBED:").trim()
                                if (confirmed == mouse) {
                                    grabConfirmed = true
                                    grabFailureCount.set(0)
                                    activeGrabbedPath = confirmed
                                    Log.i(TAG, "Exclusive EVIOCGRAB active on $confirmed")
                                    customCursorEngine.updateSystemCursorState(
                                        SystemCursorState.HIDDEN_PRIVILEGED,
                                        "OS mouse grabbed via EVIOCGRAB ($confirmed)"
                                    )
                                    refreshGrabDiagnostics()
                                    emitCursorSnapshot()
                                }
                            }
                            line.startsWith("open:") || line.startsWith("grab:") -> {
                                grabError = line.trim()
                                Log.w(TAG, "mousegrab error: $grabError")
                                activeGrabbedPath = null
                                updateDiagnostics {
                                    it.copy(
                                        lastError = "mousegrab $grabError",
                                        cursorStatusMessage = "Mouse grab failed ($grabError)"
                                    )
                                }
                            }
                            else -> {
                                synchronized(evdevLock) {
                                    processEvdevLine(line)
                                }
                            }
                        }
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "mousegrab stream ended: ${err.message}")
            }
            errReaderJob.cancel()
            if (grabProcess === proc) {
                grabProcess = null
                if (!grabConfirmed) {
                    grabFailureCount.incrementAndGet()
                }
                if (activeGrabbedPath == mouse) {
                    activeGrabbedPath = null
                    if (isGameInForeground) {
                        syncSystemCursorVisibility()
                        refreshGrabDiagnostics()
                        emitCursorSnapshot()
                    }
                } else if (grabError != null) {
                    refreshGrabDiagnostics()
                }
            }
        }
    }

    fun stopCapture() {
        stopCaptureInternal(keepForeground = false)
        syncAribWatcher()
        dispatcher.setInjectionAllowed(false)
        dispatcher.setSystemCursorHidden(false)
        dispatcher.stopServer()
        updateDiagnostics {
            it.copy(
                isCapturing = false,
                isMultiTouchReady = false,
                activeSlots = 0,
                heldKeyCount = 0
            )
        }
    }

    private fun stopCaptureInternal(keepForeground: Boolean) {
        isCaptureRunning = false
        updateMouseGrab(false)
        if (!keepForeground) {
            isGameInForeground = false
            dispatcher.setInjectionAllowed(false)
        }
        viewIdleJob?.cancel()
        viewTrailingFlushJob?.cancel()
        synDelimitedDevices.clear()
        pendingCursorFrameSync = false
        rateWindowPackets = 0
        rateWindowStartNs = 0L
        measuredMouseHz = 0
        stopWasdMacroLoop()
        dispatcher.stopAll()
        keyboardState.clearAll()
        viewAimEngine.clearPendingDeltas()
        isScopeSwitched = false
        scopeToggleLatched = false
        viewPressDelaySatisfied = false
        viewHoldKeyActive = false
        clearFireViewStateLocked()
        clearFreeLookStateLocked()
        viewMoveSeq.incrementAndGet()
        captureJob?.cancel()
        captureJob = null
        runCatching { captureProcess?.destroy() }
        captureProcess = null
        updateDiagnostics { it.copy(isCapturing = false, activeSlots = 0, heldKeyCount = 0, observedMouseHz = 0) }
    }

    fun onCapturedMouseDelta(dx: Float, dy: Float) {
        val listener = nextInputCaptureListener
        if (listener != null) {
            if (captureAllowMouseMove) {
                captureMoveAccum += (abs(dx) + abs(dy)).toInt()
                if (captureMoveAccum >= 18) {
                    nextInputCaptureListener = null
                    captureMoveAccum = 0
                    listener(KeyLabelMapper.CODE_MOUSE_MOVE, "Mouse-Move")
                }
            } else {
                val snap = customCursorEngine.applyDelta(dx, dy)
                customCursorListener?.invoke(snap)
            }
            return
        }
        if (!isGameInForeground) return
        if (dx != 0f || dy != 0f) {
            markPhysicalInputActivity()
        }
        if (isViewAimTriggeredNow()) {
            viewAimEngine.accumulateDelta(dx, dy)
            flushMouseLookIfReady()
        } else {
            val snap = customCursorEngine.applyDelta(dx, dy)
            customCursorListener?.invoke(snap)
        }
    }

    fun onDirectKeyEvent(
        keyCode: Int,
        isDown: Boolean,
        deviceId: String = KeyboardStateManager.DEFAULT_DEVICE_ID
    ) {
        val listener = nextInputCaptureListener
        if (listener != null && isDown) {
            nextInputCaptureListener = null
            captureMoveAccum = 0
            listener(keyCode, KeyLabelMapper.labelForKeyCode(keyCode))
            return
        }
        if (!isGameInForeground) return
        markPhysicalInputActivity()
        if (isDown) handleKeyDown(keyCode, deviceId) else handleKeyUp(keyCode, deviceId)
    }

    fun processEvdevLine(line: String) {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 4) return
        val devicePath = parts[0].removeSuffix(":")
        val evType = parts[1]
        val evCode = parts[2]
        val evVal = parts[3]

        val captureCb = nextInputCaptureListener
        if (captureCb != null) {
            when (evType) {
                "EV_KEY" -> if (isEvKeyDown(evVal)) {
                    val code = EvdevKeyMap.keyCodeFromEvdevName(evCode) ?: return
                    nextInputCaptureListener = null
                    captureMoveAccum = 0
                    captureCb(code, KeyLabelMapper.labelForKeyCode(code))
                } else if (isEvKeyUp(evVal)) {
                    val code = EvdevKeyMap.keyCodeFromEvdevName(evCode)
                    if (code == KeyLabelMapper.CODE_MOUSE_LEFT) {
                        val snap = customCursorEngine.snapshot()
                        commandScope.launch {
                            dispatcher.pointerUp(InputDispatcher.OWNER_CURSOR_CLICK, snap.xPx, snap.yPx)
                        }
                    }
                }
                "EV_REL" -> {
                    val raw = parseEvdevValue(evVal) ?: return
                    when (evCode) {
                        "REL_WHEEL", "REL_WHEEL_HI_RES" -> if (raw != 0) {
                            val code = if (raw > 0) KeyLabelMapper.CODE_SCROLL_UP else KeyLabelMapper.CODE_SCROLL_DOWN
                            nextInputCaptureListener = null
                            captureMoveAccum = 0
                            captureCb(code, KeyLabelMapper.labelForKeyCode(code))
                        }
                        "REL_X", "REL_Y" -> {
                            if (captureAllowMouseMove) {
                                captureMoveAccum += abs(raw)
                                if (captureMoveAccum >= 18) {
                                    nextInputCaptureListener = null
                                    captureMoveAccum = 0
                                    captureCb(KeyLabelMapper.CODE_MOUSE_MOVE, "Mouse-Move")
                                }
                            } else {
                                val dx = if (evCode == "REL_X") raw.toFloat() else 0f
                                val dy = if (evCode == "REL_Y") raw.toFloat() else 0f
                                val snap = customCursorEngine.applyDelta(dx, dy)
                                customCursorListener?.invoke(snap)
                            }
                        }
                    }
                }
            }
            return
        }

        if (!isGameInForeground) return

        when (evType) {
            "EV_KEY" -> {
                val isMouseBtn = evCode.startsWith("BTN_")
                if (isMouseBtn && preferredMousePath != null && devicePath != preferredMousePath) return
                if (!isMouseBtn && preferredKeyboardPath != null && devicePath != preferredKeyboardPath) return

                val androidCode = EvdevKeyMap.keyCodeFromEvdevName(evCode) ?: return
                markPhysicalInputActivity()
                // Explicitly ignore kernel key-repeat events (REPEAT / 00000002 / 2)
                val isDown = isEvKeyDown(evVal)
                val isUp = isEvKeyUp(evVal)
                if (!isDown && !isUp) return
                recordEvent("$evCode ${if (isDown) "DOWN" else "UP"}")
                if (isDown) handleKeyDown(androidCode, devicePath) else handleKeyUp(androidCode, devicePath)
            }
            "EV_REL" -> {
                mouseDevicePaths.add(devicePath)
                if (preferredMousePath != null && devicePath != preferredMousePath) return
                val raw = parseEvdevValue(evVal) ?: return
                val deferToSyn = synDelimitedDevices.contains(devicePath)
                when (evCode) {
                    "REL_X" -> {
                        if (raw != 0) markPhysicalInputActivity()
                        handleRelativeMouseDelta(raw.toFloat(), 0f, deferFlushToSyn = deferToSyn)
                    }
                    "REL_Y" -> {
                        if (raw != 0) markPhysicalInputActivity()
                        handleRelativeMouseDelta(0f, raw.toFloat(), deferFlushToSyn = deferToSyn)
                    }
                    "REL_WHEEL", "REL_WHEEL_HI_RES" -> if (raw != 0) {
                        markPhysicalInputActivity()
                        val scrollCode = if (raw > 0) KeyLabelMapper.CODE_SCROLL_UP else KeyLabelMapper.CODE_SCROLL_DOWN
                        recordEvent("WHEEL ${if (raw > 0) "UP" else "DOWN"}")
                        handleKeyDown(scrollCode, devicePath)
                        handleKeyUp(scrollCode, devicePath)
                    }
                }
            }
            "EV_ABS" -> {
                // Support virtualized/tablet/OTG mice that report ABS_X / ABS_Y instead of EV_REL.
                if (evCode != "ABS_X" && evCode != "ABS_Y") return
                if (preferredMousePath != null && devicePath != preferredMousePath) return
                val absVal = parseEvdevValue(evVal) ?: return
                mouseDevicePaths.add(devicePath)
                val deferToSyn = synDelimitedDevices.contains(devicePath)
                if (evCode == "ABS_X") {
                    val prev = lastAbsXByDevice.put(devicePath, absVal)
                    if (prev != null) {
                        val dx = (absVal - prev).coerceIn(-250, 250)
                        if (dx != 0) {
                            markPhysicalInputActivity()
                            handleRelativeMouseDelta(dx.toFloat(), 0f, deferFlushToSyn = deferToSyn)
                        }
                    }
                } else {
                    val prev = lastAbsYByDevice.put(devicePath, absVal)
                    if (prev != null) {
                        val dy = (absVal - prev).coerceIn(-250, 250)
                        if (dy != 0) {
                            markPhysicalInputActivity()
                            handleRelativeMouseDelta(0f, dy.toFloat(), deferFlushToSyn = deferToSyn)
                        }
                    }
                }
            }
            "EV_SYN" -> {
                when (evCode) {
                    "SYN_DROPPED" -> handleSynDropped(devicePath)
                    "SYN_REPORT" -> {
                        if (mouseDevicePaths.contains(devicePath) || preferredMousePath == devicePath) {
                            synDelimitedDevices.add(devicePath)
                            recordMouseSynPacket()
                        }
                        if (pendingCursorFrameSync) {
                            pendingCursorFrameSync = false
                            val snap = customCursorEngine.snapshot()
                            customCursorListener?.invoke(snap)
                            dispatchCoalescedCursorClickMove(snap.xPx, snap.yPx)
                        }
                        if (viewAimEngine.hasPendingDelta()) {
                            flushMouseLookIfReady()
                        }
                    }
                }
            }
        }
    }

    private fun isEvKeyDown(rawVal: String): Boolean =
        rawVal == "DOWN" || rawVal == "1" || rawVal == "00000001"

    private fun isEvKeyUp(rawVal: String): Boolean =
        rawVal == "UP" || rawVal == "0" || rawVal == "00000000"

    private fun parseEvdevValue(rawText: String): Int? {
        return runCatching { rawText.toLong(16).toInt() }.getOrNull()
            ?: rawText.toIntOrNull()
    }

    private fun currentClockNs(): Long =
        if (usesWallClock) System.nanoTime() else clockMs() * 1_000_000L

    private fun recordMouseSynPacket() {
        val nowNs = currentClockNs()
        if (rateWindowStartNs == 0L) {
            rateWindowStartNs = nowNs
            rateWindowPackets = 1
            return
        }
        rateWindowPackets++
        val elapsedNs = nowNs - rateWindowStartNs
        if (elapsedNs >= 250_000_000L) {
            val hz = ((rateWindowPackets.toLong() * 1_000_000_000L) / elapsedNs).toInt().coerceIn(0, 8000)
            measuredMouseHz = hz
            rateWindowStartNs = nowNs
            rateWindowPackets = 0
        }
    }

    private fun dispatchCoalescedCursorClickMove(xPx: Float, yPx: Float) {
        if (dispatcher.slotAllocator.get(InputDispatcher.OWNER_CURSOR_CLICK) == null) return
        if (!cursorDragInFlight.compareAndSet(false, true)) return
        commandScope.launch {
            try {
                if (!isGameInForeground) return@launch
                val snap = customCursorEngine.snapshot()
                dispatcher.pointerMove(InputDispatcher.OWNER_CURSOR_CLICK, snap.xPx, snap.yPx)
            } finally {
                cursorDragInFlight.set(false)
            }
        }
    }

    private fun handleRelativeMouseDelta(
        dx: Float,
        dy: Float,
        deferFlushToSyn: Boolean = false
    ) {
        if (isViewAimTriggeredNow()) {
            viewAimEngine.accumulateDelta(dx, dy)
            // Fuse REL_X + REL_Y of the same hardware packet before flushing at SYN_REPORT.
            if (!deferFlushToSyn) {
                flushMouseLookIfReady()
            }
        } else {
            val snap = customCursorEngine.applyDelta(dx, dy)
            if (deferFlushToSyn) {
                pendingCursorFrameSync = true
            } else {
                pendingCursorFrameSync = false
                customCursorListener?.invoke(snap)
                dispatchCoalescedCursorClickMove(snap.xPx, snap.yPx)
            }
        }
    }

    /**
     * Checks whether mouse movement should drive FPS View camera right now.
     * Supports default continuous Mouse-Move in VIEW_LOCKED mode as well as
     * manually captured button/key bindings (hold that button/key to steer View
     * while keeping WASD on Slot 0 completely uninterrupted).
     * Automatically guards legacy nodes where the mode-toggle hotkey was mistakenly
     * copied into inputBindingCode/inputBindingLabel.
     */
    private fun isViewAimTriggeredNow(): Boolean {
        if (isEditOverlayActive) return false
        if (fireViewActive || freeLookActive) return true
        if (!mouseModeMachine.isViewAimActive) return false
        val cfg = activeViewConfig() ?: return true
        val bindCode = cfg.inputBindingCode
        val bindLabel = cfg.inputBindingLabel
        val toggleLabel = activeViewNode()?.switchMouseHotkey.orEmpty()
        val isUnboundOrLegacyToggle = bindCode == 0 ||
            bindCode == KeyLabelMapper.CODE_MOUSE_MOVE ||
            bindCode == modeToggleKeyCode ||
            (toggleLabel.isNotBlank() && bindLabel.equals(toggleLabel, ignoreCase = true))
        return if (isUnboundOrLegacyToggle) true else viewHoldKeyActive
    }

    /**
     * Per-device SYN_DROPPED recovery:
     *   - If a high-polling mouse overflows its evdev ring buffer, ONLY clear pending mouse
     *     deltas and re-anchor Slot 1 (VIEW) — NEVER interrupt or release held WASD keys on Slot 0!
     *   - If a keyboard overflows, release ONLY keys owned by that specific device path.
     */
    private fun handleSynDropped(devicePath: String? = null) {
        val isMouseRelated = devicePath != null &&
            (mouseDevicePaths.contains(devicePath) || (preferredMousePath != null && devicePath == preferredMousePath))
        val isMouseOnlyDrop = isMouseRelated &&
            (!keyboardState.hasKeysForDevice(devicePath) || mouseModeMachine.isViewAimActive)

        if (isMouseOnlyDrop) {
            viewMoveSeq.incrementAndGet()
            viewIdleJob?.cancel()
            viewTrailingFlushJob?.cancel()
            viewAimEngine.clearPendingDeltas()
            val keepFiring = fireViewActive
            val keepFreeLook = !keepFiring && freeLookActive
            viewAimEngine.resetAnchor()
            commandScope.launch {
                if (keepFiring && isGameInForeground) {
                    val (fx, fy) = viewAimEngine.defaultAnchor()
                    if (dispatcher.switchViewToFireView(fx, fy)) {
                        emitFireViewFinger(true, fx, fy, forFireHold = true)
                    } else {
                        emitFireViewFinger(false)
                    }
                } else if (keepFreeLook && isGameInForeground) {
                    val (ex, ey) = viewAimEngine.defaultAnchor()
                    dispatcher.switchToFreeLook(ex, ey)
                    emitFireViewFinger(false)
                } else {
                    dispatcher.releaseFireView()
                    dispatcher.releaseFreeLook()
                    dispatcher.releaseViewPointer()
                    emitFireViewFinger(false)
                }
            }
            updateDiagnostics {
                it.copy(
                    synDroppedCount = it.synDroppedCount + 1,
                    activeSlots = dispatcher.activeSlotCount(),
                    heldKeyCount = keyboardState.heldCount(),
                    lastRawEvent = "SYN_DROPPED on mouse ($devicePath) — WASD preserved"
                )
            }
            return
        }

        val (clearedKeys, updatedVec) = if (devicePath != null && keyboardState.hasKeysForDevice(devicePath)) {
            keyboardState.onDeviceDisconnected(devicePath)
        } else {
            keyboardState.onSynDropped()
        }
        clearedKeys.forEach { releaseMappingsForKeyCode(it) }
        applyJoystickVector(updatedVec)
        syncWasdMacroLoop()
        if (devicePath == null || mouseDevicePaths.contains(devicePath)) {
            viewMoveSeq.incrementAndGet()
            viewIdleJob?.cancel()
            viewAimEngine.clearPendingDeltas()
            commandScope.launch {
                dispatcher.releaseFireView()
                dispatcher.releaseFreeLook()
                dispatcher.releaseViewPointer()
                emitFireViewFinger(false)
            }
            viewAimEngine.resetAnchor()
        }
        updateDiagnostics {
            it.copy(
                synDroppedCount = it.synDroppedCount + 1,
                activeSlots = dispatcher.activeSlotCount(),
                heldKeyCount = keyboardState.heldCount(),
                lastRawEvent = "SYN_DROPPED recovered (${clearedKeys.size} keys reset)"
            )
        }
    }

    private fun activeFpsViewNode(): KeyNode? =
        nodes.firstOrNull { it.enabled && it.componentType == ComponentType.FPS_VIEW }

    private fun activeFireViewNode(): KeyNode? =
        nodes.firstOrNull { it.enabled && it.componentType == ComponentType.FIRE_VIEW }

    private fun activeViewNode(): KeyNode? =
        activeFpsViewNode() ?: activeFireViewNode()

    private fun safeViewAnchorAvoidingFire(fireX: Float, fireY: Float): Pair<Float, Float> {
        val candidateX = 0.55f
        val candidateY = 0.44f
        val dx = candidateX - fireX
        val dy = candidateY - fireY
        return if ((dx * dx + dy * dy) < 0.015f) {
            val altY = if (fireY > 0.48f) 0.28f else 0.72f
            candidateX to altY
        } else {
            candidateX to candidateY
        }
    }

    private fun activeViewConfig(): FpsViewConfig? {
        val fpsNode = activeFpsViewNode()
        if (fpsNode != null) {
            return fpsNode.resolveControlConfig() as? FpsViewConfig
        }
        val fvNode = activeFireViewNode() ?: return null
        val fv = (fvNode.resolveControlConfig() as? FireViewConfig) ?: return null
        val (safeAnchorX, safeAnchorY) = safeViewAnchorAvoidingFire(fv.xRatio, fv.yRatio)
        return FpsViewConfig(
            sensitivityX = fv.sensitivityX,
            sensitivityY = fv.sensitivityY,
            invertX = fv.invertX,
            invertY = fv.invertY,
            mouseAcceleration = fv.mouseAcceleration,
            counterAcceleration = fv.counterAcceleration,
            smoothAimCurve = fv.smoothAimCurve,
            cameraSpeed = fv.cameraSpeed,
            preventViewFreeze = fv.preventViewFreeze,
            onlyReleaseAtEdge = fv.onlyReleaseAtEdge,
            customViewFrame = false,
            anchorXRatio = safeAnchorX,
            anchorYRatio = safeAnchorY,
            inputBindingCode = fv.viewInputCode,
            inputBindingLabel = fv.viewInputLabel,
            switchMouseHotkey = fv.switchMouseHotkey,
            resetViewHotkey = fv.resetViewHotkey,
            switchSensitivityHotkey = fv.switchSensitivityHotkey,
            switchSensitivityMode = fv.switchSensitivityMode,
            switchedSensitivityX = fv.switchedSensitivityX,
            switchedSensitivityY = fv.switchedSensitivityY,
            hidePointerInViewMode = fv.hidePointerInViewMode,
            mouseDisplayPosition = fv.mouseDisplayPosition
        )
    }

    private fun activeMovementNode(): KeyNode? =
        nodes.firstOrNull { it.enabled && it.componentType == ComponentType.JOYSTICK }

    private fun activeJoystickNode(): KeyNode? = activeMovementNode()

    private fun findFireViewNodeForKey(keyCode: Int, label: String): KeyNode? =
        nodes.firstOrNull { node ->
            if (!node.enabled || node.componentType != ComponentType.FIRE_VIEW) return@firstOrNull false
            val cfg = node.resolveControlConfig() as? FireViewConfig
            val targetCode = cfg?.hotkeyCode ?: node.hotkeyCode
            val targetLabel = cfg?.hotkeyLabel ?: node.hotkeyLabel
            (targetCode != 0 && targetCode == keyCode) ||
                (targetLabel.isNotBlank() && targetLabel.equals(label, ignoreCase = true))
        }

    private fun clearFireViewStateLocked() {
        fireViewSeq.incrementAndGet()
        fireViewActive = false
        activeFireViewShowsFinger = false
        fireViewTriggerCode = 0
        fireViewTriggerLabel = ""
        fireViewOwnerNode = null
        viewAimEngine.endFireViewHandoff()
        emitFireViewFinger(false)
    }

    private fun clearFreeLookStateLocked() {
        freeLookSeq.incrementAndGet()
        freeLookDesired = false
        freeLookToggleLatched = false
        freeLookActive = false
        freeLookTriggerCode = 0
        freeLookTriggerLabel = ""
        freeLookOwnerNode = null
        viewAimEngine.endFreeLookHandoff()
        customCursorEngine.setFreeLookActive(false)
    }

    private fun findFreeLookNodeForKey(keyCode: Int, label: String): KeyNode? =
        nodes.firstOrNull { node ->
            if (!node.enabled || node.componentType != ComponentType.FREE_LOOK) return@firstOrNull false
            val cfg = node.resolveControlConfig() as? FreeLookConfig
            val targetCode = cfg?.hotkeyCode ?: node.hotkeyCode
            val targetLabel = cfg?.hotkeyLabel ?: node.hotkeyLabel
            (targetCode != 0 && targetCode == keyCode) ||
                (targetLabel.isNotBlank() && targetLabel.equals(label, ignoreCase = true))
        }

    private fun findActiveFreeLookNode(): KeyNode? =
        nodes.firstOrNull { it.enabled && it.componentType == ComponentType.FREE_LOOK }

    private fun engageFreeLookOnAimAndSlot(node: KeyNode, resumeDeltaFlush: Boolean) {
        val cfg = (node.resolveControlConfig() as? FreeLookConfig)
            ?: FreeLookConfig(
                hotkeyCode = if (node.hotkeyCode != 0) node.hotkeyCode else KeyEvent.KEYCODE_ALT_LEFT,
                hotkeyLabel = node.hotkeyLabel.ifBlank { "L-Alt" },
                xRatio = node.xRatio,
                yRatio = node.yRatio
            )
        val effectiveUseViewSens = cfg.useViewSensitivity && (activeViewConfig() != null)
        val (eyeX, eyeY) = viewAimEngine.beginFreeLookHandoff(
            eyeXRatio = cfg.xRatio,
            eyeYRatio = cfg.yRatio,
            useViewSensitivity = effectiveUseViewSens,
            sensitivityX = cfg.sensitivityX,
            sensitivityY = cfg.sensitivityY,
            invertX = cfg.invertX,
            invertY = cfg.invertY,
            cameraSpeed = cfg.cameraSpeed,
            smoothAimCurve = cfg.smoothAimCurve,
            keepLookingAtEdge = cfg.keepLookingAtEdge,
            customDragBounds = cfg.customDragBounds,
            boundsLeft = cfg.boundsLeft,
            boundsTop = cfg.boundsTop,
            boundsRight = cfg.boundsRight,
            boundsBottom = cfg.boundsBottom
        )
        // Fire + View strictly preempts Free Look if currently firing; Free Look stays staged underneath.
        if (fireViewActive) {
            freeLookActive = false
            return
        }
        viewIdleJob?.cancel()
        viewTrailingFlushJob?.cancel()
        viewMoveSeq.incrementAndGet()
        freeLookActive = true
        val snap = customCursorEngine.setFreeLookActive(true)
        syncSystemCursorVisibility()
        customCursorListener?.invoke(snap)
        commandScope.launch {
            if (!isGameInForeground || !freeLookActive || fireViewActive) return@launch
            if (dispatcher.switchToFreeLook(eyeX, eyeY) { recordInjection() }) {
                emitFireViewFinger(false)
                if (resumeDeltaFlush && viewAimEngine.hasPendingDelta()) {
                    flushMouseLookIfReady()
                }
            }
        }
    }

    private fun activateFreeLook(node: KeyNode, triggerCode: Int, triggerLabel: String) {
        val cfg = (node.resolveControlConfig() as? FreeLookConfig)
            ?: FreeLookConfig(
                hotkeyCode = triggerCode,
                hotkeyLabel = triggerLabel,
                xRatio = node.xRatio,
                yRatio = node.yRatio
            )
        if (cfg.mode == FreeLookMode.TOGGLE) {
            val nextLatched = !freeLookToggleLatched
            freeLookToggleLatched = nextLatched
            if (!nextLatched) {
                deactivateFreeLook(resumeView = isGameInForeground && mouseModeMachine.isViewAimActive)
                return
            }
        } else {
            freeLookToggleLatched = false
        }

        val seq = freeLookSeq.incrementAndGet()
        freeLookDesired = true
        freeLookTriggerCode = triggerCode
        freeLookTriggerLabel = triggerLabel
        freeLookOwnerNode = node
        if (node.resetJoystick) {
            dispatcher.resetJoystick()
        }
        recordEvent("FREE_LOOK DOWN ($triggerLabel)")

        val delayMs = cfg.pressDelayMs.coerceIn(0, 500).toLong()
        if (delayMs <= 0L) {
            engageFreeLookOnAimAndSlot(node, resumeDeltaFlush = true)
        } else {
            scope.launch {
                delay(delayMs)
                if (freeLookSeq.get() != seq || !isGameInForeground || !freeLookDesired) return@launch
                engageFreeLookOnAimAndSlot(node, resumeDeltaFlush = true)
            }
        }
    }

    private fun deactivateFreeLook(resumeView: Boolean) {
        val seq = freeLookSeq.incrementAndGet()
        val prevCfg = freeLookOwnerNode?.resolveControlConfig() as? FreeLookConfig
        val prevLabel = freeLookTriggerLabel
        val releaseDelay = if (resumeView && freeLookActive && !fireViewActive) {
            (prevCfg?.releaseDelayMs ?: 0).coerceIn(0, 500).toLong()
        } else {
            0L
        }

        if (!freeLookActive && !freeLookDesired && releaseDelay <= 0L) {
            freeLookToggleLatched = false
            freeLookTriggerCode = 0
            freeLookTriggerLabel = ""
            freeLookOwnerNode = null
            viewAimEngine.endFreeLookHandoff()
            customCursorEngine.setFreeLookActive(false)
            return
        }

        val finishRelease = {
            freeLookDesired = false
            freeLookToggleLatched = false
            freeLookActive = false
            freeLookTriggerCode = 0
            freeLookTriggerLabel = ""
            freeLookOwnerNode = null

            viewAimEngine.endFreeLookHandoff()
            val snap = customCursorEngine.setFreeLookActive(false)
            syncSystemCursorVisibility()
            customCursorListener?.invoke(snap)
            recordEvent("FREE_LOOK UP ($prevLabel)")

            if (!fireViewActive) {
                viewIdleJob?.cancel()
                viewMoveSeq.incrementAndGet()
                if (!resumeView) {
                    viewAimEngine.clearPendingDeltas()
                    viewAimEngine.resetAnchor()
                }
                commandScope.launch {
                    if (!freeLookActive && !fireViewActive) {
                        dispatcher.releaseFreeLook()
                        if (resumeView && isGameInForeground && isViewAimTriggeredNow() && viewAimEngine.hasPendingDelta()) {
                            flushMouseLookIfReady()
                        }
                    }
                }
            }
        }

        if (releaseDelay <= 0L) {
            finishRelease()
        } else {
            scope.launch {
                delay(releaseDelay)
                if (freeLookSeq.get() != seq) return@launch
                finishRelease()
            }
        }
    }

    private fun activateFireView(node: KeyNode, triggerCode: Int, triggerLabel: String) {
        val cfg = (node.resolveControlConfig() as? FireViewConfig)
            ?: FireViewConfig(
                hotkeyCode = triggerCode,
                hotkeyLabel = triggerLabel,
                xRatio = node.xRatio,
                yRatio = node.yRatio
            )
        val seq = fireViewSeq.incrementAndGet()
        fireViewTriggerCode = triggerCode
        fireViewTriggerLabel = triggerLabel
        fireViewOwnerNode = node
        if (node.resetJoystick) {
            dispatcher.resetJoystick()
        }
        recordEvent("FIRE_VIEW DOWN ($triggerLabel)")

        val hasSeparateView = activeFpsViewNode() != null
        val effectiveUseViewSens = cfg.useViewSensitivity && hasSeparateView
        val delayMs = cfg.pressDelayMs.coerceIn(0, 500).toLong()

        val engageNow = {
            viewIdleJob?.cancel()
            viewTrailingFlushJob?.cancel()
            viewMoveSeq.incrementAndGet()
            // Preempt Free Look cleanly while preserving freeLookDesired underneath so it can resume on Fire release.
            if (freeLookActive) {
                freeLookActive = false
                val snap = customCursorEngine.setFreeLookActive(false)
                syncSystemCursorVisibility()
                customCursorListener?.invoke(snap)
            }
            fireViewActive = true
            activeFireViewShowsFinger = cfg.showVirtualFinger
            showFireViewFinger = showFireViewFinger || cfg.showVirtualFinger
            val (fireX, fireY) = viewAimEngine.beginFireViewHandoff(
                fireXRatio = cfg.xRatio,
                fireYRatio = cfg.yRatio,
                useViewSensitivity = effectiveUseViewSens,
                sensitivityX = cfg.sensitivityX,
                sensitivityY = cfg.sensitivityY,
                invertX = cfg.invertX,
                invertY = cfg.invertY,
                cameraSpeed = cfg.cameraSpeed,
                smoothAimCurve = cfg.smoothAimCurve,
                keepFiringAtEdge = cfg.keepFiringAtEdge,
                customDragBounds = cfg.customDragBounds,
                boundsLeft = cfg.boundsLeft,
                boundsTop = cfg.boundsTop,
                boundsRight = cfg.boundsRight,
                boundsBottom = cfg.boundsBottom
            )
            commandScope.launch {
                if (!isGameInForeground || !fireViewActive) return@launch
                if (dispatcher.switchViewToFireView(fireX, fireY) { recordInjection() }) {
                    if (activeFireViewShowsFinger) {
                        emitFireViewFinger(true, fireX, fireY, forFireHold = true)
                    } else {
                        emitFireViewFinger(false)
                    }
                    if (viewAimEngine.hasPendingDelta()) {
                        flushMouseLookIfReady()
                    }
                }
            }
        }

        if (delayMs <= 0L) {
            engageNow()
        } else {
            scope.launch {
                delay(delayMs)
                if (fireViewSeq.get() != seq || !isGameInForeground) return@launch
                engageNow()
            }
        }
    }

    private fun deactivateFireView(resumeView: Boolean) {
        val seq = fireViewSeq.incrementAndGet()
        val prevCfg = fireViewOwnerNode?.resolveControlConfig() as? FireViewConfig
        val prevLabel = fireViewTriggerLabel
        val releaseDelay = if (resumeView && fireViewActive) {
            (prevCfg?.releaseDelayMs ?: 0).coerceIn(0, 500).toLong()
        } else {
            0L
        }

        if (!fireViewActive && releaseDelay <= 0L) {
            fireViewTriggerCode = 0
            fireViewTriggerLabel = ""
            fireViewOwnerNode = null
            return
        }

        val finishRelease = {
            fireViewActive = false
            activeFireViewShowsFinger = false
            fireViewTriggerCode = 0
            fireViewTriggerLabel = ""
            fireViewOwnerNode = null

            viewIdleJob?.cancel()
            viewMoveSeq.incrementAndGet()

            // Restore underlying Free Look (if still desired) or View anchor WITHOUT dropping accumulated mouse deltas.
            viewAimEngine.endFireViewHandoff()
            emitFireViewFinger(false)
            recordEvent("FIRE_VIEW UP ($prevLabel)")

            val resumeFreeLookNode = if (isGameInForeground && freeLookDesired) {
                freeLookOwnerNode ?: findActiveFreeLookNode()
            } else null

            if (resumeFreeLookNode != null) {
                engageFreeLookOnAimAndSlot(resumeFreeLookNode, resumeDeltaFlush = true)
            } else {
                if (!resumeView) {
                    viewAimEngine.clearPendingDeltas()
                    viewAimEngine.resetAnchor()
                }
                commandScope.launch {
                    if (!fireViewActive && !freeLookActive) {
                        dispatcher.releaseFireView()
                        if (resumeView && isGameInForeground && isViewAimTriggeredNow() && viewAimEngine.hasPendingDelta()) {
                            flushMouseLookIfReady()
                        }
                    }
                }
            }
        }

        if (releaseDelay <= 0L) {
            finishRelease()
        } else {
            scope.launch {
                delay(releaseDelay)
                if (fireViewSeq.get() != seq) return@launch
                finishRelease()
            }
        }
    }

    private fun ownerKeyForNode(idx: Int, node: KeyNode): String =
        if (node.id != 0L) "node_${node.id}" else "idx_$idx"

    private fun matchesQuickHotkey(
        keyCode: Int,
        pressedLabel: String,
        targetCode: Int,
        targetLabel: String
    ): Boolean {
        if (targetCode != 0 && keyCode == targetCode) return true
        return targetLabel.isNotBlank() && targetLabel.equals(pressedLabel, ignoreCase = true)
    }

    private fun handleKeyDown(keyCode: Int, deviceId: String) {
        if (!isGameInForeground) return

        // While the in-game Edit Mapping Overlay is open, route ONLY left clicks/drags through
        // the native custom cursor so the player can interact with UI, drag/hold buttons, and save.
        if (isEditOverlayActive) {
            if (keyCode == KeyLabelMapper.CODE_MOUSE_LEFT) {
                val snap = customCursorEngine.snapshot()
                commandScope.launch {
                    if (!isGameInForeground) return@launch
                    if (dispatcher.pointerDown(
                            InputDispatcher.OWNER_CURSOR_CLICK,
                            PointerScope.GAME_ACTION,
                            snap.xPx,
                            snap.yPx
                        )
                    ) {
                        recordInjection()
                    }
                }
            }
            return
        }

        val viewNode = activeViewNode()
        val pressedLabel = KeyLabelMapper.labelForKeyCode(keyCode)

        // Check keyboard state first so held repeat events never re-trigger mode/reset hotkeys!
        val keyChange = keyboardState.onKeyDown(keyCode, deviceId)
        if (!keyChange.accepted) return

        // Global / FPS View mode toggle hotkey (debounced)
        val viewToggleLabel = viewNode?.switchMouseHotkey?.takeIf { it.isNotBlank() }
        if (keyCode == modeToggleKeyCode ||
            (viewToggleLabel != null && viewToggleLabel.equals(pressedLabel, ignoreCase = true))
        ) {
            toggleMouseMode()
            return
        }

        // Quick-action hotkey: Reset Aim Anchor / Release Pointers (works in any control mode)
        if (matchesQuickHotkey(
                keyCode = keyCode,
                pressedLabel = pressedLabel,
                targetCode = resetAllPointersHotkeyCode,
                targetLabel = resetAllPointersHotkeyLabel
            )
        ) {
            safeReleaseAllPointers(notifyUser = true)
            updateDiagnostics {
                it.copy(lastRawEvent = "Quick Reset Aim / Release Pointers ($pressedLabel)")
            }
            return
        }

        // Quick-action hotkey: Restart Input Bridge (debounced + dispatched async off evdevLock)
        if (matchesQuickHotkey(
                keyCode = keyCode,
                pressedLabel = pressedLabel,
                targetCode = restartInputBridgeHotkeyCode,
                targetLabel = restartInputBridgeHotkeyLabel
            )
        ) {
            val nowMs = clockMs()
            if (nowMs - lastQuickRestartMs >= 1200L) {
                lastQuickRestartMs = nowMs
                safeReleaseAllPointers(notifyUser = false)
                pendingRestartNoticeKind = BridgeStatusNotificationKind.MANUAL_RESTARTED
                updateDiagnostics {
                    it.copy(lastRawEvent = "Quick Restart Input Bridge ($pressedLabel)")
                }
                val handler = restartBridgeHandler
                if (handler != null) {
                    handler()
                } else {
                    scope.launch { startCapture() }
                }
            }
            return
        }

        // Reset View Anchor hotkey (ignored while actively firing or using Free Look)
        val resetViewLabel = viewNode?.resetViewHotkey?.takeIf { it.isNotBlank() }
        if (!fireViewActive && !freeLookActive &&
            resetViewLabel != null && resetViewLabel.equals(pressedLabel, ignoreCase = true)
        ) {
            viewIdleJob?.cancel()
            dispatcher.releaseViewPointer()
            emitFireViewFinger(false)
            viewAimEngine.resetAnchor()
            viewPressDelaySatisfied = false
            recordEvent("RESET_VIEW ($pressedLabel)")
            return
        }

        // Dedicated Switch Sensitivity hotkey (supports LONG_PRESS and CLICK)
        val switchSensLabel = viewNode?.switchSensitivityHotkey?.takeIf { it.isNotBlank() }
        if (switchSensLabel != null && switchSensLabel.equals(pressedLabel, ignoreCase = true)) {
            if (viewNode.switchSensitivityMode == SensitivitySwitchMode.CLICK) {
                scopeToggleLatched = !scopeToggleLatched
                isScopeSwitched = scopeToggleLatched
            } else {
                isScopeSwitched = true
            }
            recordEvent("SENS_SWITCH=${if (isScopeSwitched) "HIGH" else "BASE"}")
        }

        // Manually captured View hold button/key (supports both FPS View and Fire + View's Camera View binding)
        val viewCfg = activeViewConfig()
        val viewBindCode = viewCfg?.inputBindingCode ?: KeyLabelMapper.CODE_MOUSE_MOVE
        val viewBindLabel = viewCfg?.inputBindingLabel.orEmpty()
        val fvCfgDown = activeFireViewNode()?.resolveControlConfig() as? FireViewConfig
        val fvViewCodeDown = fvCfgDown?.viewInputCode ?: KeyLabelMapper.CODE_MOUSE_MOVE
        val fvViewLabelDown = fvCfgDown?.viewInputLabel.orEmpty()
        val matchesViewBind = viewBindCode != 0 && viewBindCode != KeyLabelMapper.CODE_MOUSE_MOVE &&
            (keyCode == viewBindCode || (viewBindLabel.isNotBlank() && viewBindLabel.equals(pressedLabel, ignoreCase = true)))
        val matchesFvViewBind = fvViewCodeDown != 0 && fvViewCodeDown != KeyLabelMapper.CODE_MOUSE_MOVE &&
            (keyCode == fvViewCodeDown || (fvViewLabelDown.isNotBlank() && fvViewLabelDown.equals(pressedLabel, ignoreCase = true)))
        if (matchesViewBind || matchesFvViewBind) {
            viewHoldKeyActive = true
            recordEvent("VIEW_INPUT DOWN ($pressedLabel)")
        }

        // WASD Joystick movement (with automatic opposite-key circular movement macro)
        if (keyChange.isWasd && activeJoystickNode() != null) {
            applyJoystickVector(keyChange.joystickVector)
            syncWasdMacroLoop()
            return
        }

        // In visible cursor / mouse pick mode, route left click through KeyForge's custom cursor
        // whenever our custom cursor is active (especially when the OS cursor is hidden).
        if (mouseModeMachine.mode != MouseControlMode.VIEW_LOCKED &&
            (keyCode == KeyLabelMapper.CODE_MOUSE_LEFT || keyCode == KeyLabelMapper.CODE_MOUSE_RIGHT)
        ) {
            if (keyCode == KeyLabelMapper.CODE_MOUSE_LEFT) {
                val snap = customCursorEngine.snapshot()
                if (snap.shouldShowCustomCursor) {
                    commandScope.launch {
                        if (!isGameInForeground) return@launch
                        if (dispatcher.pointerDown(
                                InputDispatcher.OWNER_CURSOR_CLICK,
                                PointerScope.GAME_ACTION,
                                snap.xPx,
                                snap.yPx
                            )
                        ) {
                            recordInjection()
                        }
                    }
                }
            }
            return
        }

        // Fire + View dual-action button: holds fire at its placed position AND smoothly takes over
        // camera control on Slot 1 while pausing the separate VIEW pointer.
        val allowFireViewTrigger = mouseModeMachine.mode == MouseControlMode.VIEW_LOCKED ||
            keyCode != KeyLabelMapper.CODE_MOUSE_LEFT
        if (allowFireViewTrigger) {
            val fireViewNode = findFireViewNodeForKey(keyCode, pressedLabel)
            if (fireViewNode != null) {
                activateFireView(fireViewNode, keyCode, pressedLabel)
                updateDiagnostics {
                    it.copy(activeSlots = dispatcher.activeSlotCount(), heldKeyCount = keyboardState.heldCount())
                }
                return
            }
        }

        // Free Look (Eye) button: holds touch at Eye button and steers camera with mouse movement
        // without changing character facing or interrupting WASD / Fire + View.
        // Active only in FPS View mode so opening inventory/map in cursor mode never drags from Eye.
        val allowFreeLookTrigger = mouseModeMachine.mode == MouseControlMode.VIEW_LOCKED
        if (allowFreeLookTrigger) {
            val freeLookNode = findFreeLookNodeForKey(keyCode, pressedLabel)
            if (freeLookNode != null) {
                activateFreeLook(freeLookNode, keyCode, pressedLabel)
                updateDiagnostics {
                    it.copy(activeSlots = dispatcher.activeSlotCount(), heldKeyCount = keyboardState.heldCount())
                }
                return
            }
        }

        nodes.forEachIndexed { idx, node ->
            if (!node.enabled) return@forEachIndexed
            if (node.componentType == ComponentType.JOYSTICK ||
                node.componentType == ComponentType.FPS_VIEW ||
                node.componentType == ComponentType.FIRE_VIEW ||
                node.componentType == ComponentType.FREE_LOOK
            ) {
                return@forEachIndexed
            }
            val labelMatches = node.hotkeyLabel.equals(pressedLabel, ignoreCase = true)
            val codeMatches = node.hotkeyCode != 0 && node.hotkeyCode == keyCode
            if (!codeMatches && !labelMatches) return@forEachIndexed

            val ownerKey = ownerKeyForNode(idx, node)
            if (node.componentType == ComponentType.AIM_SCOPE) {
                isScopeSwitched = true
            }
            if (node.resetViewFinger && !fireViewActive && !freeLookActive) {
                viewIdleJob?.cancel()
                dispatcher.releaseViewPointer()
                emitFireViewFinger(false)
                viewAimEngine.resetAnchor()
                viewPressDelaySatisfied = false
            }
            if (node.resetJoystick) {
                dispatcher.resetJoystick()
            }
            if (node.switchMouseDisplay) {
                toggleMouseMode()
            }

            val xPx = (node.xRatio * screenWidth).toInt()
            val yPx = (node.yRatio * screenHeight).toInt()
            val cfg = node.resolveControlConfig()

            when (cfg) {
                is MousePickConfig -> {
                    when (cfg.activationBehavior) {
                        MousePickActivation.HOLD_CURSOR -> setMouseMode(MouseControlMode.MOUSE_PICK)
                        MousePickActivation.TOGGLE_MODE -> toggleMousePickMode()
                    }
                }
                is AimScopeConfig -> {
                    val active = if (cfg.mode == AimScopeMode.TOGGLE) {
                        keyboardState.toggleLatch(ownerKey)
                    } else true
                    if (active) {
                        if (cfg.switchFpsSensitivity) {
                            isScopeSwitched = true
                            activeScopedOverrideX = cfg.scopedSensitivityX
                            activeScopedOverrideY = cfg.scopedSensitivityY
                        }
                        runAfterDelay(cfg.pressDelayMs.toLong()) {
                            if (!isGameInForeground) return@runAfterDelay
                            if (dispatcher.pointerDown(ownerKey, PointerScope.GAME_ACTION, xPx.toFloat(), yPx.toFloat())) {
                                recordInjection()
                            }
                        }
                    } else {
                        isScopeSwitched = false
                        activeScopedOverrideX = null
                        activeScopedOverrideY = null
                        runAfterDelay(cfg.releaseDelayMs.toLong()) {
                            dispatcher.pointerUp(ownerKey, xPx.toFloat(), yPx.toFloat())
                            if (cfg.resetViewFingerOnExit && !fireViewActive && !freeLookActive) {
                                dispatcher.releaseViewPointer()
                                emitFireViewFinger(false)
                                viewAimEngine.resetAnchor()
                            }
                        }
                    }
                }
                is TapConfig -> {
                    when (cfg.tapBehavior) {
                        TouchBehaviorType.COOLDOWN_06 -> {
                            var allowedNow = false
                            synchronized(lastCooldownTriggerMsByOwner) {
                                val now = clockMs()
                                val prev = lastCooldownTriggerMsByOwner[ownerKey]
                                if (prev == null || (now - prev) >= COOLDOWN_06_MS) {
                                    lastCooldownTriggerMsByOwner[ownerKey] = now
                                    allowedNow = true
                                }
                            }
                            if (allowedNow) {
                                runAfterDelay(cfg.pressDelayMs.toLong()) {
                                    if (!isGameInForeground) return@runAfterDelay
                                    if (dispatcher.dispatchTap(ownerKey, xPx, yPx, holdMs = cfg.releaseDelayMs.toLong())) {
                                        recordInjection()
                                    }
                                }
                            }
                        }
                        TouchBehaviorType.UP_TRIGGER -> Unit
                        else -> {
                            runAfterDelay(cfg.pressDelayMs.toLong()) {
                                if (!isGameInForeground) return@runAfterDelay
                                if (dispatcher.dispatchTap(ownerKey, xPx, yPx, holdMs = cfg.releaseDelayMs.toLong())) {
                                    recordInjection()
                                }
                            }
                        }
                    }
                }
                is HoldConfig -> {
                    val shouldPressDown = if (cfg.holdBehavior == HoldBehavior.TOGGLE_LATCH ||
                        cfg.releaseBehavior == ReleaseBehavior.SECOND_PRESS_RELEASE
                    ) {
                        keyboardState.toggleLatch(ownerKey)
                    } else true
                    if (shouldPressDown) {
                        runAfterDelay(cfg.pressDelayMs.toLong()) {
                            if (!isGameInForeground) return@runAfterDelay
                            if (dispatcher.pointerDown(ownerKey, PointerScope.GAME_ACTION, xPx.toFloat(), yPx.toFloat())) {
                                recordInjection()
                            }
                        }
                    } else {
                        runAfterDelay(cfg.releaseDelayMs.toLong()) {
                            dispatcher.pointerUp(ownerKey, xPx.toFloat(), yPx.toFloat())
                        }
                    }
                }
                is RepeatedTapConfig -> {
                    if (!isGameInForeground) return@forEachIndexed
                    val maxDur = if (cfg.activationMode == RepeatActivationMode.WHILE_HELD) 0 else cfg.maxDurationMs
                    dispatcher.startLoopTap(
                        ownerKey = ownerKey,
                        xPx = xPx,
                        yPx = yPx,
                        intervalMs = cfg.repeatIntervalMs,
                        tapDurationMs = cfg.tapDurationMs,
                        maxDurationMs = maxDur,
                        onInjection = { recordInjection() }
                    )
                }
                is com.example.data.model.SwipeConfig -> {
                    if (!isGameInForeground) return@forEachIndexed
                    val sx = (cfg.startXRatio.coerceIn(0.01f, 0.99f) * screenWidth).toInt()
                    val sy = (cfg.startYRatio.coerceIn(0.01f, 0.99f) * screenHeight).toInt()
                    val scaledEx = cfg.startXRatio + (cfg.endXRatio - cfg.startXRatio) * cfg.sensitivity.coerceIn(0.25f, 3.0f)
                    val scaledEy = cfg.startYRatio + (cfg.endYRatio - cfg.startYRatio) * cfg.sensitivity.coerceIn(0.25f, 3.0f)
                    val ex = (scaledEx.coerceIn(0.01f, 0.99f) * screenWidth).toInt()
                    val ey = (scaledEy.coerceIn(0.01f, 0.99f) * screenHeight).toInt()
                    val effectiveDurMs = (cfg.durationMs / cfg.speedMultiplier.coerceIn(0.25f, 4.0f))
                        .toInt()
                        .coerceIn(16, 2000)
                    dispatcher.dispatchSwipe(ownerKey, sx, sy, ex, ey, effectiveDurMs) {
                        recordInjection()
                    }
                }
                is com.example.data.model.MacroConfig -> {
                    if (!isGameInForeground) return@forEachIndexed
                    dispatcher.executeMacro(ownerKey, cfg.stepsJson, screenWidth, screenHeight) {
                        recordInjection()
                    }
                }
                else -> Unit
            }
        }
        updateDiagnostics {
            it.copy(activeSlots = dispatcher.activeSlotCount(), heldKeyCount = keyboardState.heldCount())
        }
    }

    private fun handleKeyUp(keyCode: Int, deviceId: String) {
        if (isEditOverlayActive) {
            keyboardState.onKeyUp(keyCode, deviceId)
            if (keyCode == KeyLabelMapper.CODE_MOUSE_LEFT) {
                val snap = customCursorEngine.snapshot()
                commandScope.launch {
                    dispatcher.pointerUp(InputDispatcher.OWNER_CURSOR_CLICK, snap.xPx, snap.yPx)
                }
            }
            return
        }
        val keyChange = keyboardState.onKeyUp(keyCode, deviceId)
        val viewNode = activeViewNode()
        val upLabel = KeyLabelMapper.labelForKeyCode(keyCode)

        val switchSensLabel = viewNode?.switchSensitivityHotkey?.takeIf { it.isNotBlank() }
        if (switchSensLabel != null &&
            switchSensLabel.equals(upLabel, ignoreCase = true) &&
            viewNode.switchSensitivityMode == SensitivitySwitchMode.LONG_PRESS
        ) {
            isScopeSwitched = false
        }

        val viewCfgUp = activeViewConfig()
        val viewBindCodeUp = viewCfgUp?.inputBindingCode ?: KeyLabelMapper.CODE_MOUSE_MOVE
        val viewBindLabelUp = viewCfgUp?.inputBindingLabel.orEmpty()
        val fvCfgUp = activeFireViewNode()?.resolveControlConfig() as? FireViewConfig
        val fvViewCodeUp = fvCfgUp?.viewInputCode ?: KeyLabelMapper.CODE_MOUSE_MOVE
        val fvViewLabelUp = fvCfgUp?.viewInputLabel.orEmpty()
        val matchesViewBindUp = viewBindCodeUp != 0 && viewBindCodeUp != KeyLabelMapper.CODE_MOUSE_MOVE &&
            (keyCode == viewBindCodeUp || (viewBindLabelUp.isNotBlank() && viewBindLabelUp.equals(upLabel, ignoreCase = true)))
        val matchesFvViewBindUp = fvViewCodeUp != 0 && fvViewCodeUp != KeyLabelMapper.CODE_MOUSE_MOVE &&
            (keyCode == fvViewCodeUp || (fvViewLabelUp.isNotBlank() && fvViewLabelUp.equals(upLabel, ignoreCase = true)))
        if (matchesViewBindUp || matchesFvViewBindUp) {
            viewHoldKeyActive = false
            if (!fireViewActive) {
                viewMoveSeq.incrementAndGet()
                viewIdleJob?.cancel()
                viewAimEngine.clearPendingDeltas()
                commandScope.launch {
                    dispatcher.releaseViewPointer()
                    emitFireViewFinger(false)
                }
                viewAimEngine.resetAnchor()
            }
            recordEvent("VIEW_INPUT UP ($upLabel)")
        }

        if (keyChange.isWasd && activeJoystickNode() != null) {
            applyJoystickVector(keyChange.joystickVector)
            syncWasdMacroLoop()
            return
        }

        val wasFireViewTrigger = (fireViewActive || fireViewOwnerNode != null) && (
            (fireViewTriggerCode != 0 && keyCode == fireViewTriggerCode) ||
                (fireViewTriggerLabel.isNotBlank() && fireViewTriggerLabel.equals(upLabel, ignoreCase = true))
            )
        if (wasFireViewTrigger) {
            deactivateFireView(resumeView = isGameInForeground && mouseModeMachine.isViewAimActive)
            updateDiagnostics {
                it.copy(activeSlots = dispatcher.activeSlotCount(), heldKeyCount = keyboardState.heldCount())
            }
            return
        }

        val wasFreeLookTrigger = (freeLookDesired || freeLookActive || freeLookOwnerNode != null) && (
            (freeLookTriggerCode != 0 && keyCode == freeLookTriggerCode) ||
                (freeLookTriggerLabel.isNotBlank() && freeLookTriggerLabel.equals(upLabel, ignoreCase = true))
            )
        if (wasFreeLookTrigger) {
            val flCfg = freeLookOwnerNode?.resolveControlConfig() as? FreeLookConfig
            if (flCfg?.mode != FreeLookMode.TOGGLE) {
                deactivateFreeLook(resumeView = isGameInForeground && mouseModeMachine.isViewAimActive)
            }
            updateDiagnostics {
                it.copy(activeSlots = dispatcher.activeSlotCount(), heldKeyCount = keyboardState.heldCount())
            }
            return
        }

        if (keyCode == KeyLabelMapper.CODE_MOUSE_LEFT) {
            val snap = customCursorEngine.snapshot()
            commandScope.launch {
                dispatcher.pointerUp(InputDispatcher.OWNER_CURSOR_CLICK, snap.xPx, snap.yPx)
            }
        }

        if (!keyChange.accepted) return
        releaseMappingsForKeyCode(keyCode)
        updateDiagnostics {
            it.copy(activeSlots = dispatcher.activeSlotCount(), heldKeyCount = keyboardState.heldCount())
        }
    }

    private fun releaseMappingsForKeyCode(keyCode: Int) {
        val upLabel = KeyLabelMapper.labelForKeyCode(keyCode)
        nodes.forEachIndexed { idx, node ->
            if (!node.enabled) return@forEachIndexed
            val labelMatches = node.hotkeyLabel.equals(upLabel, ignoreCase = true)
            val codeMatches = node.hotkeyCode != 0 && node.hotkeyCode == keyCode
            if (!codeMatches && !labelMatches) return@forEachIndexed

            val ownerKey = ownerKeyForNode(idx, node)
            if (node.componentType == ComponentType.AIM_SCOPE && !scopeToggleLatched) {
                isScopeSwitched = false
            }

            val xPx = (node.xRatio * screenWidth).toInt()
            val yPx = (node.yRatio * screenHeight).toInt()
            val cfg = node.resolveControlConfig()

            when (cfg) {
                is MousePickConfig -> {
                    if (cfg.activationBehavior == MousePickActivation.HOLD_CURSOR) {
                        setMouseMode(MouseControlMode.VIEW_LOCKED)
                    }
                }
                is AimScopeConfig -> {
                    if (cfg.mode == AimScopeMode.HOLD) {
                        isScopeSwitched = false
                        activeScopedOverrideX = null
                        activeScopedOverrideY = null
                        runAfterDelay(cfg.releaseDelayMs.toLong()) {
                            dispatcher.pointerUp(ownerKey, xPx.toFloat(), yPx.toFloat())
                            if (cfg.resetViewFingerOnExit && !fireViewActive && !freeLookActive) {
                                dispatcher.releaseViewPointer()
                                emitFireViewFinger(false)
                                viewAimEngine.resetAnchor()
                            }
                        }
                    }
                }
                is HoldConfig -> {
                    if (cfg.holdBehavior == HoldBehavior.HOLD_WHILE_PRESSED &&
                        cfg.releaseBehavior == ReleaseBehavior.RELEASE_ON_UP
                    ) {
                        runAfterDelay(cfg.releaseDelayMs.toLong()) {
                            dispatcher.pointerUp(ownerKey, xPx.toFloat(), yPx.toFloat())
                        }
                    }
                }
                is RepeatedTapConfig -> {
                    if (cfg.activationMode == RepeatActivationMode.WHILE_HELD) {
                        if (cfg.cancelBehavior == RepeatCancelBehavior.IMMEDIATE_STOP) {
                            dispatcher.stopLoopTap(ownerKey)
                        } else {
                            commandScope.launch {
                                delay(cfg.tapDurationMs.coerceIn(10, 120).toLong())
                                dispatcher.stopLoopTap(ownerKey)
                            }
                        }
                    }
                }
                is TapConfig -> {
                    if (cfg.tapBehavior == TouchBehaviorType.UP_TRIGGER || cfg.tapBehavior == TouchBehaviorType.DOWN_UP_TAP) {
                        commandScope.launch {
                            if (dispatcher.dispatchTap(ownerKey, xPx, yPx, holdMs = cfg.releaseDelayMs.toLong())) {
                                recordInjection()
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun applyJoystickVector(vec: JoystickVector) {
        if (!vec.active) {
            commandScope.launch {
                dispatcher.stopJoystick()
            }
            return
        }
        val joy = activeJoystickNode() ?: return
        val cfg = activeMovementConfig ?: (joy.resolveControlConfig() as? MovementConfig)
        val centerXRatio = (cfg?.centerXRatio ?: joy.xRatio).coerceIn(0.06f, 0.45f)
        val centerYRatio = (cfg?.centerYRatio ?: joy.yRatio).coerceIn(0.20f, 0.90f)
        val cx = centerXRatio * screenWidth
        val cy = centerYRatio * screenHeight
        val densityScale = if (screenDensity > 0.5f) screenDensity else (screenWidth / 800f).coerceIn(1.5f, 4.0f)
        val radiusDp = (cfg?.radiusDp ?: joy.radiusDp).coerceIn(24f, 76f)
        val sens = (cfg?.movementSensitivity ?: 1.0f).coerceIn(0.25f, 2.0f)
        val throwPx = (radiusDp * densityScale * 1.15f * sens).coerceIn(72f, 420f)
        val tx = (cx + vec.unitX * throwPx).coerceIn(12f, screenWidth * 0.49f)
        val ty = (cy + vec.unitY * throwPx).coerceIn(12f, screenHeight - 12f)

        commandScope.launch {
            if (!isGameInForeground) return@launch
            dispatcher.updateJoystickVector(cx, cy, tx, ty, active = true) { recordInjection() }
        }
    }

    private fun stopWasdMacroLoop() {
        synchronized(wasdMacroLock) {
            wasdMacroEpoch++
            wasdMacroJob?.cancel()
            wasdMacroJob = null
        }
    }

    private fun syncWasdMacroLoop(restartTimerIfRunning: Boolean = false) {
        synchronized(wasdMacroLock) {
            val shouldRun = isGameInForeground &&
                !isEditOverlayActive &&
                activeJoystickNode() != null &&
                keyboardState.isCircularMacroActive()
            if (!shouldRun) {
                wasdMacroEpoch++
                wasdMacroJob?.cancel()
                wasdMacroJob = null
                return
            }
            if (wasdMacroJob?.isActive == true) {
                if (!restartTimerIfRunning) return
                wasdMacroJob?.cancel()
                wasdMacroJob = null
            }
            val myEpoch = ++wasdMacroEpoch
            wasdMacroJob = scope.launch {
                var nextDeadlineNs = currentClockNs()
                while (isActive) {
                    val delayMs = (activeMovementConfig?.circularMovementDelayMs
                        ?: MovementConfig.DEFAULT_CIRCULAR_MOVEMENT_DELAY_MS)
                        .coerceIn(
                            MovementConfig.MIN_CIRCULAR_MOVEMENT_DELAY_MS,
                            MovementConfig.MAX_CIRCULAR_MOVEMENT_DELAY_MS
                        )
                        .toLong()
                    val intervalNs = delayMs * 1_000_000L
                    nextDeadlineNs += intervalNs
                    val remainingMs = if (usesWallClock) {
                        ((nextDeadlineNs - currentClockNs() + 999_999L) / 1_000_000L).coerceAtLeast(1L)
                    } else {
                        delayMs
                    }
                    delay(remainingMs)

                    var stepped = false
                    synchronized(wasdMacroLock) {
                        if (isActive &&
                            wasdMacroEpoch == myEpoch &&
                            isGameInForeground &&
                            !isEditOverlayActive &&
                            activeJoystickNode() != null
                        ) {
                            val stepResult = keyboardState.advanceCircularMacroStep()
                            if (stepResult.direction != CircularMacroDirection.NONE) {
                                applyJoystickVector(stepResult.joystickVector)
                                stepped = true
                            }
                        }
                    }
                    if (!stepped) {
                        synchronized(wasdMacroLock) {
                            if (wasdMacroEpoch == myEpoch) {
                                wasdMacroJob = null
                            }
                        }
                        break
                    }
                    if (usesWallClock) {
                        val nowNs = currentClockNs()
                        if (nowNs - nextDeadlineNs > intervalNs * 2L) {
                            nextDeadlineNs = nowNs
                        }
                    }
                }
            }
        }
    }

    private fun currentDesiredCameraOwner(): String = when {
        fireViewActive -> InputDispatcher.OWNER_FIRE_VIEW
        freeLookActive -> InputDispatcher.OWNER_FREE_LOOK
        else -> InputDispatcher.OWNER_VIEW
    }

    private fun flushMouseLookIfReady(bypassThrottleIfUnchangedSince: Long = -1L) {
        val stepToSend: ViewStepResult
        val viewNode: KeyNode?
        val seq: Long
        val targetOwner: String
        val nowNs: Long
        synchronized(lookFlushLock) {
            if (!isGameInForeground || !isViewAimTriggeredNow()) return
            val minIntervalNs = (1_000_000_000L / mouseProcessingRateHz.coerceIn(
                com.example.data.model.AppPreferences.MIN_PROCESSING_RATE_HZ,
                com.example.data.model.AppPreferences.MAX_PROCESSING_RATE_HZ
            )).coerceIn(1_000_000L, 16_000_000L)
            val clockNowNs = currentClockNs()
            val bypassedByTimer = bypassThrottleIfUnchangedSince >= 0L &&
                lastLookFlushNs == bypassThrottleIfUnchangedSince
            nowNs = if (bypassedByTimer) {
                maxOf(clockNowNs, lastLookFlushNs + minIntervalNs)
            } else {
                clockNowNs
            }
            val elapsedNs = if (lastLookFlushNs == 0L || bypassedByTimer) {
                minIntervalNs
            } else {
                (nowNs - lastLookFlushNs).coerceAtLeast(0L)
            }
            if (elapsedNs < minIntervalNs || viewDispatchInFlight.get()) {
                // Coalesce high-frequency mouse bursts into a single trailing flush without allocating
                // redundant timers while an IPC write is already draining pending deltas.
                if (!viewDispatchInFlight.get() && viewTrailingFlushJob?.isActive != true) {
                    val waitMs = (((minIntervalNs - elapsedNs) + 999_999L) / 1_000_000L).coerceIn(1L, 12L)
                    val flushTokenAtSchedule = lastLookFlushNs
                    viewTrailingFlushJob = scope.launch {
                        delay(waitMs)
                        if (viewAimEngine.hasPendingDelta()) {
                            flushMouseLookIfReady(bypassThrottleIfUnchangedSince = flushTokenAtSchedule)
                        }
                    }
                }
                return
            }
            viewTrailingFlushJob?.cancel()
            viewTrailingFlushJob = null

            targetOwner = currentDesiredCameraOwner()
            viewNode = activeViewNode()
            val step = viewAimEngine.consumeStep(
                sensitivitySwitched = isScopeSwitched,
                overrideSensX = if (isScopeSwitched) activeScopedOverrideX else null,
                overrideSensY = if (isScopeSwitched) activeScopedOverrideY else null,
                nowMs = nowNs / 1_000_000L
            ) ?: return
            lastLookFlushNs = nowNs
            seq = viewMoveSeq.incrementAndGet()
            viewDispatchInFlight.set(true)
            stepToSend = step
        }

        mouseModeMachine.updateLastHiddenCursor(
            stepToSend.endX / screenWidth.toFloat(),
            stepToSend.endY / screenHeight.toFloat()
        )

        commandScope.launch {
            try {
                if (!isGameInForeground) return@launch
                if (currentDesiredCameraOwner() != targetOwner) return@launch
                val sent = dispatcher.updateCameraOwnerDelta(
                    ownerKey = targetOwner,
                    anchorX = stepToSend.anchorX,
                    anchorY = stepToSend.anchorY,
                    endX = stepToSend.endX,
                    endY = stepToSend.endY,
                    needsReanchor = stepToSend.needsReanchor
                ) { recordInjection(throttled = true) }
                if (sent && (targetOwner == InputDispatcher.OWNER_FIRE_VIEW || targetOwner == InputDispatcher.OWNER_VIEW)) {
                    emitFireViewFinger(
                        visible = true,
                        xPx = stepToSend.endX,
                        yPx = stepToSend.endY,
                        forFireHold = (targetOwner == InputDispatcher.OWNER_FIRE_VIEW)
                    )
                }
            } finally {
                viewDispatchInFlight.set(false)
                if (isGameInForeground && isViewAimTriggeredNow() && viewAimEngine.hasPendingDelta()) {
                    flushMouseLookIfReady()
                }
            }
        }

        // Never idle-lift the finger while Fire + View or Free Look (Eye) is held down.
        // Update deadline lock-free instead of cancelling/reallocating a Job 1000 times per second!
        if (targetOwner == InputDispatcher.OWNER_VIEW && viewNode?.onlyReleaseAtEdge != true) {
            val releaseDelayMs = ((viewNode?.releaseDelayMs ?: 0) + 750).coerceIn(180, 1500).toLong()
            lastViewIdleSeq = seq
            viewIdleDeadlineNs = nowNs + releaseDelayMs * 1_000_000L
            if (viewIdleJob?.isActive != true) {
                viewIdleJob = scope.launch {
                    var waitMs = releaseDelayMs
                    while (isActive && waitMs > 0L) {
                        val targetDeadline = viewIdleDeadlineNs
                        val seenSeq = lastViewIdleSeq
                        delay(waitMs.coerceAtLeast(1L))
                        if (!usesWallClock) {
                            if (lastViewIdleSeq == seenSeq && viewIdleDeadlineNs == targetDeadline) {
                                break
                            }
                            val deltaMs = (viewIdleDeadlineNs - targetDeadline) / 1_000_000L
                            waitMs = if (deltaMs > 0L) deltaMs.coerceAtMost(releaseDelayMs) else releaseDelayMs
                        } else {
                            val remainingMs = (viewIdleDeadlineNs - currentClockNs()) / 1_000_000L
                            waitMs = if (remainingMs > 0L) remainingMs else 0L
                        }
                    }
                    commandScope.launch {
                        if (viewMoveSeq.get() == lastViewIdleSeq &&
                            !fireViewActive &&
                            !freeLookActive
                        ) {
                            dispatcher.releaseViewPointer()
                            emitFireViewFinger(false)
                            viewAimEngine.resetAnchor()
                            viewPressDelaySatisfied = false
                        }
                    }
                }
            }
        } else {
            viewIdleJob?.cancel()
            viewIdleJob = null
        }
    }

    private fun recordEvent(raw: String) {
        updateDiagnostics { cur ->
            cur.copy(
                backendName = dispatcher.activeBackendLabel,
                eventsCaptured = cur.eventsCaptured + 1,
                heldKeyCount = keyboardState.heldCount(),
                lastRawEvent = raw
            )
        }
    }

    private fun recordInjection(throttled: Boolean = false) {
        pendingTelemetryInjections.incrementAndGet()
        if (throttled) {
            val nowNs = currentClockNs()
            if (nowNs - lastDiagnosticsEmitNs < 66_000_000L) {
                return
            }
        }
        updateDiagnostics { cur ->
            cur.copy(
                backendName = dispatcher.activeBackendLabel,
                activeSlots = dispatcher.activeSlotCount()
            )
        }
    }

    private inline fun runAfterDelay(delayMs: Long, crossinline block: () -> Unit) {
        if (delayMs <= 0L) {
            commandScope.launch { block() }
        } else {
            scope.launch {
                delay(delayMs)
                commandScope.launch { block() }
            }
        }
    }

    private inline fun updateDiagnostics(transform: (InputBridgeDiagnostics) -> InputBridgeDiagnostics) {
        lastDiagnosticsEmitNs = currentClockNs()
        val extraEvents = pendingTelemetryEvents.getAndSet(0)
        val extraInjections = pendingTelemetryInjections.getAndSet(0)
        _diagnostics.value = transform(
            _diagnostics.value.copy(
                eventsCaptured = _diagnostics.value.eventsCaptured + extraEvents,
                injectionsSent = _diagnostics.value.injectionsSent + extraInjections,
                processingRateHz = mouseProcessingRateHz,
                observedMouseHz = measuredMouseHz
            )
        )
    }

    companion object {
        private const val TAG = "GameInputBridge"
        private const val COOLDOWN_06_MS = 600L
        private const val MAX_GRAB_RETRIES = 3
        const val ARIB_IDLE_TIMEOUT_MS = com.example.data.model.AppPreferences.ARIB_IDLE_RESTART_MS
        private val EVDEV_PATH_REGEX = Regex("^/dev/input/event\\d+$")
        private val DEFAULT_CLOCK_MS: () -> Long = { System.currentTimeMillis() }

        fun isValidEvdevPath(path: String?): Boolean =
            path != null && EVDEV_PATH_REGEX.matches(path)
    }
}
