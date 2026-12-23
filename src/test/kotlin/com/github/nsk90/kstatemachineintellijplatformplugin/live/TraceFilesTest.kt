package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.TraceFiles
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import java.io.StringWriter

class TraceFilesTest {
    private val registry = SessionRegistry()

    private fun open(text: String, path: String = "/tmp/t.ksmtrace") =
        registry.session(TraceFiles.read(registry, text.reader().buffered(), path, "t.ksmtrace"))!!

    @Test
    fun `a trace file opens as a session with its machines`() {
        val session = open(resourceLines("traffic.ksmtrace").joinToString("\n"))
        session.status shouldBe SessionStatus.File("/tmp/t.ksmtrace")
        registry.machineLog(session.id, "traffic#1")!!.entries.size shouldBe 14
    }

    @Test
    fun `saving and opening again gives the same machines`() {
        val original = open(resourceLines("traffic.ksmtrace").joinToString("\n"))
        val out = StringWriter()
        TraceFiles.write(registry, original.id, out) shouldBe true
        out.toString().lines().filter { it.isNotBlank() } shouldBe resourceLines("traffic.ksmtrace")
        val reopened = open(out.toString())
        reopened.machines.map { it.copy(sessionId = original.id) } shouldBe original.machines
        registry.machineLog(reopened.id, "traffic#1")!!.entries shouldBe registry.machineLog(original.id, "traffic#1")!!.entries
    }

    @Test
    fun `a file of a newer major version opens as incompatible with a hint`() {
        val status = open("""{"t":"header","v":"2.0"}""" + "\n" + """{"t":"something":1}""").status
        status.shouldBeInstanceOf<SessionStatus.Incompatible>().message shouldContain "Update"
    }

    @Test
    fun `a file without a header opens as incompatible`() {
        open("""{"t":"stopped","m":"m#1","seq":0,"ts":0}""").status.shouldBeInstanceOf<SessionStatus.Incompatible>()
        open("").status.shouldBeInstanceOf<SessionStatus.Incompatible>()
    }
}
