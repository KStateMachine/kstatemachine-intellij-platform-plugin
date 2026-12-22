package com.github.nsk90.kstatemachineintellijplatformplugin.live

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.Test
import ru.nsk.kstatemachine.trace.format.*

/**
 * Lines written by released format versions must stay readable. They also prove that the trace format works with the
 * kotlinx-serialization version bundled by the IDE (the plugin does not bundle its own).
 */
class GoldenLinesTest {
    @Test
    fun `golden 1_0 lines decode with the IDE's serialization`() {
        val records = decodeRecords(resourceLines("golden-1.0.ksmlines"))
        records.size shouldBe 17
        records[0] shouldBe HeaderRecord(FormatVersion(1, 0), appName = "app")
        records[1].shouldBeInstanceOf<StartedRecord>().root.children.map { it.id } shouldBe listOf("m/a", "m/b")
        records[16].shouldBeInstanceOf<SnapshotRecord>().stopped shouldBe true
    }

    @Test
    fun `encoding round trips with the IDE's serialization`() {
        val lines = resourceLines("traffic.ksmtrace")
        decodeRecords(lines).map(TraceJsonLines::encode) shouldBe lines
    }

    @Test
    fun `unknown and malformed lines are tolerated`() {
        TraceJsonLines.decode("""{"t":"future","m":"x"}""").shouldBeInstanceOf<DecodedLine.Unknown>().type shouldBe "future"
        TraceJsonLines.decode("not json").shouldBeInstanceOf<DecodedLine.Malformed>()
    }
}
