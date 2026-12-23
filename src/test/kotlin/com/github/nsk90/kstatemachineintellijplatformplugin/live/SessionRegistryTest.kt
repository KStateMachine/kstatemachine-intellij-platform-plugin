package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.*
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import ru.nsk.kstatemachine.trace.format.*

class SessionRegistryTest {
    private val registry = SessionRegistry()
    private val hello = HelloRecord(TRACE_FORMAT_VERSION, appName = "test app", platform = "JVM 21", libraryVersion = "0.40.0", pid = 4242)

    /** A live session fed with [lines] */
    private fun sessionOf(vararg lines: String): LiveSessionView {
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(lines.toList()))
        return registry.session(id)!!
    }

    private fun trafficSession(): LiveSessionView {
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(fixtureBody("traffic.ksmtrace")))
        return registry.session(id)!!
    }

    private val LiveMachineView.log get() = registry.machineLog(sessionId, id)!!.entries
    private val LiveMachineView.actions get() = log.filterIsInstance<Action>()

    @Test
    fun `a session shows the app of the hello`() {
        val session = sessionOf()
        session.title shouldBe "test app"
        session.platform shouldBe "JVM 21"
        session.libraryVersion shouldBe "0.40.0"
        session.pid shouldBe 4242
        session.status shouldBe SessionStatus.Connected
    }

    @Test
    fun `records of a real trace fold into one action per transition`() {
        val machine = trafficSession().machine("traffic#1")
        machine.log.map { if (it is Action) it.kind.name else (it as Marker).kind.name } shouldBe listOf(
            "START", "TRANSITION", "TRANSITION", "TRANSITION", "IGNORED", "UNDO", "TRANSITION", "IGNORED", "TRANSITION",
            "STOPPED", "RESTARTED", "START", "STOPPED", "DESTROYED",
        )
        machine.actions.all { it.isComplete } shouldBe true
        machine.status shouldBe MachineStatus.Destroyed
        machine.active.shouldBeEmpty()
    }

    @Test
    fun `start is one action from started to the first complete`() {
        val start = trafficSession().machine("traffic#1").actions.first()
        start.transition shouldBe "traffic@#start"
        start.firstSeq shouldBe 0
        start.lastSeq shouldBe 5
        start.entered shouldBe listOf("traffic", "traffic/red", "traffic/red/walk")
        start.active shouldBe listOf("traffic/red", "traffic/red/walk")
    }

    @Test
    fun `a nested transition has its exited and entered states`() {
        val blink = trafficSession().machine("traffic#1").actions[1]
        blink.transition shouldBe "traffic/red/walk@blink"
        blink.event!!.type shouldBe "SwitchEvent"
        blink.exited shouldBe listOf("traffic/red/walk")
        blink.entered shouldBe listOf("traffic/red/stop")
        blink.active shouldBe listOf("traffic/red", "traffic/red/stop")
    }

    @Test
    fun `a choice resolved before the transition belongs to it, a pending event joins it`() {
        val toChoice = trafficSession().machine("traffic#1").actions[2]
        toChoice.transition shouldBe "traffic/red@toChoice"
        toChoice.choices.map { it.state to it.target } shouldBe listOf("traffic/choice" to "traffic/yellow")
        toChoice.via shouldBe toChoice.choices
        toChoice.firstSeq shouldBe 10 // the choice record
        toChoice.records.filterIsInstance<EventPendingRecord>().single().event.type shouldBe "NextEvent"
        toChoice.active shouldBe listOf("traffic/yellow")
    }

    @Test
    fun `undo and ignored events are actions`() {
        val actions = trafficSession().machine("traffic#1").actions
        actions[4].kind shouldBe ActionKind.IGNORED
        actions[4].event!!.type shouldBe "OtherEvent"
        actions[5].transition shouldBe "traffic@#undo"
        actions[5].active shouldBe listOf("traffic/yellow")
    }

    @Test
    fun `a composed machine is linked to the machine it is composed into`() {
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(fixtureBody("traffic.ksmtrace").take(35))) // up to entering the composed machine, before it stops
        registry.onLines(id, decode(fixtureBody("child.ksmtrace").map { it.replace("child#1", "child#2") }))
        val session = registry.session(id)!!
        session.machine("child#2").parentId shouldBe "traffic#1"
        session.machine("traffic#1").parentId shouldBe null
        session.machine("traffic#1").active shouldBe listOf("traffic/child")
        session.machine("child#2").active shouldBe listOf("traffic/child/c2")
    }

    @Test
    fun `a composed machine started first is linked when the outer machine starts, and unlinked when it is removed`() {
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(fixtureBody("child.ksmtrace").take(3).map { it.replace("child#1", "child#2") }))
        registry.session(id)!!.machine("child#2").parentId shouldBe null

        registry.onLines(id, decode(fixtureBody("traffic.ksmtrace"))) // started, restarted, destroyed
        registry.session(id)!!.machine("child#2").parentId shouldBe "traffic#1"

        registry.removeMachine(id, "traffic#1") shouldBe true
        registry.session(id)!!.machine("child#2").parentId shouldBe null
    }

    @Test
    fun `ended machines above the limit are removed, the ones that ended first`() {
        val small = SessionRegistry(maxEndedMachinesPerSession = { 2 })
        val id = small.openLiveSession(hello)
        fun ignored(m: String) = """{"t":"ignored","m":"$m","seq":0,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}"""
        fun destroyed(m: String) = """{"t":"destroyed","m":"$m","seq":1,"ts":2}"""
        small.onLines(id, decode(listOf(
            ignored("a#1"), ignored("b#2"), ignored("c#3"), ignored("running#4"),
            destroyed("b#2"), destroyed("a#1"), """{"t":"detached","m":"c#3","reason":"TRACER_FAILED"}""",
        )))
        small.session(id)!!.machines.map { it.id } shouldBe listOf("a#1", "c#3", "running#4")
        small.traceOf(id)!!.drop(1).map { (it as? MachineRecord)?.m ?: (it as DetachedRecord).m }.distinct() shouldBe
            listOf("a#1", "c#3", "running#4")

        small.removeMachine(id, "a#1") shouldBe true // a manual removal frees a place
        small.onLines(id, decode(listOf(ignored("d#5"), destroyed("d#5"))))
        small.session(id)!!.machines.map { it.id } shouldBe listOf("c#3", "running#4", "d#5")
    }

    @Test
    fun `a viewer connecting late gets started, gap and snapshot without extra markers`() {
        val started = fixtureBody("traffic.ksmtrace").first()
        val machine = sessionOf(
            started,
            """{"t":"gap","m":"traffic#1","fromSeq":1,"toSeq":9,"reason":"NOT_CONNECTED"}""",
            """{"t":"snapshot","m":"traffic#1","seq":9,"ts":40,"active":["traffic/red","traffic/red/stop"]}""",
            """{"t":"ignored","m":"traffic#1","seq":10,"ts":41,"event":{"type":"X"},"reason":"NO_MATCHING_TRANSITION"}""",
        ).machine("traffic#1")
        machine.log.filterIsInstance<Marker>().map { it.kind } shouldBe listOf(MarkerKind.GAP)
        machine.active shouldBe listOf("traffic/red", "traffic/red/stop")
        machine.actions.first().isComplete shouldBe false // start records were not sent
        machine.actions.last().kind shouldBe ActionKind.IGNORED
    }

    @Test
    fun `a gap inside a transition marks it incomplete, the snapshot gives the active states`() {
        val machine = sessionOf(
            """{"t":"triggered","m":"m#1","seq":0,"ts":1,"transition":"m/a@go","event":{"type":"E"},"targets":["m/b"]}""",
            """{"t":"exited","m":"m#1","seq":1,"ts":2,"state":"m/a","transition":"m/a@go"}""",
            """{"t":"gap","m":"m#1","fromSeq":2,"toSeq":5,"reason":"BUFFER_OVERFLOW"}""",
            """{"t":"snapshot","m":"m#1","seq":5,"ts":3,"active":["m/b"]}""",
        ).machine("m#1")
        machine.actions.single().isComplete shouldBe false
        machine.log.last().shouldBeInstanceOf<Marker>().text shouldContain "BUFFER_OVERFLOW"
        machine.active shouldBe listOf("m/b")
    }

    @Test
    fun `state records whose triggered record was lost form an incomplete action`() {
        val machine = sessionOf(
            """{"t":"entered","m":"m#1","seq":7,"ts":2,"state":"m/b","transition":"m/a@go"}""",
            """{"t":"complete","m":"m#1","seq":8,"ts":3,"transition":"m/a@go","active":["m/b"]}""",
        ).machine("m#1")
        val action = machine.actions.single()
        action.transition shouldBe "m/a@go"
        action.isComplete shouldBe false
        action.active shouldBe listOf("m/b")
    }

    @Test
    fun `records missing without a gap record are marked`() {
        val machine = sessionOf(
            """{"t":"ignored","m":"m#1","seq":0,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
            """{"t":"ignored","m":"m#1","seq":5,"ts":2,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
        ).machine("m#1")
        machine.log[1].shouldBeInstanceOf<Marker>().text shouldBe "Records 1..4 missing"
    }

    @Test
    fun `an action in progress is complete so far`() {
        val machine = sessionOf(
            """{"t":"triggered","m":"m#1","seq":0,"ts":1,"transition":"m/a@go","event":{"type":"E"},"targets":["m/b"]}""",
        ).machine("m#1")
        machine.actions.single().isComplete shouldBe true
        machine.actions.single().active shouldBe null
    }

    @Test
    fun `chained choices are hops, a choice of a candidate not taken is not`() {
        val action = sessionOf(
            """{"t":"choice","m":"m#1","seq":0,"ts":1,"state":"m/other","target":"m/x"}""",
            """{"t":"choice","m":"m#1","seq":1,"ts":1,"state":"m/c1","target":"m/c2"}""",
            """{"t":"choice","m":"m#1","seq":2,"ts":1,"state":"m/c2","target":"m/b"}""",
            """{"t":"triggered","m":"m#1","seq":3,"ts":1,"transition":"m/a@go","event":{"type":"E"},"targets":["m/b/inner"]}""",
        ).machine("m#1").actions.single()
        action.choices.map { it.state } shouldBe listOf("m/other", "m/c1", "m/c2")
        action.via.map { it.state } shouldBe listOf("m/c1", "m/c2")
    }

    @Test
    fun `a choice resolved while a transition is in progress belongs to it`() {
        val actions = sessionOf(
            """{"t":"triggered","m":"m#1","seq":0,"ts":1,"transition":"m/a@go","event":{"type":"E"},"targets":["m/b"]}""",
            """{"t":"entered","m":"m#1","seq":1,"ts":1,"state":"m/b","transition":"m/a@go"}""",
            """{"t":"choice","m":"m#1","seq":2,"ts":1,"state":"m/b/initialChoice","target":"m/b/x"}""",
            """{"t":"entered","m":"m#1","seq":3,"ts":1,"state":"m/b/x","transition":"m/a@go"}""",
            """{"t":"complete","m":"m#1","seq":4,"ts":1,"transition":"m/a@go","active":["m/b","m/b/x"]}""",
            """{"t":"ignored","m":"m#1","seq":5,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
        ).machine("m#1").log.filterIsInstance<Action>()
        actions[0].choices.single().state shouldBe "m/b/initialChoice"
        actions[0].records.map { it.seq } shouldBe listOf(0L, 1L, 2L, 3L, 4L)
        actions[1].choices.shouldBeEmpty()
    }

    @Test
    fun `the first started record seen is not a restart, even with seq above zero`() {
        val machine = sessionOf(fixtureBody("traffic.ksmtrace").first().replace("\"seq\":0", "\"seq\":36")).machine("traffic#1")
        machine.log.filterIsInstance<Marker>().shouldBeEmpty()
    }

    @Test
    fun `a choice before an ignored event belongs to the ignored event`() {
        val actions = sessionOf(
            """{"t":"choice","m":"m#1","seq":0,"ts":1,"state":"m/c","target":"m/x"}""",
            """{"t":"ignored","m":"m#1","seq":1,"ts":1,"event":{"type":"E"},"reason":"CONDITION_REJECTED"}""",
        ).machine("m#1").log.filterIsInstance<Action>()
        actions.single().kind shouldBe ActionKind.IGNORED
        actions.single().choices.single().state shouldBe "m/c"
    }

    @Test
    fun `a stopped snapshot shows the machine as stopped, a restart resets it`() {
        val started = fixtureBody("traffic.ksmtrace").first()
        val restarted = started.replace("\"seq\":0", "\"seq\":10")
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(listOf(started, """{"t":"gap","m":"traffic#1","fromSeq":1,"toSeq":9,"reason":"NOT_CONNECTED"}""",
            """{"t":"snapshot","m":"traffic#1","seq":9,"ts":40,"active":[],"stopped":true}""")))
        registry.session(id)!!.machine("traffic#1").status shouldBe MachineStatus.Stopped

        registry.onLines(id, decode(listOf(restarted)))
        val machine = registry.session(id)!!.machine("traffic#1")
        machine.status shouldBe MachineStatus.Running
        machine.log.filterIsInstance<Marker>().last().kind shouldBe MarkerKind.RESTARTED
        machine.actions.last().kind shouldBe ActionKind.START
    }

    @Test
    fun `records of the outer machine's transition are one complete action of a composed machine`() {
        val started = """{"t":"started","m":"c#1","seq":0,"ts":1,"name":"c","structureHashCode":1,"root":{"id":"p/c","kind":"MACHINE","children":[{"id":"p/c/x","kind":"STATE","initial":true}]}}"""
        val actions = sessionOf(
            started,
            """{"t":"entered","m":"c#1","seq":1,"ts":1,"state":"p/c","transition":"p/c@#start"}""",
            """{"t":"triggered","m":"c#1","seq":2,"ts":1,"transition":"p/c@#start","event":{"type":"StartEventImpl"},"targets":["p/c"]}""",
            """{"t":"entered","m":"c#1","seq":3,"ts":1,"state":"p/c/x","transition":"p/c@#start"}""",
            """{"t":"complete","m":"c#1","seq":4,"ts":1,"transition":"p/c@#start","active":["p/c/x"]}""",
            """{"t":"exited","m":"c#1","seq":5,"ts":1,"state":"p/c/x","transition":"p/a@go"}""",
            """{"t":"exited","m":"c#1","seq":6,"ts":1,"state":"p/c","transition":"p/a@go"}""",
            """{"t":"ignored","m":"c#1","seq":7,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
        ).machine("c#1").actions
        actions.map { it.kind } shouldBe listOf(ActionKind.START, ActionKind.OUTER, ActionKind.IGNORED)
        actions[1].isComplete shouldBe true
        actions[1].exited shouldBe listOf("p/c/x", "p/c")
        actions[0].isComplete shouldBe true
    }

    @Test
    fun `detached ends the trace of a machine`() {
        val machine = sessionOf(
            """{"t":"ignored","m":"m#1","seq":0,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
            """{"t":"detached","m":"m#1","reason":"TRACER_FAILED","message":"boom"}""",
        ).machine("m#1")
        machine.status shouldBe MachineStatus.Detached("TRACER_FAILED", "boom")
        machine.log.last().shouldBeInstanceOf<Marker>().kind shouldBe MarkerKind.DETACHED
    }

    @Test
    fun `unknown and malformed lines become session markers`() {
        val session = sessionOf("""{"t":"future"}""", "garbage", """{"t":"hello","v":"1.0"}""")
        session.markers.map { it.kind } shouldBe listOf(MarkerKind.UNKNOWN_RECORD, MarkerKind.MALFORMED, MarkerKind.MALFORMED)
        session.machines.shouldBeEmpty()
    }

    @Test
    fun `old log entries are dropped`() {
        val small = SessionRegistry(maxActionsPerMachine = { 3 })
        val id = small.openLiveSession(hello)
        small.onLines(id, decode((0..9).map {
            """{"t":"ignored","m":"m#1","seq":$it,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}"""
        }))
        val log = small.machineLog(id, "m#1")!!
        log.entries.map { (it as Action).firstSeq } shouldBe listOf(7L, 8L, 9L)
        log.firstIndex shouldBe 7
        log.version shouldBe small.session(id)!!.machine("m#1").logVersion
    }

    @Test
    fun `a machine is removed with its records only after its trace ended`() {
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(fixtureBody("traffic.ksmtrace").take(10)))
        registry.removeMachine(id, "traffic#1") shouldBe false // running

        registry.onLines(id, decode(fixtureBody("traffic.ksmtrace").drop(10)))
        registry.onLines(id, decode(listOf(
            """{"t":"ignored","m":"other#2","seq":0,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
        )))
        registry.session(id)!!.machine("traffic#1").status shouldBe MachineStatus.Destroyed
        registry.removeMachine(id, "traffic#1") shouldBe true
        registry.session(id)!!.machines.map { it.id } shouldBe listOf("other#2")
        registry.traceOf(id)!!.drop(1).map { (it as MachineRecord).m }.distinct() shouldBe listOf("other#2")
    }

    @Test
    fun `ended machines of all sessions are removed together`() {
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(fixtureBody("traffic.ksmtrace") + listOf(
            """{"t":"ignored","m":"other#2","seq":0,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
            """{"t":"ignored","m":"broken#3","seq":0,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
            """{"t":"detached","m":"broken#3","reason":"TRACER_FAILED"}""",
        )))
        registry.removeEndedMachines()
        registry.session(id)!!.machines.map { it.id } shouldBe listOf("other#2")
    }

    @Test
    fun `disconnect, remove and change notifications`() {
        var changes = 0
        val notifying = SessionRegistry(onChanged = { changes++ })
        val live = notifying.openLiveSession(hello)
        val other = notifying.openLiveSession(hello)
        notifying.disconnected(live)
        notifying.session(live)!!.status shouldBe SessionStatus.Disconnected
        notifying.removeInactive()
        notifying.sessions().map { it.id } shouldBe listOf(other)
        notifying.remove(other)
        notifying.sessions().shouldBeEmpty()
        changes shouldBe 5
    }
}
