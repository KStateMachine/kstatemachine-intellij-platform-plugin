package com.github.nsk90.kstatemachineintellijplatformplugin.live.session

import ru.nsk.kstatemachine.trace.format.*
import java.io.BufferedReader
import java.io.Writer

/** Reads and writes trace files (`.ksmtrace`, JSON Lines with a header first) */
object TraceFiles {
    /**
     * Opens the trace in [reader] as a new session of [registry]. A file that is not a trace, or uses a trace format
     * this plugin cannot read, opens as an incompatible session with a message instead of failing.
     *
     * @return id of the new session
     */
    fun read(registry: SessionRegistry, reader: BufferedReader, path: String, title: String): Long {
        val lines = reader.lineSequence().filter { it.isNotBlank() }.iterator()
        val first = if (lines.hasNext()) TraceJsonLines.decode(lines.next()) else null
        val header = (first as? DecodedLine.Record)?.record as? HeaderRecord
            ?: return registry.openIncompatibleSession(
                title, null, null, "Not a KStateMachine trace: the first line is not a trace header"
            )
        val compatibility = checkCompatibility(header.v)
        if (compatibility is Compatibility.Incompatible)
            return registry.openIncompatibleSession(title, header.platform, header.libraryVersion, compatibility.message)

        val sessionId = registry.openFileSession(path, title, header)
        lines.asSequence().chunked(CHUNK).forEach { chunk -> registry.onLines(sessionId, chunk.map(TraceJsonLines::decode)) }
        return sessionId
    }

    /** Writes the trace of session [sessionId] to [writer]; false if there is no such session */
    fun write(registry: SessionRegistry, sessionId: Long, writer: Writer): Boolean {
        val trace = registry.traceOf(sessionId) ?: return false
        trace.forEach { writer.appendLine(TraceJsonLines.encode(it)) }
        writer.flush()
        return true
    }

    private const val CHUNK = 1_000
}
