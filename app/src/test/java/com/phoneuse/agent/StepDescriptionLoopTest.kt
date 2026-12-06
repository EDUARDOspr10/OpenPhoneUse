package com.phoneuse.agent

import com.phoneuse.app.RunSteps
import com.phoneuse.chat.StepLog
import com.phoneuse.chat.StepsCodec
import com.phoneuse.i18n.Lang
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelTurn
import com.phoneuse.model.ToolSpec
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.*
import org.junit.Test

class StepDescriptionLoopTest {
    private class Script(val reply: (Int, String?) -> ModelTurn) : ModelClient {
        val inputs = mutableListOf<List<InputItem>>()
        val offeredTools = mutableListOf<Set<String>>()
        override suspend fun next(
            instructions: String, input: List<InputItem>, tools: List<ToolSpec>, onTextDelta: (String) -> Unit,
        ): ModelTurn {
            inputs += input.toList()
            offeredTools += tools.map { it.name }.toSet()
            val ref = input.filterIsInstance<InputItem.DeveloperText>().lastOrNull()?.text?.substringAfterLast(' ')
            return reply(inputs.size, ref)
        }
    }

    private fun screen(label: String) = ScreenSnapshot("test.app", 1080, 2400, listOf(UiNode(
        0, listOf(0), "android.widget.Button", label, null, null, "test.app:id/button",
        Bounds(0, 80, 200, 180), clickable = true,
    )))

    private fun call(name: String, ref: String? = null, note: String = "A list of results appeared.") =
        InputItem.FunctionCall(name, name, buildJsonObject {
            when (name) {
                "tap" -> put("index", 1)
                "finish" -> put("summary", "Done")
            }
            if (ref != null) putJsonObject(StepObservations.FIELD) {
                put("ref", ref)
                put("text", note)
            }
        }.toString())

    private fun turn(vararg calls: InputItem.FunctionCall) = ModelTurn(null, calls.toList(), null)
    private fun loop(model: Script, device: DeviceController, enabled: Boolean = true) =
        AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), describePreviousStep = enabled)

    @Test fun aLabeledLinkKeepsItsIntentSeparateFromItsObservedOutcomeInLiveAndSavedChat() = runTest {
        val uri = "maps:search:City%20Hall"
        val label = "Find City Hall on the map"
        val observed = "The map showed a City Hall result."
        val device = FakeDeviceController(listOf(screen("City Hall")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(InputItem.FunctionCall("open", "open_uri", buildJsonObject {
                put("uri", uri)
                put("label", label)
            }.toString()))
            2 -> turn(call("finish", requireNotNull(ref), observed))
            else -> error("Unexpected request")
        } }
        val live = mutableListOf<List<StepLog>>()
        val rows = RunSteps { live += it }
        loop(model, device).run(emptyList(), "Find City Hall", false).collect { event ->
            when (event) {
                is AgentEvent.Acting -> rows.append(event.description, event.stepId)
                is AgentEvent.StepDetail -> rows.result(event.stepId, event.direct, event.uncertain)
                is AgentEvent.StepObserved -> rows.observed(event.stepId, event.observation)
                is AgentEvent.Failed -> error(event.message)
                else -> Unit
            }
        }
        val direct = ActionFact.Dispatched("open_uri", true).detail()
        val expected = listOf(StepLog(label, direct, observed))
        assertEquals(label, live.first().single().text)
        assertEquals(expected, live.last())
        assertEquals(expected, StepsCodec.decode(StepsCodec.encode(rows.finish())))
        assertEquals(listOf("openUri($uri)"), device.calls.filter { it.startsWith("openUri(") })
        assertEquals(2, model.inputs.size)
    }

    @Test fun absentOrUnusableLinkLabelsUseTheLocalizedFallbackAndStillOpenTheOriginalUri() = runTest {
        val uri = "https://example.org/private-query"
        val labels = listOf(
            null, JsonNull, JsonPrimitive(42), buildJsonObject { put("text", "Open") }, JsonPrimitive("   "),
            JsonPrimitive("Search\nResults"), JsonPrimitive("x".repeat(1000)), JsonPrimitive(uri),
            JsonPrimitive("Open $uri"), JsonPrimitive("geo:0,0?q=park"), JsonPrimitive("Open android.settings.DISPLAY_SETTINGS"),
        )
        val previousLanguage = Lang.korean
        try {
            for (korean in listOf(false, true)) {
                Lang.korean = korean
                val device = FakeDeviceController(listOf(screen("Results")))
                val model = Script { n, _ ->
                    if (n > labels.size) turn(call("finish"))
                    else turn(InputItem.FunctionCall("open$n", "open_uri", buildJsonObject {
                        put("uri", uri)
                        labels[n - 1]?.let { put("label", it) }
                    }.toString()))
                }
                val events = loop(model, device).run(emptyList(), "Open the link", false).toList()
                assertTrue(events.toString(), events.last() is AgentEvent.Finished)
                val fallback = if (korean) "링크 열기" else "Open link"
                assertEquals(List(labels.size) { fallback }, events.filterIsInstance<AgentEvent.Acting>().map { it.description })
                assertEquals(List(labels.size) { "openUri($uri)" }, device.calls.filter { it.startsWith("openUri(") })
                assertEquals(labels.size + 1, model.inputs.size)
            }
        } finally {
            Lang.korean = previousLanguage
        }
    }

    @Test fun aLinkLabelCannotTurnAFailedOpenIntoASuccessfulOutcome() = runTest {
        val device = FakeDeviceController(listOf(screen("Home"))).apply { failAll = true }
        val model = Script { n, ref ->
            assertNull(ref)
            if (n == 1) turn(InputItem.FunctionCall("open", "open_uri", """{"uri":"maps:bus","label":"Find bus stops"}"""))
            else turn(call("finish"))
        }
        val events = loop(model, device).run(emptyList(), "Find bus stops", false).toList()
        assertEquals("Find bus stops", events.filterIsInstance<AgentEvent.Acting>().single().description)
        assertEquals(ActionFact.Failed.detail(), events.filterIsInstance<AgentEvent.StepDetail>().single().direct)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertEquals(2, model.inputs.size)
    }

    @Test fun searchObservationRidesTheNextTapWithoutAddingARequestOrDeviceRead() = runTest {
        suspend fun run(enabled: Boolean): List<String> {
            val device = FakeDeviceController(listOf(screen("Search")))
            device.snapshotHook = { if (device.calls.any { it.startsWith("tap(") }) screen("First result") else it }
            val model = Script { n, ref -> when (n) {
                1 -> turn(call("tap"), call("list_apps"))
                2 -> {
                    assertEquals(enabled, ref != null)
                    turn(call("tap", ref))
                }
                3 -> turn(call("finish"))
                else -> error("Unexpected follow-up call")
            } }
            val events = loop(model, device, enabled).run(emptyList(), "Open the first result", true).toList()
            val rows = events.filterIsInstance<AgentEvent.Acting>()
            assertEquals(3, rows.size)
            val seen = events.filterIsInstance<AgentEvent.StepObserved>()
            if (enabled) {
                assertEquals(AgentEvent.StepObserved(rows.first().stepId!!, "A list of results appeared."), seen.single())
                assertTrue(events.indexOf(seen.single()) > events.indexOf(rows[1]))
                assertTrue(events.indexOf(seen.single()) < events.indexOf(rows[2]))
                val request = model.inputs[1]
                assertEquals("list_apps", request.filterIsInstance<InputItem.FunctionOutput>().last().callId)
                assertTrue(request.filterIsInstance<InputItem.DeveloperText>().single().text.contains("after your tap call"))
            } else assertTrue(seen.isEmpty())
            assertTrue(events.last() is AgentEvent.Finished)
            assertEquals(3, model.inputs.size)
            assertEquals(2, device.calls.count { it.startsWith("tap(") })
            return device.calls
        }
        assertEquals(run(false), run(true))
    }

    @Test fun onlyTheAcceptedScreenCanDescribeTheTapAfterASpeculativeRestart() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> turn(call("finish", requireNotNull(ref), "From the discarded response."))
            3 -> turn(call("finish", requireNotNull(ref), "The results are visible."))
            else -> error("Unexpected follow-up call")
        } }
        device.quickWindowMs = 1000
        device.liveHash = { if (model.inputs.size == 2) 42 else null }
        device.snapshotHook = { if (model.inputs.size >= 2) screen("First result") else it }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(3, model.inputs.size)
        assertEquals("The results are visible.", events.filterIsInstance<AgentEvent.StepObserved>().single().observation)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun aTruncatedSpeculativeReplacementRevokesThePreviousScreenReference() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        var oldRef: String? = null
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> {
                oldRef = requireNotNull(ref)
                turn(call("finish", ref, "From the discarded response."))
            }
            3 -> {
                assertNull(ref)
                turn(call("finish", oldRef, "The results are visible."))
            }
            else -> error("Unexpected follow-up call")
        } }
        device.quickWindowMs = 1000
        device.liveHash = { if (model.inputs.size == 2) 42 else null }
        device.snapshotHook = { if (model.inputs.size >= 2) screen("First result").copy(truncated = true) else it }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.last() is AgentEvent.Finished)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
        assertEquals(3, model.inputs.size)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun aVoiceTakeoverBeforeTheReplacementScreenRevokesThePreviousActionReference() = runTest {
        val inner = FakeDeviceController(listOf(screen("Search")))
        var sessions = 0
        val device = object : DeviceController by inner {
            override fun interruptions() = sessions
        }
        var oldRef: String? = null
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> {
                oldRef = requireNotNull(ref)
                sessions++
                turn(call("finish", ref, "From the discarded response."))
            }
            3 -> {
                assertNull(ref)
                turn(call("finish", oldRef, "Calendar appeared."))
            }
            else -> error("Unexpected follow-up call")
        } }
        inner.quickWindowMs = 1000
        inner.liveHash = { if (model.inputs.size == 2) 42 else null }
        inner.snapshotHook = { if (sessions > 0) screen("Calendar") else it }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(3, model.inputs.size)
        assertTrue(model.inputs.last().filterIsInstance<InputItem.UserText>().last().text.contains("Calendar"))
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
        assertEquals(1, inner.calls.count { it.startsWith("tap(") })
    }

    @Test fun anUnofferedDelegateCannotDescribeThePreviousTap() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, ref -> when (n) {
            1 -> turn(call("tap"))
            2 -> turn(call("delegate", requireNotNull(ref)))
            3 -> turn(call("finish"))
            else -> error("Unexpected follow-up call")
        } }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(3, model.inputs.size)
        assertFalse("delegate" in model.offeredTools[1])
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertNotNull(events.filterIsInstance<AgentEvent.StepDetail>().last().uncertain)
    }

    @Test fun aDeclinedTapCannotGainAConflictingObservation() = runTest {
        val device = FakeDeviceController(listOf(screen("Delete all files")))
        val model = Script { n, ref ->
            assertNull(ref)
            if (n == 1) turn(call("tap")) else turn(call("finish", "invented", "The files were deleted."))
        }
        val executor = ToolExecutor(device, FakeUserGate().apply { confirmResult = false })
        val events = AgentLoop(model, executor, SteeringQueue()).run(emptyList(), "Inspect files", true).toList()
        assertTrue(events.toString(), events.last() is AgentEvent.Finished)
        assertEquals(ActionFact.Declined.detail(), events.filterIsInstance<AgentEvent.StepDetail>().single().direct)
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertFalse(device.calls.any { it.startsWith("tap(") })
    }

    @Test fun rereadingAnUnclearScreenKeepsTheFirstOutcomeAndIdentifiesTheActualSecondTap() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, _ -> when (n) {
            1, 3 -> turn(call("tap"))
            2 -> turn(call("get_screen"))
            else -> turn(call("finish"))
        } }
        val events = loop(model, device).run(emptyList(), "Search", true).toList()
        val taps = events.filterIsInstance<AgentEvent.Acting>().filter { it.description.contains("Search") }
        val details = events.filterIsInstance<AgentEvent.StepDetail>()
        assertEquals(2, taps.size)
        val first = details.last { it.stepId == taps.first().stepId }
        assertNotNull(first.uncertain)
        assertEquals(ActionFact.Dispatched("tap", false).detail(), first.direct)
        val repeated = details.filter { it.stepId == taps.last().stepId }
        assertTrue(repeated.isNotEmpty() && repeated.all { it.direct.contains("다시") })
        assertTrue(events.none { it is AgentEvent.StepObserved })
        assertEquals(2, device.calls.count { it.startsWith("tap(") })
    }

    @Test fun stopAfterDispatchKeepsTheFactWithoutCallingTheModelAgain() = runTest {
        val device = FakeDeviceController(listOf(screen("Search")))
        val model = Script { n, _ -> check(n == 1); turn(call("tap")) }
        val detail = loop(model, device).run(emptyList(), "Search", true).first { it is AgentEvent.StepDetail } as AgentEvent.StepDetail
        assertEquals(ActionFact.Dispatched("tap", false).detail(), detail.direct)
        assertNotNull(detail.uncertain)
        assertEquals(1, device.calls.count { it.startsWith("tap(") })
        assertEquals(1, model.inputs.size)
    }
}
