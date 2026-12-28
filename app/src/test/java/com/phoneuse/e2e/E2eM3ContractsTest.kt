package com.phoneuse.e2e

import com.phoneuse.agent.AgentEvent
import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.AgentPrompt
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.MemoryAccess
import com.phoneuse.agent.MessagingAccess
import com.phoneuse.agent.Personalization
import com.phoneuse.agent.PhoneAccess
import com.phoneuse.agent.RoutineAccess
import com.phoneuse.agent.SteeringQueue
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.chat.ConversationSearch
import com.phoneuse.memory.InMemoryMemoryStore
import com.phoneuse.phone.AlarmSource
import com.phoneuse.phone.AlarmTool
import com.phoneuse.screen.CoordinateFormat
import com.phoneuse.phone.CalendarSource
import com.phoneuse.phone.CalendarTool
import com.phoneuse.phone.CallLogSource
import com.phoneuse.phone.CallLogTool
import com.phoneuse.phone.CallSource
import com.phoneuse.phone.CallTool
import com.phoneuse.phone.ContactAdder
import com.phoneuse.phone.ContactWriter
import com.phoneuse.phone.ContactsSource
import com.phoneuse.phone.ContactsTool
import com.phoneuse.phone.ControlsSource
import com.phoneuse.phone.ControlsTool
import com.phoneuse.phone.LocationSource
import com.phoneuse.phone.LocationTool
import com.phoneuse.phone.NotificationSource
import com.phoneuse.phone.NotificationTool
import com.phoneuse.phone.PhotoSource
import com.phoneuse.phone.PhotosTool
import com.phoneuse.phone.PlaceSearch
import com.phoneuse.phone.RecipientResolver
import com.phoneuse.phone.SmsSource
import com.phoneuse.phone.SmsTool
import com.phoneuse.routine.ReminderScheduler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Tier 2: Milestone 3 Contracts — Prompt & Tool Schema Slimming (Features 9–10).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class E2eM3ContractsTest {
    @get:Rule val langRule = LangRule()

    private inline fun <reified T> stub(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, _, _ -> null } as T

    private fun fullExecutor(device: E2eFakeDevice) = ToolExecutor(
        device = device,
        gate = FakeUserGate(),
        memory = MemoryAccess(InMemoryMemoryStore(), ConversationSearch { _, _, _ -> emptyList() }),
        phone = PhoneAccess(
            LocationTool(stub<LocationSource>()),
            stub<PlaceSearch>(),
            stub<ReminderScheduler>(),
            contacts = ContactsTool(stub<ContactsSource>()),
            calendar = CalendarTool(stub<CalendarSource>()) { emptyList() },
            alarms = AlarmTool(stub<AlarmSource>()),
            photos = PhotosTool(stub<PhotoSource>(), null, { emptyList() }),
            calls = CallTool(stub<CallSource>(), RecipientResolver(stub<ContactsSource>())),
            controls = ControlsTool(stub<ControlsSource>()),
            callLog = CallLogTool(stub<CallLogSource>()),
            contactAdder = ContactAdder(stub<ContactWriter>()),
        ),
        messaging = MessagingAccess(NotificationTool(stub<NotificationSource>()), SmsTool(stub<SmsSource>())),
        routines = RoutineAccess(null, null),
    )

    private fun leanInstructionsForGemini(): String {
        val methods = AgentPrompt::class.java.methods
        methods.firstOrNull {
            it.name == "leanInstructions" && it.parameterCount == 2
        }?.let { m ->
            return m.invoke(AgentPrompt, CoordinateFormat.NORMALIZED_1000, true) as String
        }
        methods.firstOrNull {
            it.name == "instructions" && it.parameterCount == 3 && it.parameterTypes[2] == Boolean::class.javaPrimitiveType
        }?.let { m ->
            return m.invoke(AgentPrompt, CoordinateFormat.NORMALIZED_1000, true, true) as String
        }
        return AgentPrompt.instructions(CoordinateFormat.NORMALIZED_1000, images = true)
    }

    private fun createLeanLoop(model: E2eScriptedModel, executor: ToolExecutor): AgentLoop {
        val ctor = AgentLoop::class.java.constructors.firstOrNull { c ->
            c.parameters.any { it.name in setOf("lean", "leanTools", "filterTools") && it.type == Boolean::class.javaPrimitiveType }
        }
        if (ctor != null) {
            val args = ctor.parameters.map { p ->
                when (p.name) {
                    "model" -> model
                    "executor" -> executor
                    "steering" -> SteeringQueue()
                    "describePreviousStep" -> false
                    "lean", "leanTools", "filterTools" -> true
                    else -> null
                }
            }.toTypedArray()
            return runCatching { ctor.newInstance(*args) as AgentLoop }.getOrNull()
                ?: AgentLoop(model, executor, SteeringQueue(), describePreviousStep = false)
        }
        return AgentLoop(model, executor, SteeringQueue(), describePreviousStep = false)
    }

    /** Feature 9: Lean Gemini prompt reduces chars and guides open_uri [FAIL_UNTIL_M3] */
    @Test fun f9_leanGeminiPromptReducesCharsAndGuidesOpenUri() {
        val leanInstructions = leanInstructionsForGemini()
        val built = AgentPrompt.build(
            personalization = Personalization(),
            memoryOn = false,
            autoRemember = false,
            webSearch = false,
            instructions = leanInstructions,
        )

        assertTrue(
            "Expected lean Gemini prompt < 14,000 chars (was ${built.length})",
            built.length < 14_000,
        )
        assertFalse(
            "Lean Gemini prompt should omit shopping/Coupang essay",
            built.contains("Coupang", ignoreCase = true),
        )
        assertTrue(built.contains("open_uri"))
        assertTrue(built.contains("stay_in_app"))
    }

    /** Feature 10a: AgentLoop filters irrelevant tools in lean mode [FAIL_UNTIL_M3] */
    @Test fun f10_agentLoopFiltersIrrelevantToolsInLeanMode() = runTest {
        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val executor = fullExecutor(device)
        val model = E2eScriptedModel(
            listOf(e2eTurn(e2eCall("finish", """{"summary":"Opened YouTube"}"""))),
        )
        val loop = createLeanLoop(model, executor)

        val events = loop.run(emptyList(), "open YouTube and search cats", observeFirst = false).toList()
        assertEquals(AgentEvent.Finished("Opened YouTube"), events.last())

        val offered = model.toolNames.first().toSet()
        assertTrue("tap" in offered)
        assertTrue("type_text" in offered)
        assertTrue("open_app" in offered)
        assertTrue("open_uri" in offered)
        assertTrue("finish" in offered)
        val unrelated = listOf("make_routine", "geocode", "set_alarm", "list_dir", "create_contact")
        assertFalse(
            "Unrelated tools ($unrelated) should be filtered out for a simple UI navigation prompt; offered=$offered",
            unrelated.any { it in offered },
        )
    }

    /** Feature 10b: ToolExecutor.specs remains unchanged for ToolSpecsPinTest [PASS_NOW] */
    @Test fun f10_toolExecutorSpecsRemainUnchangedForPinTest() {
        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val executor = fullExecutor(device)
        val names = executor.specs.map { it.name }.toSet()
        assertTrue("tap" in names)
        assertTrue("open_uri" in names)
        assertTrue("finish" in names)
        assertTrue("make_routine" in names)
        assertTrue("geocode" in names)
    }
}
