package com.example.data

import com.example.data.model.ComponentType
import com.example.data.model.ControlSettingsKind
import com.example.data.model.KeyNode
import com.example.data.model.KeymapProfile
import com.example.data.model.MacroStepCodec
import com.example.data.model.MouseDisplayPosition
import com.example.data.model.NodeColorTag
import com.example.data.model.SensitivitySwitchMode
import com.example.data.model.TouchBehaviorType
import com.example.engine.KeyLabelMapper
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

object ProfileSerializer {

    fun suggestedFileName(profileName: String): String {
        val cleaned = profileName
            .trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_')
            .take(40)
            .ifBlank { "keymap_profile" }
        return "KeyForge_${cleaned}.json"
    }

    fun exportToJson(profile: KeymapProfile): String {
        val root = JSONObject()
        root.put("schema", "keyforge_profile_v3")
        root.put("name", profile.name)
        root.put("gamePackageName", profile.gamePackageName)
        root.put("description", profile.description)
        root.put("overlayOpacity", profile.overlayOpacity.toDouble())
        root.put("showKeyLabels", profile.showKeyLabels)

        val nodesArray = JSONArray()
        profile.nodes.forEach { n ->
            val obj = JSONObject()
            obj.put("componentType", n.componentType.name)
            obj.put("label", n.label)
            obj.put("hotkeyCode", n.hotkeyCode)
            obj.put("hotkeyLabel", n.hotkeyLabel)
            obj.put("xRatio", n.xRatio.toDouble())
            obj.put("yRatio", n.yRatio.toDouble())
            obj.put("endXRatio", n.endXRatio.toDouble())
            obj.put("endYRatio", n.endYRatio.toDouble())
            obj.put("radiusDp", n.radiusDp.toDouble())
            obj.put("enabled", n.enabled)
            obj.put("nodeOpacity", n.nodeOpacity.toDouble())
            obj.put("touchType", n.touchType.name)
            obj.put("crazyTapCps", n.crazyTapCps)
            obj.put("loopIntervalMs", n.loopIntervalMs)
            obj.put("loopTapDurationMs", n.loopTapDurationMs)
            obj.put("loopMaxDurationMs", n.loopMaxDurationMs)
            obj.put("resetViewFinger", n.resetViewFinger)
            obj.put("resetJoystick", n.resetJoystick)
            obj.put("switchMouseDisplay", n.switchMouseDisplay)
            obj.put("colorTag", n.colorTag.name)
            obj.put("switchMouseHotkey", n.switchMouseHotkey)
            obj.put("resetViewHotkey", n.resetViewHotkey)
            obj.put("mouseDisplayPosition", n.mouseDisplayPosition.name)
            obj.put("customViewFrame", n.customViewFrame)
            obj.put("viewFrameLeft", n.viewFrameLeft.toDouble())
            obj.put("viewFrameTop", n.viewFrameTop.toDouble())
            obj.put("viewFrameRight", n.viewFrameRight.toDouble())
            obj.put("viewFrameBottom", n.viewFrameBottom.toDouble())
            obj.put("sensitivityX", n.sensitivityX)
            obj.put("sensitivityY", n.sensitivityY)
            obj.put("linkSensitivity", n.linkSensitivity)
            obj.put("switchSensitivityHotkey", n.switchSensitivityHotkey)
            obj.put("switchSensitivityMode", n.switchSensitivityMode.name)
            obj.put("switchedSensitivityX", n.switchedSensitivityX)
            obj.put("switchedSensitivityY", n.switchedSensitivityY)
            obj.put("onlyReleaseAtEdge", n.onlyReleaseAtEdge)
            obj.put("releaseDelayMs", n.releaseDelayMs)
            obj.put("pressDelayMs", n.pressDelayMs)
            obj.put("mouseAcceleration", n.mouseAcceleration.toDouble())
            obj.put("counterAcceleration", n.counterAcceleration.toDouble())
            obj.put("preventViewFreeze", n.preventViewFreeze)
            obj.put("smoothAimCurve", n.smoothAimCurve)
            obj.put("swipeDurationMs", n.swipeDurationMs)
            obj.put("swipeSpeed", n.swipeSpeed.toDouble())
            obj.put("swipeSensitivity", n.swipeSensitivity.toDouble())
            obj.put("macroStepsJson", n.macroStepsJson)
            obj.put("configJson", n.configJson)
            nodesArray.put(obj)
        }
        root.put("nodes", nodesArray)
        return root.toString(2)
    }

    fun importFromJson(json: String, targetPackageName: String? = null): Result<KeymapProfile> {
        return runCatching {
            val payload = extractJsonPayload(json)
            if (payload.isBlank()) {
                throw IllegalArgumentException("Keymap JSON is empty. Paste JSON text or choose a .json file.")
            }

            val parsedValue = JSONTokener(payload).nextValue()
            val root: JSONObject
            val arr: JSONArray

            when (parsedValue) {
                is JSONArray -> {
                    root = JSONObject()
                    arr = parsedValue
                }
                is JSONObject -> {
                    val unwrapped = unwrapContainer(parsedValue)
                    root = unwrapped
                    arr = findNodesArray(unwrapped)
                        ?: throw IllegalArgumentException("Invalid keymap JSON: missing 'nodes' array.")
                }
                else -> {
                    throw IllegalArgumentException("Input is not a valid KeyForge JSON profile.")
                }
            }

            val name = root.optSafeString("name")
                .ifBlank { root.optSafeString("profileName") }
                .ifBlank { "Imported Keymap" }
            val jsonPkg = root.optSafeString("gamePackageName")
                .ifBlank { root.optSafeString("packageName") }
            val gamePkg = targetPackageName?.takeIf { it.isNotBlank() }
                ?: jsonPkg.ifBlank { "com.unknown.game" }
            val description = root.optSafeString("description", "Imported from KeyForge JSON")
                .ifBlank { "Imported from KeyForge JSON" }
            val opacity = root.optSafeFloat("overlayOpacity", 0.72f, 0.15f, 1.0f)
            val showLabels = root.optSafeBoolean("showKeyLabels", true)

            val nodes = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i)
                        ?: throw IllegalArgumentException("Node #${i + 1} is not a valid JSON object.")
                    add(parseNodeObject(o))
                }
            }

            KeymapProfile(
                gamePackageName = gamePkg,
                name = name,
                description = description,
                overlayOpacity = opacity,
                showKeyLabels = showLabels,
                nodes = nodes
            )
        }
    }

    private fun parseNodeObject(o: JSONObject): KeyNode {
        val componentType = parseComponentType(o.optSafeString("componentType", "TOUCH"))

        var hotkeyCode = o.optSafeInt("hotkeyCode", 0, -1000, 10000)
        var hotkeyLabel = o.optSafeString("hotkeyLabel", "Unset").ifBlank { "Unset" }
        if (hotkeyCode == 0 && !hotkeyLabel.equals("Unset", ignoreCase = true)) {
            hotkeyCode = KeyLabelMapper.keyCodeForLabel(hotkeyLabel) ?: 0
        } else if (hotkeyCode != 0 && hotkeyLabel.equals("Unset", ignoreCase = true)) {
            hotkeyLabel = KeyLabelMapper.labelForKeyCode(hotkeyCode)
        }

        val frameLeft = o.optSafeFloat("viewFrameLeft", 0.53f, 0.02f, 0.90f)
        val frameTop = o.optSafeFloat("viewFrameTop", 0.14f, 0.02f, 0.85f)
        val frameRight = o.optSafeFloat("viewFrameRight", 0.95f, 0.15f, 0.98f)
            .coerceAtLeast((frameLeft + 0.05f).coerceAtMost(0.98f))
        val frameBottom = o.optSafeFloat("viewFrameBottom", 0.86f, 0.15f, 0.98f)
            .coerceAtLeast((frameTop + 0.05f).coerceAtMost(0.98f))

        val rawMacroSteps = o.optSafeString("macroStepsJson")
            .ifBlank { o.optSafeString("macroSteps") }
            .ifBlank { "[]" }
        val normalizedMacroSteps = if (componentType == ComponentType.MACRO) {
            MacroStepCodec.encode(MacroStepCodec.parse(rawMacroSteps))
        } else {
            rawMacroSteps
        }

        val rawConfigJson = o.optSafeString("configJson")
            .ifBlank { o.optSafeString("config") }
        val validatedConfigJson = validateConfigJson(rawConfigJson, componentType)

        val baseNode = KeyNode(
            componentType = componentType,
            label = o.optSafeString("label", "K").ifBlank { "K" },
            hotkeyCode = hotkeyCode,
            hotkeyLabel = hotkeyLabel,
            xRatio = o.optSafeFloat("xRatio", 0.5f, 0.03f, 0.97f),
            yRatio = o.optSafeFloat("yRatio", 0.5f, 0.05f, 0.95f),
            endXRatio = o.optSafeFloat("endXRatio", 0.6f, 0.03f, 0.97f),
            endYRatio = o.optSafeFloat("endYRatio", 0.5f, 0.05f, 0.95f),
            radiusDp = o.optSafeFloat("radiusDp", 24f, 16f, 76f),
            enabled = o.optSafeBoolean("enabled", true),
            nodeOpacity = o.optSafeFloat("nodeOpacity", 1.0f, 0.15f, 1.0f),
            touchType = parseTouchType(o.optSafeString("touchType", "TAP")),
            crazyTapCps = o.optSafeInt("crazyTapCps", 10, 1, 30),
            loopIntervalMs = o.optSafeInt("loopIntervalMs", 80, 15, 2000),
            loopTapDurationMs = o.optSafeInt("loopTapDurationMs", 35, 10, 500),
            loopMaxDurationMs = o.optSafeInt("loopMaxDurationMs", 0, 0, 15000),
            resetViewFinger = o.optSafeBoolean("resetViewFinger", false),
            resetJoystick = o.optSafeBoolean("resetJoystick", false),
            switchMouseDisplay = o.optSafeBoolean("switchMouseDisplay", false),
            colorTag = parseEnum(o.optSafeString("colorTag", "INDIGO"), NodeColorTag.INDIGO),
            switchMouseHotkey = o.optSafeString("switchMouseHotkey", "Mouse-M"),
            resetViewHotkey = o.optSafeString("resetViewHotkey", "Return"),
            mouseDisplayPosition = parseEnum(
                o.optSafeString("mouseDisplayPosition", "CENTER"),
                MouseDisplayPosition.CENTER
            ),
            customViewFrame = o.optSafeBoolean("customViewFrame", false),
            viewFrameLeft = frameLeft,
            viewFrameTop = frameTop,
            viewFrameRight = frameRight,
            viewFrameBottom = frameBottom,
            sensitivityX = o.optSafeInt("sensitivityX", 104, 1, 1000),
            sensitivityY = o.optSafeInt("sensitivityY", 118, 1, 1000),
            linkSensitivity = o.optSafeBoolean("linkSensitivity", false),
            switchSensitivityHotkey = o.optSafeString("switchSensitivityHotkey", ""),
            switchSensitivityMode = parseEnum(
                o.optSafeString("switchSensitivityMode", "LONG_PRESS"),
                SensitivitySwitchMode.LONG_PRESS
            ),
            switchedSensitivityX = o.optSafeInt("switchedSensitivityX", 411, 1, 1000),
            switchedSensitivityY = o.optSafeInt("switchedSensitivityY", 412, 1, 1000),
            onlyReleaseAtEdge = o.optSafeBoolean("onlyReleaseAtEdge", false),
            releaseDelayMs = o.optSafeInt("releaseDelayMs", 0, 0, 500),
            pressDelayMs = o.optSafeInt("pressDelayMs", 0, 0, 500),
            mouseAcceleration = o.optSafeFloat("mouseAcceleration", 0.0f, 0f, 3.0f),
            counterAcceleration = o.optSafeFloat("counterAcceleration", 6.0f, 0f, 15f),
            preventViewFreeze = o.optSafeBoolean("preventViewFreeze", true),
            smoothAimCurve = o.optSafeBoolean("smoothAimCurve", true),
            swipeDurationMs = o.optSafeInt("swipeDurationMs", 180, 20, 1500),
            swipeSpeed = o.optSafeFloat("swipeSpeed", 1.0f, 0.25f, 4.0f),
            swipeSensitivity = o.optSafeFloat("swipeSensitivity", 1.0f, 0.25f, 3.0f),
            macroStepsJson = normalizedMacroSteps,
            configJson = validatedConfigJson
        )
        return if (validatedConfigJson.isBlank() &&
            componentType == ComponentType.SWIPE &&
            (baseNode.swipeSpeed != 1.0f || baseNode.swipeSensitivity != 1.0f)
        ) {
            baseNode.copy(
                configJson = com.example.data.model.ControlConfigCodec.encode(
                    com.example.data.model.ControlConfigCodec.synthesizeFromNode(baseNode)
                )
            )
        } else {
            baseNode
        }
    }

    private fun validateConfigJson(raw: String, componentType: ComponentType): String {
        if (raw.isBlank()) return ""
        return runCatching {
            val obj = JSONObject(raw)
            val kind = ControlSettingsKind.valueOf(obj.optString("kind"))
            val expectedKinds = when (componentType) {
                ComponentType.JOYSTICK -> setOf(ControlSettingsKind.MOVEMENT_WASD)
                ComponentType.FPS_VIEW -> setOf(ControlSettingsKind.FPS_VIEW)
                ComponentType.FREE_LOOK -> setOf(ControlSettingsKind.FREE_LOOK)
                ComponentType.FIRE_VIEW -> setOf(ControlSettingsKind.FIRE_VIEW)
                ComponentType.MOUSE_PICK -> setOf(ControlSettingsKind.MOUSE_PICK)
                ComponentType.AIM_SCOPE -> setOf(ControlSettingsKind.AIM_SCOPE)
                ComponentType.SWIPE -> setOf(ControlSettingsKind.SWIPE)
                ComponentType.MACRO -> setOf(ControlSettingsKind.MACRO)
                ComponentType.TOUCH, ComponentType.MOUSE_SCROLL -> setOf(
                    ControlSettingsKind.NORMAL_TAP,
                    ControlSettingsKind.HOLD,
                    ControlSettingsKind.REPEATED_TAP
                )
            }
            if (kind in expectedKinds) obj.toString() else ""
        }.getOrDefault("")
    }

    private fun unwrapContainer(root: JSONObject): JSONObject {
        if (findNodesArray(root) != null) return root
        val wrapperKeys = listOf("profile", "keymap", "data")
        for (key in wrapperKeys) {
            val nested = root.optJSONObject(key)
            if (nested != null && findNodesArray(nested) != null) {
                return nested
            }
        }
        return root
    }

    private fun findNodesArray(obj: JSONObject): JSONArray? {
        val keys = listOf("nodes", "controls", "keys", "mappings")
        for (k in keys) {
            val arr = obj.optJSONArray(k)
            if (arr != null) return arr
        }
        return null
    }

    /**
     * Cleans BOM / zero-width chars, markdown code fences, double-encoded JSON strings,
     * and surrounding share-sheet header/footer text so real-world pasted or shared JSON succeeds.
     */
    internal fun extractJsonPayload(raw: String): String {
        var text = raw
            .replace("\uFEFF", "")
            .replace("\u200B", "")
            .replace("\u200E", "")
            .replace("\u200F", "")
            .trim()
        if (text.isEmpty()) return ""

        // Strip markdown code blocks (```json ... ``` or ``` ... ```)
        if (text.contains("```")) {
            val fenceRegex = Regex("```(?:json|JSON)?\\s*([\\s\\S]*?)```")
            val match = fenceRegex.find(text)
            if (match != null) {
                text = match.groupValues[1].trim()
            } else {
                text = text.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
                    .removeSuffix("```").trim()
            }
        }

        // Unwrap double-encoded JSON string literal if copied from a serialized string
        if (text.startsWith("\"") && text.endsWith("\"")) {
            val unwrapped = runCatching { JSONTokener(text).nextValue() as? String }.getOrNull()
            if (!unwrapped.isNullOrBlank()) {
                text = unwrapped.trim()
            }
        }

        val firstBrace = text.indexOf('{')
        val firstBracket = text.indexOf('[')
        val start = when {
            firstBrace >= 0 && firstBracket >= 0 -> minOf(firstBrace, firstBracket)
            firstBrace >= 0 -> firstBrace
            firstBracket >= 0 -> firstBracket
            else -> return text
        }

        val openChar = text[start]
        val closeChar = if (openChar == '{') '}' else ']'
        var depth = 0
        var inString = false
        var escaped = false

        for (i in start until text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\' && inString) {
                escaped = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == openChar) {
                    depth++
                } else if (c == closeChar) {
                    depth--
                    if (depth == 0) {
                        return text.substring(start, i + 1)
                    }
                }
            }
        }
        return text.substring(start)
    }

    private fun parseComponentType(raw: String): ComponentType {
        val norm = raw.trim().uppercase(Locale.US).replace(' ', '_').replace('+', '_')
        return when (norm) {
            "WASD", "MOVEMENT", "MOVEMENT_WASD" -> ComponentType.JOYSTICK
            "FPSVIEW", "VIEW" -> ComponentType.FPS_VIEW
            "FIREVIEW", "FIRE_AND_VIEW" -> ComponentType.FIRE_VIEW
            "FREELOOK", "EYE" -> ComponentType.FREE_LOOK
            "AIMSCOPE", "SCOPE", "ADS" -> ComponentType.AIM_SCOPE
            "MOUSEPICK" -> ComponentType.MOUSE_PICK
            "MOUSESCROLL", "SCROLL" -> ComponentType.MOUSE_SCROLL
            else -> runCatching { ComponentType.valueOf(norm) }.getOrDefault(ComponentType.TOUCH)
        }
    }

    private fun parseTouchType(raw: String): TouchBehaviorType {
        val norm = raw.trim().uppercase(Locale.US)
        return when (norm) {
            "CRAZY_TAP" -> TouchBehaviorType.LOOP_TAP
            "NORMAL_TAP" -> TouchBehaviorType.TAP
            else -> runCatching { TouchBehaviorType.valueOf(norm) }.getOrDefault(TouchBehaviorType.TAP)
        }
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String, fallback: T): T {
        val norm = raw.trim().uppercase(Locale.US)
        return runCatching { enumValueOf<T>(norm) }.getOrDefault(fallback)
    }

    private fun JSONObject.optSafeString(key: String, fallback: String = ""): String {
        if (!has(key) || isNull(key)) return fallback
        val v: Any = opt(key) ?: return fallback
        if (v == JSONObject.NULL) return fallback
        return when (v) {
            is JSONObject -> v.toString()
            is JSONArray -> v.toString()
            else -> v.toString()
        }
    }

    private fun JSONObject.optSafeFloat(
        key: String,
        fallback: Float,
        min: Float,
        max: Float
    ): Float {
        if (!has(key) || isNull(key)) return fallback.coerceIn(min, max)
        val v: Any = opt(key) ?: return fallback.coerceIn(min, max)
        val raw = when (v) {
            is Number -> v.toFloat()
            is String -> v.trim().toFloatOrNull()
            else -> null
        } ?: return fallback.coerceIn(min, max)
        if (!raw.isFinite()) return fallback.coerceIn(min, max)
        return raw.coerceIn(min, max)
    }

    private fun JSONObject.optSafeInt(
        key: String,
        fallback: Int,
        min: Int,
        max: Int
    ): Int {
        if (!has(key) || isNull(key)) return fallback.coerceIn(min, max)
        val v: Any = opt(key) ?: return fallback.coerceIn(min, max)
        val raw = when (v) {
            is Number -> v.toInt()
            is String -> v.trim().toDoubleOrNull()?.toInt()
            else -> null
        } ?: return fallback.coerceIn(min, max)
        return raw.coerceIn(min, max)
    }

    private fun JSONObject.optSafeBoolean(key: String, fallback: Boolean): Boolean {
        if (!has(key) || isNull(key)) return fallback
        val v: Any = opt(key) ?: return fallback
        return when (v) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> when (v.trim().lowercase(Locale.US)) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> fallback
            }
            else -> fallback
        }
    }
}
