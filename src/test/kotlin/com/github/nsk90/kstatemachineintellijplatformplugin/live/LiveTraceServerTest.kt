package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.server.LiveTraceServer
import com.github.nsk90.kstatemachineintellijplatformplugin.live.server.ServerStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.MachineStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionStatus
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.junit.After
import org.junit.Test
import ru.nsk.kstatemachine.trace.format.*
import java.net.URI
import java.util.Collections

/** A real WebSocket client, like the inspector in an app */
private class TestClient(uri: URI, headers: Map<String, String> = emptyMap()) : WebSocketClient(uri, headers) {
    val received: MutableList<TraceRecord> = Collections.synchronizedList(mutableListOf())

    @Volatile
    var closeCode: Int? = null

    override fun onOpen(handshake: ServerHandshake) = Unit
    override fun onMessage(message: String) {
        received += decodeRecords(message.lines())
    }

    override fun onClose(code: Int, reason: String?, remote: Boolean) {
        closeCode = code
    }

    override fun onError(ex: Exception) = Unit

    fun sendRecords(vararg records: TraceRecord) = send(LiveProtocol.encodeFrame(records.toList()))
}

class LiveTraceServerTest {
    private val registry = SessionRegistry()
    private val statuses: MutableList<ServerStatus> = Collections.synchronizedList(mutableListOf())
    private val servers = mutableListOf<LiveTraceServer>()

    private fun startServer(port: Int = 0): LiveTraceServer {
        val server = LiveTraceServer(port, registry, WelcomeRecord(TRACE_FORMAT_VERSION, serverName = "test")) {
            statuses += it
        }
        servers += server
        server.start()
        return server
    }

    private fun runningPort(): Int {
        startServer()
        awaitUntil { statuses.any { it is ServerStatus.Running } }
        return (statuses.first { it is ServerStatus.Running } as ServerStatus.Running).port
    }

    private fun client(port: Int, path: String = LiveProtocol.PATH, headers: Map<String, String> = emptyMap()) =
        TestClient(URI("ws://127.0.0.1:$port$path"), headers)

    @After
    fun stop() = servers.forEach { it.stop(1_000) }

    @Test
    fun `an app streams its trace into a session`() {
        val client = client(runningPort())
        client.connectBlocking() shouldBe true
        client.sendRecords(HelloRecord(TRACE_FORMAT_VERSION, appName = "e2e"))
        awaitUntil { client.received.isNotEmpty() }
        client.received.single().shouldBeInstanceOf<WelcomeRecord>()

        client.send(fixtureBody("traffic.ksmtrace").take(10).joinToString("\n"))
        client.send(fixtureBody("traffic.ksmtrace").drop(10).joinToString("\n"))
        awaitUntil { registry.sessions().singleOrNull()?.machines?.singleOrNull()?.status == MachineStatus.Destroyed }
        val session = registry.sessions().single()
        session.title shouldBe "e2e"
        registry.machineLog(session.id, "traffic#1")!!.entries.size shouldBe 14

        client.closeBlocking()
        awaitUntil { registry.sessions().single().status == SessionStatus.Disconnected }
    }

    @Test
    fun `an app of another major format version is rejected and the connection closed`() {
        val client = client(runningPort())
        client.connectBlocking() shouldBe true
        client.sendRecords(HelloRecord(FormatVersion(TRACE_FORMAT_VERSION.major + 1, 0)))
        awaitUntil { client.closeCode != null }
        client.received.single().shouldBeInstanceOf<RejectRecord>()
        registry.sessions().single().status.shouldBeInstanceOf<SessionStatus.Incompatible>()
    }

    @Test
    fun `web pages and other paths cannot connect`() {
        val port = runningPort()
        client(port, headers = mapOf("Origin" to "https://example.com")).connectBlocking() shouldBe false
        client(port, path = "/other").connectBlocking() shouldBe false
        registry.sessions().shouldBeEmpty()
    }

    @Test
    fun `a port in use is reported as a status`() {
        val port = runningPort()
        startServer(port)
        awaitUntil { statuses.any { it is ServerStatus.PortInUse } }
        statuses.last() shouldBe ServerStatus.PortInUse(port)
    }
}
