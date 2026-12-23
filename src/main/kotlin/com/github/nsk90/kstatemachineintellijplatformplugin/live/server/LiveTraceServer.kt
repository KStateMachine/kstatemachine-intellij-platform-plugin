package com.github.nsk90.kstatemachineintellijplatformplugin.live.server

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft
import org.java_websocket.exceptions.InvalidDataException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshakeBuilder
import org.java_websocket.server.WebSocketServer
import ru.nsk.kstatemachine.trace.format.LiveProtocol
import ru.nsk.kstatemachine.trace.format.WelcomeRecord
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress

/** State of the live trace server */
sealed interface ServerStatus {
    data object Stopped : ServerStatus
    data class Running(val port: Int) : ServerStatus

    /** Another program (or another IDE) listens on [port] */
    data class PortInUse(val port: Int) : ServerStatus
    data class Failed(val port: Int, val message: String) : ServerStatus
}

/**
 * WebSocket server for apps streaming traces with the KStateMachine inspector, see [LiveProtocol].
 * Listens on the loopback address only, and refuses connections from web pages (requests with an `Origin` header).
 * Each connection is one session in [registry].
 *
 * Callbacks come on the server's own threads; [onStatus] and [onIncompatible] are called on them too.
 *
 * @param onIncompatible an app was rejected because this plugin cannot read its trace format, see [StreamHandler]
 */
class LiveTraceServer(
    port: Int,
    private val registry: SessionRegistry,
    private val welcome: WelcomeRecord,
    private val onIncompatible: (appName: String, message: String) -> Unit = { _, _ -> },
    private val onStatus: (ServerStatus) -> Unit,
) : WebSocketServer(InetSocketAddress(InetAddress.getLoopbackAddress(), port)) {
    private val requestedPort = port

    init {
        // no SO_REUSEADDR: on Windows it would let a second IDE bind the same port
        connectionLostTimeout = CONNECTION_LOST_TIMEOUT_SECONDS
        isDaemon = true
    }

    override fun onWebsocketHandshakeReceivedAsServer(
        conn: WebSocket,
        draft: Draft,
        request: ClientHandshake,
    ): ServerHandshakeBuilder {
        if (request.resourceDescriptor.substringBefore('?') != LiveProtocol.PATH)
            throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "unknown path")
        if (request.hasFieldValue(ORIGIN_HEADER)) // browsers always send it, the inspector never does
            throw InvalidDataException(CloseFrame.POLICY_VALIDATION, "connections from web pages are not accepted")
        return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request)
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        conn.setAttachment(
            StreamHandler(
                registry,
                welcome,
                send = { conn.send(it) },
                close = { conn.close(CloseFrame.NORMAL, it) },
                onIncompatible = onIncompatible,
            )
        )
    }

    override fun onMessage(conn: WebSocket, message: String) {
        try {
            conn.getAttachment<StreamHandler>()?.onFrame(message)
        } catch (_: Exception) {
            // never let the server thread die on one connection
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        conn.getAttachment<StreamHandler>()?.onClosed()
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        if (conn != null) return // a problem of one connection, it is closed and reported by onClose
        onStatus(
            if (ex is BindException) ServerStatus.PortInUse(requestedPort)
            else ServerStatus.Failed(requestedPort, ex.message ?: ex.toString())
        )
    }

    override fun onStart() {
        onStatus(ServerStatus.Running(port))
    }

    private companion object {
        const val ORIGIN_HEADER = "Origin"
        const val CONNECTION_LOST_TIMEOUT_SECONDS = 30
    }
}
