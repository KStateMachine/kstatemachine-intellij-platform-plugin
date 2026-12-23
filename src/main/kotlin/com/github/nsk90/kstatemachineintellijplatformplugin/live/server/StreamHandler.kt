package com.github.nsk90.kstatemachineintellijplatformplugin.live.server

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import ru.nsk.kstatemachine.trace.format.*

/**
 * The server side of one connection, see [LiveProtocol]: answers the client's hello with a welcome or a reject, then
 * passes the records of every frame to [registry]. Never throws: unreadable input becomes markers of the session or
 * a reject.
 *
 * @param send sends the text of a frame to the client
 * @param close closes the connection, after what was sent
 * @param onIncompatible an app with a trace format this plugin cannot read was rejected, with the hint for the user
 */
class StreamHandler(
    private val registry: SessionRegistry,
    private val welcome: WelcomeRecord,
    private val send: (String) -> Unit,
    private val close: (reason: String) -> Unit,
    private val onIncompatible: (appName: String, message: String) -> Unit = { _, _ -> },
) {
    private var sessionId: Long? = null
    private var isClosed = false

    /** Called for every text frame, in order */
    fun onFrame(text: String) {
        if (isClosed) return
        val lines = try {
            LiveProtocol.decodeFrame(text)
        } catch (e: Exception) { // decodeFrame does not throw by contract, but a server must not die on input
            listOf(DecodedLine.Malformed(e.toString(), text))
        }
        val session = sessionId
        if (session == null) handshake(lines) else registry.onLines(session, lines)
    }

    /** The connection is closed, by either side */
    fun onClosed() {
        isClosed = true
        sessionId?.let { registry.disconnected(it) }
    }

    private fun handshake(lines: List<DecodedLine>) {
        val hello = (lines.singleOrNull() as? DecodedLine.Record)?.record as? HelloRecord
        if (hello == null) {
            reject(
                RejectRecord(
                    reason = "expected a hello record",
                    supported = supportedRange(),
                    hint = "the client does not follow the KStateMachine live protocol",
                )
            )
            return
        }
        when (val compatibility = checkCompatibility(hello.v)) {
            Compatibility.Compatible -> {
                sessionId = registry.openLiveSession(hello)
                send(LiveProtocol.encodeFrame(listOf(welcome)))
            }
            is Compatibility.Incompatible -> {
                val title = hello.appName ?: SessionRegistry.DEFAULT_APP_TITLE
                registry.openIncompatibleSession(
                    title = title,
                    platform = hello.platform,
                    libraryVersion = hello.libraryVersion,
                    message = compatibility.message,
                    pid = hello.pid,
                )
                reject(RejectRecord("incompatible trace format", supportedRange(), compatibility.message))
                onIncompatible(title, compatibility.message)
            }
        }
    }

    private fun reject(reject: RejectRecord) {
        send(LiveProtocol.encodeFrame(listOf(reject)))
        isClosed = true
        close(reject.reason)
    }

    private fun supportedRange() = "${TRACE_FORMAT_VERSION.major}.x"
}
