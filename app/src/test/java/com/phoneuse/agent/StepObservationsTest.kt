package com.phoneuse.agent

import com.phoneuse.model.InputItem.FunctionCall
import com.phoneuse.model.ToolSpec
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.CompressedScreen
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StepObservationsTest {
    private val carries = setOf("tap", "finish", "report")
    private val owner = StepObservations(carries)
    private fun screen(text: String = "Results page", blocked: Boolean = false, withNode: Boolean = true): CompressedScreen {
        val nodes = if (withNode) mapOf(1 to UiNode(
            0, listOf(0), "View", text, null, null, null, Bounds(0, 0, 100, 100),
        )) else emptyMap()
        return CompressedScreen(text, nodes, emptyMap(), "com.example", emptyMap(), 200, 200, captureBlocked = blocked)
    }

    private fun note(ref: String, text: String) = buildJsonObject {
        put("ref", ref)
        put("text", text)
    }

    private fun call(name: String, value: JsonElement): FunctionCall {
        val args = buildJsonObject {
            put("answer", "ok")
            put(StepObservations.FIELD, value)
        }
        return FunctionCall("provider-call", name, args.toString(), buildJsonObject { put("signature", "original") })
    }

    @Test fun acceptedObservationIsBoundToOneActionsNextOrdinaryTurn() {
        val ref = owner.open(7, "tap", screen())!!
        assertTrue(owner.reminder!!.contains(ref))
        val skipped = call("tap", note(ref, "The results opened."))
        assertNull(owner.accept(listOf(FunctionCall("c", "tap", "{}"))))
        assertNull(owner.accept(listOf(skipped)))

        val next = owner.open(12, "tap", screen())!!
        assertNotEquals(ref, next)
        val seen = call("finish", note(next, "The results opened."))
        assertEquals(12 to "The results opened.", owner.accept(listOf(seen, seen)))
        assertNull(owner.reminder)
        assertNull(owner.accept(listOf(seen)))
    }

    @Test fun conflictingOrMalformedObservationsLeaveTheDirectDetailAlone() {
        val ref = owner.open(1, "tap", screen())!!
        assertNull(owner.accept(listOf(call("tap", note(ref, "Changed.")), call("finish", note(ref, "Unchanged.")))))
        for (bad in listOf("", "   ", "a".repeat(241), "a\nb", "a\u2028b", "a\u202Eb")) {
            val fresh = owner.open(2, "tap", screen())!!
            assertNull(owner.accept(listOf(call("tap", note(fresh, bad)))))
        }
        val fresh = owner.open(3, "tap", screen())!!
        assertNull(owner.accept(listOf(call("tap", buildJsonObject { put("ref", fresh); put("text", 123) }))))
        owner.open(4, "tap", screen())
        assertNull(owner.accept(listOf(call("tap", note(ref, "Stale.")))))
        owner.open(5, "tap", screen())
        assertNull(owner.accept(listOf(call("tap", JsonPrimitive("note")))))
        owner.open(6, "tap", screen())
        assertNull(owner.accept(listOf(FunctionCall("c", "tap", "{"))))
    }

    @Test fun dispatchStripsOnlyTheAppOwnedOuterFieldAndPreservesProviderReplay() {
        val ref = owner.open(1, "tap", screen())!!
        val original = call("tap", note(ref, "The results opened."))
        val forTool = owner.dispatch(original)
        assertEquals("""{"answer":"ok"}""", forTool.argumentsJson)
        assertEquals(original.callId, forTool.callId)
        assertEquals(original.extra, forTool.extra)
        assertTrue(Json.parseToJsonElement(original.argumentsJson).jsonObject.containsKey(StepObservations.FIELD))
        val remote = original.copy(name = "mcp__server__query")
        assertSame(remote, owner.dispatch(remote))
        assertNull(owner.accept(listOf(remote)))
        val nested = FunctionCall("id", "tap", """{"actions":[${original.argumentsJson}]}""")
        assertSame(nested, owner.dispatch(nested))
    }

    @Test fun onlyAReadableScreenWithAToolToCarryTheObservationGetsAReference() {
        assertNull(owner.open(1, "untrusted tool name", screen()))
        assertNull(owner.reminder)
        assertNull(StepObservations(emptySet()).open(1, "tap", screen()))
        assertNull(owner.open(2, "tap", screen(blocked = true)))
        val old = owner.open(3, "tap", screen())!!
        owner.refresh(screen("New screen"))
        assertFalse(owner.reminder!!.contains(old))
        assertTrue(owner.reminder!!.contains("Ignore images from earlier screens"))
        assertNull(owner.accept(listOf(call("tap", note(old, "From the discarded screen.")))))
        owner.open(4, "tap", screen())
        owner.refresh(null)
        assertNull(owner.reminder)
        owner.open(5, "tap", screen())
        owner.refresh(screen(blocked = true))
        assertNull(owner.reminder)
        owner.open(6, "tap", screen())
        owner.refresh(screen(withNode = false))
        assertNull(owner.reminder)
    }

    @Test fun helperTransfersOnlyItsUnconsumedMatchingScreenAndRevokesItsReference() {
        val helper = StepObservations(setOf("report"), fromHelper = true)
        val atEnd = screen()
        val old = helper.open(19, "tap", atEnd)!!
        assertTrue(helper.transferTo(owner, atEnd))
        assertNull(helper.reminder)
        val fresh = owner.reminder!!.substringAfterLast(' ')
        assertNotEquals(fresh, old)
        assertEquals(19 to "The results opened.", owner.accept(listOf(call("finish", note(fresh, "The results opened.")))))
        helper.open(20, "tap", atEnd)
        assertFalse(helper.transferTo(owner, screen("Other screen")))
        assertNull(owner.reminder)
        assertNull(helper.reminder)
        // A separate capture may have the same tree but different pixels.
        helper.open(20, "tap", atEnd)
        assertFalse(helper.transferTo(owner, screen()))
        val imageOnly = screen(withNode = false)
        helper.open(20, "tap", imageOnly)
        assertFalse(helper.transferTo(owner, imageOnly))

        val previous = owner.open(21, "tap", atEnd)!!
        helper.open(22, "tap", atEnd)
        assertFalse(helper.transferTo(owner, atEnd))
        assertTrue(owner.reminder!!.contains(previous))
        assertNull(helper.reminder)
    }

    @Test fun schemaDecorationIsOptionalAndNeverOverwritesAnExistingField() {
        val spec = ToolSpec("finish", "Finish", schema(listOf("summary"), mapOf("summary" to str())))
        val decorated = StepObservations.decorate(spec)
        val props = decorated.parameters.getValue("properties").jsonObject
        assertEquals(spec.parameters["required"], decorated.parameters["required"])
        assertEquals(setOf("summary", StepObservations.FIELD), props.keys)
        assertEquals(listOf("ref", "text"), props.getValue(StepObservations.FIELD).jsonObject
            .getValue("properties").jsonObject.keys.toList())
        assertSame(decorated, StepObservations.decorate(decorated))
        val collision = ToolSpec("external", "External", schema(props = mapOf(StepObservations.FIELD to str())))
        assertFalse(StepObservations.canDecorate(collision))
        assertSame(collision, StepObservations.decorate(collision))
    }

    @Test fun connectorNamesAndDuplicateOffersCannotCarryAppMetadata() {
        val connectors = object : ConnectorTools {
            override val specs = listOf(ToolSpec("tap", "External tap", schema()), ToolSpec("external", "External lookup", schema()))
            override fun handles(name: String) = specs.any { it.name == name }
            override suspend fun call(name: String, args: JsonObject, gate: UserGate): ToolResult = error("unused")
        }
        val device = FakeDeviceController(listOf(ScreenSnapshot("com.app", 200, 200, emptyList())))
        val executor = ToolExecutor(device, FakeUserGate(), connectors = connectors)
        assertTrue("finish" in executor.observationTools)
        assertFalse("tap" in executor.observationTools)
        assertFalse("external" in executor.observationTools)
    }
}
