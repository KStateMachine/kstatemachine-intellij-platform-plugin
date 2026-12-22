package com.github.nsk90.kstatemachineintellijplatformplugin.live.ui

import com.github.nsk90.kstatemachineintellijplatformplugin.MyBundle
import com.github.nsk90.kstatemachineintellijplatformplugin.live.LiveInspectorConfigurable
import com.github.nsk90.kstatemachineintellijplatformplugin.live.LiveInspectorListener
import com.github.nsk90.kstatemachineintellijplatformplugin.live.LiveInspectorService
import com.github.nsk90.kstatemachineintellijplatformplugin.live.server.ServerStatus
import com.github.nsk90.kstatemachineintellijplatformplugin.live.session.*
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanelWithEmptyText
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.tree.TreeUtil
import org.jetbrains.annotations.TestOnly
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.JTree
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.text.DefaultCaret
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

/**
 * The Live tab: sessions (connected apps and opened trace files) with their machines on top, below it the selected
 * machine either as a graph or as its log with details of the selected log entry.
 */
class LivePanel(private val project: Project, parentDisposable: Disposable) {
    private val service = LiveInspectorService.getInstance()
    private val registry get() = service.registry

    private val statusLabel = JBLabel().apply { border = JBUI.Borders.empty(0, 6) }

    private val treeRoot = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(treeRoot)
    private val tree = Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        expandsSelectedPaths = false // restoring the selection must not open nodes the user collapsed
        cellRenderer = SessionCellRenderer()
        emptyText.text = MyBundle.message("live.empty")
        emptyText.appendSecondaryText(MyBundle.message("live.empty.hint"), SimpleTextAttributes.GRAY_ATTRIBUTES, null)
    }

    /** Structure of the tree last built, it is rebuilt only when it changes */
    private var treeShape: List<Any> = emptyList()

    private val logModel = LogTableModel()
    private val logTable = JBTable(logModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        // a row is one log entry: select whole rows and draw no focus border around a single cell
        rowSelectionAllowed = true
        columnSelectionAllowed = false
        setShowGrid(false)
        autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        emptyText.text = MyBundle.message("live.log.empty")
        val renderer = LogCellRenderer()
        setDefaultRenderer(Any::class.java) { table, value, selected, _, row, column ->
            renderer.getTableCellRendererComponent(table, value, selected, false, row, column)
        }
        columnModel.getColumn(0).preferredWidth = JBUI.scale(70)
        columnModel.getColumn(1).preferredWidth = JBUI.scale(70)
        columnModel.getColumn(2).preferredWidth = JBUI.scale(120)
        columnModel.getColumn(3).preferredWidth = JBUI.scale(400)
    }

    private val details = JBTextArea().apply {
        isEditable = false
        lineWrap = false
        border = JBUI.Borders.empty(4)
        // new text does not move the caret, so the pane stays scrolled where the user left it, see refreshDetails
        (caret as? DefaultCaret)?.updatePolicy = DefaultCaret.NEVER_UPDATE
    }

    /** What the details pane shows: a log entry (by its index in the whole log) or a machine, see refreshDetails */
    private var shownDetails: Any? = null

    /** Scroll to new log entries as they come; turned off by selecting an entry */
    private var follow = true
    private var selectedMachine: MachineKey? = null
    private var shownLog: MachineLog? = null
    private var updatingSelection = false

    /** What the middle area shows: the graph of the selected machine or its log */
    internal enum class View { GRAPH, LOG }

    private var view = View.LOG
    private val viewCards = CardLayout()

    /** Place for the graph of the selected machine, the renderer is not there yet */
    private val graph = JBPanelWithEmptyText().apply {
        emptyText.text = MyBundle.message("live.graph.empty")
    }

    /** The log with the details of the selected entry below it */
    private val logAndDetails = OnePixelSplitter(true, 0.7f).apply {
        firstComponent = ScrollPaneFactory.createScrollPane(logTable)
        secondComponent = ScrollPaneFactory.createScrollPane(details)
    }

    private val viewPanel = JPanel(viewCards).apply {
        add(graph, View.GRAPH.name)
        add(logAndDetails, View.LOG.name)
    }

    val component: JComponent

    init {
        viewCards.show(viewPanel, view.name)
        val viewSwitch = ActionManager.getInstance()
            .createActionToolbar("KStateMachineLiveView", createViewActions(), true)
        viewSwitch.targetComponent = viewPanel
        val middle = JPanel(BorderLayout()).apply {
            add(viewSwitch.component, BorderLayout.NORTH)
            add(viewPanel, BorderLayout.CENTER)
        }
        val content = OnePixelSplitter(true, 0.3f).apply {
            firstComponent = ScrollPaneFactory.createScrollPane(tree)
            secondComponent = middle
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("KStateMachineLive", createActions(), true)
        toolbar.targetComponent = tree
        val top = JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(statusLabel, BorderLayout.CENTER)
        }
        component = JPanel(BorderLayout()).apply {
            add(top, BorderLayout.NORTH)
            add(content, BorderLayout.CENTER)
        }

        installTreePopup()

        tree.addTreeSelectionListener {
            if (updatingSelection) return@addTreeSelectionListener
            selectedMachine = (selectedNode()?.userObject as? MachineItem)?.key
            follow = true
            refreshLog(force = true)
        }
        logTable.selectionModel.addListSelectionListener { event ->
            if (updatingSelection) return@addListSelectionListener
            // also while the mouse button is still pressed, so records coming meanwhile do not scroll away
            if (logTable.selectedRow >= 0) follow = false
            if (event.valueIsAdjusting) return@addListSelectionListener
            refreshLog(force = false) // records that came while the mouse button was pressed
            refreshDetails()
        }

        ApplicationManager.getApplication().messageBus.connect(parentDisposable)
            .subscribe(LiveInspectorListener.TOPIC, LiveInspectorListener {
                ApplicationManager.getApplication().invokeLater({ refresh() }, { project.isDisposed })
            })
        refresh() // the server is started by LiveInspectorStartup
    }

    internal fun refresh() {
        statusLabel.text = serverStatusText(service.status)
        refreshTree()
        refreshLog(force = false)
    }

    // ---- sessions tree ----

    private sealed interface NodeKey
    private data class SessionKey(val sessionId: Long) : NodeKey
    private data class MachineKey(val sessionId: Long, val machineId: String) : NodeKey
    private data class SessionItem(val session: LiveSessionView) {
        val key get() = SessionKey(session.id)
    }

    /** @param appDisconnected the app of the machine went away, its last known state is shown */
    private data class MachineItem(val machine: LiveMachineView, val appDisconnected: Boolean) {
        val key get() = MachineKey(machine.sessionId, machine.id)
    }

    private fun keyOf(node: DefaultMutableTreeNode): NodeKey? = when (val item = node.userObject) {
        is SessionItem -> item.key
        is MachineItem -> item.key
        else -> null
    }

    private fun refreshTree() {
        val sessions = registry.sessions()
        val shape = sessions.flatMap { session ->
            listOf(session.id) + session.machines.map { Triple(session.id, it.id, it.parentId) }
        }
        if (shape != treeShape) {
            treeShape = shape
            rebuildTree(sessions)
        } else {
            updateTreeItems(sessions)
        }
        if (tree.isSelectionEmpty) selectLatestMachine(sessions)
    }

    /**
     * Rebuilds the tree when sessions or machines come or go. Nodes the user collapsed stay collapsed, new nodes are
     * expanded, and the selected node stays selected (without expanding its collapsed parents).
     */
    private fun rebuildTree(sessions: List<LiveSessionView>) {
        val collapsed = HashSet<NodeKey>()
        TreeUtil.treeNodeTraverser(treeRoot).forEach { node ->
            node as DefaultMutableTreeNode
            val key = keyOf(node) ?: return@forEach
            if (!node.isLeaf && !tree.isExpanded(TreePath(node.path))) collapsed += key
        }
        val selected = selectedNode()?.let { keyOf(it) }
        updatingSelection = true
        try {
            treeRoot.removeAllChildren()
            for (session in sessions) {
                val sessionNode = DefaultMutableTreeNode(SessionItem(session))
                val disconnected = session.status == SessionStatus.Disconnected
                val nodes = HashMap<String, DefaultMutableTreeNode>()
                session.machines.forEach { nodes[it.id] = DefaultMutableTreeNode(MachineItem(it, disconnected)) }
                for (machine in session.machines) {
                    val parent = machine.parentId?.let { nodes[it] } ?: sessionNode
                    parent.add(nodes.getValue(machine.id))
                }
                treeRoot.add(sessionNode)
            }
            treeModel.reload()
            expand(treeRoot, collapsed)
            if (selected != null) {
                val node = TreeUtil.treeNodeTraverser(treeRoot)
                    .firstOrNull { keyOf(it as DefaultMutableTreeNode) == selected } as DefaultMutableTreeNode?
                if (node != null) tree.selectionPath = TreePath(node.path)
            }
        } finally {
            updatingSelection = false
        }
        // the selected machine went away: show that nothing is selected
        if (tree.isSelectionEmpty && selectedMachine != null) {
            selectedMachine = null
            refreshLog(force = true)
        }
    }

    /** Expands [node] and its descendants, except the collapsed ones and everything inside them */
    private fun expand(node: DefaultMutableTreeNode, collapsed: Set<NodeKey>) {
        if (node.isLeaf) return
        val key = keyOf(node)
        if (key != null && key in collapsed) return
        if (node !== treeRoot) tree.expandPath(TreePath(node.path))
        node.children().asSequence().forEach { expand(it as DefaultMutableTreeNode, collapsed) }
    }

    private fun updateTreeItems(sessions: List<LiveSessionView>) {
        val sessionsById = sessions.associateBy { it.id }
        TreeUtil.treeNodeTraverser(treeRoot).forEach { node ->
            node as DefaultMutableTreeNode
            when (val item = node.userObject) {
                is SessionItem -> sessionsById[item.session.id]?.let { node.userObject = SessionItem(it) }
                is MachineItem -> sessionsById[item.machine.sessionId]?.let { session ->
                    session.machines.firstOrNull { it.id == item.machine.id }?.let {
                        node.userObject = MachineItem(it, session.status == SessionStatus.Disconnected)
                    }
                }
            }
            if (node !== treeRoot) treeModel.nodeChanged(node)
        }
    }

    /**
     * Nothing is selected: selects the first machine of the newest session that is still connected (or opened from a
     * file), never one of a disconnected app.
     */
    private fun selectLatestMachine(sessions: List<LiveSessionView>) {
        val session = sessions.lastOrNull { it.status != SessionStatus.Disconnected && it.machines.isNotEmpty() } ?: return
        val machineId = session.machines.first().id
        val node = findNode { (it as? MachineItem)?.key == MachineKey(session.id, machineId) } ?: return
        selectNode(node) // the selection listener shows its log
    }

    private fun findNode(predicate: (Any?) -> Boolean): DefaultMutableTreeNode? =
        TreeUtil.treeNodeTraverser(treeRoot).firstOrNull { predicate((it as DefaultMutableTreeNode).userObject) }
                as DefaultMutableTreeNode?

    private fun selectNode(node: DefaultMutableTreeNode) {
        val path = TreePath(node.path)
        tree.selectionPath = path
        tree.scrollPathToVisible(path)
    }

    private fun selectedNode() = tree.lastSelectedPathComponent as? DefaultMutableTreeNode

    private fun selectedSessionId(): Long? = when (val item = selectedNode()?.userObject) {
        is SessionItem -> item.session.id
        is MachineItem -> item.machine.sessionId
        else -> null
    }

    private fun LiveMachineView.isEnded() = status == MachineStatus.Destroyed || status is MachineStatus.Detached

    private fun selectedMachineItem(): MachineItem? = selectedNode()?.userObject as? MachineItem

    private fun selectedMachineView(): LiveMachineView? = selectedMachineItem()?.machine

    // ---- log ----

    private fun refreshLog(force: Boolean) {
        val key = selectedMachine
        val machine = selectedMachineView()
        if (key == null || machine == null) {
            shownLog = null
            logModel.set(null, LiveLogText(null))
            refreshDetails()
            return
        }
        if (!force && shownLog?.version == machine.logVersion) return
        // the user is selecting an entry with the mouse: wait until the button is released
        if (!force && logTable.selectionModel.valueIsAdjusting) return
        val log = registry.machineLog(key.sessionId, key.machineId) ?: return
        val previous = shownLog
        // keep the selected entry selected, entries may be dropped from the front
        val selectedIndex = logTable.selectedRow.takeIf { it >= 0 && previous != null && !force }
            ?.let { previous!!.firstIndex + it }
        shownLog = log
        updatingSelection = true
        try {
            logModel.set(log, LiveLogText.forMachine(machine))
            if (selectedIndex != null) {
                val row = (selectedIndex - log.firstIndex).toInt()
                if (row in 0 until logModel.rowCount) logTable.setRowSelectionInterval(row, row)
            }
        } finally {
            updatingSelection = false
        }
        if (follow && logModel.rowCount > 0) {
            logTable.clearSelection()
            logTable.scrollRectToVisible(logTable.getCellRect(logModel.rowCount - 1, 0, true))
        }
        refreshDetails()
    }

    private fun refreshDetails() {
        val machine = selectedMachineView()
        val text = LiveLogText.forMachine(machine)
        val row = logTable.selectedRow
        val newText = when {
            machine == null -> ""
            row >= 0 -> text.details(logModel.entry(row))
            else -> "${machine.name ?: machine.id}: ${LiveLogText.machineStatus(machine, selectedMachineItem()?.appDisconnected == true)}\n" +
                    "Active: ${text.leaves(machine.active)}"
        }
        val shown = when {
            machine == null -> null
            row >= 0 -> selectedMachine to (shownLog?.firstIndex ?: 0) + row
            else -> selectedMachine
        }
        if (newText != details.text) details.text = newText
        // the same entry or machine with new records keeps its scroll position, another one is shown from the top
        if (shown != shownDetails) {
            shownDetails = shown
            details.caretPosition = 0
            details.scrollRectToVisible(Rectangle(0, 0, 1, 1))
        }
    }

    private class LogTableModel : AbstractTableModel() {
        private var entries: List<LogEntry> = emptyList()
        private var text = LiveLogText(null)

        fun set(log: MachineLog?, text: LiveLogText) {
            entries = log?.entries ?: emptyList()
            this.text = text
            fireTableDataChanged()
        }

        fun entry(row: Int) = entries[row]

        override fun getRowCount() = entries.size
        override fun getColumnCount() = COLUMNS.size
        override fun getColumnName(column: Int) = COLUMNS[column]
        override fun getValueAt(row: Int, column: Int): Any {
            val entry = entries[row]
            return when (column) {
                0 -> text.seq(entry)
                1 -> text.time(entry)
                2 -> text.event(entry)
                else -> text.description(entry)
            }
        }

        fun isQuiet(row: Int) = when (val entry = entries[row]) {
            is Marker -> true
            is Action -> entry.kind == ActionKind.IGNORED || entry.kind == ActionKind.PENDING
        }

        fun isProblem(row: Int) = when (val entry = entries[row]) {
            is Marker -> entry.kind != MarkerKind.RESTARTED
            is Action -> !entry.isComplete || entry.kind == ActionKind.FATAL_ERROR
        }

        companion object {
            private val COLUMNS = listOf("Seq", "Time, s", "Event", "What happened")
        }
    }

    private inner class LogCellRenderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(
            table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ) {
            val attributes = when {
                logModel.isProblem(row) -> SimpleTextAttributes.ERROR_ATTRIBUTES
                logModel.isQuiet(row) -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                else -> SimpleTextAttributes.REGULAR_ATTRIBUTES
            }
            append(value?.toString() ?: "", attributes)
        }
    }

    private class SessionCellRenderer : ColoredTreeCellRenderer() {
        private val GRAYED_BOLD = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor)

        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            when (val item = (value as? DefaultMutableTreeNode)?.userObject) {
                is SessionItem -> {
                    val status = item.session.status
                    val sessionIcon = if (status is SessionStatus.File) AllIcons.FileTypes.Text else AllIcons.Nodes.Plugin
                    // an app that went away looks disabled, like the machines in it
                    val gone = status == SessionStatus.Disconnected || status is SessionStatus.Incompatible
                    icon = if (gone) IconLoader.getDisabledIcon(sessionIcon) else sessionIcon
                    append(
                        LiveLogText.session(item.session),
                        if (gone) GRAYED_BOLD else SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES,
                    )
                    append("  " + LiveLogText.sessionStatus(item.session), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is MachineItem -> {
                    val running = item.machine.status == MachineStatus.Running && !item.appDisconnected
                    val machineIcon = if (item.machine.status == MachineStatus.Running) AllIcons.Actions.Execute else AllIcons.Actions.Suspend
                    icon = if (item.appDisconnected) IconLoader.getDisabledIcon(machineIcon) else machineIcon
                    append(item.machine.id, if (running) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append("  " + LiveLogText.machineStatus(item.machine, item.appDisconnected), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
        }
    }

    // ---- for tests ----

    /** Rows of the sessions tree as text, indented by depth */
    @TestOnly
    internal fun treeRows(): List<String> = (0 until tree.rowCount).map { row ->
        val path = tree.getPathForRow(row)
        val text = when (val item = (path.lastPathComponent as DefaultMutableTreeNode).userObject) {
            is SessionItem -> item.session.title
            is MachineItem -> item.machine.id
            else -> ""
        }
        "  ".repeat(path.pathCount - 2) + text
    }

    /** Rows of [treeRows] that the context menu can remove */
    @TestOnly
    internal fun removableRows(): List<String> = (0 until tree.rowCount).mapNotNull { row ->
        when (val item = (tree.getPathForRow(row).lastPathComponent as DefaultMutableTreeNode).userObject) {
            is SessionItem -> item.session.title.takeIf { isRemovable(item) }
            is MachineItem -> item.machine.id.takeIf { isRemovable(item) }
            else -> null
        }
    }

    internal val logTableForTests: JTable
        @TestOnly get() = logTable

    internal val detailsText: String
        @TestOnly get() = details.text

    internal val detailsArea: JBTextArea
        @TestOnly get() = details

    @TestOnly
    internal fun collapseSession(title: String) {
        findNode { (it as? SessionItem)?.session?.title == title }?.let { tree.collapsePath(TreePath(it.path)) }
    }

    @TestOnly
    internal fun selectedText(): String? = when (val item = selectedNode()?.userObject) {
        is SessionItem -> item.session.title
        is MachineItem -> "${item.machine.sessionId}/${item.machine.id}"
        else -> null
    }

    @TestOnly
    internal fun selectSession(title: String) {
        findNode { (it as? SessionItem)?.session?.title == title }?.let { tree.selectionPath = TreePath(it.path) }
    }

    @TestOnly
    internal fun selectMachine(machineId: String) {
        findNode { (it as? MachineItem)?.machine?.id == machineId }?.let { selectNode(it) }
    }

    // ---- context menu ----

    /** Right click on a disconnected app, a trace file or an ended machine offers removing just that entry */
    private fun installTreePopup() {
        val group = DefaultActionGroup(object : DumbAwareAction() {
            override fun actionPerformed(e: AnActionEvent) {
                when (val item = selectedNode()?.userObject) {
                    is SessionItem -> registry.remove(item.session.id)
                    is MachineItem -> registry.removeMachine(item.machine.sessionId, item.machine.id)
                }
            }
            override fun update(e: AnActionEvent) {
                val item = selectedNode()?.userObject
                e.presentation.text = MyBundle.message(
                    if (item is MachineItem) "live.popup.remove.machine" else "live.popup.remove.session"
                )
                e.presentation.icon = AllIcons.General.Remove
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        tree.addMouseListener(object : PopupHandler() {
            override fun invokePopup(comp: Component, x: Int, y: Int) {
                val path = tree.getPathForLocation(x, y) ?: return
                val item = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject
                if (!isRemovable(item)) return
                tree.selectionPath = path
                val menu = ActionManager.getInstance().createActionPopupMenu("KStateMachineLivePopup", group)
                menu.setTargetComponent(tree)
                menu.component.show(comp, x, y)
            }
        })
    }

    /** Entries that are over: a disconnected or incompatible app, a trace file, a destroyed machine or an ended trace */
    private fun isRemovable(item: Any?): Boolean = when (item) {
        is SessionItem -> item.session.status != SessionStatus.Connected
        is MachineItem -> item.machine.isEnded()
        else -> false
    }

    // ---- graph / log switch ----

    private fun createViewActions() = DefaultActionGroup().apply {
        add(viewAction(View.GRAPH, "live.view.graph", AllIcons.FileTypes.Diagram))
        add(viewAction(View.LOG, "live.view.log", AllIcons.Actions.ListFiles))
    }

    private fun viewAction(target: View, textKey: String, icon: javax.swing.Icon) =
        object : DumbAwareToggleAction(MyBundle.message(textKey), null, icon) {
            override fun isSelected(e: AnActionEvent) = view == target
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                if (state) showView(target)
            }
            override fun update(e: AnActionEvent) {
                super.update(e)
                e.presentation.putClientProperty(ActionUtil.SHOW_TEXT_IN_TOOLBAR, true)
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }

    internal fun showView(target: View) {
        view = target
        viewCards.show(viewPanel, target.name)
    }

    internal val shownView: View
        @TestOnly get() = view

    // ---- toolbar ----

    private fun createActions() = DefaultActionGroup().apply {
        add(object : DumbAwareAction(MyBundle.message("live.action.open"), null, AllIcons.Actions.MenuOpen) {
            override fun actionPerformed(e: AnActionEvent) = openTraceFiles()
        })
        add(object : DumbAwareAction(MyBundle.message("live.action.save"), null, AllIcons.Actions.MenuSaveall) {
            override fun actionPerformed(e: AnActionEvent) = saveSelectedSession()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedSessionId() != null
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : DumbAwareAction(MyBundle.message("live.action.remove"), null, AllIcons.General.Remove) {
            override fun actionPerformed(e: AnActionEvent) {
                when (val item = selectedNode()?.userObject) {
                    is SessionItem -> registry.remove(item.session.id)
                    is MachineItem -> registry.removeMachine(item.machine.sessionId, item.machine.id)
                }
            }
            override fun update(e: AnActionEvent) {
                val item = selectedNode()?.userObject
                e.presentation.isEnabled = item is SessionItem || (item is MachineItem && item.machine.isEnded())
                e.presentation.text = MyBundle.message(
                    if (item is MachineItem) "live.action.remove.machine" else "live.action.remove"
                )
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : DumbAwareAction(MyBundle.message("live.action.removeEnded"), null, AllIcons.Actions.ClearCash) {
            override fun actionPerformed(e: AnActionEvent) = registry.removeEndedMachines()
        })
        add(object : DumbAwareAction(MyBundle.message("live.action.clear"), null, AllIcons.Actions.GC) {
            override fun actionPerformed(e: AnActionEvent) = registry.removeInactive()
        })
        addSeparator()
        add(object : DumbAwareToggleAction(MyBundle.message("live.action.follow"), null, AllIcons.RunConfigurations.Scroll_down) {
            override fun isSelected(e: AnActionEvent) = follow
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                follow = state
                if (state) refreshLog(force = true)
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        })
        add(object : DumbAwareAction(MyBundle.message("live.action.settings"), null, AllIcons.General.Settings) {
            override fun actionPerformed(e: AnActionEvent) =
                ShowSettingsUtil.getInstance().showSettingsDialog(project, LiveInspectorConfigurable::class.java)
        })
    }

    private fun openTraceFiles() {
        val descriptor = FileChooserDescriptorFactory.createMultipleFilesNoJarsDescriptor()
            .withTitle(MyBundle.message("live.action.open"))
        FileChooser.chooseFiles(descriptor, project, null) { files ->
            files.forEach { file ->
                try {
                    file.inputStream.bufferedReader().use { TraceFiles.read(registry, it, file.path, file.name) }
                } catch (e: Exception) {
                    Messages.showErrorDialog(project, "${file.name}: ${e.message}", MyBundle.message("live.action.open"))
                }
            }
        }
    }

    private fun saveSelectedSession() {
        val sessionId = selectedSessionId() ?: return
        val descriptor = FileSaverDescriptor(MyBundle.message("live.action.save"), "", "ksmtrace")
        val target = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            .save("trace.ksmtrace") ?: return
        try {
            target.file.bufferedWriter().use { TraceFiles.write(registry, sessionId, it) }
        } catch (e: Exception) {
            Messages.showErrorDialog(project, e.message ?: e.toString(), MyBundle.message("live.action.save"))
        }
    }

    private fun serverStatusText(status: ServerStatus) = when (status) {
        ServerStatus.Stopped -> MyBundle.message("live.status.stopped")
        is ServerStatus.Running -> MyBundle.message("live.status.running", status.port.toString())
        is ServerStatus.PortInUse -> MyBundle.message("live.status.portInUse", status.port.toString())
        is ServerStatus.Failed -> MyBundle.message("live.status.failed", status.port.toString(), status.message)
    }
}
