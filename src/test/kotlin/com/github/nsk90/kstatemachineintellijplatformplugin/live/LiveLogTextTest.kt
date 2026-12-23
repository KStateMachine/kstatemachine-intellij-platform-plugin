package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.*
import com.github.nsk90.kstatemachineintellijplatformplugin.live.ui.LiveLogText
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.Test
import ru.nsk.kstatemachine.trace.format.*

/** Text of the Live tab, on traces recorded by the library's inspector-demo (document with a composed upload) */
class LiveLogTextTest {
    private val registry = SessionRegistry()
    private val sessionId = registry.openLiveSession(HelloRecord(TRACE_FORMAT_VERSION, appName = "demo", pid = 4242)).also {
        registry.onLines(it, decode(fixtureBody("demo-document.ksmtrace")))
        registry.onLines(it, decode(fixtureBody("demo-upload.ksmtrace")))
    }
    private val session = registry.session(sessionId)!!

    private fun descriptions(machineId: String): List<String> {
        val text = LiveLogText.forMachine(session.machine(machineId))
        return registry.machineLog(sessionId, machineId)!!.entries.map { text.description(it) }
    }

    @Test
    fun `log rows describe what the machine did, ids relative to the machine`() {
        descriptions("document#1").take(9) shouldBe listOf(
            "started → idle",
            "ignored: no matching transition",
            "idle → editing  (open, via route)",
            "editing/draft → editing/formatting",
            "undo → editing",
            "editing/draft → editing/formatting",
            "editing → paused  (pause)",
            "paused → editing/formatting  (resume)",
            "editing → review  (submit)",
        )
        descriptions("document#1") shouldContainAll listOf(
            "held until it is ready (deferred)",
            "released, processed now",
            "review → upload  (approved)",
            "document → closed  (close)",
            "Started again",
        )
    }

    @Test
    fun `every entry of a real trace is complete and has text`() {
        for (machine in session.machines) {
            val text = LiveLogText.forMachine(machine)
            registry.machineLog(sessionId, machine.id)!!.entries.forEach { entry ->
                (entry as? Action)?.isComplete?.let { it shouldBe true }
                text.description(entry) shouldNotContain "null"
                text.details(entry) shouldNotContain "null"
            }
        }
    }

    @Test
    fun `the outer machine exiting a composed machine during its transition is part of that transition`() {
        session.machine("upload#1").parentId shouldBe "document#1"
        val sent = registry.machineLog(sessionId, "upload#1")!!.entries.filterIsInstance<Action>()
            .first { it.transition == "document/upload/sending@sent" }
        sent.exited shouldBe listOf("document/upload/sending", "document/upload/uploaded", "document/upload")
        LiveLogText.forMachine(session.machine("upload#1")).details(sent) shouldContain "exited uploaded"
    }

    @Test
    fun `details list the records of an action`() {
        val text = LiveLogText.forMachine(session.machine("document#1"))
        val open = registry.machineLog(sessionId, "document#1")!!.entries.filterIsInstance<Action>()
            .first { it.event?.type == "Open" }
        val details = text.details(open)
        details shouldContain "Event: Open"
        details shouldContain "Transition: idle (open)"
        details shouldContain "Active after: editing/draft"
        details shouldContain "choice route → editing"
    }

    @Test
    fun `machine status shows the active leaves`() {
        LiveLogText.machineStatus(session.machine("document#1")) shouldBe "running · closed"
        LiveLogText.machineStatus(session.machine("upload#1")) shouldBe "stopped"
        LiveLogText.sessionStatus(session) shouldBe "connected · pid 4242"
    }
}
