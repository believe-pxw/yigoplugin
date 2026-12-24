package com.github.believepxw.yigo.tool

import com.github.believepxw.yigo.icons.YigoIcons
import com.github.believepxw.yigo.ref.VariableReference
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.psi.*
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlAttribute
import com.intellij.psi.xml.XmlFile
import com.intellij.psi.xml.XmlTag
import com.github.believepxw.yigo.util.YigoUtils
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import example.index.FormIndex
import java.awt.*
import java.awt.geom.Path2D
import java.awt.datatransfer.StringSelection
import java.awt.dnd.DnDConstants
import java.awt.dnd.DragGestureEvent
import java.awt.dnd.DragGestureListener
import java.awt.dnd.DragSource
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseListener
import java.util.*
import javax.swing.*
import javax.swing.border.Border

class YigoLayoutPanel(val project: Project, private val toolWindow: ToolWindow) : JPanel(BorderLayout()) {

    val rootPanel: JPanel = object : JPanel(), Scrollable {
        // Implement Scrollable with smart width tracking: 
        // Expand to viewport if minimum content fits (true), but allow scroll if even minimum is wider (false).
        override fun getScrollableTracksViewportWidth(): Boolean {
            val viewport = parent as? JViewport ?: return true
            return minimumSize.width <= viewport.width
        }
        
        // Let height grow as needed
        override fun getScrollableTracksViewportHeight(): Boolean = false
        
        // Standard Scrollable implementation
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle?, orientation: Int, direction: Int): Int = 20
        override fun getScrollableBlockIncrement(visibleRect: Rectangle?, orientation: Int, direction: Int): Int = 60
    }
    private val scrollPane = JBScrollPane(rootPanel)
    
    // State
    internal val tagToComponent = WeakHashMap<XmlTag, JComponent>()
    private var lastSelectedComponent: JComponent? = null // From Editor Caret
    internal var lastSearchHighlight: JComponent? = null // From Search
    
    // Handlers
    private val searchHandler = YigoSearchHandler(this)
    private val deleteHandler = YigoDeleteHandler(this)
    
    // Constant for client property key
    companion object {
        private const val KEY_ORIGINAL_BORDER = "YigoOriginalBorder"
        private const val KEY_XML_TAG = "YigoXmlTag"
        private const val KEY_NAV_LISTENER = "YigoNavigationListener"
    }
    
    // Embed Loading Queue
    private val embedLoadQueue = ArrayDeque<() -> Unit>()
    private var activeEmbedLoads = 0
    private val MAX_CONCURRENT_EMBED_LOADS = 5
    
    // Flag to prevent recursive navigation updates
    private var isProgrammaticSwitch = false
    private var isNavigatingToXml = false
    internal var isDeletingControls = false
    var isBatchUpdating = false

    // Top Bar Panel for OperationCollection
    private val topBarPanel = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
        isOpaque = true
        background = JBColor(Color(248, 249, 250), Color(43, 45, 48))
    }
    private val tableHideOverrides = mutableMapOf<String, Boolean>()

    init {
        rootPanel.layout = BoxLayout(rootPanel, BoxLayout.Y_AXIS)
        rootPanel.border = JBUI.Borders.empty(10)
        
        add(topBarPanel, BorderLayout.NORTH)
        add(scrollPane, BorderLayout.CENTER)
        
        // Register Search Shortcut (Ctrl+F / Cmd+F)
        val searchAction = object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                val currentEditor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
                val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(currentEditor.document) as? XmlFile ?: return
                val rootTag = psiFile.rootTag ?: return
                val bodyTag = rootTag.findFirstSubTag("Body") ?: rootTag
                searchHandler.ScopeSearchDialog(bodyTag).showDialog()
            }
        }
        val keyStroke = KeyStroke.getKeyStroke(KeyEvent.VK_F, Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx)
        this.registerKeyboardAction(searchAction, keyStroke, WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        rootPanel.registerKeyboardAction(searchAction, keyStroke, WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)

        updateUIFromXml()

        // 1. Real-time Focus Sync (CaretListener)
        EditorFactory.getInstance().eventMulticaster.addCaretListener(object : CaretListener {
            override fun caretPositionChanged(event: CaretEvent) {
                if (event.editor.project == project) {
                     // Wrap in ReadAction as highlightComponentAtCaret accesses PSI
                     ApplicationManager.getApplication().runReadAction {
                         highlightComponentAtCaret(event.editor)
                     }
                }
            }
        }, toolWindow.contentManager)

        // 2. File Selection Listener (Refresh UI)
        project.messageBus.connect(toolWindow.contentManager).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (event.newFile == null || event.oldFile == event.newFile) return 
                    updateUIFromXml(preserveScroll = false) 
                }
            }
        )

        // 3. PSI Change Listener (Refresh UI)
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childrenChanged(event: PsiTreeChangeEvent) { processEvent(event) }
            override fun childAdded(event: PsiTreeChangeEvent) { processEvent(event) }
            override fun childRemoved(event: PsiTreeChangeEvent) { processEvent(event) }
            override fun childMoved(event: PsiTreeChangeEvent) { processEvent(event) }
            
            fun processEvent(event: PsiTreeChangeEvent) {
                 if (isDeletingControls || isBatchUpdating) return
                 val element = event.parent ?: event.child ?: return
                 val tag = PsiTreeUtil.getParentOfType(element, XmlTag::class.java, false)
                 
                 if (tag != null) {
                     val mappableContainer = findMappableContainer(tag)
                     if (mappableContainer != null) {
                         val pointer = com.intellij.psi.SmartPointerManager.getInstance(project).createSmartPsiElementPointer(mappableContainer)
                         SwingUtilities.invokeLater {
                             if (project.isDisposed) return@invokeLater
                             ApplicationManager.getApplication().runReadAction {
                                 val liveContainer = pointer.element
                                 if (liveContainer != null && liveContainer.isValid) {
                                     // If the PSI node was completely replaced by parser, rebuild UI to prevent stale references in Parent components/listeners
                                     if (liveContainer !== mappableContainer && !tagToComponent.containsKey(liveContainer)) {
                                         updateUIFromXml(preserveScroll = true)
                                     } else {
                                         refreshComponent(liveContainer)
                                         highlightComponentAtCaret(FileEditorManager.getInstance(project).selectedTextEditor ?: return@runReadAction)
                                     }
                                 } else {
                                     updateUIFromXml(preserveScroll = true)
                                 }
                             }
                         }
                         return
                     }
                 }
                 
                 SwingUtilities.invokeLater {
                    if (project.isDisposed) return@invokeLater
                    ApplicationManager.getApplication().runReadAction {
                        updateUIFromXml(preserveScroll = true)
                    }
                 }
            }
        }, toolWindow.contentManager)
    }

    private fun findMappableContainer(startTag: XmlTag): XmlTag? {
        var current: XmlTag? = startTag
        while (current != null) {
            if (tagToComponent.containsKey(current) && isContainerTag(current.name)) return current
            if (current.name == "Form" || current.name == "Body") return null 
            current = current.parentTag
        }
        return null
    }

    private fun isContainerTag(name: String): Boolean {
        return name == "GridLayoutPanel" || name == "FlexGridLayoutPanel" || 
               name == "Grid" || name == "TabPanel" || 
               name == "FlexFlowLayoutPanel" || name == "SubDetail" || 
               name == "LinearLayoutPanel" || name == "FlowLayoutPanel" ||
               name == "SplitPanel"
    }

    fun refreshComponent(tag: XmlTag) {
        val comp = tagToComponent[tag] ?: return
        when (tag.name) {
            "Grid" -> {
                if (comp is JPanel) {
                    comp.removeAll()
                    populateWrappedGridTable(tag, comp)
                    comp.revalidate()
                    comp.repaint()
                    attachNavigationListener(comp, tag)
                }
            }
            "GridLayoutPanel" -> {
                if (comp is TransparentHighlightPanel) {
                    comp.removeAll()
                    populateCoordinateGridPanel(tag, comp, emptySet()) // Note: visitedForms simplified here
                    comp.revalidate()
                    comp.repaint()
                    attachNavigationListener(comp, tag)
                }
            }
            "FlexGridLayoutPanel" -> {
                if (comp is JPanel) {
                    comp.removeAll()
                    populateFlexGridPanel(tag, comp, emptySet())
                    comp.revalidate()
                    comp.repaint()
                    attachNavigationListener(comp, tag)
                }
            }
            "TabPanel" -> {
                if (comp is JBTabbedPane) {
                    isProgrammaticSwitch = true
                    try {
                        val selectedIndex = comp.selectedIndex
                        comp.removeAll()
                        populateTabPanel(tag, comp, emptySet())
                        if (selectedIndex >= 0 && selectedIndex < comp.tabCount) {
                            comp.selectedIndex = selectedIndex
                        }
                    } finally {
                        isProgrammaticSwitch = false
                    }
                    comp.revalidate()
                    comp.repaint()
                }
            }
            "FlexFlowLayoutPanel", "SubDetail", "LinearLayoutPanel", "FlowLayoutPanel" -> {
                if (comp is JPanel) {
                    comp.removeAll()
                    populateFlexFlowPanel(tag, comp, emptySet())
                    comp.revalidate()
                    comp.repaint()
                    attachNavigationListener(comp, tag)
                }
            }
            "SplitPanel" -> {
                if (comp is JPanel) {
                    comp.removeAll()
                    populateSplitPanel(tag, comp, emptySet())
                    comp.revalidate()
                    comp.repaint()
                    attachNavigationListener(comp, tag)
                }
            }
        }
    }


    
    // --- Helper Methods to Register Component and Store Border ---
    private fun registerComponent(tag: XmlTag, component: JComponent) {
        tagToComponent[tag] = component
        saveOriginalBorder(component)
        attachNavigationListener(component, tag)
    }

    private fun saveOriginalBorder(component: JComponent) {
        val border = component.border
        if (border != null) {
            component.putClientProperty(KEY_ORIGINAL_BORDER, border)
        }
    }
    
    internal fun restoreBorder(component: JComponent) {
        if (component.getClientProperty("SKIP_COMPOUND_BORDER") == true) {
            component.putClientProperty("HIGHLIGHT_COLOR", null)
            component.repaint()
            return
        }
        val original = component.getClientProperty(KEY_ORIGINAL_BORDER) as? Border
        component.border = original ?: BorderFactory.createEmptyBorder()
    }
    
    internal fun setHighlightBorder(component: JComponent, color: Color, thickness: Int) {
        if (component.getClientProperty("SKIP_COMPOUND_BORDER") == true) {
            component.putClientProperty("HIGHLIGHT_COLOR", color)
            component.repaint()
            return
        }
        val original = component.getClientProperty(KEY_ORIGINAL_BORDER) as? Border
        val highlight = BorderFactory.createLineBorder(color, thickness)
        
        // Wrap original border instead of replacing it
        if (original != null) {
            component.border = BorderFactory.createCompoundBorder(highlight, original)
        } else {
            component.border = highlight
        }
    }
    // -------------------------------------------------------------
    
    internal fun requestEmbedLoad(task: () -> Unit) {
        embedLoadQueue.add(task)
        processEmbedQueue()
    }
    
    private fun processEmbedQueue() {
        if (activeEmbedLoads >= MAX_CONCURRENT_EMBED_LOADS || embedLoadQueue.isEmpty()) return
        
        val task = embedLoadQueue.poll() ?: return
        activeEmbedLoads++
        
        try {
            task()
        } catch (e: Exception) {
            activeEmbedLoads--
            processEmbedQueue()
        }
    }
    
    private fun onEmbedLoadFinished() {
        activeEmbedLoads--
        processEmbedQueue()
    }


    fun findParentGridTag(startTag: XmlTag): XmlTag? {
        var current: XmlTag? = startTag
        while (current != null) {
            if (current.name == "Grid") return current
            if (current.name == "Form" || current.name == "Body") return null 
            current = current.parentTag
        }
        return null
    }

    internal fun isColumnHidden(colTag: XmlTag, gridTag: XmlTag): Boolean {
        val colVis = colTag.getAttributeValue("Visible")
        if (colVis?.equals("false", ignoreCase = true) == true || colVis?.equals("Macro_DebugMode()", ignoreCase = true) == true) return true
        return false
    }

    internal fun shouldHideInvisibleColumns(gridTag: XmlTag): Boolean {
        val key = gridTag.getAttributeValue("Key") ?: gridTag.textOffset.toString()
        return tableHideOverrides[key] ?: false
    }

    internal fun setTableHideInvisible(gridTag: XmlTag, hide: Boolean) {
        val key = gridTag.getAttributeValue("Key") ?: gridTag.textOffset.toString()
        tableHideOverrides[key] = hide
        refreshComponent(gridTag)
    }

    private fun updateTopBar(opCollectionTag: XmlTag?, rootTag: XmlTag) {
        topBarPanel.removeAll()

        if (opCollectionTag != null) {
            renderOperationCollection(opCollectionTag, topBarPanel)
            topBarPanel.isVisible = true
        } else {
            topBarPanel.isVisible = false
        }
    }

    private class ToolbarOverflowLayout(
        private val gap: Int,
        private val moreBtn: JComponent,
        private val onOverflowChanged: (List<JComponent>) -> Unit
    ) : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component?) {}
        override fun removeLayoutComponent(comp: Component?) {}

        override fun preferredLayoutSize(parent: Container): Dimension {
            var totalW = 0
            var maxH = 0
            var count = 0
            for (comp in parent.components) {
                if (comp === moreBtn) continue
                val pref = comp.preferredSize
                totalW += pref.width
                maxH = maxOf(maxH, pref.height)
                count++
            }
            if (count > 0) totalW += (count - 1) * gap
            val insets = parent.insets
            return Dimension(totalW + insets.left + insets.right, maxH + insets.top + insets.bottom)
        }

        override fun minimumLayoutSize(parent: Container): Dimension {
            val morePref = moreBtn.preferredSize
            val insets = parent.insets
            return Dimension(morePref.width + insets.left + insets.right, morePref.height + insets.top + insets.bottom)
        }

        override fun layoutContainer(parent: Container) {
            val insets = parent.insets
            val availW = parent.width - insets.left - insets.right
            val availH = parent.height - insets.top - insets.bottom
            if (availW <= 0) return

            val children = parent.components.filterIsInstance<JComponent>().filter { it !== moreBtn }
            val moreW = moreBtn.preferredSize.width

            var totalNeeded = 0
            for (i in children.indices) {
                totalNeeded += children[i].preferredSize.width
                if (i > 0) totalNeeded += gap
            }

            val overflowList = mutableListOf<JComponent>()

            if (totalNeeded <= availW) {
                var curX = insets.left
                for (comp in children) {
                    val pref = comp.preferredSize
                    val y = insets.top + (availH - pref.height).coerceAtLeast(0) / 2
                    comp.setBounds(curX, y, pref.width, pref.height)
                    comp.isVisible = true
                    curX += pref.width + gap
                }
                moreBtn.isVisible = false
            } else {
                val budget = availW - moreW - gap
                var curX = insets.left
                var showingCount = 0
                var canFitMore = budget > 0

                for (i in children.indices) {
                    val comp = children[i]
                    val pref = comp.preferredSize
                    val neededWithThis = if (showingCount == 0) pref.width else pref.width + gap
                    if (canFitMore && (curX + neededWithThis <= insets.left + budget)) {
                        val y = insets.top + (availH - pref.height).coerceAtLeast(0) / 2
                        comp.setBounds(curX, y, pref.width, pref.height)
                        comp.isVisible = true
                        curX += pref.width + gap
                        showingCount++
                    } else {
                        canFitMore = false
                        comp.isVisible = false
                        overflowList.add(comp)
                    }
                }

                val moreH = moreBtn.preferredSize.height
                val moreY = insets.top + (availH - moreH).coerceAtLeast(0) / 2
                moreBtn.setBounds(curX, moreY, moreW, moreH)
                moreBtn.isVisible = true
            }

            onOverflowChanged(overflowList)
        }
    }

    private fun renderOperationCollection(opTag: XmlTag, container: JComponent) {
        val opToolbar = JPanel().apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 8)
        }

        var currentOverflowList = listOf<JComponent>()
        val moreBtn = createMoreButton { triggerComp ->
            if (currentOverflowList.isNotEmpty()) {
                val popup = JPopupMenu()
                for (comp in currentOverflowList) {
                    val tag = comp.getClientProperty("YIGO_TAG") as? XmlTag ?: continue
                    val isGroup = comp.getClientProperty("YIGO_IS_GROUP") as? Boolean ?: false
                    val caption = comp.getClientProperty("YIGO_CAPTION") as? String ?: "Op"

                    if (isGroup) {
                        val groupMenu = JMenu(caption)
                        val subOps = tag.findSubTags("Operation")
                        for (subOp in subOps) {
                            val subCap = subOp.getAttributeValue("Caption") ?: subOp.getAttributeValue("Key") ?: "Op"
                            val item = JMenuItem(subCap).apply {
                                addActionListener {
                                    val targetComp = tagToComponent[subOp] ?: comp
                                    selectComponent(targetComp)
                                    navigateToTag(subOp)
                                }
                            }
                            groupMenu.add(item)
                        }
                        popup.add(groupMenu)
                    } else {
                        val item = JMenuItem(caption).apply {
                            addActionListener {
                                selectComponent(comp)
                                navigateToTag(tag)
                            }
                        }
                        popup.add(item)
                    }
                }
                popup.show(triggerComp, 0, triggerComp.height)
            }
        }

        opToolbar.layout = ToolbarOverflowLayout(
            gap = JBUI.scale(6),
            moreBtn = moreBtn,
            onOverflowChanged = { overflow ->
                currentOverflowList = overflow
            }
        )

        val subTags = opTag.subTags
        for (sub in subTags) {
            when (sub.name) {
                "Operation" -> {
                    val btn = createOperationButton(sub)
                    registerComponent(sub, btn)
                    opToolbar.add(btn)
                }
                "OperationCollection" -> {
                    val groupBtn = createOperationGroupButton(sub)
                    registerComponent(sub, groupBtn)
                    opToolbar.add(groupBtn)
                }
            }
        }
        opToolbar.add(moreBtn)

        container.add(opToolbar, BorderLayout.CENTER)
    }

    private fun createMoreButton(onClick: (JComponent) -> Unit): JComponent {
        val btn = object : JPanel(BorderLayout()) {
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(8)
                g2.color = background
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.color = JBColor(Color(218, 222, 229), Color(75, 78, 82))
                g2.stroke = BasicStroke(1f)
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.dispose()
                super.paintComponent(g)
            }
        }.apply {
            isOpaque = false
            background = JBColor(Color(248, 250, 254), Color(50, 54, 60))
            border = JBUI.Borders.empty(3, 10)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            putClientProperty("SKIP_COMPOUND_BORDER", true)

            val label = JLabel("更多 ▾").apply {
                font = JBUI.Fonts.label()
                foreground = JBColor(Color(33, 115, 220), Color(95, 160, 240))
                horizontalAlignment = SwingConstants.CENTER
            }
            add(label, BorderLayout.CENTER)
            preferredSize = Dimension(label.preferredSize.width + JBUI.scale(22), JBUI.scale(28))

            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    background = JBColor(Color(235, 242, 252), Color(58, 66, 76))
                    repaint()
                }
                override fun mouseExited(e: MouseEvent) {
                    background = JBColor(Color(248, 250, 254), Color(50, 54, 60))
                    repaint()
                }
                override fun mouseClicked(e: MouseEvent) {
                    onClick(this@apply)
                }
            })
        }
        return btn
    }

    private fun createOperationButton(tag: XmlTag): JComponent {
        val caption = tag.getAttributeValue("Caption") ?: tag.getAttributeValue("Key") ?: "Op"
        val btn = object : JPanel(BorderLayout()) {
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(8)
                val highlightColor = getClientProperty("HIGHLIGHT_COLOR") as? Color
                val isHighlighted = highlightColor != null || lastSelectedComponent === this

                g2.color = if (isHighlighted) {
                    JBColor(Color(238, 245, 255), Color(42, 58, 80))
                } else {
                    background
                }
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)

                if (isHighlighted) {
                    g2.color = highlightColor ?: JBColor(Color(59, 130, 246), Color(68, 138, 255))
                    g2.stroke = BasicStroke(2f)
                    g2.drawRoundRect(1, 1, width - 3, height - 3, arc, arc)
                } else {
                    g2.color = JBColor(Color(218, 222, 229), Color(75, 78, 82))
                    g2.stroke = BasicStroke(1f)
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                g2.dispose()
                super.paintComponent(g)
            }
        }
        btn.isOpaque = false
        btn.background = JBColor(Color(255, 255, 255), Color(60, 63, 65))
        btn.border = JBUI.Borders.empty(3, 12)
        btn.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        btn.putClientProperty("SKIP_COMPOUND_BORDER", true)
        btn.putClientProperty("YIGO_TAG", tag)
        btn.putClientProperty("YIGO_CAPTION", caption)
        btn.putClientProperty("YIGO_IS_GROUP", false)

        val label = JLabel(caption).apply {
            font = JBUI.Fonts.label()
            foreground = JBColor.foreground()
            horizontalAlignment = SwingConstants.CENTER
        }
        btn.add(label, BorderLayout.CENTER)
        btn.preferredSize = Dimension(label.preferredSize.width + JBUI.scale(26), JBUI.scale(28))

        btn.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                btn.background = JBColor(Color(240, 243, 248), Color(70, 74, 80))
                btn.repaint()
            }
            override fun mouseExited(e: MouseEvent) {
                btn.background = JBColor(Color(255, 255, 255), Color(60, 63, 65))
                btn.repaint()
            }
        })

        return btn
    }

    private fun createOperationGroupButton(tag: XmlTag): JComponent {
        val caption = tag.getAttributeValue("Caption") ?: tag.getAttributeValue("Key") ?: "组"
        val btn = object : JPanel(BorderLayout()) {
            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(8)
                val highlightColor = getClientProperty("HIGHLIGHT_COLOR") as? Color
                val isHighlighted = highlightColor != null || lastSelectedComponent === this

                g2.color = if (isHighlighted) {
                    JBColor(Color(235, 243, 255), Color(38, 55, 78))
                } else {
                    background
                }
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)

                if (isHighlighted) {
                    g2.color = highlightColor ?: JBColor(Color(59, 130, 246), Color(68, 138, 255))
                    g2.stroke = BasicStroke(2f)
                    g2.drawRoundRect(1, 1, width - 3, height - 3, arc, arc)
                } else {
                    g2.color = JBColor(Color(205, 220, 240), Color(65, 78, 92))
                    g2.stroke = BasicStroke(1f)
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                g2.dispose()
                super.paintComponent(g)
            }
        }
        btn.isOpaque = false
        btn.background = JBColor(Color(248, 250, 254), Color(50, 54, 60))
        btn.border = JBUI.Borders.empty(3, 12)
        btn.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        btn.putClientProperty("SKIP_COMPOUND_BORDER", true)
        btn.putClientProperty("YIGO_TAG", tag)
        btn.putClientProperty("YIGO_CAPTION", caption)
        btn.putClientProperty("YIGO_IS_GROUP", true)

        val label = JLabel("$caption ▾").apply {
            font = JBUI.Fonts.label()
            foreground = JBColor(Color(33, 115, 220), Color(95, 160, 240))
            horizontalAlignment = SwingConstants.CENTER
        }
        btn.add(label, BorderLayout.CENTER)
        btn.preferredSize = Dimension(label.preferredSize.width + JBUI.scale(26), JBUI.scale(28))

        btn.addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                btn.background = JBColor(Color(235, 242, 252), Color(58, 66, 76))
                btn.repaint()
            }
            override fun mouseExited(e: MouseEvent) {
                btn.background = JBColor(Color(248, 250, 254), Color(50, 54, 60))
                btn.repaint()
            }
            override fun mouseClicked(e: MouseEvent) {
                val subOps = tag.findSubTags("Operation")
                if (subOps.isNotEmpty()) {
                    val popup = JPopupMenu()
                    for (subOp in subOps) {
                        val subCap = subOp.getAttributeValue("Caption") ?: subOp.getAttributeValue("Key") ?: "Op"
                        val item = JMenuItem(subCap)
                        item.addActionListener {
                            val targetComp = tagToComponent[subOp] ?: btn
                            selectComponent(targetComp)
                            navigateToTag(subOp)
                        }
                        popup.add(item)
                    }
                    popup.show(btn, 0, btn.height)
                }
            }
        })

        return btn
    }

    private fun updateUIFromXml(preserveScroll: Boolean = false) {
        val vScroll = scrollPane.verticalScrollBar.value
        val hScroll = scrollPane.horizontalScrollBar.value

        rootPanel.removeAll()
        tagToComponent.clear()
        // renderStack.clear() // Removed
        embedLoadQueue.clear() // Clear pending queue on refresh
        // activeEmbedLoads is not reset to 0 because pending tasks might still come back. 
        // But we are rebuilding UI, so we don't care about old results?
        // Ideally we should cancel them, but ReadAction cancellation is via promise. 
        // For now, allow them to finish and just update dead components? 
        // Actually, finishOnUiThread updating 'embedPanel' which is removed from rootPanel. 
        // So it's fine.
        
        if (lastSearchHighlight != null) {
            restoreBorder(lastSearchHighlight!!)
            lastSearchHighlight = null
        }
        lastSelectedComponent = null
        
        val editor = FileEditorManager.getInstance(project).selectedTextEditor
        if (editor == null) {
            topBarPanel.isVisible = false
            rootPanel.add(JLabel("No active editor"))
            rootPanel.revalidate()
            rootPanel.repaint()
            return
        }

        val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(editor.document)
        if (psiFile !is XmlFile) {
            topBarPanel.isVisible = false
            rootPanel.add(JLabel("Not an XML file"))
            rootPanel.revalidate()
            rootPanel.repaint()
            return
        }

        val rootTag = psiFile.rootTag
        if (rootTag == null || rootTag.name != "Form") {
             topBarPanel.isVisible = false
             rootPanel.add(JLabel("Not a Yigo Form"))
             rootPanel.revalidate()
             rootPanel.repaint()
             return
        }
        
        val key = rootTag.getAttributeValue("Key") ?: ""
        val initialVisited = if (key.isNotEmpty()) setOf(key) else emptySet()

        val opCollectionTag = rootTag.findFirstSubTag("OperationCollection")
        updateTopBar(opCollectionTag, rootTag)

        val bodyTag = rootTag.findFirstSubTag("Body")
        if (bodyTag != null) {
            renderTag(bodyTag, rootPanel, initialVisited)
        } else {
             rootPanel.add(JLabel("No Body tag found"))
        }

        topBarPanel.revalidate()
        topBarPanel.repaint()
        rootPanel.revalidate()
        rootPanel.repaint()
        
        SwingUtilities.invokeLater {
            if (project.isDisposed) return@invokeLater
            ApplicationManager.getApplication().runReadAction {
                if (preserveScroll) {
                     scrollPane.verticalScrollBar.value = vScroll
                     scrollPane.horizontalScrollBar.value = hScroll
                     highlightComponentAtCaret(editor, suppressScroll = true)
                } else {
                     highlightComponentAtCaret(editor, suppressScroll = false)
                }
                
            }
        }
    }

    // Track the currently highlighted grid to clear it later
    private var lastHighlightedGrid: TransparentHighlightPanel? = null
    
    internal fun highlightComponentAtCaret(editor: Editor, suppressScroll: Boolean = false) {
        val offset = editor.caretModel.offset
        // 1. Read PSI to find tag (Must be in ReadAction)
        var targetTag: XmlTag? = null
        var highlightRowToSet = -1
        var highlightColToSet = -1
        var targetGridTag: XmlTag? = null
        
        ApplicationManager.getApplication().runReadAction {
            val psiFile = PsiDocumentManager.getInstance(project).getPsiFile(editor.document) ?: return@runReadAction
            var element = psiFile.findElementAt(offset)
            // If offset is on whitespace (e.g. indentation before tag), peek at the next token
            if (element is PsiWhiteSpace && offset < psiFile.textLength - 1) {
                val nextElement = psiFile.findElementAt(offset + 1)
                if (nextElement != null && nextElement !is PsiWhiteSpace) {
                    element = nextElement
                }
            }
            var tag = PsiTreeUtil.getParentOfType(element, XmlTag::class.java, false)
            
            // --- Highlighting Logic for RowDef / ColumnDef ---
            // Check if we are inside a RowDef or ColumnDef
            var current = tag
            while (current != null) {
                if (current.name == "RowDef") {
                    // Find index
                    var index = 0
                    var sibling = current.prevSibling
                    while (sibling != null) {
                        if (sibling is XmlTag && sibling.name == "RowDef") index++
                        sibling = sibling.prevSibling
                    }
                    highlightRowToSet = index
                    // Find parent GridLayoutPanel (RowDef -> RowDefCollection -> GridLayoutPanel)
                    targetGridTag = current.parentTag?.parentTag
                    break
                } else if (current.name == "ColumnDef") {
                     // Find index
                    var index = 0
                    var sibling = current.prevSibling
                    while (sibling != null) {
                        if (sibling is XmlTag && sibling.name == "ColumnDef") index++
                        sibling = sibling.prevSibling
                    }
                    highlightColToSet = index
                    targetGridTag = current.parentTag?.parentTag
                    break
                }
                // Stop if we hit Form/Body or a mapped component to avoid walking too far
                if (tagToComponent.containsKey(current) || current.name == "Form") break
                current = current.parentTag
            }
            // -----------------------------------------------

            while (tag != null && !tagToComponent.containsKey(tag)) {
                tag = tag.parentTag
                if (tag?.name == "Form" || tag?.name == "Body") break 
            }
            targetTag = tag
        }
        
        // Update UI
        val finalGridTag = targetGridTag
        val finalRow = highlightRowToSet
        val finalCol = highlightColToSet
        val shouldSuppressScroll = isNavigatingToXml || suppressScroll
        
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            rootPanel.validate() // Force layout to get valid bounds for new components
            
            // 1. Handle Grid Highlighting
            if (finalGridTag != null && (finalRow != -1 || finalCol != -1)) {
                 val gridComponent = tagToComponent[finalGridTag]
                 if (gridComponent is TransparentHighlightPanel) {
                     gridComponent.setHighlight(finalRow, finalCol)
                     if (lastHighlightedGrid != null && lastHighlightedGrid != gridComponent) {
                         lastHighlightedGrid?.setHighlight(-1, -1)
                     }
                     lastHighlightedGrid = gridComponent
                     
                     ensureComponentVisible(gridComponent, shouldSuppressScroll)
                 }
            } else {
                // Clear previous highlight if we moved away from Row/Col def
                if (lastHighlightedGrid != null) {
                    lastHighlightedGrid?.setHighlight(-1, -1)
                    lastHighlightedGrid = null
                }
            }

            // 2. Handle Normal Component Highlighting
            if (targetTag != null) {
                val component = tagToComponent[targetTag]
                if (component != null) {
                    selectComponent(component, shouldSuppressScroll)
                }
            }
        }
    }

    internal fun selectComponent(component: JComponent, suppressScroll: Boolean = false) {
        if (project.isDisposed) return
        if (lastSelectedComponent != null && lastSelectedComponent != component && lastSelectedComponent != lastSearchHighlight) {
            restoreBorder(lastSelectedComponent!!)
        }

        if (component != lastSearchHighlight) {
            setHighlightBorder(component, Color.BLUE, 2)
        }

        ensureComponentVisible(component, suppressScroll)
        lastSelectedComponent = component
        component.repaint()
    }
    
    internal fun ensureComponentVisible(component: JComponent, suppressScroll: Boolean = false) {
        // 1. Walk up hierarchy to find JTabbedPane and switch tabs
        var current: Container? = component
        while (current != null) {
            val parent = current.parent
            if (parent is JTabbedPane) {
                val index = parent.indexOfComponent(current)
                if (index != -1 && parent.selectedIndex != index) {
                    isProgrammaticSwitch = true
                    try {
                        parent.selectedIndex = index
                    } finally {
                        isProgrammaticSwitch = false
                    }
                }
            }
            current = parent
        }
        
        // 2. Scroll to visible
        if (!suppressScroll) {
            component.scrollRectToVisible(component.bounds)
        }
    }

    internal fun navigateToTag(tag: XmlTag, requestFocus: Boolean = true) {
        if (project.isDisposed) return
        
        // Read PSI to get offset and file info
        var offset = 0
        var vFile: VirtualFile? = null
        var psiFile: PsiFile? = null
        
        ApplicationManager.getApplication().runReadAction {
            if (tag.isValid) {
                offset = tag.textOffset
                psiFile = tag.containingFile
                vFile = psiFile?.virtualFile
            }
        }
        
        if (vFile == null || psiFile == null) return
        
        val fileEditorHelper = FileEditorManager.getInstance(project)
        val currentEditor = fileEditorHelper.selectedTextEditor
        
        if (currentEditor == null || currentEditor.document != PsiDocumentManager.getInstance(project).getDocument(psiFile!!)) {
             fileEditorHelper.openEditor(OpenFileDescriptor(project, vFile!!), true)
        } else {
             isNavigatingToXml = true
        }
        
        try {
            val targetEditor = fileEditorHelper.selectedTextEditor ?: return
            targetEditor.caretModel.moveToOffset(offset)
            targetEditor.scrollingModel.scrollToCaret(ScrollType.MAKE_VISIBLE)
            if (requestFocus) {
                targetEditor.contentComponent.requestFocus()
            }
        } finally {
            isNavigatingToXml = false
            highlightComponentAtCaret(fileEditorHelper.selectedTextEditor ?: return)
        }
    }

    internal fun navigateToTableDefinition(gridTag: XmlTag, tableKey: String) {
        if (project.isDisposed) return
        var targetTableTag: XmlTag? = null
        ApplicationManager.getApplication().runReadAction {
            if (!gridTag.isValid) return@runReadAction
            targetTableTag = YigoUtils.findTable(gridTag, tableKey)
            if (targetTableTag == null) {
                val rowCollection = gridTag.findFirstSubTag("GridRowCollection")
                val firstRow = rowCollection?.findSubTags("GridRow")?.firstOrNull()
                val resolved = firstRow?.getAttribute("TableKey")?.valueElement?.references?.firstOrNull()?.resolve()
                if (resolved is XmlTag) {
                    targetTableTag = resolved
                } else if (resolved is XmlAttribute) {
                    targetTableTag = resolved.parent as? XmlTag
                } else if (resolved?.parent is XmlAttribute) {
                    targetTableTag = (resolved.parent as XmlAttribute).parent as? XmlTag
                }
            }
        }
        if (targetTableTag != null && targetTableTag!!.isValid) {
            navigateToTag(targetTableTag!!)
        }
    }

    private fun attachNavigationListener(component: JComponent, tag: XmlTag) {
        val old = component.getClientProperty(KEY_NAV_LISTENER) as? MouseListener
        if (old != null) component.removeMouseListener(old)

        val listener = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.isPopupTrigger || !SwingUtilities.isLeftMouseButton(e)) return
                if (component is JTabbedPane) {
                     val tabIndex = component.indexAtLocation(e.x, e.y)
                     if (tabIndex != -1) return
                }
                // 立即在当前组件上高亮，不依赖编辑器光标反查
                selectComponent(component)
                navigateToTag(tag)
            }
        }
        component.addMouseListener(listener)
        component.putClientProperty(KEY_NAV_LISTENER, listener)
    }

    private fun renderTag(tag: XmlTag, parentPanel: JComponent, visitedForms: Set<String> = emptySet()) {
        val tagName = tag.name
        val component: JComponent?
        
        // --- 1. Create Component based on Type ---
        when (tagName) {
            "Body", "Block" -> {
                for (subTag in tag.subTags) {
                    renderTag(subTag, parentPanel, visitedForms)
                }
                return // Container-only tags, no component to resize
            }
            else -> {
                val componentReq = createComponent(tag, visitedForms)
                if (componentReq != null) {
                    registerComponent(tag, componentReq)
                    val finalComp = wrapWithScrollIfNeeded(tag, componentReq)
                    parentPanel.add(finalComp)
                    component = componentReq
                } else {
                    component = null
                }
            }
        }
    }

    private fun wrapWithScrollIfNeeded(tag: XmlTag, component: JComponent): JComponent {
        val overflowX = tag.getAttributeValue("OverflowX")
        val overflowY = tag.getAttributeValue("OverflowY")
        
        val needScroll = (overflowX == "Auto" || overflowX == "Scroll" || 
                          overflowY == "Auto" || overflowY == "Scroll")

        if (needScroll) {
             val scroll = JBScrollPane(component)
             scroll.border = JBUI.Borders.empty() 
             
             // Set ScrollBar Policies
             when(overflowX) {
                 "Scroll" -> scroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_ALWAYS
                 "Auto" -> scroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
                 "Hidden" -> scroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
                 else -> scroll.horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED // Default to As Needed if implicit
             }
             
             when(overflowY) {
                 "Scroll" -> scroll.verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_ALWAYS
                 "Auto" -> scroll.verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
                 "Hidden" -> scroll.verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
                 else -> scroll.verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
             }
             
             // Pass through TitledBorder if intended? 
             // No, the inner has the border.
             return scroll
        }
        return component
    }

    private fun createComponent(tag: XmlTag, visitedForms: Set<String> = emptySet()): JComponent? {
        val tagName = tag.name
        return when (tagName) {
             "GridLayoutPanel" -> createCoordinateGridPanel(tag, visitedForms)
             "FlexGridLayoutPanel" -> createFlexGridPanel(tag, visitedForms)
             "SplitPanel" -> createSplitPanel(tag, visitedForms)
             "TabPanel" -> createTabPanel(tag, visitedForms)
             "FlexFlowLayoutPanel", "SubDetail", "LinearLayoutPanel", "FlowLayoutPanel" -> createFlexFlowPanel(tag, visitedForms)
             "Grid" -> createWrappedGridTable(tag)
             "Embed" -> createEmbedPanel(tag, visitedForms)
             "ToolBar", "SplitSize", "RowDefCollection", "ColumnDefCollection" -> null
             else -> createLeafComponent(tag)
        }
    }

    private fun createSplitPanel(tag: XmlTag, visitedForms: Set<String>): JPanel {
         val container = JPanel()
         val orientation = tag.getAttributeValue("Orientation")
         val axis = if (orientation.equals("Vertical", ignoreCase = true)) BoxLayout.Y_AXIS else BoxLayout.X_AXIS
         container.layout = BoxLayout(container, axis)
         container.border = BorderFactory.createTitledBorder(getTitle(tag))
         addContainerContextMenu(container, tag)
         
         populateSplitPanel(tag, container, visitedForms)
         return container
    }

    private fun populateSplitPanel(tag: XmlTag, container: JPanel, visitedForms: Set<String>) {
        for (subTag in tag.subTags) {
            renderTag(subTag, container, visitedForms)
        }
    }

    private fun createTabPanel(tag: XmlTag, visitedForms: Set<String>): JBTabbedPane {
         val tabbedPane = object : JBTabbedPane() {
             var isCalculating = false
             override fun getPreferredSize(): Dimension {
                 if (isCalculating) return super.getPreferredSize()
                 isCalculating = true
                 try {
                     val baseSize = super.getPreferredSize()
                     val selected = selectedComponent ?: return baseSize
                     var maxContentHeight = 0
                     for (i in 0 until tabCount) {
                         val c = getComponentAt(i)
                         val h = c.preferredSize.height
                         if (h > maxContentHeight) maxContentHeight = h
                     }
                     val overhead = baseSize.height - maxContentHeight
                     val targetHeight = overhead + selected.preferredSize.height
                     return Dimension(baseSize.width, targetHeight)
                 } finally {
                     isCalculating = false
                 }
             }
         }

         tabbedPane.border = BorderFactory.createTitledBorder(getTitle(tag))
         saveOriginalBorder(tabbedPane)
         addContainerContextMenu(tabbedPane, tag)

         populateTabPanel(tag, tabbedPane, visitedForms)
         return tabbedPane
    }

    private fun populateTabPanel(tag: XmlTag, tabbedPane: JBTabbedPane, visitedForms: Set<String>) {
        // Remove existing listener as we are going to rebuild tabs and it might refer to old tabTags
        val existingListeners = tabbedPane.changeListeners
        for (list in existingListeners) {
            if (list !is Component) tabbedPane.removeChangeListener(list)
        }

        val tabTags = mutableListOf<XmlTag>()
        for (subTag in tag.subTags) {
            if (subTag.name == "ItemChanged") continue
            val tabContainer = JPanel()
            tabContainer.layout = BoxLayout(tabContainer, BoxLayout.Y_AXIS)
            renderTag(subTag, tabContainer, visitedForms)
            val title = getTitle(subTag)
            tabbedPane.addTab(title, tabContainer)
            tabTags.add(subTag)
        }

        tabbedPane.addChangeListener {
            if (isProgrammaticSwitch) return@addChangeListener
            val index = tabbedPane.selectedIndex
            if (index >= 0 && index < tabTags.size) {
                navigateToTag(tabTags[index])
            }
        }
    }

    private fun createFlexFlowPanel(tag: XmlTag, visitedForms: Set<String>): JPanel {
         val container = JPanel()
         container.layout = BoxLayout(container, BoxLayout.Y_AXIS)
         container.border = BorderFactory.createTitledBorder(getTitle(tag))
         container.transferHandler = FlexDropHandler(this, tag, project)
         addContainerContextMenu(container, tag)
         populateFlexFlowPanel(tag, container, visitedForms)
         return container
    }

    private fun populateFlexFlowPanel(tag: XmlTag, container: JPanel, visitedForms: Set<String>) {
        for (subTag in tag.subTags) {
            renderTag(subTag, container, visitedForms)
        }
    }

    private fun createEmbedPanel(tag: XmlTag, visitedForms: Set<String>): JPanel {
         val embedPanel = JPanel(BorderLayout())
         embedPanel.border = BorderFactory.createTitledBorder(getTitle(tag) + " [Embedded]")
         
         val formKey = tag.getAttributeValue("FormKey")
         if (!formKey.isNullOrEmpty() && !visitedForms.contains(formKey)) {
             val placeholder = JLabel("Loading $formKey...")
             embedPanel.add(placeholder, BorderLayout.CENTER)
             
             requestEmbedLoad {
                 ReadAction.nonBlocking<XmlTag?> {
                     val defAttr = FormIndex.findFormDefinition(project, formKey)
                     if (defAttr != null) {
                         PsiTreeUtil.getParentOfType(defAttr, XmlTag::class.java)
                     } else null
                 }
                 .inSmartMode(project)
                 .coalesceBy(this, formKey)
                 .finishOnUiThread(ModalityState.defaultModalityState()) { defTag ->
                     try {
                         embedPanel.remove(placeholder)
                         if (defTag != null) {
                             val body = defTag.findFirstSubTag("Body")
                             if (body != null) {
                                 val innerPanel = JPanel()
                                 innerPanel.layout = BoxLayout(innerPanel, BoxLayout.Y_AXIS)
                                 embedPanel.add(innerPanel, BorderLayout.CENTER)
                                 renderTag(body, innerPanel, visitedForms + formKey)
                             } else {
                                 embedPanel.add(JLabel("Empty Body in $formKey"), BorderLayout.CENTER)
                             }
                         } else {
                             embedPanel.add(JLabel("Form not found: $formKey"), BorderLayout.CENTER)
                         }
                         embedPanel.revalidate()
                         embedPanel.repaint()
                     } finally {
                         onEmbedLoadFinished()
                     }
                 }
                 .submit(AppExecutorUtil.getAppExecutorService())
                 .onError { onEmbedLoadFinished() }
             }
         } else if (visitedForms.contains(formKey)) {
             embedPanel.add(JLabel("Recursion detected: $formKey"), BorderLayout.CENTER)
         } else {
             val comp = createLeafComponent(tag)
             embedPanel.add(comp, BorderLayout.CENTER)
         }
         return embedPanel
        }
        


    internal fun isValidGridChild(tagName: String): Boolean {
        if (tagName.endsWith("DefCollection")) return false
        return VariableReference.variableDefinitionTagNames.contains(tagName) ||
               tagName == "Grid" || tagName == "Embed" ||
               tagName == "GridLayoutPanel" || tagName == "FlexGridLayoutPanel" || 
               tagName == "FlexFlowLayoutPanel" || tagName == "LinearLayoutPanel" ||
               tagName == "SplitPanel" || tagName == "TabPanel"
    }

    internal fun getTitle(tag: XmlTag): String {
        val key = tag.getAttributeValue("Key") ?: ""
        val caption = tag.getAttributeValue("Caption")
        return if (!caption.isNullOrEmpty()) caption else key.ifEmpty { tag.name }
    }
    
    internal fun getIconForTag(tag: XmlTag): Icon? {
        val tagName = tag.name
        if (tagName == "GridCell") {
            val cellType = tag.getAttributeValue("CellType")
            return if (!cellType.isNullOrEmpty()) getIconForTag(cellType) else null
        }
        return getIconForTag(tagName)
    }

    internal fun getIconForTag(tagName: String): Icon? {
        return YigoIcons.getIconForTag(tagName)
    }

    internal fun isTagRequired(tag: XmlTag): Boolean {
        // 1. Direct check on current tag
        if (isDirectlyRequired(tag)) return true

        // 2. If it's a GridColumn, check if any corresponding GridCell in the same Grid is required
        if (tag.name == "GridColumn") {
            val colKey = tag.getAttributeValue("Key")
            if (!colKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag // GridColumn -> GridColumnCollection -> Grid
                if (gridTag != null && gridTag.name == "Grid") {
                    val rowCollection = gridTag.findFirstSubTag("GridRowCollection")
                    val rows = rowCollection?.findSubTags("GridRow") ?: emptyArray()
                    for (row in rows) {
                        for (cell in row.findSubTags("GridCell")) {
                            if (cell.getAttributeValue("Key") == colKey) {
                                if (isDirectlyRequired(cell)) return true
                            }
                        }
                    }
                }
            }
        }

        // 3. If it's a GridCell, check if its corresponding GridColumn has Required="true"
        if (tag.name == "GridCell") {
            val cellKey = tag.getAttributeValue("Key")
            if (!cellKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag?.parentTag // GridCell -> GridRow -> GridRowCollection -> Grid
                if (gridTag != null && gridTag.name == "Grid") {
                    val colCollection = gridTag.findFirstSubTag("GridColumnCollection")
                    val cols = colCollection?.findSubTags("GridColumn") ?: emptyArray()
                    for (col in cols) {
                        if (col.getAttributeValue("Key") == cellKey) {
                            if (isDirectlyRequired(col)) return true
                        }
                    }
                }
            }
        }

        return false
    }

    private fun isDirectlyRequired(tag: XmlTag): Boolean {
        if (tag.getAttributeValue("Required")?.equals("true", ignoreCase = true) == true) {
            return true
        }
        val dataBinding = tag.findFirstSubTag("DataBinding")
        return dataBinding?.getAttributeValue("Required")?.equals("true", ignoreCase = true) == true
    }

    internal fun hasCheckRule(tag: XmlTag): Boolean {
        // 1. Direct check on current tag
        if (isDirectlyHasCheckRule(tag)) return true

        // 2. If it's a GridColumn, check if any corresponding GridCell in the same Grid has CheckRule
        if (tag.name == "GridColumn") {
            val colKey = tag.getAttributeValue("Key")
            if (!colKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag
                if (gridTag != null && gridTag.name == "Grid") {
                    val rowCollection = gridTag.findFirstSubTag("GridRowCollection")
                    val rows = rowCollection?.findSubTags("GridRow") ?: emptyArray()
                    for (row in rows) {
                        for (cell in row.findSubTags("GridCell")) {
                            if (cell.getAttributeValue("Key") == colKey) {
                                if (isDirectlyHasCheckRule(cell)) return true
                            }
                        }
                    }
                }
            }
        }

        // 3. If it's a GridCell, check if its corresponding GridColumn has CheckRule
        if (tag.name == "GridCell") {
            val cellKey = tag.getAttributeValue("Key")
            if (!cellKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag?.parentTag
                if (gridTag != null && gridTag.name == "Grid") {
                    val colCollection = gridTag.findFirstSubTag("GridColumnCollection")
                    val cols = colCollection?.findSubTags("GridColumn") ?: emptyArray()
                    for (col in cols) {
                        if (col.getAttributeValue("Key") == cellKey) {
                            if (isDirectlyHasCheckRule(col)) return true
                        }
                    }
                }
            }
        }

        return false
    }

    private fun isDirectlyHasCheckRule(tag: XmlTag): Boolean {
        val attr = tag.getAttributeValue("CheckRule")
        if (!attr.isNullOrBlank()) return true

        val childRule = tag.findFirstSubTag("CheckRule")
        if (childRule != null && childRule.value.trimmedText.isNotEmpty()) return true

        val dataBinding = tag.findFirstSubTag("DataBinding")
        if (dataBinding != null) {
            val dbAttr = dataBinding.getAttributeValue("CheckRule")
            if (!dbAttr.isNullOrBlank()) return true
            val dbChild = dataBinding.findFirstSubTag("CheckRule")
            if (dbChild != null && dbChild.value.trimmedText.isNotEmpty()) return true
        }

        return false
    }

    internal fun hasValueChanged(tag: XmlTag): Boolean {
        // 1. Direct check on current tag
        if (isDirectlyHasValueChanged(tag)) return true

        // 2. If it's a GridColumn, check if any corresponding GridCell in the same Grid has ValueChanged
        if (tag.name == "GridColumn") {
            val colKey = tag.getAttributeValue("Key")
            if (!colKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag
                if (gridTag != null && gridTag.name == "Grid") {
                    val rowCollection = gridTag.findFirstSubTag("GridRowCollection")
                    val rows = rowCollection?.findSubTags("GridRow") ?: emptyArray()
                    for (row in rows) {
                        for (cell in row.findSubTags("GridCell")) {
                            if (cell.getAttributeValue("Key") == colKey) {
                                if (isDirectlyHasValueChanged(cell)) return true
                            }
                        }
                    }
                }
            }
        }

        // 3. If it's a GridCell, check if its corresponding GridColumn has ValueChanged
        if (tag.name == "GridCell") {
            val cellKey = tag.getAttributeValue("Key")
            if (!cellKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag?.parentTag
                if (gridTag != null && gridTag.name == "Grid") {
                    val colCollection = gridTag.findFirstSubTag("GridColumnCollection")
                    val cols = colCollection?.findSubTags("GridColumn") ?: emptyArray()
                    for (col in cols) {
                        if (col.getAttributeValue("Key") == cellKey) {
                            if (isDirectlyHasValueChanged(col)) return true
                        }
                    }
                }
            }
        }

        return false
    }

    private fun isDirectlyHasValueChanged(tag: XmlTag): Boolean {
        val attr = tag.getAttributeValue("ValueChanged")
        if (!attr.isNullOrBlank()) return true

        val childRule = tag.findFirstSubTag("ValueChanged")
        if (childRule != null && childRule.value.trimmedText.isNotEmpty()) return true

        val dataBinding = tag.findFirstSubTag("DataBinding")
        if (dataBinding != null) {
            val dbAttr = dataBinding.getAttributeValue("ValueChanged")
            if (!dbAttr.isNullOrBlank()) return true
            val dbChild = dataBinding.findFirstSubTag("ValueChanged")
            if (dbChild != null && dbChild.value.trimmedText.isNotEmpty()) return true
        }

        return false
    }

    internal fun hasDefaultValue(tag: XmlTag): Boolean {
        // 1. Direct check on current tag
        if (isDirectlyHasDefaultValue(tag)) return true

        // 2. If it's a GridColumn, check if any corresponding GridCell in the same Grid has DefaultValue
        if (tag.name == "GridColumn") {
            val colKey = tag.getAttributeValue("Key")
            if (!colKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag
                if (gridTag != null && gridTag.name == "Grid") {
                    val rowCollection = gridTag.findFirstSubTag("GridRowCollection")
                    val rows = rowCollection?.findSubTags("GridRow") ?: emptyArray()
                    for (row in rows) {
                        for (cell in row.findSubTags("GridCell")) {
                            if (cell.getAttributeValue("Key") == colKey) {
                                if (isDirectlyHasDefaultValue(cell)) return true
                            }
                        }
                    }
                }
            }
        }

        // 3. If it's a GridCell, check if its corresponding GridColumn has DefaultValue
        if (tag.name == "GridCell") {
            val cellKey = tag.getAttributeValue("Key")
            if (!cellKey.isNullOrEmpty()) {
                val gridTag = tag.parentTag?.parentTag?.parentTag
                if (gridTag != null && gridTag.name == "Grid") {
                    val colCollection = gridTag.findFirstSubTag("GridColumnCollection")
                    val cols = colCollection?.findSubTags("GridColumn") ?: emptyArray()
                    for (col in cols) {
                        if (col.getAttributeValue("Key") == cellKey) {
                            if (isDirectlyHasDefaultValue(col)) return true
                        }
                    }
                }
            }
        }

        return false
    }

    private fun isDirectlyHasDefaultValue(tag: XmlTag): Boolean {
        // Check attributes on tag
        if (!tag.getAttributeValue("DefaultFormulaValue").isNullOrBlank()) return true
        if (!tag.getAttributeValue("DefaultValue").isNullOrBlank()) return true

        // Check child tags
        val dfTag = tag.findFirstSubTag("DefaultFormulaValue")
        if (dfTag != null && dfTag.value.trimmedText.isNotEmpty()) return true

        val dvTag = tag.findFirstSubTag("DefaultValue")
        if (dvTag != null && dvTag.value.trimmedText.isNotEmpty()) return true

        // Check <DataBinding>
        val dataBinding = tag.findFirstSubTag("DataBinding")
        if (dataBinding != null) {
            if (!dataBinding.getAttributeValue("DefaultFormulaValue").isNullOrBlank()) return true
            if (!dataBinding.getAttributeValue("DefaultValue").isNullOrBlank()) return true

            val dbDfTag = dataBinding.findFirstSubTag("DefaultFormulaValue")
            if (dbDfTag != null && dbDfTag.value.trimmedText.isNotEmpty()) return true

            val dbDvTag = dataBinding.findFirstSubTag("DefaultValue")
            if (dbDvTag != null && dbDvTag.value.trimmedText.isNotEmpty()) return true
        }

        return false
    }

    private fun isDirectlyHasAdvancedQuery(tag: XmlTag): Boolean {
        // Check <Condition> child tags
        val conditionTags = tag.findSubTags("Condition")
        for (cond in conditionTags) {
            if (cond.getAttributeValue("UseAdvancedQuery")?.equals("true", ignoreCase = true) == true) {
                return true
            }
        }
        return false
    }

    private fun createLeafComponent(tag: XmlTag): JComponent {
        val isRequired = isTagRequired(tag)
        val hasRule = hasCheckRule(tag)
        val hasEvent = hasValueChanged(tag)
        val hasDefault = hasDefaultValue(tag)
        val hasAdvanced = isDirectlyHasAdvancedQuery(tag)
        val hasAnyDot = hasRule || hasEvent || hasDefault

        val panel = object : JPanel(BorderLayout()) {
            override fun paintComponent(g: Graphics) {
                // Rounded background
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = background
                g2.fillRoundRect(0, 0, width - 1, height - 1, 8, 8)
                if (isRequired) {
                    // Required border: soft warning red
                    g2.color = JBColor(Color(239, 154, 154), Color(180, 90, 90))
                    g2.drawRoundRect(0, 0, width - 1, height - 1, 8, 8)
                    // Left indicator strip: bold red bar
                    g2.color = JBColor(Color(229, 57, 53), Color(239, 83, 80))
                    g2.fillRoundRect(1, 2, 4, (height - 5).coerceAtLeast(1), 3, 3)
                } else if (getClientProperty("IS_GHOST_COLUMN") == true) {
                    // Ghost column border: subtle dashed outline (international standard for hidden elements)
                    g2.color = JBColor(Color(195, 200, 208), Color(75, 80, 88))
                    val oldStroke = g2.stroke
                    g2.stroke = BasicStroke(1.0f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10.0f, floatArrayOf(3.0f, 3.0f), 0.0f)
                    g2.drawRoundRect(0, 0, width - 1, height - 1, 8, 8)
                    g2.stroke = oldStroke
                } else {
                    g2.color = JBColor.border()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, 8, 8)
                }

                // 右侧固定竖列状态指示点（4x4 精致微点，位置固定永远不漂移：上=事件蓝点，中=规则橙点，下=默认值绿点）
                val dotX = width - 8
                val dotSize = 4
                if (hasEvent) {
                    // 上：值改变事件 ValueChanged（科技蓝）
                    g2.color = JBColor(Color(30, 136, 229), Color(66, 165, 245))
                    g2.fillOval(dotX, 6, dotSize, dotSize)
                }
                if (hasRule) {
                    // 中：校验规则 CheckRule（琥珀橙）
                    g2.color = JBColor(Color(245, 124, 0), Color(255, 179, 0))
                    g2.fillOval(dotX, 14, dotSize, dotSize)
                }
                if (hasDefault) {
                    // 下：默认值公式/默认值 DefaultFormulaValue / DefaultValue（青绿）
                    g2.color = JBColor(Color(0, 137, 123), Color(77, 182, 172))
                    g2.fillOval(dotX, 22, dotSize, dotSize)
                }

                if (hasAdvanced) {
                    // Swallowtail flag / Bookmark outline icon vertically centered on the right
                    val flagW = 8.0
                    val flagH = 11.0
                    val notch = 2.5
                    val flagX = if (hasAnyDot) (width - 20.0) else (width - 15.0)
                    val flagY = (height - flagH) / 2.0
                    val path = Path2D.Double()
                    path.moveTo(flagX, flagY)
                    path.lineTo(flagX + flagW, flagY)
                    path.lineTo(flagX + flagW, flagY + flagH)
                    path.lineTo(flagX + flagW / 2.0, flagY + flagH - notch)
                    path.lineTo(flagX, flagY + flagH)
                    path.closePath()

                    // Faint subtle tint
                    g2.color = JBColor(Color(120, 130, 140, 20), Color(180, 190, 200, 25))
                    g2.fill(path)

                    // Outline stroke
                    g2.color = JBColor(Color(115, 125, 135), Color(160, 168, 178))
                    val oldStroke = g2.stroke
                    g2.stroke = BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    g2.draw(path)
                    g2.stroke = oldStroke
                }
                g2.dispose()
                super.paintComponent(g) // Paint children (label)
            }
        }
        panel.isOpaque = false // For rounded corners
        panel.background = if (isRequired) {
            JBColor(Color(255, 246, 246), Color(62, 50, 52))
        } else {
            JBColor(Color(245, 245, 245), Color(60, 63, 65))
        }
        val leftPad = if (isRequired) 8 else 5
        val rightPad = when {
            hasAdvanced -> 24
            hasAnyDot -> 13
            else -> 5
        }
        panel.border = JBUI.Borders.empty(2, leftPad, 2, rightPad)
        
        // 标题完全采用纯净文本，彻底不占用任何多余字符空间
        val labelText = getTitle(tag)
        val label = JLabel(labelText)
        label.icon = getIconForTag(tag)
        label.iconTextGap = 8
        label.horizontalAlignment = SwingConstants.LEFT // Align left to show icon properly
        label.foreground = JBColor.foreground()
        label.font = JBUI.Fonts.label().deriveFont(12f)
        panel.add(label, BorderLayout.CENTER)
        
        panel.preferredSize = Dimension(80, 32)
        panel.minimumSize = Dimension(20, 32) // Allow shrinking width to fit compact layouts
        panel.putClientProperty(KEY_XML_TAG, tag)
        
        val ds = DragSource.getDefaultDragSource()
        val listener = object : DragGestureListener {
             override fun dragGestureRecognized(dge: DragGestureEvent) {
                 val key = ApplicationManager.getApplication().runReadAction<String> {
                     if (tag.isValid) tag.getAttributeValue("Key") ?: "" else ""
                 }
                 DragContext.draggedTag = tag
                 val transferable = StringSelection(key)
                 ds.startDrag(dge, DragSource.DefaultMoveDrop, transferable, null)
             }
         }
        ds.createDefaultDragGestureRecognizer(panel, DnDConstants.ACTION_MOVE, listener)
        
        // Right-click menu for leaf controls
        panel.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { handlePopup(e) }
            override fun mouseReleased(e: MouseEvent) { handlePopup(e) }

            private fun handlePopup(e: MouseEvent) {
                if (e.isPopupTrigger) {
                    // Priority 1: Grid elements (Column/Cell) -> Show Grid menu
                    if (tag.name == "GridColumn" || tag.name == "GridCell") {
                        val gridTag = findParentGridTag(tag)
                        if (gridTag != null) {
                            val parentComp = tagToComponent[gridTag]
                            if (parentComp != null) {
                                val p = SwingUtilities.convertPoint(e.component, e.point, parentComp)
                                showContainerContextMenu(parentComp, gridTag, p.x, p.y, targetTag = tag)
                                return
                            }
                        }
                    }

                    // Priority 2: Inside GridLayoutPanel -> Show GLP menu (adding controls)
                    val glpTag = findParentGridLayoutPanelTag(tag)
                    if (glpTag != null) {
                        val parentComp = tagToComponent[glpTag]
                        if (parentComp != null) {
                            val p = SwingUtilities.convertPoint(e.component, e.point, parentComp)
                            showContainerContextMenu(parentComp, glpTag, p.x, p.y, targetTag = tag)
                            return
                        }
                    }
                    
                    showLeafDeleteMenu(e, tag)
                }
            }
        })
        
        return panel
    }

    private fun createWrappedGridTable(tag: XmlTag): JComponent {
        val mainPanel = object : JPanel(BorderLayout()) {
            override fun getMaximumSize(): Dimension {
                return Dimension(Int.MAX_VALUE, preferredSize.height)
            }
        }.apply {
            isOpaque = false
            border = JBUI.Borders.customLine(JBColor.border(), 1)
        }
        mainPanel.transferHandler = TableDropHandler(tag, project)
        addContainerContextMenu(mainPanel, tag)
        populateWrappedGridTable(tag, mainPanel)
        return mainPanel
    }
    
    private fun populateWrappedGridTable(tag: XmlTag, mainPanel: JPanel) {
        mainPanel.removeAll()
        mainPanel.layout = BorderLayout()

        val colCollection = tag.findFirstSubTag("GridColumnCollection")
        val allColumns = colCollection?.findSubTags("GridColumn") ?: emptyArray()
        val hiddenColCount = allColumns.count { isColumnHidden(it, tag) }
        val isHiding = shouldHideInvisibleColumns(tag)
        val columns = if (isHiding) allColumns.filter { !isColumnHidden(it, tag) }.toTypedArray() else allColumns
        
        val rowCollection = tag.findFirstSubTag("GridRowCollection")
        val rows = rowCollection?.findSubTags("GridRow") ?: emptyArray()
        val firstRow = rows.firstOrNull()
        val tableKey = firstRow?.getAttributeValue("TableKey")

        // 1. Header Bar: Title on WEST, Actions (TableKey Button + Micro Chip) on EAST
        val headerBar = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = JBColor(Color(246, 247, 249), Color(46, 48, 51))
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(2, 8, 2, 8)
            )
        }
        val titleLabel = JLabel("Table ${getTitle(tag)}").apply {
            font = JBUI.Fonts.label().asBold()
            foreground = JBColor.foreground()
        }
        headerBar.add(titleLabel, BorderLayout.WEST)

        // Allow clicking titleLabel or headerBar to select and focus the Table <Grid>
        val navToGrid: (MouseEvent) -> Unit = { e ->
            if (SwingUtilities.isLeftMouseButton(e) && !e.isPopupTrigger) {
                selectComponent(mainPanel)
                navigateToTag(tag)
            }
        }
        headerBar.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        headerBar.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = navToGrid(e)
        })
        titleLabel.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        titleLabel.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = navToGrid(e)
        })

        val actionsPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
        }

        // TableKey jump button on the right
        if (!tableKey.isNullOrEmpty()) {
            val tableKeyBtn = object : JPanel(BorderLayout()) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = background
                    g2.fillRoundRect(0, 0, width - 1, height - 1, JBUI.scale(10), JBUI.scale(10))
                    g2.color = JBColor(Color(200, 215, 235), Color(65, 75, 88))
                    g2.drawRoundRect(0, 0, width - 1, height - 1, JBUI.scale(10), JBUI.scale(10))
                    g2.dispose()
                    super.paintComponent(g)
                }
            }.apply {
                isOpaque = false
                background = JBColor(Color(240, 244, 250), Color(48, 52, 58))
                border = JBUI.Borders.empty(1, 8)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)

                val label = JLabel(tableKey).apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = JBColor(Color(25, 110, 220), Color(125, 185, 255))
                    horizontalAlignment = SwingConstants.CENTER
                }
                add(label, BorderLayout.CENTER)
                preferredSize = Dimension(label.preferredSize.width + JBUI.scale(18), JBUI.scale(20))
                maximumSize = Dimension(label.preferredSize.width + JBUI.scale(18), JBUI.scale(20))

                addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        background = JBColor(Color(228, 236, 248), Color(58, 64, 72))
                        repaint()
                    }
                    override fun mouseExited(e: MouseEvent) {
                        background = JBColor(Color(240, 244, 250), Color(48, 52, 58))
                        repaint()
                    }
                    override fun mouseClicked(e: MouseEvent) {
                        if (SwingUtilities.isLeftMouseButton(e) && !e.isPopupTrigger) {
                            navigateToTableDefinition(tag, tableKey)
                        }
                    }
                })
            }
            actionsPanel.add(tableKeyBtn)
        }

        // Invisible columns toggle chip on the right
        if (hiddenColCount > 0) {
            val chipText = if (isHiding) "已折叠 $hiddenColCount 列 · 展开" else "收起 $hiddenColCount 个隐藏列"
            val toggleChip = object : JPanel(BorderLayout()) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g.create() as Graphics2D
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = background
                    g2.fillRoundRect(0, 0, width - 1, height - 1, JBUI.scale(10), JBUI.scale(10))
                    g2.color = if (isHiding) JBColor(Color(190, 210, 235), Color(55, 75, 98)) else JBColor.border()
                    g2.drawRoundRect(0, 0, width - 1, height - 1, JBUI.scale(10), JBUI.scale(10))
                    g2.dispose()
                    super.paintComponent(g)
                }
            }.apply {
                isOpaque = false
                background = if (isHiding) JBColor(Color(235, 243, 255), Color(38, 48, 60)) else JBColor(Color(246, 247, 249), Color(48, 50, 54))
                border = JBUI.Borders.empty(1, 8)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)

                val label = JLabel(chipText).apply {
                    font = JBUI.Fonts.smallFont()
                    foreground = if (isHiding) JBColor(Color(25, 105, 210), Color(115, 175, 250)) else JBColor(Color(120, 125, 135), Color(135, 140, 148))
                    horizontalAlignment = SwingConstants.CENTER
                }
                add(label, BorderLayout.CENTER)
                preferredSize = Dimension(label.preferredSize.width + JBUI.scale(18), JBUI.scale(20))
                maximumSize = Dimension(label.preferredSize.width + JBUI.scale(18), JBUI.scale(20))

                addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        background = if (isHiding) JBColor(Color(220, 235, 252), Color(46, 58, 72)) else JBColor(Color(236, 238, 242), Color(56, 60, 65))
                        repaint()
                    }
                    override fun mouseExited(e: MouseEvent) {
                        background = if (isHiding) JBColor(Color(235, 243, 255), Color(38, 48, 60)) else JBColor(Color(246, 247, 249), Color(48, 50, 54))
                        repaint()
                    }
                    override fun mouseClicked(e: MouseEvent) {
                        setTableHideInvisible(tag, !isHiding)
                    }
                })
            }
            actionsPanel.add(toggleChip)
        }
        headerBar.add(actionsPanel, BorderLayout.EAST)
        mainPanel.add(headerBar, BorderLayout.NORTH)
        addContainerContextMenu(headerBar, tag)

        // 2. Content Grid (GridBagLayout) - top padding set to 0 so distance equals normal row spacing
        val contentGrid = JPanel(GridBagLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 4, 4, 4)
        }
        contentGrid.transferHandler = TableDropHandler(tag, project)
        addContainerContextMenu(contentGrid, tag)
        contentGrid.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = navToGrid(e)
        })

        val maxColsPerRow = 8
        var gridYCounter = 0
        
        val chunks = columns.toList().chunked(maxColsPerRow)
        
        chunks.forEachIndexed { chunkIndex, chunkCols ->
             chunkCols.forEachIndexed { colInChunk, colTag ->
                 val c = GridBagConstraints()
                 c.gridx = colInChunk
                 c.gridy = gridYCounter
                 c.fill = GridBagConstraints.HORIZONTAL
                 c.weightx = 1.0
                 c.weighty = 0.0
                 c.anchor = GridBagConstraints.NORTH
                 c.insets = JBUI.insets(2)
                 
                 val isHidden = isColumnHidden(colTag, tag)
                 val header = createLeafComponent(colTag)
                 if (isHidden) {
                     header.putClientProperty("IS_GHOST_COLUMN", true)
                     header.background = JBColor(Color(246, 247, 249), Color(44, 46, 49))
                     (header.getComponent(0) as? JLabel)?.apply {
                         font = JBUI.Fonts.label()
                         foreground = JBColor(Color(135, 140, 150), Color(130, 135, 145))
                     }
                 } else {
                     header.background = JBColor(Color(225, 230, 240), Color(60, 70, 80))
                     (header.getComponent(0) as? JLabel)?.font = JBUI.Fonts.label().asBold() 
                 }
                 registerComponent(colTag, header)
                 contentGrid.add(header, c)
             }
             gridYCounter++
        }
        
        val sep = JSeparator(JSeparator.HORIZONTAL)
        val sepC = GridBagConstraints()
        sepC.gridx = 0
        sepC.gridy = gridYCounter
        sepC.gridwidth = maxColsPerRow
        sepC.weighty = 0.0
        sepC.fill = GridBagConstraints.HORIZONTAL
        contentGrid.add(sep, sepC)
        gridYCounter++
        
        rows.forEachIndexed { rIndex, rowTag ->
             val cells = rowTag.findSubTags("GridCell")
             val cellMap = cells.associateBy { it.getAttributeValue("Key") }
             
             chunks.forEachIndexed { chunkIndex, chunkCols ->
                 chunkCols.forEachIndexed { colInChunk, colTag ->
                      val key = colTag.getAttributeValue("Key")
                      val cellTag = cellMap[key]
                      
                      if (cellTag != null) {
                          val c = GridBagConstraints()
                          c.gridx = colInChunk
                          c.gridy = gridYCounter
                          c.fill = GridBagConstraints.HORIZONTAL
                          c.weightx = 1.0
                          c.weighty = 0.0
                          c.anchor = GridBagConstraints.NORTH
                          c.insets = JBUI.insets(1)
                          
                          val cell = createLeafComponent(cellTag)
                          if (isColumnHidden(colTag, tag)) {
                              cell.putClientProperty("IS_GHOST_COLUMN", true)
                              cell.background = JBColor(Color(250, 250, 252), Color(40, 42, 44))
                              (cell.getComponent(0) as? JLabel)?.foreground = JBColor(Color(140, 145, 155), Color(125, 130, 138))
                          }
                          registerComponent(cellTag, cell)
                          contentGrid.add(cell, c)
                      } else {
                          val placeholder = createPlaceholder(colInChunk, gridYCounter, tag) 
                          val c = GridBagConstraints()
                          c.gridx = colInChunk
                          c.gridy = gridYCounter
                          c.fill = GridBagConstraints.HORIZONTAL
                          c.weightx = 1.0
                          c.weighty = 0.0
                          c.anchor = GridBagConstraints.NORTH
                          c.insets = JBUI.insets(1)
                          
                          contentGrid.add(placeholder, c)
                      }
                 }
                 gridYCounter++
             }
             
             if (rIndex < rows.size - 1) {
                 val rowSep = JSeparator(JSeparator.HORIZONTAL)
                 val rc = GridBagConstraints()
                 rc.gridx = 0
                 rc.gridy = gridYCounter
                 rc.gridwidth = maxColsPerRow
                 rc.weighty = 0.0
                 rc.fill = GridBagConstraints.HORIZONTAL
                 rc.insets = JBUI.insets(5, 0, 5, 0)
                 contentGrid.add(rowSep, rc)
                 gridYCounter++
             }
        }
        
        mainPanel.add(contentGrid, BorderLayout.CENTER)
    }

    private fun createComponentForGridCell(tag: XmlTag): JComponent {
        // Now delegate to central createComponent which handles nested containers correcty
        return createComponent(tag) ?: createLeafComponent(tag)
    }

    private fun createFlexGridPanel(tag: XmlTag, visitedForms: Set<String> = emptySet()): JPanel {
        val layout = GridBagLayout()
        val panel = JPanel(layout)
        panel.border = BorderFactory.createTitledBorder("FlexGrid: ${getTitle(tag)}")
        panel.transferHandler = FlexDropHandler(this, tag, project)
        addContainerContextMenu(panel, tag)
        
        populateFlexGridPanel(tag, panel, visitedForms)
        return panel
    }

    private fun populateFlexGridPanel(tag: XmlTag, panel: JPanel, visitedForms: Set<String>) {
        val columnCount = tag.getAttributeValue("ColumnCount")?.toIntOrNull() ?: 1
        val children = tag.subTags.filter { isValidGridChild(it.name) }
        
        children.forEachIndexed { index, child ->
            val x = index % columnCount
            val y = index / columnCount
            
            val c = GridBagConstraints()
            c.gridx = x
            c.gridy = y
            c.weightx = 1.0
            c.weighty = 0.0
            c.fill = GridBagConstraints.HORIZONTAL
            c.insets = JBUI.insets(2)
            c.anchor = GridBagConstraints.NORTHWEST
            
            val compCode = createComponent(child, visitedForms) ?: createLeafComponent(child)
            registerComponent(child, compCode)
            panel.add(compCode, c)
        }
        
        val spacer = JPanel()
        val spacerC = GridBagConstraints()
        spacerC.gridx = 0
        spacerC.gridy = (children.size / columnCount) + 1
        spacerC.weighty = 1.0
        spacerC.fill = GridBagConstraints.VERTICAL
        panel.add(spacer, spacerC)
    }

    // --- Flex Drag & Drop Extracted to YigoDragDropHandlers.kt ---

    private fun createCoordinateGridPanel(tag: XmlTag, visitedForms: Set<String> = emptySet()): JPanel {
        val layout = GridBagLayout()
        val panel = TransparentHighlightPanel(layout) // Use custom panel for highlighting
        panel.border = BorderFactory.createTitledBorder("Grid: ${getTitle(tag)}")
        panel.transferHandler = GridDropHandler(this, tag, project)
        addContainerContextMenu(panel, tag)
        
        populateCoordinateGridPanel(tag, panel, visitedForms)
        return panel
    }

    private fun populateCoordinateGridPanel(tag: XmlTag, panel: TransparentHighlightPanel, visitedForms: Set<String>) {
        val layout = panel.layout as GridBagLayout
        
        // 1. Analyze Grid Dimensions and Weights
        var rowCount = 0
        var colCount = 0
        
        val rowDefCollection = tag.findFirstSubTag("RowDefCollection")
        if (rowDefCollection != null) {
            val rows = rowDefCollection.findSubTags("RowDef")
            rowCount = rows.size
            val heights = IntArray(rowCount)
            val weights = DoubleArray(rowCount)
            rows.forEachIndexed { i, row ->
                val hAttr = row.getAttributeValue("Height") ?: ""
                if (hAttr.endsWith("%")) {
                    weights[i] = hAttr.removeSuffix("%").toDoubleOrNull()?.div(100.0) ?: 0.0
                    heights[i] = 0
                } else if (hAttr.endsWith("px")) {
                    heights[i] = 0
                    weights[i] = 0.0
                } else {
                     val v = hAttr.toIntOrNull()
                     if (v != null) heights[i] = v
                }
            }
            layout.rowHeights = heights
            layout.rowWeights = weights
        }
        
        val colDefCollection = tag.findFirstSubTag("ColumnDefCollection")
        if (colDefCollection != null) {
            val cols = colDefCollection.findSubTags("ColumnDef")
            colCount = cols.size
            val widths = IntArray(colCount)
            val weights = DoubleArray(colCount)
            cols.forEachIndexed { i, col ->
                val wAttr = col.getAttributeValue("Width") ?: ""
                if (wAttr.endsWith("%")) {
                    weights[i] = wAttr.removeSuffix("%").toDoubleOrNull()?.div(100.0) ?: 0.0
                    widths[i] = 0
                } else if (wAttr.endsWith("px")) {
                    widths[i] = 0
                    weights[i] = 0.0
                } else {
                     val v = wAttr.toIntOrNull()
                     if (v != null) widths[i] = v
                }
            }
            layout.columnWidths = widths
            layout.columnWeights = weights
        }

        var maxX = 0
        var maxY = 0
        val componentChildren = mutableListOf<XmlTag>()
        for (child in tag.subTags) {
             if (isValidGridChild(child.name)) {
                 componentChildren.add(child)
                 val x = child.getAttributeValue("X")?.toIntOrNull() ?: 0
                 val y = child.getAttributeValue("Y")?.toIntOrNull() ?: 0
                 val xSpan = child.getAttributeValue("XSpan")?.toIntOrNull() ?: 1
                 val ySpan = child.getAttributeValue("YSpan")?.toIntOrNull() ?: 1
                 if (x + xSpan > maxX) maxX = x + xSpan
                 if (y + ySpan > maxY) maxY = y + ySpan
             }
        }
        
        if (rowCount == 0) rowCount = if (maxY > 0) maxY else 1
        if (colCount == 0) colCount = if (maxX > 0) maxX else 4
        if (maxX > colCount) colCount = maxX
        if (maxY > rowCount) rowCount = maxY
        
        panel.setGridDimensions(rowCount, colCount)

        val occupied = Array(rowCount) { BooleanArray(colCount) }
        val componentMap = mutableMapOf<String, MutableList<XmlTag>>()
        for (comp in componentChildren) {
             val x = comp.getAttributeValue("X")?.toIntOrNull() ?: 0
             val y = comp.getAttributeValue("Y")?.toIntOrNull() ?: 0
             componentMap.computeIfAbsent("$x,$y") { mutableListOf() }.add(comp)
        }
        
        for (y in 0 until rowCount) {
            for (x in 0 until colCount) {
                val compTags = componentMap["$x,$y"]
                if (occupied.getOrNull(y)?.getOrNull(x) == true && (compTags == null || compTags.isEmpty())) continue
                
                val c = GridBagConstraints()
                c.gridx = x
                c.gridy = y
                c.weightx = 1.0
                c.weighty = 1.0
                c.fill = GridBagConstraints.BOTH
                c.insets = JBUI.insets(1)

                if (compTags != null && compTags.isNotEmpty()) {
                    compTags.sortByDescending { it.getAttributeValue("Visible") != "false" }
                    val firstTag = compTags[0]
                    val xSpan = firstTag.getAttributeValue("XSpan")?.toIntOrNull() ?: 1
                    val ySpan = firstTag.getAttributeValue("YSpan")?.toIntOrNull() ?: 1
                    c.gridwidth = xSpan
                    c.gridheight = ySpan
                    
                    val cellContent: Component
                    val childComp = createComponent(firstTag, visitedForms) ?: createLeafComponent(firstTag)
                    if (compTags.size == 1) {
                         cellContent = childComp
                         registerComponent(firstTag, cellContent)
                    } else {
                         val cellPanel = JPanel()
                         cellPanel.layout = BoxLayout(cellPanel, BoxLayout.Y_AXIS)
                         cellPanel.border = BorderFactory.createLineBorder(JBColor.ORANGE)
                         compTags.forEach { 
                             val comp = createComponentForGridCell(it)
                             registerComponent(it, comp)
                             cellPanel.add(comp)
                         }
                         cellContent = cellPanel
                    }
                    panel.add(cellContent, c)
                    for (dy in 0 until ySpan) {
                        for (dx in 0 until xSpan) {
                            if (y + dy < rowCount && x + dx < colCount) {
                                occupied[y + dy][x + dx] = true
                            }
                        }
                    }
                } else {
                    c.gridwidth = 1
                    c.gridheight = 1
                    panel.add(createPlaceholder(x, y, tag), c)
                }
            }
        }
    }
    
    // Custom JPanel to support drawing highlights over/under children
    private class TransparentHighlightPanel(layout: LayoutManager) : JPanel(layout) {
        var highlightRow = -1
        var highlightCol = -1
        private var rowCount = 0
        private var colCount = 0
        
        fun setGridDimensions(rows: Int, cols: Int) {
            this.rowCount = rows
            this.colCount = cols
        }
        
        fun setHighlight(row: Int, col: Int) {
            if (highlightRow != row || highlightCol != col) {
                highlightRow = row
                highlightCol = col
                repaint()
            }
        }

        override fun paintChildren(g: Graphics) {
            super.paintChildren(g) // Paint components first
            
            if (highlightRow >= 0 || highlightCol >= 0) {
                val layout = layout as? GridBagLayout ?: return
                
                // Use getLayoutDimensions to calculate exact grid lines
                // dimensions[0] = column widths
                // dimensions[1] = row heights
                val dimensions = layout.getLayoutDimensions()
                val origin = layout.getLayoutOrigin()
                val columnWidths = dimensions[0]
                val rowHeights = dimensions[1]
                
                var x = origin.x
                var y = origin.y
                var w = 0
                var h = 0
                
                // Calculate Total Size if needed or specific component location
                // We want to highlight the entire "Strip".
                
                val totalW = columnWidths.sum()
                val totalH = rowHeights.sum()
                
                val g2 = g.create() as Graphics2D
                g2.color = Color(255, 255, 0, 40) // Semi-transparent yellow
                
                if (highlightCol >= 0 && highlightCol < columnWidths.size) {
                    // Calculate X start and Width of the column
                    var colX = origin.x
                    for (i in 0 until highlightCol) {
                        colX += columnWidths[i]
                    }
                    val colW = columnWidths[highlightCol]
                    
                    // Highlight Column Strip (Full Height)
                    g2.fillRect(colX, origin.y, colW, totalH)
                    g2.color = Color(255, 200, 0, 180)
                    g2.stroke = BasicStroke(2f)
                    g2.drawRect(colX, origin.y, colW, totalH)
                    // Reset color for next draw
                    g2.color = Color(255, 255, 0, 40)
                }
                
                if (highlightRow >= 0 && highlightRow < rowHeights.size) {
                    // Calculate Y start and Height of the row
                    var rowY = origin.y
                    for (i in 0 until highlightRow) {
                        rowY += rowHeights[i]
                    }
                    val rowH = rowHeights[highlightRow]
                    
                    // Highlight Row Strip (Full Width)
                    g2.fillRect(origin.x, rowY, totalW, rowH)
                    g2.color = Color(255, 200, 0, 180)
                    g2.stroke = BasicStroke(2f)
                    g2.drawRect(origin.x, rowY, totalW, rowH)
                }
                
                g2.dispose()
            }
        }
    }

    private fun findParentGridLayoutPanelTag(tag: XmlTag): XmlTag? {
        var current = tag.parentTag
        while (current != null) {
            if (current.name == "GridLayoutPanel") return current
            if (current.name == "Form" || current.name == "Body") break
            current = current.parentTag
        }
        return null
    }

    private fun addContainerContextMenu(panel: JComponent, tag: XmlTag) {
        panel.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { handlePopup(e) }
            override fun mouseReleased(e: MouseEvent) { handlePopup(e) }

            private fun handlePopup(e: MouseEvent) {
                if (e.isPopupTrigger) {
                    showContainerContextMenu(e.component as JComponent, tag, e.x, e.y)
                }
            }
        })
    }

    private fun showContainerContextMenu(component: JComponent, tag: XmlTag, x: Int, y: Int, targetTag: XmlTag? = null) {
        val menu = JPopupMenu()

        if (tag.name == "GridLayoutPanel") {
            val addControlItem = JMenuItem("Add Control...")
            addControlItem.addActionListener {
                YigoControlBuilder(project).showAddControlDialog(addControlItem, tag, x, y, component)
            }
            menu.add(addControlItem)

            val addByDEItem = JMenuItem("Add by DataElementKey...")
            addByDEItem.addActionListener {
                YigoControlBuilder(project).showAddByDEDialog(addByDEItem, tag, x, y, component)
            }
            menu.add(addByDEItem)
            menu.addSeparator()

            val itemRow = JMenuItem("Go to RowDefCollection")
            itemRow.addActionListener {
                findChildTag(tag, "RowDefCollection")?.let { navigateToTag(it) }
            }
            menu.add(itemRow)

            val itemCol = JMenuItem("Go to ColumnDefCollection")
            itemCol.addActionListener {
                findChildTag(tag, "ColumnDefCollection")?.let { navigateToTag(it) }
            }
            menu.add(itemCol)
            menu.addSeparator()
        } else if (tag.name == "Grid") {
            val afterColumnKey = if (targetTag?.name == "GridColumn") targetTag.getAttributeValue("Key") else null
            val addColumnItem = JMenuItem(if (afterColumnKey != null) "Add Column After..." else "Add Column...")
            addColumnItem.addActionListener {
                YigoControlBuilder(project).showAddGridColumnDialog(component, tag, afterColumnKey)
            }
            menu.add(addColumnItem)

            val addByDEItem = JMenuItem("Add by DataElementKey...")
            addByDEItem.addActionListener {
                YigoControlBuilder(project).showAddByDEDialog(addByDEItem, tag, containerComponent = component, afterColumnKey = afterColumnKey)
            }
            menu.add(addByDEItem)
            
            val colCollection = tag.findFirstSubTag("GridColumnCollection")
            val allColumns = colCollection?.findSubTags("GridColumn") ?: emptyArray()
            if (allColumns.size > 1) {
                val reorderItem = JMenuItem("批量调整列顺序...", AllIcons.Actions.MoveUp)
                reorderItem.addActionListener {
                    val dialog = YigoColumnReorderDialog(this, tag, targetTag)
                    if (dialog.hasColumns()) {
                        dialog.show()
                    }
                }
                menu.add(reorderItem)
            }

            val hiddenCount = allColumns.count { isColumnHidden(it, tag) }
            if (hiddenCount > 0) {
                val isHiding = shouldHideInvisibleColumns(tag)
                val toggleHideItem = JMenuItem(if (isHiding) "展开全部列 (含 $hiddenCount 列隐藏)" else "收起隐藏列 ($hiddenCount 列)")
                toggleHideItem.addActionListener {
                    setTableHideInvisible(tag, !isHiding)
                }
                menu.add(toggleHideItem)
            }
            menu.addSeparator()
        }

        val itemSearch = JMenuItem("Search in this container...")
        itemSearch.addActionListener {
            searchHandler.ScopeSearchDialog(tag).showDialog()
        }
        menu.add(itemSearch)

        val itemShowOperations = JMenuItem("Show All Operations...")
        itemShowOperations.addActionListener {
            var formTag: XmlTag? = tag
            while (formTag != null && formTag.name != "Form") {
                formTag = formTag.parentTag
            }
            if (formTag != null) {
                searchHandler.OperationsSearchDialog(formTag).showDialog()
            }
        }
        menu.add(itemShowOperations)

        menu.addSeparator()
        val batchDeleteItem = JMenuItem("Batch Delete...")
        batchDeleteItem.addActionListener {
            deleteHandler.showBatchDeleteDialog(tag)
        }
        menu.add(batchDeleteItem)

        if (targetTag != null) {
            val label = if (targetTag.name != "GridColumn") "Control" else "Column"
            val deleteTagItem = JMenuItem("Delete Current $label")
            deleteTagItem.icon = AllIcons.Actions.GC
            deleteTagItem.addActionListener {
                deleteHandler.deleteTagsWithCascade(listOf(targetTag), cascade = false)
            }
            menu.add(deleteTagItem)
            
            val deleteCascadeItem = JMenuItem("Delete Current $label with Cascade")
            deleteCascadeItem.icon = AllIcons.Actions.GC
            deleteCascadeItem.addActionListener {
                deleteHandler.deleteTagsWithCascade(listOf(targetTag), cascade = true)
            }
            menu.add(deleteCascadeItem)
        } else {
            val deleteItem = JMenuItem("Delete Container")
            deleteItem.icon = AllIcons.Actions.GC
            deleteItem.addActionListener {
                deleteHandler.deleteTagsWithCascade(listOf(tag), cascade = false)
            }
            menu.add(deleteItem)
            
            val deleteCascadeItem = JMenuItem("Delete Container with Cascade")
            deleteCascadeItem.icon = AllIcons.Actions.GC
            deleteCascadeItem.addActionListener {
                deleteHandler.deleteTagsWithCascade(listOf(tag), cascade = true)
            }
            menu.add(deleteCascadeItem)
        }

        menu.show(component, x, y)
    }
    
    // Helper search because tag.findFirstSubTag is sometimes not enough if we need recursive? 
    // No, standard subtag is fine for this structure.
    internal fun findChildTag(parent: XmlTag, name: String): XmlTag? {
        var result: XmlTag? = null
        ApplicationManager.getApplication().runReadAction {
            if (parent.isValid) {
                result = parent.findFirstSubTag(name)
            }
        }
        return result
    }
    
    private fun createPlaceholder(x: Int, y: Int, parentTag: XmlTag? = null): JComponent {
        val panel = JPanel()
        panel.background = JBColor(Color(250, 250, 250), Color(43, 43, 43))
        panel.border = BorderFactory.createDashedBorder(JBColor.border(), 1.0f, 3.0f, 3.0f, true)
        panel.toolTipText = "Empty Cell ($x, $y)"
        panel.name = "Placeholder:$x,$y" 

        panel.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) { handlePopup(e) }
            override fun mouseReleased(e: MouseEvent) { handlePopup(e) }

            private fun handlePopup(e: MouseEvent) {
                if (e.isPopupTrigger && parentTag != null) {
                    val p = SwingUtilities.convertPoint(e.component, e.point, tagToComponent[parentTag] ?: e.component)
                    showContainerContextMenu(tagToComponent[parentTag] ?: e.component as JComponent, parentTag, p.x, p.y)
                }
            }
        })

        return panel
    }

    // ===================== Delete Feature =====================
    
    private fun showLeafDeleteMenu(e: MouseEvent, tag: XmlTag) {
        deleteHandler.showLeafDeleteMenu(e, tag)
    }

}

    

