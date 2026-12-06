package com.phoneuse.agent

import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelTurn
import com.phoneuse.model.ToolSpec
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HelperStepObservationsTest {
    private enum class End { LAST_ACTION, REPORT, FOREIGN_REFERENCE }

    /** Read the reference actually delivered to this model. Neither side can see the other's request. */
    private class Script(val answer: (Int, String?) -> ModelTurn) : ModelClient {
        val refs = mutableListOf<String?>()
        val reminders = mutableListOf<String?>()
        val inputs = mutableListOf<List<InputItem>>()
        override suspend fun next(
            instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit,
        ): ModelTurn {
            inputs += input.toList()
            val reminder = input.filterIsInstance<InputItem.DeveloperText>().lastOrNull()?.text
            reminders += reminder
            val ref = reminder?.lineSequence()?.last()
                ?.takeIf { it.startsWith("Previous action observation ref: ") }?.substringAfterLast(' ')
            refs += ref
            return answer(refs.size, ref)
        }
    }

    private fun action(id: String, name: String, args: JsonObjectBuilder.() -> Unit) = ModelTurn(
        null, listOf(InputItem.FunctionCall(id, name, buildJsonObject(args).toString())), null,
    )

    private fun JsonObjectBuilder.note(ref: String?, text: String) {
        if (ref != null) putJsonObject(StepObservations.FIELD) {
            put("ref", ref)
            put("text", text)
        }
    }

    private fun screen(label: String) = ScreenSnapshot("com.fixture", 1080, 2400, listOf(
        UiNode(0, listOf(0), "android.widget.Button", label, null, null, null, Bounds(100, 100, 300, 160), clickable = true),
    ))

    private data class Run(val events: List<AgentEvent>, val mainRefs: List<String?>, val helperRefs: List<String?>, val device: List<String>)

    @Test fun aGenericDelegationIdentifiesItsLastControlOnlyInTheReturnedToolOutput() = runTest {
        suspend fun handoff(target: UiNode, lastTool: String, enabled: Boolean): String {
            val pages = listOf(screen("Menu"), screen("").copy(roots = listOf(target)), screen("Results"))
            val device = FakeDeviceController(pages)
            device.snapshotHook = { pages[device.calls.count { it.startsWith("tap(") || it.startsWith("longPress(") }] }
            val main = Script { turn, ref -> when (turn) {
                1 -> action("delegate", "delegate") { put("task", "Browse the menu"); put("max_steps", 2) }
                2 -> action("finish", "finish") { put("summary", "Done"); note(ref, "Results appeared.") }
                else -> error("Unexpected main request")
            } }
            val helper = Script { turn, _ -> when (turn) {
                1 -> action("menu", "tap") { put("index", 1) }
                2 -> action("target", lastTool) { put("index", 1) }
                else -> error("Unexpected helper request")
            } }
            val loop = AgentLoop(main, ToolExecutor(device, FakeUserGate()), SteeringQueue(), helperModel = helper,
                describePreviousStep = enabled)
            val events = loop.run(emptyList(), "Browse the menu", observeFirst = false).toList()
            assertTrue(events.toString(), events.last() is AgentEvent.Finished)
            assertEquals(2, main.inputs.size)
            assertEquals(2, helper.inputs.size)
            assertEquals(enabled, main.refs.last() != null)
            assertTrue(main.reminders.none { it?.contains(target.text!!) == true })
            return main.inputs.last().filterIsInstance<InputItem.FunctionOutput>().single().output
        }
        val search = screen("Search").roots.single()
        for (tool in listOf("tap", "long_press")) {
            assertTrue(handoff(search, tool, true).contains("Last helper control label: \"Search\""))
        }
        assertFalse(handoff(search, "tap", false).contains("Search"))
        val privateField = search.copy(text = "Private draft", editable = true)
        assertFalse(handoff(privateField, "tap", true).contains("Private draft"))
    }

    private suspend fun run(end: End, enabled: Boolean): Run {
        val pages = listOf(screen("Start"), screen("Search"), screen("Results"))
        val device = FakeDeviceController(pages)
        device.snapshotHook = { pages[device.calls.count { it.startsWith("tap(") }] }
        var mainRef: String? = null
        var helperRef: String? = null
        val main = Script { turn, ref ->
            when (turn) {
                1 -> action("main-tap", "tap") { put("index", 1) }
                2 -> action("delegate", "delegate") {
                    mainRef = ref
                    put("task", "Tap Search")
                    put("max_steps", if (end == End.LAST_ACTION) 1 else 2)
                    note(ref, "Search is open.")
                }
                3 -> action("finish", "finish") {
                    put("summary", "Done")
                    // A report already consumed its reference, regardless of whether the supplied text made sense.
                    note(if (end == End.LAST_ACTION) ref else helperRef, "Results are visible.")
                }
                else -> error("Unexpected main request $turn")
            }
        }
        val helper = Script { turn, ref ->
            when (turn) {
                1 -> action("helper-tap", "tap") { put("index", 1) }
                2 -> action("report", "report") {
                    helperRef = ref
                    put("result", "Done")
                    note(if (end == End.FOREIGN_REFERENCE) mainRef else ref, "Results are visible.")
                }
                else -> error("Unexpected helper request $turn")
            }
        }
        val loop = AgentLoop(main, ToolExecutor(device, FakeUserGate()), SteeringQueue(), helperModel = helper,
            describePreviousStep = enabled)
        val events = loop.run(emptyList(), "Open Search and use the helper to see results", observeFirst = true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        if (enabled) {
            val reader = if (end == End.LAST_ACTION) main else helper
            assertTrue(reader.reminders.last().orEmpty().contains("after the helper's tap call"))
        }
        return Run(events, main.refs, helper.refs, device.calls)
    }

    @Test fun reportOrHandoffDescribesOnlyTheHelperActionWithTheSameNumberOfRequestsAndDeviceOperations() = runTest {
        for (end in End.entries) {
            val baseline = run(end, false)
            val enabled = run(end, true)
            assertEquals(3, enabled.mainRefs.size)
            assertEquals(if (end == End.LAST_ACTION) 1 else 2, enabled.helperRefs.size)
            assertEquals(baseline.mainRefs.size, enabled.mainRefs.size)
            assertEquals(baseline.helperRefs.size, enabled.helperRefs.size)
            assertEquals(baseline.device, enabled.device)
            assertEquals(2, enabled.device.count { it.startsWith("tap(") })
            assertTrue(baseline.mainRefs.all { it == null } && baseline.helperRefs.all { it == null })
            assertTrue(baseline.events.none { it is AgentEvent.StepObserved })
            assertNull(enabled.helperRefs.first())
            assertTrue(enabled.mainRefs[1] != null)
            assertEquals(end == End.LAST_ACTION, enabled.mainRefs.last() != null)
            if (end != End.LAST_ACTION) {
                assertTrue(enabled.helperRefs[1] != null)
                assertFalse(enabled.mainRefs[1] == enabled.helperRefs[1])
            }
            val actions = enabled.events.filterIsInstance<AgentEvent.Acting>()
            assertEquals(3, actions.size) // main tap, delegate header, helper tap
            val expected = buildList {
                add(AgentEvent.StepObserved(actions.first().stepId!!, "Search is open."))
                if (end != End.FOREIGN_REFERENCE) add(AgentEvent.StepObserved(actions.last().stepId!!, "Results are visible."))
            }
            assertEquals(end.name, expected, enabled.events.filterIsInstance<AgentEvent.StepObserved>())
            assertTrue(enabled.events.filterIsInstance<AgentEvent.StepDetail>()
                .last { it.stepId == actions.last().stepId }.uncertain != null)
        }
    }
}
