package com.github.nsk90.kstatemachineintellijplatformplugin.live.ui

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.Action
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.ActionKind
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.LiveMachineView
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.LogEntry
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.MachineStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.Marker
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.LiveSessionView
import ru.nsk.kstatemachine.trace.format.*
import java.util.Locale

/**
 * Text of the Live tab: log rows, details of a log entry, sessions and machines. State ids are shown relative to the
 * machine (`document/editing/draft` as `editing/draft`).
 */
class LiveLogText(private val rootId: String?) {
    fun seq(entry: LogEntry): String = when (entry) {
        is Action -> if (entry.firstSeq == entry.lastSeq) "${entry.firstSeq}" else "${entry.firstSeq}–${entry.lastSeq}"
        is Marker -> ""
    }

    /** Seconds since the app started tracing */
    fun time(entry: LogEntry): String = when (entry) {
        is Action -> String.format(Locale.ROOT, "%.3f", entry.ts / 1_000_000.0)
        is Marker -> ""
    }

    fun event(entry: LogEntry): String = (entry as? Action)?.event?.type ?: ""

    /** What happened, in one line */
    fun description(entry: LogEntry): String = when (entry) {
        is Marker -> entry.text
        is Action -> {
            val text = when (entry.kind) {
                ActionKind.START -> "started" + (entry.active?.let { " → ${leaves(it)}" } ?: "")
                ActionKind.TRANSITION -> transition(entry)
                ActionKind.UNDO -> "undo → ${targets(entry)}"
                ActionKind.OUTER -> outer(entry)
                ActionKind.IGNORED -> "ignored: " + reason(entry.records.firstNotNullOfOrNull { it as? EventIgnoredRecord }?.reason)
                ActionKind.PENDING -> "queued, the machine is processing another event"
                ActionKind.DEFERRED -> "held until it is ready (deferred)"
                ActionKind.RELEASED -> "released, processed now"
                ActionKind.CANCELLED -> "held event cancelled"
                ActionKind.STOPPED -> "stopped"
                ActionKind.DESTROYED -> "destroyed"
                ActionKind.FATAL_ERROR ->
                    "fatal error: " + (entry.records.firstNotNullOfOrNull { it as? FatalErrorRecord }?.message ?: "")
            }
            if (entry.isComplete) text else "$text (incomplete, records are missing)"
        }
    }

    /** Everything about one log entry, for the details pane */
    fun details(entry: LogEntry): String = when (entry) {
        is Marker -> "${entry.kind}: ${entry.text}"
        is Action -> buildString {
            appendLine(description(entry))
            entry.event?.let { event ->
                append("Event: ${event.type}")
                event.text?.let { append("  ($it)") }
                appendLine()
                event.argument?.let { appendLine("Argument: $it") }
            }
            entry.transition?.let { appendLine("Transition: ${transitionName(it)}") }
            entry.active?.let { appendLine("Active after: ${leaves(it)}") }
            appendLine("Records:")
            entry.records.forEach { appendLine("  ${record(it)}") }
        }
    }

    fun record(record: MachineRecord): String = "#${record.seq} " + when (record) {
        is StartedRecord -> "started ${record.name ?: ""}"
        is StoppedRecord -> "stopped"
        is DestroyedRecord -> "destroyed"
        is FatalErrorRecord -> "fatal error: ${record.message}"
        is TransitionTriggeredRecord ->
            "triggered ${transitionName(record.transition)} by ${record.event.type} → ${record.targets.joinToString { short(it) }}"
        is TransitionCompleteRecord -> "complete, active: ${leaves(record.active)}"
        is StateEnteredRecord -> "entered ${short(record.state)}" + (record.data?.let { " with data $it" } ?: "")
        is StateExitedRecord -> "exited ${short(record.state)}"
        is StateFinishedRecord -> "finished ${short(record.state)}"
        is ChoiceResolvedRecord -> "choice ${short(record.state)} → ${short(record.target)}"
        is EventIgnoredRecord -> "ignored ${record.event.type}: ${reason(record.reason)}"
        is EventPendingRecord -> "pending ${record.event.type}"
        is EventDeferredRecord -> "deferred ${record.event.type}"
        is EventReleasedRecord -> "released ${record.event.type}"
        is EventCancelledRecord -> "cancelled ${record.event.type}"
        is SnapshotRecord -> "snapshot, active: ${leaves(record.active)}" + if (record.stopped) ", stopped" else ""
        else -> record.toString()
    }

    /** Id relative to the machine, the machine itself by its own id */
    fun short(id: String): String {
        val root = rootId ?: return id
        return if (id.startsWith("$root/")) id.substring(root.length + 1) else id
    }

    /** Active states without their parents, which are implied: `[editing, editing/draft]` as `editing/draft` */
    fun leaves(active: List<String>): String =
        active.filter { id -> active.none { it.startsWith("$id/") } }.joinToString { short(it) }.ifEmpty { "none" }

    /** `source@name` as `source (name)`; index names (`#0`) and library transitions are shown as is */
    fun transitionName(transition: String): String {
        val source = short(transition.substringBefore('@'))
        val name = transition.substringAfter('@', "")
        return if (name.isEmpty() || name.startsWith("#")) "$source@$name" else "$source ($name)"
    }

    private fun transition(action: Action): String {
        val transition = action.transition ?: return "transition"
        val source = short(transition.substringBefore('@'))
        val name = transition.substringAfter('@', "").takeUnless { it.isEmpty() || it.startsWith("#") }
        val via = action.via.map { short(it.state) }
        return buildString {
            append(source)
            append(" → ")
            append(targets(action))
            val notes = listOfNotNull(name, via.takeIf { it.isNotEmpty() }?.let { "via ${it.joinToString()}" })
            if (notes.isNotEmpty()) append("  (${notes.joinToString()})")
        }
    }

    private fun outer(action: Action): String {
        val changes = listOfNotNull(
            action.exited.takeIf { it.isNotEmpty() }?.let { "exited ${it.joinToString { id -> short(id) }}" },
            action.entered.takeIf { it.isNotEmpty() }?.let { "entered ${it.joinToString { id -> short(id) }}" },
        )
        return "by the outer machine, ${transitionName(action.transition ?: "")}: ${changes.joinToString("; ")}"
    }

    private fun targets(action: Action) =
        if (action.targets.isEmpty()) "no state change" else action.targets.joinToString { short(it) }

    private fun reason(reason: String?) = reason?.lowercase(Locale.ROOT)?.replace('_', ' ') ?: "unknown reason"

    companion object {
        fun forMachine(machine: LiveMachineView?) = LiveLogText(machine?.started?.root?.id)

        fun session(session: LiveSessionView): String = session.title

        fun sessionStatus(session: LiveSessionView): String = listOfNotNull(
            when (val status = session.status) {
                SessionStatus.Connected -> "connected"
                SessionStatus.Disconnected -> "disconnected"
                is SessionStatus.File -> "file"
                is SessionStatus.Incompatible -> "incompatible: ${status.message}"
            },
            session.pid?.let { "pid $it" },
            session.platform,
            session.libraryVersion?.let { "KStateMachine $it" },
        ).joinToString(" · ")

        /** @param appDisconnected the app went away, so a running machine shows its last known state */
        fun machineStatus(machine: LiveMachineView, appDisconnected: Boolean = false): String {
            val status = when (val status = machine.status) {
                MachineStatus.Running -> "running"
                MachineStatus.Stopped -> "stopped"
                MachineStatus.Destroyed -> "destroyed"
                is MachineStatus.Detached -> "trace ended: ${status.reason.lowercase(Locale.ROOT).replace('_', ' ')}"
            }
            val active = forMachine(machine).leaves(machine.active)
            return when {
                machine.status != MachineStatus.Running -> status
                appDisconnected -> "app disconnected · last: $active"
                else -> "$status · $active"
            }
        }
    }
}
