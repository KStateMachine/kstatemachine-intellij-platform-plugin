package com.github.nsk90.kstatemachineintellijplatformplugin.live.session

import ru.nsk.kstatemachine.trace.format.*

/**
 * All live sessions (app connections and opened trace files) and the machines in them. Thread-safe: the server
 * calls it from its connection threads, the UI reads copies through [sessions].
 *
 * Records of a machine are folded into [Action]s: a `triggered` record opens an action, the state records with the
 * same transition id and `pending` records join it, the matching `complete` closes it. Choice records come before
 * the `triggered` (or `ignored`) record of the same event and are attached to it. Grouping is by transition id, not
 * by position, so an action whose start was lost (for example in a gap) is still shown, marked incomplete.
 * A choice resolved while a transition is in progress (an initial choice of an entered state) belongs to that
 * transition.
 *
 * @param maxActionsPerMachine log entries kept per machine, older ones are dropped
 * @param maxEndedMachinesPerSession machines whose trace ended (destroyed or detached) kept per session; when more
 * end, the ones that ended first are removed, as by [removeMachine]. Apps that create many short-lived machines
 * would otherwise grow a session without limit.
 * @param onChanged called after every change, outside the lock, on the thread that made the change
 */
class SessionRegistry(
    private val maxActionsPerMachine: () -> Int = { DEFAULT_MAX_ACTIONS },
    private val maxEndedMachinesPerSession: () -> Int = { DEFAULT_MAX_ENDED_MACHINES },
    private val onChanged: () -> Unit = {},
) {
    private val lock = Any()
    private var nextId = 1L
    private val sessions = LinkedHashMap<Long, SessionState>()

    /** A connected app passed the handshake */
    fun openLiveSession(hello: HelloRecord): Long = open(
        SessionState(
            nextId++, hello.appName ?: DEFAULT_APP_TITLE, SessionStatus.Connected, hello.platform, hello.libraryVersion,
            pid = hello.pid,
        )
    )

    /** An app or a file that uses a trace format this plugin cannot read; it is shown with [message] */
    fun openIncompatibleSession(
        title: String,
        platform: String?,
        libraryVersion: String?,
        message: String,
        pid: Long? = null,
    ): Long = open(SessionState(nextId++, title, SessionStatus.Incompatible(message), platform, libraryVersion, pid = pid))

    /** A trace file with a readable [header] */
    fun openFileSession(path: String, title: String, header: HeaderRecord): Long =
        open(SessionState(nextId++, title, SessionStatus.File(path), header.platform, header.libraryVersion, header))

    private fun open(session: SessionState): Long {
        synchronized(lock) { sessions[session.id] = session }
        onChanged()
        return session.id
    }

    /** Decoded lines of a session, in order */
    fun onLines(sessionId: Long, lines: List<DecodedLine>) {
        if (lines.isEmpty()) return
        synchronized(lock) {
            val session = sessions[sessionId] ?: return
            val maxActions = maxActionsPerMachine()
            val maxEnded = maxEndedMachinesPerSession()
            lines.forEach { session.onLine(it, maxActions, maxEnded) }
        }
        onChanged()
    }

    /** The app went away */
    fun disconnected(sessionId: Long) {
        synchronized(lock) {
            val session = sessions[sessionId] ?: return
            if (session.status == SessionStatus.Connected) session.status = SessionStatus.Disconnected
        }
        onChanged()
    }

    fun remove(sessionId: Long) {
        synchronized(lock) { sessions.remove(sessionId) } ?: return
        onChanged()
    }

    /**
     * Removes a machine whose trace ended (destroyed or detached), with its records, so a saved trace does not have it
     * either. A machine that may still send records is not removed.
     *
     * @return false if there is no such machine or its trace did not end
     */
    fun removeMachine(sessionId: Long, machineId: String): Boolean {
        val removed = synchronized(lock) { sessions[sessionId]?.removeMachine(machineId) == true }
        if (removed) onChanged()
        return removed
    }

    /** Removes the machines whose trace ended (destroyed or detached) from all sessions, see [removeMachine] */
    fun removeEndedMachines() {
        synchronized(lock) {
            sessions.values.forEach { session -> session.machines.values.filter { it.isEnded }.forEach { session.removeMachine(it.id) } }
        }
        onChanged()
    }

    /** Removes sessions that are not connected */
    fun removeInactive() {
        synchronized(lock) { sessions.values.removeAll { it.status != SessionStatus.Connected } }
        onChanged()
    }

    /** Copies of all sessions, in the order they were opened */
    fun sessions(): List<LiveSessionView> = synchronized(lock) { sessions.values.map { it.toView() } }

    fun session(sessionId: Long): LiveSessionView? = synchronized(lock) { sessions[sessionId]?.toView() }

    /** A copy of the log of one machine; sessions views do not include logs, as they may be long */
    fun machineLog(sessionId: Long, machineId: String): MachineLog? =
        synchronized(lock) { sessions[sessionId]?.machines?.get(machineId)?.logView() }

    /**
     * What a trace file of the session contains: a header and the records received, in order. If older records were
     * dropped, the started record of each machine is kept in front, so the file still has the structures.
     */
    fun traceOf(sessionId: Long): List<TraceRecord>? = synchronized(lock) { sessions[sessionId]?.trace() }

    private class SessionState(
        val id: Long,
        val title: String,
        var status: SessionStatus,
        val platform: String?,
        val libraryVersion: String?,
        val header: HeaderRecord? = null,
        val pid: Long? = null,
    ) {
        val machines = LinkedHashMap<String, MachineState>()
        val markers = ArrayList<Marker>()
        val records = ArrayDeque<TraceRecord>()
        var recordsDropped = false

        /** Ids of composed machine leaves in the structures of the machines, to the machines that have them */
        private val machineLeafOwners = HashMap<String, MutableList<String>>()

        /** Machines whose trace ended, in the order they ended */
        private val ended = ArrayDeque<String>()

        fun onLine(line: DecodedLine, maxActions: Int, maxEnded: Int) {
            when (line) {
                is DecodedLine.Record -> try {
                    onRecord(line.record, maxActions, maxEnded)
                } catch (e: RuntimeException) {
                    // a record this code does not expect must not lose the records after it
                    addMarker(Marker(MarkerKind.MALFORMED, "Record #${(line.record as? MachineRecord)?.seq} could not be processed: $e"))
                }
                is DecodedLine.Unknown -> addMarker(Marker(MarkerKind.UNKNOWN_RECORD, "Unknown record type '${line.type}'"))
                is DecodedLine.Malformed -> addMarker(Marker(MarkerKind.MALFORMED, "Unreadable line: ${line.error}"))
            }
        }

        private fun onRecord(record: TraceRecord, maxActions: Int, maxEnded: Int) {
            val machineId = machineIdOf(record) ?: run {
                addMarker(Marker(MarkerKind.MALFORMED, "Unexpected ${record::class.simpleName} in the trace"))
                return
            }
            keep(record)
            val machine = machines.getOrPut(machineId) { MachineState(machineId) }
            val startedBefore = machine.started
            val endedBefore = machine.isEnded
            machine.onRecord(record, maxActions)
            if (machine.started !== startedBefore) {
                removeMachineLeaves(machineId, startedBefore)
                machine.started?.root?.children?.forEach { addMachineLeaves(machineId, it) }
            }
            if (!endedBefore && machine.isEnded) {
                ended.addLast(machineId)
                while (ended.size > maxEnded) removeMachine(ended.first())
            }
        }

        fun removeMachine(machineId: String): Boolean {
            val machine = machines[machineId]
            if (machine?.isEnded != true) return false
            machines.remove(machineId)
            ended.remove(machineId)
            removeMachineLeaves(machineId, machine.started)
            records.removeAll { machineIdOf(it) == machineId }
            return true
        }

        private fun addMachineLeaves(machineId: String, node: StateNodeRecord) {
            if (node.kind == MACHINE_KIND) machineLeafOwners.getOrPut(node.id) { ArrayList(1) } += machineId
            node.children.forEach { addMachineLeaves(machineId, it) }
        }

        private fun removeMachineLeaves(machineId: String, started: StartedRecord?) {
            started?.root?.children?.forEach { removeMachineLeaves(machineId, it) }
        }

        private fun removeMachineLeaves(machineId: String, node: StateNodeRecord) {
            if (node.kind == MACHINE_KIND) {
                val owners = machineLeafOwners[node.id]
                if (owners != null && owners.remove(machineId) && owners.isEmpty()) machineLeafOwners.remove(node.id)
            }
            node.children.forEach { removeMachineLeaves(machineId, it) }
        }

        private fun machineIdOf(record: TraceRecord): String? = when (record) {
            is MachineRecord -> record.m
            is GapRecord -> record.m
            is DetachedRecord -> record.m
            else -> null
        }

        private fun keep(record: TraceRecord) {
            records.addLast(record)
            if (records.size > MAX_SESSION_RECORDS) {
                records.removeFirst()
                recordsDropped = true
            }
        }

        private fun addMarker(marker: Marker) {
            markers += marker
            if (markers.size > MAX_SESSION_MARKERS) markers.removeAt(0)
        }

        fun trace(): List<TraceRecord> = buildList {
            add(header ?: HeaderRecord(TRACE_FORMAT_VERSION, appName = title, platform = platform, libraryVersion = libraryVersion))
            if (recordsDropped) {
                val kept = records.toSet()
                machines.values.mapNotNull { it.started }.filter { it !in kept }.forEach { add(it) }
            }
            addAll(records)
        }

        fun toView(): LiveSessionView {
            val machineViews = machines.values.map { it.toView(sessionId = id, parentId = parentOf(it)) }
            return LiveSessionView(id, title, status, platform, libraryVersion, pid, machineViews, markers.toList())
        }

        /** The machine whose structure has the root of [machine] as a composed machine leaf */
        private fun parentOf(machine: MachineState): String? {
            val rootId = machine.started?.root?.id ?: return null
            return machineLeafOwners[rootId]?.firstOrNull { it != machine.id }
        }
    }

    private class MachineState(val id: String) {
        var started: StartedRecord? = null
        var status: MachineStatus = MachineStatus.Running

        /** The machine sends no more records: it was destroyed, or its trace ended */
        val isEnded get() = status == MachineStatus.Destroyed || status is MachineStatus.Detached
        val active = LinkedHashSet<String>()
        val log = ArrayDeque<Any>() // ActionBuilder or Marker
        /** How many entries were dropped from the front of [log] */
        var dropped = 0L
        /** Changes with every record, so readers know when to copy the log again */
        var version = 0L
        var open: ActionBuilder? = null
        val pendingChoices = ArrayList<ChoiceResolvedRecord>()

        /** Seq of the next record, `null` while unknown */
        var expectedSeq: Long? = null

        fun onRecord(record: TraceRecord, maxActions: Int) {
            version++
            when (record) {
                is GapRecord -> {
                    closeOpen()
                    pendingChoices.clear()
                    add(Marker(MarkerKind.GAP, "Records ${record.fromSeq}..${record.toSeq} lost (${record.reason})"))
                    expectedSeq = record.toSeq // the snapshot that follows has this seq
                }
                is DetachedRecord -> {
                    closeOpen()
                    status = MachineStatus.Detached(record.reason, record.message)
                    add(Marker(MarkerKind.DETACHED, "Trace ended: ${record.reason}" + (record.message?.let { ", $it" } ?: "")))
                }
                is MachineRecord -> onMachineRecord(record)
                else -> Unit
            }
            while (log.size > maxActions) {
                log.removeFirst()
                dropped++
            }
        }

        private fun onMachineRecord(record: MachineRecord) {
            checkSeq(record)
            when (record) {
                is StartedRecord -> {
                    closeOpen()
                    if (started != null) add(Marker(MarkerKind.RESTARTED, "Started again"))
                    started = record
                    status = MachineStatus.Running
                    active.clear()
                    pendingChoices.clear()
                    open(ActionBuilder(ActionKind.START, "${record.root.id}@$START_SUFFIX"), record)
                }
                is TransitionTriggeredRecord -> {
                    val current = open
                    if (current != null && current.transition == record.transition && current.kind == ActionKind.START) {
                        current.targets = record.targets
                        current.records += record
                    } else {
                        closeOpen()
                        val action = ActionBuilder(kindOf(record.transition), record.transition)
                        action.event = record.event
                        action.targets = record.targets
                        action.takeChoices()
                        open(action, record)
                    }
                }
                is StateEnteredRecord -> {
                    inTransition(record.transition, record)
                    if (record.state != started?.root?.id) active += record.state
                }
                is StateExitedRecord -> {
                    inTransition(record.transition, record)
                    active -= record.state
                }
                is StateFinishedRecord -> inTransition(record.transition, record)
                is TransitionCompleteRecord -> {
                    inTransition(record.transition, record)
                    active.replaceWith(record.active)
                    // an outer machine's transition joins the open action of this machine, but does not complete it
                    val current = open
                    if (current != null && current.transition == record.transition) {
                        current.active = record.active
                        open = null
                    }
                }
                is ChoiceResolvedRecord -> open?.let {
                    it.records += record
                    it.choices += record
                } ?: pendingChoices.add(record)
                is EventPendingRecord -> open?.records?.add(record) ?: single(ActionKind.PENDING, record, record.event)
                is EventIgnoredRecord -> single(ActionKind.IGNORED, record, record.event, withChoices = true)
                is EventDeferredRecord -> single(ActionKind.DEFERRED, record, record.event)
                is EventReleasedRecord -> single(ActionKind.RELEASED, record, record.event)
                is EventCancelledRecord -> single(ActionKind.CANCELLED, record, record.event)
                is StoppedRecord -> {
                    status = MachineStatus.Stopped
                    active.clear()
                    single(ActionKind.STOPPED, record, null)
                }
                is DestroyedRecord -> {
                    closeOpen()
                    status = MachineStatus.Destroyed
                    single(ActionKind.DESTROYED, record, null)
                }
                is FatalErrorRecord -> single(ActionKind.FATAL_ERROR, record, null)
                is SnapshotRecord -> {
                    active.replaceWith(record.active)
                    if (record.stopped) status = MachineStatus.Stopped
                    else if (status == MachineStatus.Stopped) status = MachineStatus.Running
                }
            }
        }

        /** Records missing without a gap record (for example a trace file cut in the middle) */
        private fun checkSeq(record: MachineRecord) {
            val expected = expectedSeq
            if (expected != null && record.seq != expected && record !is StartedRecord) {
                closeOpen()
                pendingChoices.clear()
                add(Marker(MarkerKind.GAP, "Records $expected..${record.seq - 1} missing"))
            }
            expectedSeq = record.seq + 1
        }

        /** A state or complete record of transition [transition]: joins the open action or starts an incomplete one */
        private fun inTransition(transition: String, record: MachineRecord) {
            val current = open
            if (isOuter(transition)) {
                outerRecord(transition, record)
                return
            }
            if (current != null && current.transition == transition) {
                current.records += record
                return
            }
            closeOpen()
            open(ActionBuilder(kindOf(transition), transition).also { it.isComplete = false }, record)
        }

        /**
         * A transition of the machine this one is composed into: the outer machine entered or exited it. This
         * machine's own transitions start at its root, which is a leaf of the outer machine.
         */
        private fun isOuter(transition: String): Boolean {
            val root = started?.root?.id ?: return false
            return !transition.startsWith("$root@") && !transition.startsWith("$root/")
        }

        /**
         * Records caused by the outer machine. They may come in the middle of this machine's transition (a listener
         * of this machine made the outer one exit it), then they join it; otherwise consecutive records of one outer
         * transition are one [ActionKind.OUTER] action, which never gets a complete record.
         */
        private fun outerRecord(transition: String, record: MachineRecord) {
            open?.let {
                it.records += record
                return
            }
            val last = log.lastOrNull() as? ActionBuilder
            if (last != null && last.kind == ActionKind.OUTER && last.transition == transition) {
                last.records += record
                return
            }
            add(ActionBuilder(ActionKind.OUTER, transition).also { it.records += record })
        }

        private fun single(kind: ActionKind, record: MachineRecord, event: EventInfo?, withChoices: Boolean = false) {
            val action = ActionBuilder(kind, null)
            action.event = event
            if (withChoices) action.takeChoices()
            action.records += record
            add(action)
        }

        private fun ActionBuilder.takeChoices() {
            choices += pendingChoices
            records.addAll(0, pendingChoices)
            pendingChoices.clear()
        }

        private fun open(action: ActionBuilder, first: MachineRecord) {
            action.records += first
            open = action
            add(action)
        }

        /** The open action will not get more records */
        private fun closeOpen() {
            open?.isComplete = false
            open = null
        }

        private fun add(entry: Any) {
            log.addLast(entry)
        }

        fun toView(sessionId: Long, parentId: String?) = LiveMachineView(
            sessionId = sessionId,
            id = id,
            name = started?.name,
            started = started,
            status = status,
            active = active.toList(),
            parentId = parentId,
            logVersion = version,
        )

        fun logView() = MachineLog(
            firstIndex = dropped,
            entries = log.map { if (it is ActionBuilder) it.toAction(inProgress = it === open) else it as Marker },
            version = version,
        )

        private fun kindOf(transition: String) = when {
            transition.endsWith("@$START_SUFFIX") -> ActionKind.START
            transition.endsWith("@$UNDO_SUFFIX") -> ActionKind.UNDO
            else -> ActionKind.TRANSITION
        }

        private fun LinkedHashSet<String>.replaceWith(items: List<String>) {
            clear()
            addAll(items)
        }
    }

    private class ActionBuilder(val kind: ActionKind, val transition: String?) {
        var event: EventInfo? = null
        var targets: List<String> = emptyList()
        val choices = ArrayList<ChoiceResolvedRecord>()
        val records = ArrayList<MachineRecord>()
        var active: List<String>? = null
        var isComplete = true

        /** @param inProgress the action is still open: its complete record has not come yet */
        fun toAction(inProgress: Boolean) = Action(
            kind, transition, event, targets, choices.toList(), records.toList(), active,
            isComplete = isComplete && (inProgress || transition == null || active != null || kind == ActionKind.OUTER),
        )
    }

    companion object {
        const val DEFAULT_MAX_ACTIONS = 10_000
        const val DEFAULT_MAX_ENDED_MACHINES = 100
        const val DEFAULT_APP_TITLE = "App"
        private const val MAX_SESSION_RECORDS = 100_000
        private const val MAX_SESSION_MARKERS = 1_000
        private const val MACHINE_KIND = "MACHINE"
        private const val START_SUFFIX = "#start"
        private const val UNDO_SUFFIX = "#undo"
    }
}
