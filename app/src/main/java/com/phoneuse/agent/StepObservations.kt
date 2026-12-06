package com.phoneuse.agent

import com.phoneuse.model.InputItem.FunctionCall
import com.phoneuse.model.ToolSpec
import com.phoneuse.screen.CompressedScreen
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One model's opportunity to describe the screen returned by a specific action in this run. */
internal class StepObservations(private val carries: Set<String>, private val fromHelper: Boolean = false) {
    private data class Pending(
        val id: Int, val source: String, val screen: CompressedScreen, val ref: String, val treeOnly: Boolean,
        val targetLabel: String?,
    )
    private var pending: Pending? = null
    val targetLabel: String? get() = pending?.targetLabel

    val reminder: String?
        get() = pending?.let {
            val basis = if (it.treeOnly) "Use only the latest screen text. Ignore images from earlier screens.\n" else ""
            "Describe the screen after ${it.source} call.\n" + basis + "Previous action observation ref: ${it.ref}"
        }

    /** Only the executor's eligible action results should open an observation. */
    fun open(stepId: Int, toolName: String, screen: CompressedScreen, treeOnly: Boolean = false, targetLabel: String? = null): String? {
        // Only fixed tool names belong in app instructions. The screen, arguments and provider call IDs are data.
        if (toolName !in ToolExecutor.DEVICE_TOOLS) {
            clear()
            return null
        }
        val source = if (fromHelper) "the helper's $toolName" else "your $toolName"
        return issue(stepId, source, screen, treeOnly, targetLabel)
    }

    private fun issue(stepId: Int, source: String, screen: CompressedScreen, treeOnly: Boolean, targetLabel: String?): String? {
        pending = if (carries.isEmpty() || screen.captureBlocked || (treeOnly && screen.elements.values.none { it.visibleToUser })) {
            null
        } else {
            Pending(stepId, source, screen, UUID.randomUUID().toString(), treeOnly, targetLabel)
        }
        return pending?.ref
    }

    fun clear() {
        pending = null
    }

    /** A speculative turn was discarded. Only the new screen may now be described. */
    fun refresh(screen: CompressedScreen?) {
        val last = pending ?: return
        if (screen == null) clear() else issue(last.id, last.source, screen, treeOnly = true, targetLabel = last.targetLabel)
    }

    /** Relinquish this owner's reference when returning control. A different screen cannot speak for it. */
    fun transferTo(other: StepObservations, screen: CompressedScreen?): Boolean {
        val last = pending ?: return false
        clear()
        if (other.pending != null || last.screen !== screen) return false
        return other.issue(last.id, last.source, last.screen, treeOnly = true, targetLabel = last.targetLabel) != null
    }

    /** Examine just the calls the loop accepted from the next ordinary turn, once per accepted turn. */
    fun accept(calls: List<FunctionCall>): Pair<Int, String>? {
        val last = pending ?: return null
        clear()
        var observation: String? = null
        for (call in calls) {
            if (call.name !in carries) continue
            val args = arguments(call) ?: return null
            val field = args[FIELD] ?: continue
            val value = field as? JsonObject ?: return null
            if (value.keys != observationFields || value.string("ref") != last.ref) return null
            val text = value.string("text") ?: return null
            if (text.isBlank() || text.length > MAX_LENGTH) return null
            if (text.any { it.isISOControl() || it.category in forbiddenCategories }) return null
            val sentence = text.trim()
            if (observation != null && observation != sentence) return null
            observation = sentence
        }
        return observation?.let { last.id to it }
    }

    /** Keep the provider's original call (including signatures) in replay. Strip only the app's outer field for execution. */
    fun dispatch(call: FunctionCall): FunctionCall {
        if (call.name !in carries) return call
        val args = arguments(call) ?: return call
        if (FIELD !in args) return call
        return call.copy(argumentsJson = JsonObject(args - FIELD).toString())
    }

    companion object {
        const val FIELD = "previous_step_observation"
        const val INSTRUCTION =
            "When the app supplies a previous action observation ref, use the screen returned by that action. " +
            "If it clearly shows what happened, attach previous_step_observation with that exact ref and one short " +
            "plain-language sentence in the user's language to your next ordinary tool call if its schema allows it. " +
            "Describe only evidence relevant to that action. An unrelated change such as a ticking clock or navigation " +
            "elsewhere cannot confirm the outcome. Do not infer a cause or claim the intended effect without visible evidence. " +
            "Omit private values, typed text, and quoted screen content. " +
            "If the outcome is uncertain or the tool has no such field, omit the observation. Never call a tool just to report it."

        private const val MAX_LENGTH = 240
        private val observationFields = setOf("ref", "text")
        private val forbiddenCategories = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)
        private val fieldSchema = obj(
            "ref" to str("The previous action observation ref supplied for this turn."),
            "text" to str("One short sentence about the outcome visible on the returned screen."),
            required = listOf("ref", "text"),
        )

        fun canDecorate(spec: ToolSpec): Boolean {
            val properties = spec.parameters["properties"] as? JsonObject ?: return false
            return spec.parameters["type"] == JsonPrimitive("object") && FIELD !in properties
        }

        fun decorate(spec: ToolSpec): ToolSpec {
            if (!canDecorate(spec)) return spec
            val properties = spec.parameters.getValue("properties") as JsonObject
            val decorated = JsonObject(properties + (FIELD to fieldSchema))
            return spec.copy(parameters = JsonObject(spec.parameters + ("properties" to decorated)))
        }

        private fun arguments(call: FunctionCall): JsonObject? = try {
            Json.parseToJsonElement(call.argumentsJson) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonObject.string(key: String): String? =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
