package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.*
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.Test
import ru.nsk.kstatemachine.trace.format.*
import kotlin.random.Random

/** The registry reads broken traces (lost, repeated, reordered and changed records) without failing */
class SessionRegistryFuzzTest {
    private val hello = HelloRecord(TRACE_FORMAT_VERSION, appName = "fuzz")

    @Test
    fun `a complete record of an outer transition without an open action is read`() {
        val registry = SessionRegistry()
        val id = registry.openLiveSession(hello)
        registry.onLines(id, decode(fixtureBody("child.ksmtrace").take(5) + listOf(
            """{"t":"complete","m":"child#1","seq":5,"ts":1,"transition":"traffic/green@toChild","active":["traffic/child/c2"]}""",
            """{"t":"ignored","m":"child#1","seq":6,"ts":2,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}""",
        )))
        val session = registry.session(id)!!
        session.markers.shouldBeEmpty()
        session.machines.single().active shouldBe listOf("traffic/child/c2")
        registry.machineLog(id, "child#1")!!.entries.last().shouldBeIgnored()
    }

    private fun LogEntry.shouldBeIgnored() = (this as Action).kind shouldBe ActionKind.IGNORED

    @Test
    fun `broken traces are read without internal errors`() {
        val sources = listOf("traffic.ksmtrace", "child.ksmtrace", "demo-document.ksmtrace", "demo-upload.ksmtrace")
            .flatMap { fixtureBody(it) }
        val transitions = Regex("\"transition\":\"([^\"]*)\"").findAll(sources.joinToString("\n"))
            .map { it.groupValues[1] }.distinct().toList()
        repeat(500) { seed ->
            val random = Random(seed)
            val lines = mutate(sources, transitions, random)
            val registry = SessionRegistry(maxActionsPerMachine = { 50 }, maxEndedMachinesPerSession = { 2 })
            val id = registry.openLiveSession(hello)
            var rest = lines
            while (rest.isNotEmpty()) {
                val batch = random.nextInt(1, 20)
                registry.onLines(id, decode(rest.take(batch)))
                rest = rest.drop(batch)
                val session = registry.session(id)!!
                session.machines.forEach { registry.machineLog(id, it.id)!! }
                registry.traceOf(id)!!
            }
            val errors = registry.session(id)!!.markers.filter { "could not be processed" in it.text }
            withClue(seed) { errors.shouldBeEmpty() }
        }
    }

    private fun <T> withClue(seed: Int, block: () -> T): T = io.kotest.assertions.withClue("seed $seed", block)

    private fun mutate(lines: List<String>, transitions: List<String>, random: Random): List<String> = buildList {
        for (line in lines) {
            when (random.nextInt(100)) {
                in 0..9 -> Unit // lost
                in 10..14 -> { add(line); add(line) } // repeated
                in 15..19 -> add(random.nextInt(size + 1).coerceAtMost(size), line) // out of order
                in 20..24 -> add(line.replace(Regex("\"transition\":\"[^\"]*\""), "\"transition\":\"${transitions.random(random)}\""))
                in 25..27 -> add(line.replace(Regex("\"seq\":\\d+"), "\"seq\":${random.nextInt(200)}"))
                in 28..29 -> add(line.replace(Regex("\"m\":\"[^\"]*\""), "\"m\":\"other#${random.nextInt(3)}\""))
                in 30..30 -> add(line.take(random.nextInt(line.length))) // cut
                else -> add(line)
            }
        }
    }
}
