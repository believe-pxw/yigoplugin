<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# yigo Changelog

## [Unreleased]

## [1.2.2] - 2026-12-24

### Added

- **表格列批量调整顺序 (`YigoColumnReorderDialog`)**：
  - 在 `YigoLayoutPanel` 表格（`Grid`）右键菜单中新增「批量调整列顺序...」入口，支持多选（`Ctrl`/`Shift`）、列表内直接拖拽排序、搜索高亮定位与一键全选匹配、置顶/上移/下移/置底（支持 `Alt` 方向键快捷操作）、一步移到指定列之前/之后、隐藏列一键沉底及还原顺序。
  - 采用最小移动算法在单次 `WriteCommandAction` 中同步重排 `GridColumnCollection` 下的 `GridColumn` 与各 `GridRow` 下的 `GridCell`，支持 `Ctrl + Z` 整体撤销。

### Changed

- **IntelliJ 平台废弃 API 替换**：
  - 将 `YigoLayoutPanel` 与 `OpenIdeaFileRestService` 中的 `FileEditorManager.openFile(VirtualFile, boolean)` 替换为 `FileEditorManager.openEditor(OpenFileDescriptor, boolean)`。
  - 将 `TracRunConfigGenerator` 中的 `ActionsKt.runReadAction` 替换为 `ApplicationManager.getApplication().runReadAction`，消除新版 IDE（2026.x）Plugin Verifier 的废弃 API 警告。

### Fixed

- **修复 `YigoLayoutPanel` 表格列无法拖动换位问题**：
  - 为 `populateWrappedGridTable` 中的 `contentGrid` 绑定 `TableDropHandler`，并将列落点命中逻辑升级为沿组件树深层查找（`SwingUtilities.getDeepestComponentAt`）与相对坐标换算，同时补充同表格归属校验与 `ReadAction` 保护。

## [1.2.1] - 2026-10-13

### Changed

- **Yigo Layout 布局设计器弱视觉指示器统一优化**：
  - 将 `ValueChanged`、`CheckRule`、`DefaultFormulaValue` 三个规则/事件指示器统一为右侧垂直排列（上、中、下固定槽位）的圆点弱视觉方案，必填项仅保留红色背景高亮，极大节省单元格横向空间。

### Fixed

- **Java 方法引用跨 Jar 包检索 (`JavaMethodReference`)**：
  - 扩展 `JavaMethodReference#resolve` 的检索范围，支持优先在项目源码 (`projectScope`) 中查找，未命中时自动回退至全局依赖及外部 Jar 包 (`allScope`)，并修复简写函数在 `ShortNameFunction` 未找到时跳过 `OnlyInUIFunction` 的问题。
- **`Ctrl + F12` 文件结构树展开与去重修复 (`YigoStructureViewFactory`)**：
  - 引入唯一树路径包装值 (`ScopedTreeValue`) 与 `ExpandInfoProvider`，解决 `Ctrl + F12` (`FilteringTreeStructure`) 因相同 `PsiElement` 节点去重剪枝导致「嵌入表单 (Embedded Forms)」无法展开的问题。
  - 修复 `<Grid>` 控件下 `<GridColumnCollection>` 与 `<GridRowCollection>` 的递归解析，完整展开所有 `GridColumn` 和 `GridCell` 节点并支持直接模糊检索。

## [1.2.0] - 2026-09-30

### Added

- **文件业务结构检索 (File Structure / `Ctrl + F12`)**：
  - 针对 Yigo XML 定制专属的业务结构大纲工厂 (`YigoStructureViewFactory`)，深度支持 `Ctrl + F12` 快速搜索弹窗和 `Alt + 7` Structure 视窗。
  - 按照业务语义清晰分类大纲：数据源与对象 (DataSources)、操作与按钮 (OperationCollection)、界面控件 (UI Controls)、嵌入表单 (Embedded Forms)、宏与业务逻辑 (Macros)。
  - **全量跨文件展开嵌入表单 (Embed Form)**：自动识别 `<Embed>` 标签并跨文件提取外部子表单，全量展开其内部包含的所有界面控件及引用的数据源，支持在弹窗中直接搜索子表单字段并一键点击跳转至外部 XML。
  - **全量跨文件展开嵌入数据表 (EmbedTable)**：深度解析 `<EmbedTable>`，跨文件加载外部 DataObject 并展开所有 Column 字段。
  - **四重兜底查找体系**：融合 Index 快速索引、全局 AllScope 索引、当前文件同级目录同名文件检测与全局文件名匹配，确保在 prompt 目录、测试工程或复杂工作空间中 100% 毫秒级命中目标表单与数据对象。
  - **操作集合层级透视**：支持平级与嵌套 `OperationCollection` 的完整层级展示，提供动作公式说明。
  - **DataObject 深度解析**：支持 `DataSource` 下的 `DataObject` 与 `TableCollection` 嵌套解析，全面支持主子表与列字段展示。
- **高级查询标识**：增加高级查询识别与高亮展示。

### Changed

- **Yigo Layout 布局设计器交互优化**：
  - 工具栏 (Toolbar) 支持自适应宽度折叠与“更多”下拉菜单。
  - 优化圆角 Tab 风格按钮，彻底修复文字省略号截断的问题。
  - 表格表头紧凑化展示，支持点击 TableKey 快速跳转定位。
- **Trac 变更信息提取与性能优化**：
  - Cookie 调整为应用级别持久化，优化缓存失效机制。
  - 数据库适配增强，全面兼容 Kingbase（人大金仓）并支持自定义驱动。

### Fixed

- **线程安全性与并发稳定性**：全面接入 `ReadAction`（读锁）保护所有 PSI 读取与遍历逻辑，杜绝并发与异步读取报错。
- **平台 API 兼容性**：替换弃用的 IntelliJ 平台 API，适配新版 IDE 运行规范。

## [1.0.2] - 2025-06-16

### Added

- Initial scaffold created from [IntelliJ Platform Plugin Template](https://github.com/JetBrains/intellij-platform-plugin-template)

[Unreleased]: https://github.com/believe-pxw/yigo/compare/v1.2.2...HEAD
[1.2.2]: https://github.com/believe-pxw/yigo/compare/v1.2.1...v1.2.2
[1.2.1]: https://github.com/believe-pxw/yigo/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/believe-pxw/yigo/compare/v1.0.2...v1.2.0
[1.0.2]: https://github.com/believe-pxw/yigo/commits/v1.0.2
