package com.github.believepxw.yigo.tool

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.psi.xml.XmlTag
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class YigoColumnReorderDialog(
    private val panel: YigoLayoutPanel,
    private val gridTag: XmlTag,
    private val initialSelectedTag: XmlTag? = null
) : DialogWrapper(panel.project, true) {

    private data class ColumnItem(
        val colTag: XmlTag,
        val key: String,
        val caption: String,
        val isHidden: Boolean,
        val icon: Icon?,
        val originalIndex: Int
    ) {
        val displayTitle: String
            get() = caption.ifBlank { key.ifBlank { colTag.name } }

        fun matches(query: String): Boolean {
            if (query.isBlank()) return false
            return key.contains(query, ignoreCase = true) || caption.contains(query, ignoreCase = true)
        }
    }

    private val originalItems = mutableListOf<ColumnItem>()
    private val listModel = DefaultListModel<ColumnItem>()
    private val columnList = JBList(listModel)
    private val searchField = JBTextField()
    private val statusLabel = JLabel()
    private var currentQuery: String = ""

    private lateinit var moveTopBtn: JButton
    private lateinit var moveUpBtn: JButton
    private lateinit var moveDownBtn: JButton
    private lateinit var moveBottomBtn: JButton
    private lateinit var moveRelativeBtn: JButton
    private lateinit var sinkHiddenBtn: JButton
    private lateinit var resetBtn: JButton
    private lateinit var selectMatchesBtn: JButton
    private lateinit var nextMatchBtn: JButton

    init {
        loadColumns()
        val gridTitle = ApplicationManager.getApplication().runReadAction<String> {
            if (gridTag.isValid) panel.getTitle(gridTag) else "Grid"
        }
        title = "批量调整列顺序 - $gridTitle (共 ${originalItems.size} 列)"
        setOKButtonText("应用调整")
        setCancelButtonText("取消")
        init()
        selectInitialItem()
        updateButtonStates()
    }

    fun hasColumns(): Boolean = originalItems.size > 1

    private fun loadColumns() {
        ApplicationManager.getApplication().runReadAction {
            if (!gridTag.isValid) return@runReadAction
            val colCollection = gridTag.findFirstSubTag("GridColumnCollection") ?: return@runReadAction
            val cols = colCollection.findSubTags("GridColumn")

            // Map first-row GridCell by Key so we can show meaningful cell-type icons
            val firstRowCells = gridTag.findFirstSubTag("GridRowCollection")
                ?.findSubTags("GridRow")
                ?.firstOrNull()
                ?.findSubTags("GridCell")
                ?.associateBy { it.getAttributeValue("Key") ?: "" }
                ?: emptyMap()

            cols.forEachIndexed { idx, colTag ->
                val key = colTag.getAttributeValue("Key") ?: ""
                val caption = colTag.getAttributeValue("Caption") ?: ""
                val isHidden = panel.isColumnHidden(colTag, gridTag)
                val cellTag = firstRowCells[key]
                val icon = (if (cellTag != null) panel.getIconForTag(cellTag) else null) ?: panel.getIconForTag(colTag)
                val item = ColumnItem(
                    colTag = colTag,
                    key = key,
                    caption = caption,
                    isHidden = isHidden,
                    icon = icon,
                    originalIndex = idx
                )
                originalItems.add(item)
                listModel.addElement(item)
            }
        }
    }

    private fun selectInitialItem() {
        if (initialSelectedTag == null) return
        val targetKey = ApplicationManager.getApplication().runReadAction<String?> {
            if (initialSelectedTag.isValid) initialSelectedTag.getAttributeValue("Key") else null
        }
        val idx = (0 until listModel.size).firstOrNull { i ->
            val item = listModel.getElementAt(i)
            item.colTag === initialSelectedTag || (!targetKey.isNullOrEmpty() && item.key == targetKey)
        }
        if (idx != null) {
            columnList.selectedIndex = idx
            columnList.ensureIndexIsVisible(idx)
        }
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(JBUI.scale(10), JBUI.scale(8))).apply {
            preferredSize = Dimension(JBUI.scale(680), JBUI.scale(520))
            border = JBUI.Borders.empty(4)
        }

        // 1. Top Search & Quick Select Bar
        val topBar = JPanel(BorderLayout(JBUI.scale(6), 0))
        searchField.emptyText.text = "输入列名或 Key 搜索定位（Enter 跳至下一个）..."
        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = onSearchChanged()
            override fun removeUpdate(e: DocumentEvent?) = onSearchChanged()
            override fun changedUpdate(e: DocumentEvent?) = onSearchChanged()
        })
        searchField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    e.consume()
                    jumpToNextMatch()
                }
            }
        })

        nextMatchBtn = JButton("下一个", AllIcons.Actions.FindForward).apply {
            isFocusable = false
            addActionListener { jumpToNextMatch() }
        }
        selectMatchesBtn = JButton("全选匹配").apply {
            isFocusable = false
            toolTipText = "选中当前所有匹配搜索词的列，便于整批移动"
            addActionListener { selectAllMatches() }
        }

        val searchActions = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(nextMatchBtn)
            add(selectMatchesBtn)
        }

        topBar.add(JLabel(AllIcons.Actions.Search), BorderLayout.WEST)
        topBar.add(searchField, BorderLayout.CENTER)
        topBar.add(searchActions, BorderLayout.EAST)
        root.add(topBar, BorderLayout.NORTH)

        // 2. Center List with Drag-and-Drop Multi-Select Reordering
        columnList.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        columnList.dragEnabled = true
        columnList.dropMode = DropMode.INSERT
        columnList.transferHandler = ListReorderTransferHandler()
        columnList.fixedCellHeight = JBUI.scale(30)
        columnList.cellRenderer = ColumnItemCellRenderer()
        columnList.addListSelectionListener { updateButtonStates() }

        // Keyboard shortcuts: Alt+Up / Alt+Down / Alt+Home / Alt+End
        columnList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (!e.isAltDown) return
                when (e.keyCode) {
                    KeyEvent.VK_UP -> {
                        e.consume()
                        moveSelectedUp()
                    }
                    KeyEvent.VK_DOWN -> {
                        e.consume()
                        moveSelectedDown()
                    }
                    KeyEvent.VK_HOME -> {
                        e.consume()
                        moveSelectedToTop()
                    }
                    KeyEvent.VK_END -> {
                        e.consume()
                        moveSelectedToBottom()
                    }
                }
            }
        })

        val scrollPane = JBScrollPane(columnList)
        root.add(scrollPane, BorderLayout.CENTER)

        // 3. Right Action Buttons Panel
        val btnPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.emptyLeft(4)
        }

        val btnWidth = JBUI.scale(136)
        val btnHeight = JBUI.scale(30)
        fun createActionButton(text: String, icon: Icon? = null, tooltip: String? = null, action: () -> Unit): JButton {
            return JButton(text, icon).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                horizontalAlignment = SwingConstants.LEFT
                maximumSize = Dimension(btnWidth, btnHeight)
                preferredSize = Dimension(btnWidth, btnHeight)
                toolTipText = tooltip
                isFocusable = false
                addActionListener { action() }
            }
        }

        moveTopBtn = createActionButton("置顶", AllIcons.Actions.MoveToTopLeft, "将选中列移到最前面 (Alt+Home)") { moveSelectedToTop() }
        moveUpBtn = createActionButton("上移", AllIcons.Actions.MoveUp, "将选中列上移一位 (Alt+↑)") { moveSelectedUp() }
        moveDownBtn = createActionButton("下移", AllIcons.Actions.MoveDown, "将选中列下移一位 (Alt+↓)") { moveSelectedDown() }
        moveBottomBtn = createActionButton("置底", AllIcons.Actions.MoveToBottomLeft, "将选中列移到最后面 (Alt+End)") { moveSelectedToBottom() }
        moveRelativeBtn = createActionButton("移到指定列...", AllIcons.Actions.Forward, "将选中列一步移到某列之前或之后") { moveSelectedRelativeToColumn() }
        sinkHiddenBtn = createActionButton("隐藏列沉底", AllIcons.Actions.ListFiles, "将所有隐藏列统一移至末尾，保持相对顺序") { sinkHiddenColumnsToBottom() }
        resetBtn = createActionButton("还原顺序", AllIcons.Actions.Rollback, "恢复为打开弹窗时的初始顺序") { resetOrder() }

        btnPanel.add(moveTopBtn)
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(6)))
        btnPanel.add(moveUpBtn)
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(6)))
        btnPanel.add(moveDownBtn)
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(6)))
        btnPanel.add(moveBottomBtn)
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(12)))
        btnPanel.add(JSeparator(SwingConstants.HORIZONTAL).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(btnWidth, JBUI.scale(2))
        })
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(12)))
        btnPanel.add(moveRelativeBtn)
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(12)))
        btnPanel.add(JSeparator(SwingConstants.HORIZONTAL).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(btnWidth, JBUI.scale(2))
        })
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(12)))
        btnPanel.add(sinkHiddenBtn)
        btnPanel.add(Box.createVerticalStrut(JBUI.scale(6)))
        btnPanel.add(resetBtn)
        btnPanel.add(Box.createVerticalGlue())

        root.add(btnPanel, BorderLayout.EAST)

        // 4. Bottom Status / Hint Bar
        statusLabel.font = JBUI.Fonts.smallFont()
        statusLabel.foreground = JBColor.GRAY
        root.add(statusLabel, BorderLayout.SOUTH)

        return root
    }

    override fun getPreferredFocusedComponent(): JComponent = columnList

    private fun onSearchChanged() {
        currentQuery = searchField.text.trim()
        columnList.repaint()
        if (currentQuery.isNotEmpty()) {
            val firstIdx = (0 until listModel.size).firstOrNull { listModel.getElementAt(it).matches(currentQuery) }
            if (firstIdx != null) {
                columnList.ensureIndexIsVisible(firstIdx)
            }
        }
        updateButtonStates()
    }

    private fun jumpToNextMatch() {
        if (currentQuery.isBlank() || listModel.size == 0) return
        val startIdx = (columnList.leadSelectionIndex + 1).coerceAtLeast(0)
        for (offset in 0 until listModel.size) {
            val idx = (startIdx + offset) % listModel.size
            if (listModel.getElementAt(idx).matches(currentQuery)) {
                columnList.selectedIndex = idx
                columnList.ensureIndexIsVisible(idx)
                return
            }
        }
    }

    private fun selectAllMatches() {
        if (currentQuery.isBlank()) return
        val matchedIndices = (0 until listModel.size).filter { listModel.getElementAt(it).matches(currentQuery) }
        if (matchedIndices.isNotEmpty()) {
            columnList.selectedIndices = matchedIndices.toIntArray()
            columnList.ensureIndexIsVisible(matchedIndices.first())
        }
    }

    private fun moveSelectedUp() {
        val indices = columnList.selectedIndices
        if (indices.isEmpty()) return
        val newIndices = IntArray(indices.size)
        val occupied = mutableSetOf<Int>()
        for (i in indices.indices) {
            val idx = indices[i]
            if (idx > 0 && !occupied.contains(idx - 1)) {
                val item = listModel.getElementAt(idx)
                val prev = listModel.getElementAt(idx - 1)
                listModel.setElementAt(item, idx - 1)
                listModel.setElementAt(prev, idx)
                newIndices[i] = idx - 1
                occupied.add(idx - 1)
            } else {
                newIndices[i] = idx
                occupied.add(idx)
            }
        }
        applySelection(newIndices)
    }

    private fun moveSelectedDown() {
        val indices = columnList.selectedIndices
        if (indices.isEmpty()) return
        val lastIdx = listModel.size - 1
        val newIndices = IntArray(indices.size)
        val occupied = mutableSetOf<Int>()
        for (i in indices.indices.reversed()) {
            val idx = indices[i]
            if (idx < lastIdx && !occupied.contains(idx + 1)) {
                val item = listModel.getElementAt(idx)
                val next = listModel.getElementAt(idx + 1)
                listModel.setElementAt(item, idx + 1)
                listModel.setElementAt(next, idx)
                newIndices[i] = idx + 1
                occupied.add(idx + 1)
            } else {
                newIndices[i] = idx
                occupied.add(idx)
            }
        }
        applySelection(newIndices)
    }

    private fun moveSelectedToTop() {
        val indices = columnList.selectedIndices
        if (indices.isEmpty()) return
        moveSelectedToDropIndex(0)
    }

    private fun moveSelectedToBottom() {
        val indices = columnList.selectedIndices
        if (indices.isEmpty()) return
        moveSelectedToDropIndex(listModel.size)
    }

    private fun moveSelectedToDropIndex(dropIndex: Int) {
        val indices = columnList.selectedIndices
        if (indices.isEmpty()) return
        val selectedSet = indices.toSet()

        val selectedItems = mutableListOf<ColumnItem>()
        val remainingItems = mutableListOf<ColumnItem>()
        for (i in 0 until listModel.size) {
            val item = listModel.getElementAt(i)
            if (i in selectedSet) selectedItems.add(item) else remainingItems.add(item)
        }

        var adjustedIndex = dropIndex
        for (idx in indices) {
            if (idx < dropIndex) adjustedIndex--
        }
        adjustedIndex = adjustedIndex.coerceIn(0, remainingItems.size)

        val rebuilt = ArrayList<ColumnItem>(listModel.size)
        rebuilt.addAll(remainingItems.subList(0, adjustedIndex))
        rebuilt.addAll(selectedItems)
        rebuilt.addAll(remainingItems.subList(adjustedIndex, remainingItems.size))

        replaceModel(rebuilt)
        val newIndices = IntArray(selectedItems.size) { adjustedIndex + it }
        applySelection(newIndices)
    }

    private fun moveSelectedRelativeToColumn() {
        val indices = columnList.selectedIndices
        if (indices.isEmpty()) return
        val selectedSet = indices.toSet()

        val remainingWithDisplay = mutableListOf<Pair<ColumnItem, String>>()
        for (i in 0 until listModel.size) {
            if (i !in selectedSet) {
                val item = listModel.getElementAt(i)
                val suffix = if (item.key.isNotEmpty() && item.key != item.displayTitle) " (${item.key})" else ""
                val hiddenMark = if (item.isHidden) " [隐藏]" else ""
                remainingWithDisplay.add(item to "#${i + 1} ${item.displayTitle}$suffix$hiddenMark")
            }
        }
        if (remainingWithDisplay.isEmpty()) return

        val remainingItems = remainingWithDisplay.map { it.first }
        val targetListModel = DefaultListModel<Pair<Int, String>>()
        remainingWithDisplay.forEachIndexed { idx, pair -> targetListModel.addElement(idx to pair.second) }

        val targetList = JBList(targetListModel).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            selectedIndex = 0
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val pair = value as? Pair<*, *>
                    return super.getListCellRendererComponent(list, pair?.second ?: value, index, isSelected, cellHasFocus)
                }
            }
        }

        val filterField = JBTextField().apply {
            emptyText.text = "输入关键字过滤目标列..."
            document.addDocumentListener(object : DocumentListener {
                private fun filter() {
                    val q = text.trim()
                    targetListModel.clear()
                    remainingWithDisplay.forEachIndexed { idx, pair ->
                        if (q.isEmpty() || pair.first.matches(q)) {
                            targetListModel.addElement(idx to pair.second)
                        }
                    }
                    if (targetListModel.size > 0) {
                        targetList.selectedIndex = 0
                    }
                }
                override fun insertUpdate(e: DocumentEvent?) = filter()
                override fun removeUpdate(e: DocumentEvent?) = filter()
                override fun changedUpdate(e: DocumentEvent?) = filter()
            })
        }

        val beforeRadio = JRadioButton("移到该列之前")
        val afterRadio = JRadioButton("移到该列之后", true)
        ButtonGroup().apply {
            add(beforeRadio)
            add(afterRadio)
        }

        val form = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            preferredSize = Dimension(JBUI.scale(400), JBUI.scale(300))
            val north = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                add(JLabel("已选 ${indices.size} 列，选择目标参照列："), BorderLayout.NORTH)
                add(filterField, BorderLayout.CENTER)
            }
            add(north, BorderLayout.NORTH)
            add(JBScrollPane(targetList), BorderLayout.CENTER)
            val radioRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(10), 0)).apply {
                isOpaque = false
                add(beforeRadio)
                add(afterRadio)
            }
            add(radioRow, BorderLayout.SOUTH)
        }

        val result = JOptionPane.showConfirmDialog(
            contentPanel,
            form,
            "移到指定列",
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE
        )
        if (result != JOptionPane.OK_OPTION) return

        val chosen = targetList.selectedValue ?: return
        val targetPosInRemaining = chosen.first

        val selectedItems = indices.map { listModel.getElementAt(it) }
        val insertPos = if (beforeRadio.isSelected) targetPosInRemaining else targetPosInRemaining + 1

        val rebuilt = ArrayList<ColumnItem>(listModel.size)
        rebuilt.addAll(remainingItems.subList(0, insertPos))
        rebuilt.addAll(selectedItems)
        rebuilt.addAll(remainingItems.subList(insertPos, remainingItems.size))

        replaceModel(rebuilt)
        val newIndices = IntArray(selectedItems.size) { insertPos + it }
        applySelection(newIndices)
    }

    private fun sinkHiddenColumnsToBottom() {
        val visible = mutableListOf<ColumnItem>()
        val hidden = mutableListOf<ColumnItem>()
        for (i in 0 until listModel.size) {
            val item = listModel.getElementAt(i)
            if (item.isHidden) hidden.add(item) else visible.add(item)
        }
        if (hidden.isEmpty() || visible.isEmpty()) return

        val selectedTags = columnList.selectedValuesList.map { it.colTag }.toSet()
        val rebuilt = ArrayList<ColumnItem>(listModel.size).apply {
            addAll(visible)
            addAll(hidden)
        }
        replaceModel(rebuilt)

        val newIndices = rebuilt.mapIndexedNotNull { idx, item ->
            if (item.colTag in selectedTags) idx else null
        }.toIntArray()
        if (newIndices.isNotEmpty()) {
            applySelection(newIndices)
        } else {
            updateButtonStates()
        }
    }

    private fun resetOrder() {
        val selectedTags = columnList.selectedValuesList.map { it.colTag }.toSet()
        replaceModel(originalItems)
        val newIndices = originalItems.mapIndexedNotNull { idx, item ->
            if (item.colTag in selectedTags) idx else null
        }.toIntArray()
        if (newIndices.isNotEmpty()) {
            applySelection(newIndices)
        } else {
            updateButtonStates()
        }
    }

    private fun replaceModel(items: List<ColumnItem>) {
        listModel.clear()
        items.forEach { listModel.addElement(it) }
    }

    private fun applySelection(indices: IntArray) {
        columnList.selectedIndices = indices
        if (indices.isNotEmpty()) {
            columnList.ensureIndexIsVisible(indices.first())
            if (indices.size > 1) {
                columnList.ensureIndexIsVisible(indices.last())
            }
        }
        updateButtonStates()
    }

    private fun countChangedPositions(): Int {
        var changed = 0
        for (i in 0 until listModel.size) {
            if (listModel.getElementAt(i).originalIndex != i) changed++
        }
        return changed
    }

    private fun updateButtonStates() {
        val indices = columnList.selectedIndices
        val hasSelection = indices.isNotEmpty()
        val size = listModel.size
        val changedCount = countChangedPositions()
        val hasHidden = originalItems.any { it.isHidden }
        val hasVisible = originalItems.any { !it.isHidden }

        val canMoveUp = hasSelection && (0 until indices.size).any { i ->
            val idx = indices[i]
            idx > 0 && (i == 0 || indices[i - 1] != idx - 1)
        }
        val canMoveDown = hasSelection && (indices.indices.reversed()).any { i ->
            val idx = indices[i]
            idx < size - 1 && (i == indices.lastIndex || indices[i + 1] != idx + 1)
        }

        moveTopBtn.isEnabled = canMoveUp
        moveUpBtn.isEnabled = canMoveUp
        moveDownBtn.isEnabled = canMoveDown
        moveBottomBtn.isEnabled = canMoveDown
        moveRelativeBtn.isEnabled = hasSelection && indices.size < size
        sinkHiddenBtn.isEnabled = hasHidden && hasVisible
        resetBtn.isEnabled = changedCount > 0

        val matchCount = if (currentQuery.isNotBlank()) {
            (0 until size).count { listModel.getElementAt(it).matches(currentQuery) }
        } else 0
        nextMatchBtn.isEnabled = matchCount > 0
        selectMatchesBtn.isEnabled = matchCount > 0

        val matchInfo = if (currentQuery.isNotBlank()) " · 匹配 $matchCount 列" else ""
        statusLabel.text = "已选 ${indices.size} 列 · 位置变动 $changedCount 列$matchInfo（支持 Ctrl/Shift 多选与直接拖拽排序，应用后支持 Ctrl+Z 一次性撤销）"
        isOKActionEnabled = changedCount > 0
    }

    override fun doOKAction() {
        val newOrder = (0 until listModel.size).map { listModel.getElementAt(it).colTag }
        super.doOKAction()
        applyReorderToXml(newOrder)
    }

    private fun applyReorderToXml(desiredColumns: List<XmlTag>) {
        if (desiredColumns.size <= 1) return

        ApplicationManager.getApplication().invokeLater {
            if (panel.project.isDisposed) return@invokeLater
            panel.isBatchUpdating = true
            try {
                WriteCommandAction.runWriteCommandAction(panel.project, "Batch Reorder Grid Columns", null, Runnable {
                    if (!gridTag.isValid) return@Runnable
                    val colCollection = gridTag.findFirstSubTag("GridColumnCollection") ?: return@Runnable
                    val validDesiredCols = desiredColumns.filter { it.isValid && it.parentTag == colCollection }
                    if (validDesiredCols.size <= 1) return@Runnable

                    // 1. Minimal-move reorder for <GridColumn>
                    val desiredKeys = validDesiredCols.mapNotNull { it.getAttributeValue("Key")?.takeIf { k -> k.isNotEmpty() } }
                    reorderTagsMinimally(colCollection, "GridColumn", validDesiredCols)

                    // 2. Minimal-move reorder for <GridCell> in each <GridRow>
                    val rowCollection = gridTag.findFirstSubTag("GridRowCollection")
                    if (rowCollection != null) {
                        for (row in rowCollection.findSubTags("GridRow")) {
                            val cellByKey = row.findSubTags("GridCell")
                                .associateBy { it.getAttributeValue("Key") ?: "" }
                            val desiredCells = desiredKeys.mapNotNull { key -> cellByKey[key] }
                            if (desiredCells.size > 1) {
                                reorderTagsMinimally(row, "GridCell", desiredCells)
                            }
                        }
                    }
                })

                ApplicationManager.getApplication().runReadAction {
                    if (gridTag.isValid) {
                        panel.refreshComponent(gridTag)
                    }
                }
            } finally {
                panel.isBatchUpdating = false
            }
        }
    }

    /**
     * Reorders direct child tags with [childTagName] under [container] into [desiredOrder]
     * using minimal anchor-based moves, preserving untouched sibling nodes, comments, and formatting.
     */
    private fun reorderTagsMinimally(container: XmlTag, childTagName: String, desiredOrder: List<XmlTag>) {
        if (desiredOrder.isEmpty()) return

        var anchor: XmlTag? = null
        for (target in desiredOrder) {
            if (!target.isValid || target.parentTag != container) continue

            if (anchor == null) {
                val currentFirst = container.findSubTags(childTagName).firstOrNull()
                if (currentFirst == null || currentFirst === target) {
                    anchor = target
                } else {
                    val copy = target.copy() as XmlTag
                    val added = container.addBefore(copy, currentFirst) as XmlTag
                    target.delete()
                    anchor = added
                }
            } else {
                val nextSameTag = findNextSiblingTag(anchor, childTagName)
                if (nextSameTag === target) {
                    anchor = target
                } else {
                    val copy = target.copy() as XmlTag
                    val added = container.addAfter(copy, anchor) as XmlTag
                    target.delete()
                    anchor = added
                }
            }
        }
    }

    private fun findNextSiblingTag(tag: XmlTag, expectedName: String): XmlTag? {
        var sibling = tag.nextSibling
        while (sibling != null) {
            if (sibling is XmlTag && sibling.name == expectedName) {
                return sibling
            }
            sibling = sibling.nextSibling
        }
        return null
    }

    // --- List Drag & Drop TransferHandler ---
    private inner class ListReorderTransferHandler : TransferHandler() {
        private val localFlavor = DataFlavor(IntArray::class.java, "YigoColumnIndices")

        override fun getSourceActions(c: JComponent?): Int = MOVE

        override fun createTransferable(c: JComponent?): Transferable {
            val indices = columnList.selectedIndices
            return object : Transferable {
                override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(localFlavor)
                override fun isDataFlavorSupported(flavor: DataFlavor?): Boolean = flavor == localFlavor
                override fun getTransferData(flavor: DataFlavor?): Any = indices
            }
        }

        override fun canImport(support: TransferSupport): Boolean {
            return support.isDrop && support.component === columnList && support.isDataFlavorSupported(localFlavor)
        }

        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            val dropLocation = support.dropLocation as? JList.DropLocation ?: return false
            moveSelectedToDropIndex(dropLocation.index)
            return true
        }
    }

    // --- Custom Cell Renderer ---
    private inner class ColumnItemCellRenderer : ListCellRenderer<ColumnItem> {
        private val rowPanel = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = JBUI.Borders.empty(3, 8)
            isOpaque = true
        }
        private val indexLabel = JLabel().apply {
            font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.smallFont().size)
            horizontalAlignment = SwingConstants.RIGHT
            preferredSize = Dimension(JBUI.scale(30), JBUI.scale(20))
        }
        private val mainLabel = JLabel().apply {
            font = JBUI.Fonts.label()
            iconTextGap = JBUI.scale(6)
        }
        private val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
        }
        private val movedLabel = JLabel().apply {
            font = JBUI.Fonts.smallFont()
        }
        private val hiddenBadge = JLabel("[隐藏]").apply {
            font = JBUI.Fonts.smallFont()
            foreground = JBColor(Color(150, 155, 165), Color(130, 135, 145))
        }

        init {
            val leftWrap = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(indexLabel, BorderLayout.WEST)
                add(mainLabel, BorderLayout.CENTER)
            }
            rightPanel.add(movedLabel)
            rightPanel.add(hiddenBadge)
            rowPanel.add(leftWrap, BorderLayout.CENTER)
            rowPanel.add(rightPanel, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(
            list: JList<out ColumnItem>,
            value: ColumnItem,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            val isMatched = currentQuery.isNotBlank() && value.matches(currentQuery)
            val isMoved = value.originalIndex != index

            rowPanel.background = when {
                isSelected -> list.selectionBackground
                isMatched -> JBColor(Color(255, 248, 214), Color(74, 66, 38))
                else -> list.background
            }

            indexLabel.text = String.format("%02d", index + 1)
            indexLabel.foreground = if (isSelected) list.selectionForeground else JBColor.GRAY

            val keyPart = if (value.key.isNotEmpty() && value.key != value.displayTitle) {
                "  (${value.key})"
            } else {
                ""
            }
            mainLabel.icon = value.icon
            mainLabel.text = "${value.displayTitle}$keyPart"
            mainLabel.foreground = when {
                isSelected -> list.selectionForeground
                value.isHidden -> JBColor(Color(140, 145, 155), Color(130, 135, 145))
                else -> list.foreground
            }

            movedLabel.isVisible = isMoved
            if (isMoved) {
                movedLabel.text = "原 #${value.originalIndex + 1}"
                movedLabel.foreground = if (isSelected) {
                    list.selectionForeground
                } else {
                    JBColor(Color(33, 115, 220), Color(105, 170, 245))
                }
            }

            hiddenBadge.isVisible = value.isHidden
            if (value.isHidden) {
                hiddenBadge.foreground = if (isSelected) {
                    list.selectionForeground
                } else {
                    JBColor(Color(150, 155, 165), Color(130, 135, 145))
                }
            }

            return rowPanel
        }
    }
}
