package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.server.StreamHandler
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionStatus
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import ru.nsk.kstatemachine.trace.format.*

class StreamHandlerTest {
    private val registry = SessionRegistry()
    private val sent = mutableListOf<TraceRecord>()
    private var closedWith: String? = null
    private val incompatible = mutableListOf<Pair<String, String>>()
    private val handler = StreamHandler(
        registry,
        WelcomeRecord(TRACE_FORMAT_VERSION, serverName = "test"),
        send = { sent += decodeRecords(it.lines()) },
        close = { closedWith = it },
        onIncompatible = { app, message -> incompatible += app to message },
    )

    private fun frame(vararg records: TraceRecord) = handler.onFrame(LiveProtocol.encodeFrame(records.toList()))

    @Test
    fun `a hello of the same major version is welcome and opens a session`() {
        frame(HelloRecord(FormatVersion(TRACE_FORMAT_VERSION.major, 99), appName = "app"))
        sent.single().shouldBeInstanceOf<WelcomeRecord>().v shouldBe TRACE_FORMAT_VERSION
        closedWith shouldBe null
        registry.sessions().single().status shouldBe SessionStatus.Connected
        incompatible.shouldBeEmpty()
    }

    @Test
    fun `records after the welcome reach the session, the end of the connection disconnects it`() {
        frame(HelloRecord(TRACE_FORMAT_VERSION))
        handler.onFrame(fixtureBody("traffic.ksmtrace").take(6).joinToString("\n"))
        registry.sessions().single().machine("traffic#1").active shouldBe listOf("traffic/red", "traffic/red/walk")
        handler.onClosed()
        registry.sessions().single().status shouldBe SessionStatus.Disconnected
    }

    @Test
    fun `a hello of another major version is rejected with a hint and shown as incompatible`() {
        frame(HelloRecord(FormatVersion(TRACE_FORMAT_VERSION.major + 1, 0), appName = "new app"))
        val reject = sent.single().shouldBeInstanceOf<RejectRecord>()
        reject.supported shouldBe "${TRACE_FORMAT_VERSION.major}.x"
        reject.hint!! shouldContain "Update"
        closedWith shouldBe reject.reason
        val status = registry.sessions().single().status.shouldBeInstanceOf<SessionStatus.Incompatible>()
        status.message shouldBe reject.hint
        incompatible shouldBe listOf("new app" to reject.hint) // shown to the user as a notification
    }

    @Test
    fun `anything but a hello first is rejected without a session`() {
        handler.onFrame("garbage")
        sent.single().shouldBeInstanceOf<RejectRecord>().reason shouldContain "hello"
        closedWith shouldBe "expected a hello record"
        registry.sessions().shouldBeEmpty()
        handler.onFrame(LiveProtocol.encodeFrame(listOf(HelloRecord(TRACE_FORMAT_VERSION)))) // closed: ignored
        sent.size shouldBe 1
    }

    @Test
    fun `garbage after the handshake becomes markers`() {
        frame(HelloRecord(TRACE_FORMAT_VERSION))
        handler.onFrame("{\n\u0000\n" + """{"t":"later-version-record"}""")
        registry.sessions().single().markers.size shouldBe 3
    }
}
