package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.LiveMachineView
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.LiveSessionView
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.SessionRegistry
import ru.nsk.kstatemachine.trace.format.DecodedLine
import ru.nsk.kstatemachine.trace.format.TraceJsonLines
import ru.nsk.kstatemachine.trace.format.TraceRecord

/** Lines of a test resource in `live/` */
fun resourceLines(name: String): List<String> =
    checkNotNull(SessionRegistry::class.java.getResource("/live/$name")) { "no resource $name" }
        .readText().lines().filter { it.isNotBlank() }

fun decode(lines: List<String>): List<DecodedLine> = lines.map(TraceJsonLines::decode)

fun decodeRecords(lines: List<String>): List<TraceRecord> = decode(lines).map { (it as DecodedLine.Record).record }

/** Lines of a trace fixture without its header */
fun fixtureBody(name: String): List<String> = resourceLines(name).drop(1)

fun LiveSessionView.machine(id: String): LiveMachineView = machines.single { it.id == id }

fun awaitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val end = System.currentTimeMillis() + timeoutMs
    while (!condition()) {
        check(System.currentTimeMillis() < end) { "condition not met in $timeoutMs ms" }
        Thread.sleep(10)
    }
}
