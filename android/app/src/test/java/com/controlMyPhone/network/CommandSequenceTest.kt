package com.controlMyPhone.network

import com.controlMyPhone.model.CommandResponse
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CommandSequenceTest {
    private val key = """{"action":"press_key","params":{"key":"back"}}"""
    private val wait = """{"action":"wait","params":{"durationMs":321}}"""
    private val shot = """{"action":"take_screenshot"}"""
    private fun plan(steps: String, options: String = "") = CommandSequence.parse(
        Json.parseToJsonElement("""{"steps":[$steps]$options}""").jsonObject
    )

    private val events = mutableListOf<String>()
    private fun record(steps: String, options: String = "", fail: Int = -1) = runBlocking {
        var count = 0
        val response = plan(steps, options).run("cmd", { events += "delay:$it" }) {
            events += it.action!!
            CommandResponse(commandId = "cmd", success = ++count != fail,
                data = if (it.action == "take_screenshot") buildJsonObject { put("image", "jpeg") } else null)
        }
        assertTrue(response.success)
        response.data!!
    }

    @Test fun defaultAppliesOnlyBetweenActions() {
        val data = record("$key,$key,$shot")
        assertEquals(listOf("press_key", "delay:100", "press_key", "delay:100", "take_screenshot"), events)
        assertEquals(JsonPrimitive(3), data["completedSteps"])
        assertEquals(JsonPrimitive(true), data["ok"])
        assertEquals(JsonPrimitive("jpeg"), data.getValue("steps").jsonArray.last().jsonObject.getValue("data").jsonObject["image"])
    }

    @Test fun explicitZeroDisablesWait() {
        record("$key,$key", ""","intervalMs":0""")
        assertEquals(listOf("press_key", "press_key"), events)
    }

    @Test fun explicitWaitReplacesBothGaps() {
        record("$key,$wait,$key,$key", ""","intervalMs":450""")
        assertEquals(listOf("press_key", "delay:321", "press_key", "delay:450", "press_key"), events)
    }

    @Test fun stopOnFirstFailureByDefault() {
        val data = record("$key,$key,$key", fail = 2)
        assertEquals(JsonPrimitive(false), data["ok"])
        assertEquals(JsonPrimitive(1), data["completedSteps"])
        assertEquals(2, data.getValue("steps").jsonArray.size)
        assertEquals(3, events.size)
    }

    @Test fun continuingStillReportsFailure() {
        val data = record("$key,$key,$key", ""","stopOnError":false""", 1)
        assertEquals(JsonPrimitive(false), data["ok"])
        assertEquals(JsonPrimitive(2), data["completedSteps"])
        assertEquals(3, data.getValue("steps").jsonArray.size)
    }

    @Test fun rejectsWholeInvalidPlanBeforeExecution() {
        val invalid = listOf("", List(51) { key }.joinToString(","), "$shot,$key",
            """$key,{"action":"press_key","params":{"key":"unknown"}}""",
            """$key,{"action":"shell_command"}""", """$key,{"action":"run_sequence"}""",
            """$key,{"action":"swipe_coordinates","params":{"startX":1}}""",
            """$key,{"action":"input_text","params":{"password":"x","text":"a"}}""",
            """$key,{"action":"wait","params":{"durationMs":-1}}""")
        for (steps in invalid) assertThrows(Exception::class.java) { record(steps) }
        for (option in listOf(""""intervalMs":5001""", """"intervalMs":-1""", """"intervalMs":null""",
            """"intervalMs":1.5""", """"stopOnError":"false"""", """"timeoutMs":25001""")) {
            assertThrows(Exception::class.java) { record(key, ",$option") }
        }
        assertTrue(events.isEmpty())
    }

    @Test fun timeoutKeepsCompletedStepsAndSkipsRemainder() = runBlocking {
        val result = plan("$key,$wait,$shot", ""","timeoutMs":80""").run("cmd") {
            events += it.action!!
            CommandResponse(commandId = "cmd", success = true)
        }.data!!
        assertEquals(JsonPrimitive(true), result["timedOut"])
        assertEquals(JsonPrimitive(false), result["ok"])
        assertEquals(JsonPrimitive(1), result["completedSteps"])
        assertEquals(listOf("press_key"), events)
    }

    @Test fun externalCancellationDoesNotExecuteLaterSteps() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val job = launch {
            plan("$key,$wait,$key").run("cmd") {
                events += it.action!!
                first.complete(Unit)
                CommandResponse(commandId = "cmd", success = true)
            }
        }
        first.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(listOf("press_key"), events)
    }
}
