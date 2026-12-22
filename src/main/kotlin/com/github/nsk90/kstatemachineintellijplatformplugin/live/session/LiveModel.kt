package com.github.nsk90.kstatemachineintellijplatformplugin.live.session

import ru.nsk.kstatemachine.trace.format.ChoiceResolvedRecord
import ru.nsk.kstatemachine.trace.format.EventInfo
import ru.nsk.kstatemachine.trace.format.MachineRecord
import ru.nsk.kstatemachine.trace.format.StartedRecord
import ru.nsk.kstatemachine.trace.format.StateEnteredRecord
import ru.nsk.kstatemachine.trace.format.StateExitedRecord

/*
 * Immutable views of live sessions, read by the UI. They are copies taken under the registry lock
 * (see SessionRegistry.sessions), safe to use on any thread.
 */

/** One app connection, or one opened trace file */
data class LiveSessionView(
    val id: Long,
    val title: String,
    val status: SessionStatus,
    val platform: String?,
    val libraryVersion: String?,
    /** Process id of a connected app, if it sent one */
    val pid: Long?,
    val machines: List<LiveMachineView>,
    /** Problems not about one machine: unknown and malformed lines */
    val markers: List<Marker>,
)

sealed interface SessionStatus {
    data object Connected : SessionStatus
    data object Disconnected : SessionStatus

    /** Opened from a trace file */
    data class File(val path: String) : SessionStatus

    /** The app or the file uses a trace format this plugin cannot read */
    data class Incompatible(val message: String) : SessionStatus
}

data class LiveMachineView(
    val sessionId: Long,
    /** Machine id of the trace, unique in its session (`<name>#<n>`) */
    val id: String,
    val name: String?,
    /** Latest started record: the structure of the machine */
    val started: StartedRecord?,
    val status: MachineStatus,
    val active: List<String>,
    /** Id of the machine in the same session this one is composed into, if both are traced */
    val parentId: String?,
    /** Changes whenever the log of the machine changes, see [SessionRegistry.machineLog] */
    val logVersion: Long,
)

/** The log of one machine, see [SessionRegistry.machineLog] */
data class MachineLog(
    /** Index of the first entry among all entries the machine ever had: older entries were dropped */
    val firstIndex: Long,
    val entries: List<LogEntry>,
    /** Same as [LiveMachineView.logVersion] when the log was copied */
    val version: Long,
)

sealed interface MachineStatus {
    data object Running : MachineStatus
    data object Stopped : MachineStatus
    data object Destroyed : MachineStatus

    /** The trace of this machine ended, see [reason] (`DetachReason` values) */
    data class Detached(val reason: String, val message: String?) : MachineStatus
}

sealed interface LogEntry

/**
 * One thing the machine did: a whole transition with its state records, or a single record (an ignored event, a
 * stop, ...).
 */
data class Action(
    val kind: ActionKind,
    /** Transition id for [ActionKind.START], [ActionKind.TRANSITION], [ActionKind.UNDO] and [ActionKind.OUTER] */
    val transition: String?,
    val event: EventInfo?,
    /** Resolved targets of the transition, from the `triggered` record */
    val targets: List<String>,
    /**
     * Choice pseudo-states resolved while the machine looked for a transition for this event, in order. A choice of
     * a candidate transition that was not taken is here too; [via] has only the hops that lead to [targets].
     */
    val choices: List<ChoiceResolvedRecord>,
    /** All records of the action, in order */
    val records: List<MachineRecord>,
    /** Active states after the action, `null` if unknown (an incomplete action) */
    val active: List<String>?,
    /** False if records of the action are missing, for example after a gap */
    val isComplete: Boolean,
) : LogEntry {
    val firstSeq: Long get() = records.first().seq
    val lastSeq: Long get() = records.last().seq
    val ts: Long get() = records.first().ts
    val exited: List<String> get() = records.mapNotNull { (it as? StateExitedRecord)?.state }
    val entered: List<String> get() = records.mapNotNull { (it as? StateEnteredRecord)?.state }

    /** Pseudo-state hops from [choices] that lead to [targets], in order (a chained choice gives several hops) */
    val via: List<ChoiceResolvedRecord>
        get() {
            val hops = LinkedHashSet<ChoiceResolvedRecord>()
            for (last in choices.filter { leadsToTargets(it.target) }) {
                var current: ChoiceResolvedRecord? = last
                while (current != null && hops.add(current)) {
                    val state = current.state
                    current = choices.lastOrNull { it.target == state } // the choice leading here
                }
            }
            return hops.sortedBy { it.seq }
        }

    private fun leadsToTargets(state: String) = targets.any { it == state || it.startsWith("$state/") }
}

enum class ActionKind {
    /** From `started` to the first `complete` */
    START,
    TRANSITION,

    /** The library's undo transition (`@#undo`) */
    UNDO,

    /**
     * States of this composed machine entered or exited by a transition of the machine it is composed into, see
     * [Action.transition]
     */
    OUTER,
    IGNORED,
    PENDING,
    DEFERRED,
    RELEASED,
    CANCELLED,
    STOPPED,
    DESTROYED,
    FATAL_ERROR,
}

/** A place in the log where the trace is not continuous, or something could not be read */
data class Marker(val kind: MarkerKind, val text: String) : LogEntry

enum class MarkerKind {
    /** Records were lost, the state after it comes from a snapshot */
    GAP,

    /** The trace of a machine ended */
    DETACHED,

    /** The machine was started again */
    RESTARTED,

    /** A record type of a newer format version */
    UNKNOWN_RECORD,

    /** A line that could not be read */
    MALFORMED,
}
