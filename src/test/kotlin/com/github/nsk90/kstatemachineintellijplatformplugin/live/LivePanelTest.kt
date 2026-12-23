package com.github.nsk90.kstatemachineintellijplatformplugin.live

import com.github.nsk90.kstatemachineintellijplatformplugin.live.ui.LivePanel
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import ru.nsk.kstatemachine.trace.format.HelloRecord
import ru.nsk.kstatemachine.trace.format.TRACE_FORMAT_VERSION

/** The Live tab with sessions fed directly into the registry (the server is not started in tests) */
class LivePanelTest : BasePlatformTestCase() {
    private val registry get() = LiveInspectorService.getInstance().registry
    private var sessionId = 0L

    override fun setUp() {
        super.setUp()
        sessionId = registry.openLiveSession(HelloRecord(TRACE_FORMAT_VERSION, appName = "demo"))
    }

    override fun tearDown() {
        try {
            registry.sessions().forEach { registry.remove(it.id) }
        } finally {
            super.tearDown()
        }
    }

    private fun panel() = LivePanel(project, testRootDisposable)

    fun `test machines are listed under their session, a composed machine under its parent`() {
        registry.onLines(sessionId, decode(fixtureBody("demo-document.ksmtrace")))
        registry.onLines(sessionId, decode(fixtureBody("demo-upload.ksmtrace")))
        panel().treeRows() shouldBe listOf("demo", "  document#1", "    upload#1")
    }

    fun `test the first machine is selected and its log is shown, following the latest entry`() {
        val lines = decode(fixtureBody("demo-document.ksmtrace"))
        registry.onLines(sessionId, lines.take(20))
        val panel = panel()
        val table = panel.logTableForTests
        val rows = table.rowCount
        rows shouldBe registry.machineLog(sessionId, "document#1")!!.entries.size
        table.getValueAt(0, 3) shouldBe "started → idle"
        table.selectedRow shouldBe -1 // following
        panel.detailsText shouldStartWith "document: running"

        // an entry selected by the user stays selected when more records come
        table.setRowSelectionInterval(2, 2)
        panel.detailsText shouldContain "Records:"
        registry.onLines(sessionId, lines.drop(20))
        panel.refresh()
        table.rowCount shouldBe registry.machineLog(sessionId, "document#1")!!.entries.size
        table.selectedRow shouldBe 2
        table.getValueAt(2, 3) shouldBe "idle → editing  (open, via route)"
    }

    fun `test records coming while the mouse selects an entry do not take the selection away`() {
        val lines = decode(fixtureBody("demo-document.ksmtrace"))
        registry.onLines(sessionId, lines.take(20))
        val panel = panel()
        val table = panel.logTableForTests
        // a mouse press selects the row while the selection is adjusting, until the button is released
        table.selectionModel.valueIsAdjusting = true
        table.setRowSelectionInterval(2, 2)
        registry.onLines(sessionId, lines.drop(20).take(10))
        panel.refresh()
        table.selectedRow shouldBe 2

        table.selectionModel.valueIsAdjusting = false // released: the log catches up, the entry stays selected
        table.rowCount shouldBe registry.machineLog(sessionId, "document#1")!!.entries.size
        table.selectedRow shouldBe 2
        registry.onLines(sessionId, lines.drop(30))
        panel.refresh()
        table.selectedRow shouldBe 2
        panel.detailsText shouldContain "Records:"
    }

    fun `test the details stay where the user scrolled them when records come, another entry starts from the top`() {
        val lines = decode(fixtureBody("demo-document.ksmtrace"))
        registry.onLines(sessionId, lines.take(20))
        val panel = panel()
        val table = panel.logTableForTests
        table.setRowSelectionInterval(2, 2)
        panel.detailsArea.caretPosition = 10 // the user moved down in the details
        registry.onLines(sessionId, lines.drop(20))
        panel.refresh()
        panel.detailsArea.caretPosition shouldBe 10

        table.setRowSelectionInterval(3, 3)
        panel.detailsArea.caretPosition shouldBe 0
    }

    private fun ignored(machineId: String, seq: Int) = decode(listOf(
        """{"t":"ignored","m":"$machineId","seq":$seq,"ts":1,"event":{"type":"E"},"reason":"NO_MATCHING_TRANSITION"}"""
    ))

    fun `test a restarted app is selected, the disconnected one keeps its collapsed state and is not selected`() {
        registry.onLines(sessionId, ignored("light#1", 0))
        val panel = panel()
        panel.selectedText() shouldBe "$sessionId/light#1"

        // the app restarts: the old session is disconnected, a new one comes
        registry.disconnected(sessionId)
        val restarted = registry.openLiveSession(HelloRecord(TRACE_FORMAT_VERSION, appName = "demo 2"))
        registry.onLines(restarted, ignored("light#1", 0))
        panel.collapseSession("demo")
        panel.refresh()
        panel.treeRows() shouldBe listOf("demo", "demo 2", "  light#1")
        // collapsing moves the selection to the collapsed node (Swing), it stays there, no jump to another machine
        panel.selectedText() shouldBe "demo"

        // more machines come: the tree is rebuilt, but the collapsed session stays collapsed
        registry.onLines(restarted, ignored("download#2", 0))
        panel.refresh()
        panel.treeRows() shouldBe listOf("demo", "demo 2", "  light#1", "  download#2")

        // the user removes the old app: the new one is selected, never a machine of a disconnected app
        registry.remove(sessionId)
        panel.refresh()
        panel.selectedText() shouldBe "$restarted/light#1"
    }

    fun `test a selected session stays selected when machines come`() {
        registry.onLines(sessionId, ignored("light#1", 0))
        val panel = panel()
        panel.selectSession("demo")
        registry.onLines(sessionId, ignored("download#2", 0))
        panel.refresh()
        panel.selectedText() shouldBe "demo"
        panel.treeRows() shouldBe listOf("demo", "  light#1", "  download#2")
    }

    fun `test selecting another machine shows its log`() {
        registry.onLines(sessionId, decode(fixtureBody("demo-document.ksmtrace")))
        registry.onLines(sessionId, decode(fixtureBody("demo-upload.ksmtrace")))
        val panel = panel()
        panel.selectMachine("upload#1")
        panel.logTableForTests.getValueAt(0, 3) shouldBe "started → connecting"
        panel.detailsText shouldStartWith "upload: stopped"
    }

    fun `test only ended entries can be removed from the context menu`() {
        registry.onLines(sessionId, ignored("light#1", 0))
        registry.onLines(sessionId, decode(listOf("""{"t":"destroyed","m":"download#2","seq":0,"ts":1}""")))
        val panel = panel()
        panel.removableRows() shouldBe listOf("download#2")

        registry.disconnected(sessionId)
        panel.refresh()
        panel.removableRows() shouldBe listOf("demo", "download#2")
    }

    fun `test the log selects whole rows`() {
        val table = panel().logTableForTests
        table.rowSelectionAllowed shouldBe true
        table.columnSelectionAllowed shouldBe false
    }

    fun `test the middle area switches between the log and the graph`() {
        val panel = panel()
        panel.shownView shouldBe LivePanel.View.LOG
        panel.showView(LivePanel.View.GRAPH)
        panel.shownView shouldBe LivePanel.View.GRAPH
    }
}
