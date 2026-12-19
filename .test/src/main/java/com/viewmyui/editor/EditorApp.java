package com.viewmyui.editor;

import com.viewmyui.core.manifest.BlitNode;
import com.viewmyui.core.manifest.ManifestReader;
import com.viewmyui.core.manifest.ScreenScene;
import com.viewmyui.core.manifest.UiManifest;
import com.viewmyui.core.pack.PackResolver;
import com.viewmyui.core.render.Compositor;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.ObservableList;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Point2D;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.*;
import javafx.scene.control.cell.CheckBoxTreeTableCell;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 编辑器：读 manifest + 资源包目录 → 合成 → 显示，并把"每个节点用了精灵图的哪一块"画出来。
 *
 * <p>合成逻辑全在 {@code core}，这里只做显示与交互。
 *
 * <h3>UI 布局（Paint.NET 风格）</h3>
 * <pre>
 * ┌─ 菜单栏 ───────────────────────────────────────────────┐
 * ├─ TOP 工具栏：打开/资源包/对比/导出 | 适应|节点框|像素格 ──┤
 * │                                          [九宫格][边框值] │
 * ├───────────────────────┬─────────────────────────────────┤
 * │                       │ 材质选择区                       │
 * │                       │   历史工作区 / 当前包列表         │
 * │      画布 (Canvas)     ├─────────────────────────────────┤
 * │                       │ 场景                             │
 * │                       │   screenBox 下拉切换             │
 * │                       ├─────────────────────────────────┤
 * │                       │ 控件区（节点可见性）               │
 * │                       │   TreeTable + 可见性 CheckBox     │
 * │                       ├─────────────────────────────────┤
 * │                       │ 图层/纹理预览                     │
 * │                       │   TextureSheet + 调试选项         │
 * ├───────────────────────┴─────────────────────────────────┤
 * │ 状态信息                                    [-][100%][+] │
 * └─────────────────────────────────────────────────────────┘
 * </pre>
 */
public final class EditorApp extends Application {

    private static final int MAX_WATCH_DIRS = 512;

    private final Canvas canvas = new Canvas(1, 1);
    private final TextureSheet sheet = new TextureSheet();
    private final Label sheetInfo = new Label("—");
    private final Label status = new Label("用「打开 manifest」载入采集结果");
    private final Label packsLabel = new Label();
    private final ComboBox<ScreenItem> screenBox = new ComboBox<>();
    private final ComboBox<WorkspaceItem> workspaceBox = new ComboBox<>();
    private final ComboBox<ScaleModeItem> scaleBox = new ComboBox<>();
    private final TreeTableView<NodeRow> table = new TreeTableView<>();
    private final CheckBox gridBox = new CheckBox("节点框");
    private final CheckBox pixelBox = new CheckBox("像素网格");
    private final CheckBox nineSliceBox = new CheckBox("九宫格");
    private final Spinner<Integer> sliceSpinner = new Spinner<>(1, 32, 4);
    private final Slider zoomSlider = new Slider(0.25, 16, 1);
    private final Label zoomLabel = new Label("1.00x");

    /** 用户手动隐藏的节点（不参与合成也不参与 pick） */
    private final Set<BlitNode> hiddenNodes = new HashSet<>();

    private final List<Path> packs = new ArrayList<>();
    private final Map<String, BufferedImage> textureCache = new HashMap<>();

    private List<ScreenScene> screenList = List.of();

    private Stage stage;
    private ScrollPane scrollPane;
    private Path manifestPath;
    private EditorConfig config;
    private UiManifest manifest;
    private ScreenScene scene;
    private BufferedImage composite;
    private WritableImage fxImage;
    private PackResolver resolver = new PackResolver(List.of());

    private BlitNode hovered;
    private BlitNode selected;
    private double zoom = 1;
    private int screenIndex;
    private boolean updatingScreens;
    private boolean updatingTable;
    private boolean updatingWorkspaces;
    private boolean updatingZoom;
    private boolean initialFitDone;
    private int missingCount;
    private List<String> missingTextures = List.of();
    private Set<String> missingSet = Set.of();
    private final Map<BlitNode, TreeItem<NodeRow>> rowItems = new HashMap<>();
    private final Set<String> expandedGroups = new HashSet<>();

    private Thread watchThread;
    /**
     * 监听线程的代次。每次重启递增，旧线程发现代次变化就退出。
     *
     * <p>不能只用一个 {@code watching} 布尔：重启时会先置 false 再置 true，
     * 而旧线程可能正卡在 {@code registerTree} 这类不可中断的目录遍历里，
     * 等它回来时标志已经又变回 true，于是旧线程继续永久存活，和新线程一起重复触发重载。
     */
    private final AtomicInteger watchGeneration = new AtomicInteger();
    /** 当前代次的 WatchService：重启时关掉它，唤醒阻塞在 poll 上的旧线程 */
    private final Object watchLock = new Object();
    private volatile WatchService activeWatchService;

    /** 文件事件合并：同一时刻只允许一个重排在队列里，避免一次保存触发几十次全量合成 */
    private final AtomicBoolean reloadQueued = new AtomicBoolean();
    /** 模态对话框/原生文件选择器的嵌套层数；>0 时把热重载推迟到关闭之后 */
    private int modalDepth;
    /** 有模态窗口时收到的热重载请求，等窗口关闭后再执行一次 */
    private boolean reloadDeferred;

    @Override
    public void start(Stage primaryStage) {
        this.stage = primaryStage;

        BorderPane root = new BorderPane();
        root.setTop(new VBox(buildMenuBar(), buildToolbar()));
        root.setCenter(buildCenter());
        root.setBottom(buildStatusBar());

        // 小屏幕上不要把窗口撑出屏幕外，否则底部状态栏会被任务栏挡住
        javafx.geometry.Rectangle2D screen = javafx.stage.Screen.getPrimary().getVisualBounds();
        double windowWidth = Math.min(1180, screen.getWidth() * 0.94);
        double windowHeight = Math.min(760, screen.getHeight() * 0.92);
        Scene fxScene = new Scene(root, windowWidth, windowHeight);
        installShortcuts(fxScene);
        installDragAndDrop(root);

        primaryStage.setScene(fxScene);
        primaryStage.setTitle("View My UI — Minecraft UI 补丁预览");
        // 从游戏里拉起来时很容易被游戏窗口挡住，先置顶一下再取消
        primaryStage.setAlwaysOnTop(true);
        primaryStage.show();
        primaryStage.toFront();
        primaryStage.requestFocus();
        Platform.runLater(() -> primaryStage.setAlwaysOnTop(false));

        List<String> args = getParameters().getRaw();
        Path initialManifest = null;
        for (int i = 0; i < args.size(); i++) {
            if ("--packs".equals(args.get(i)) && i + 1 < args.size()) {
                for (String dir : args.get(++i).split(";")) {
                    if (!dir.isBlank()) {
                        packs.add(Path.of(dir));
                    }
                }
            } else if (!args.get(i).startsWith("--")) {
                initialManifest = Path.of(args.get(i));
            }
        }
        refreshPacksLabel();
        if (initialManifest != null) {
            load(initialManifest);
        }
        System.out.println("[viewmyui-editor] manifest=" + initialManifest + " packs=" + packs);
    }

    // ---------------------------------------------------------------- 菜单 & 工具栏

    private MenuBar buildMenuBar() {
        // === 文件 ===
        MenuItem openItem = new MenuItem("打开 manifest…");
        openItem.setAccelerator(new KeyCodeCombination(KeyCode.O, KeyCombination.CONTROL_DOWN));
        openItem.setOnAction(e -> chooseManifest());

        MenuItem reloadItem = new MenuItem("热重载");
        reloadItem.setAccelerator(new KeyCodeCombination(KeyCode.F5));
        reloadItem.setOnAction(e -> reload());

        MenuItem exportPngItem = new MenuItem("导出合成图 PNG…");
        exportPngItem.setAccelerator(new KeyCodeCombination(KeyCode.E, KeyCombination.CONTROL_DOWN));
        exportPngItem.setOnAction(e -> exportPng());

        MenuItem exportRefItem = new MenuItem("导出切图参考图…");
        exportRefItem.setOnAction(e -> exportReference());

        Menu fileMenu = new Menu("文件(F)", null, openItem, reloadItem, new SeparatorMenuItem(),
                exportPngItem, exportRefItem);

        // === 视图 ===
        MenuItem fitItem = new MenuItem("适应窗口");
        fitItem.setAccelerator(new KeyCodeCombination(KeyCode.F));
        fitItem.setOnAction(e -> fitToWindow());

        MenuItem zoomInItem = new MenuItem("放大");
        zoomInItem.setAccelerator(new KeyCodeCombination(KeyCode.EQUALS, KeyCombination.CONTROL_DOWN));
        zoomInItem.setOnAction(e -> setZoom(Math.min(16, zoom + 0.5), true));

        MenuItem zoomOutItem = new MenuItem("缩小");
        zoomOutItem.setAccelerator(new KeyCodeCombination(KeyCode.MINUS, KeyCombination.CONTROL_DOWN));
        zoomOutItem.setOnAction(e -> setZoom(Math.max(0.25, zoom - 0.5), true));

        MenuItem zoomResetItem = new MenuItem("100%");
        zoomResetItem.setAccelerator(new KeyCodeCombination(KeyCode.DIGIT0, KeyCombination.CONTROL_DOWN));
        zoomResetItem.setOnAction(e -> setZoom(1.0, true));

        CheckMenuItem gridMenu = new CheckMenuItem("节点框");
        gridMenu.selectedProperty().bindBidirectional(gridBox.selectedProperty());

        CheckMenuItem pixelMenu = new CheckMenuItem("像素网格");
        pixelMenu.selectedProperty().bindBidirectional(pixelBox.selectedProperty());

        CheckMenuItem nineMenu = new CheckMenuItem("九宫格");
        nineMenu.selectedProperty().bindBidirectional(nineSliceBox.selectedProperty());

        Menu viewMenu = new Menu("视图(V)", null, fitItem, zoomInItem, zoomOutItem, zoomResetItem,
                new SeparatorMenuItem(), gridMenu, pixelMenu, nineMenu);

        // === 资源包 ===
        MenuItem packsItem = new MenuItem("管理资源包…");
        packsItem.setOnAction(e -> editPacks());

        MenuItem compareItem = new MenuItem("并排对比…");
        compareItem.setOnAction(e -> comparePacks());

        Menu packsMenu = new Menu("资源包(P)", null, packsItem, compareItem);

        MenuBar menuBar = new MenuBar(fileMenu, viewMenu, packsMenu);
        menuBar.setUseSystemMenuBar(true);
        return menuBar;
    }

    /**
     * TOP 工具栏（高频操作行）：文件组 + 视图组，调试项（九宫格/缩放采样）移到右侧图层面板。
     */
    private HBox buildToolbar() {
        Button open = new Button("打开");
        open.setTooltip(new Tooltip("Ctrl+O"));
        open.setOnAction(e -> chooseManifest());

        Button packButton = new Button("资源包");
        packButton.setOnAction(e -> editPacks());

        Button compare = new Button("对比");
        compare.setOnAction(e -> comparePacks());

        MenuItem compositeItem = new MenuItem("合成图 PNG…  (Ctrl+E)");
        compositeItem.setOnAction(e -> exportPng());
        MenuItem referenceItem = new MenuItem("切图参考图…");
        referenceItem.setOnAction(e -> exportReference());
        MenuButton export = new MenuButton("导出", null, compositeItem, referenceItem);

        Button fit = new Button("适应");
        fit.setOnAction(e -> fitToWindow());

        // 分隔符：左侧文件组 | 右侧视图组
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        HBox toolbar = new HBox(6,
                new Label("文件"), open, packButton, compare, export,
                new Separator(Orientation.VERTICAL),
                spacer,
                new Label("视图"), fit, gridBox, pixelBox);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        toolbar.setPadding(new Insets(4, 10, 4, 10));
        return toolbar;
    }

    private void setZoom(double value, boolean redrawAfter) {
        double clamped = Math.max(0.25, Math.min(16, value));
        zoom = clamped;
        if (Math.abs(zoomSlider.getValue() - clamped) > 1e-6) {
            updatingZoom = true;
            zoomSlider.setValue(clamped);
            updatingZoom = false;
        }
        zoomLabel.setText(String.format("%.2fx", zoom));
        if (redrawAfter) {
            redraw();
        }
    }

    private void setZoom(double value) {
        setZoom(value, false);
    }

    /**
     * 以光标为锚点缩放。
     *
     * <p>关键：setZoom + redraw 会改 canvas 尺寸，ScrollPane 会收到布局请求。
     * 这里立刻 layout ScrollPane 并在同一个事件周期内设置 hvalue/vvalue，
     * 避免 ScrollPane 在下一帧自动 clamp 产生"先跳到 (0,0) 再跳回锚点"的闪烁。
     */
    private void zoomAt(double sceneX, double sceneY, double target) {
        double clamped = Math.max(0.25, Math.min(16, target));
        if (composite == null || scrollPane == null || Math.abs(clamped - zoom) < 1e-9) {
            return;
        }
        double oldZoom = zoom;
        Point2D cursor = scrollPane.sceneToLocal(sceneX, sceneY);
        // 光标对应的画布坐标 = 当前滚动量 + 视口内偏移
        double anchorX = scrollPane.getHvalue() * scrollableWidth() + cursor.getX();
        double anchorY = scrollPane.getVvalue() * scrollableHeight() + cursor.getY();
        double ratio = clamped / oldZoom;

        setZoom(clamped);
        redraw();

        // 立刻 layout ScrollPane，让它算出新的 scrollableWidth/Height
        scrollPane.applyCss();
        scrollPane.layout();
        Point2D now = scrollPane.sceneToLocal(sceneX, sceneY);
        double rangeX = scrollableWidth();
        double rangeY = scrollableHeight();
        // anchorX * ratio = 新 zoom 下锚点的画布坐标
        double targetX = anchorX * ratio - now.getX();
        double targetY = anchorY * ratio - now.getY();
        scrollPane.setHvalue(rangeX > 0 ? Math.max(0, Math.min(1, targetX / rangeX)) : 0);
        scrollPane.setVvalue(rangeY > 0 ? Math.max(0, Math.min(1, targetY / rangeY)) : 0);
    }

    private double scrollableWidth() {
        Bounds viewport = scrollPane.getViewportBounds();
        return Math.max(0, canvas.getWidth() - viewport.getWidth());
    }

    private double scrollableHeight() {
        Bounds viewport = scrollPane.getViewportBounds();
        return Math.max(0, canvas.getHeight() - viewport.getHeight());
    }

    private SplitPane buildCenter() {
        scrollPane = new ScrollPane(new Pane(canvas));
        scrollPane.setPannable(true);
        scrollPane.setFitToWidth(false);
        scrollPane.setFitToHeight(false);

        canvas.setOnMouseMoved(e -> hover(e.getX(), e.getY()));
        canvas.setOnMouseExited(e -> {
            hovered = null;
            redraw();
            updateSheet();
        });
        canvas.setOnMouseClicked(e -> {
            BlitNode hit = pick(e.getX(), e.getY());
            if (hit == null) {
                selected = null;
                updatingTable = true;
                table.getSelectionModel().clearSelection();
                updatingTable = false;
            } else {
                selected = hit;
                selectRow(hit);
            }
            redraw();
            updateSheet();
        });
        canvas.setOnScroll(e -> {
            if (!e.isControlDown() || e.getDeltaY() == 0) {
                return;
            }
            zoomAt(e.getSceneX(), e.getSceneY(), zoom + (e.getDeltaY() > 0 ? 0.5 : -0.5));
            e.consume();
        });

        SplitPane split = new SplitPane(scrollPane, buildRightPanel());
        split.setDividerPositions(0.65);
        return split;
    }

    // ---------------------------------------------------------------- 右侧面板（TitledPane 分段）

    /**
     * Paint.NET 风格右侧面板：多段可折叠 TitledPane。
     * 从上到下：材质选择区 → 场景切换 → 控件区（节点可见性）→ 图层/纹理预览。
     */
    private ScrollPane buildRightPanel() {
        // === 材质选择区 ===
        VBox packSection = buildPackSection();

        // === 场景 ===
        VBox screenSection = buildScreenSection();

        // === 控件区（节点可见性）===
        VBox nodeSection = buildNodeSection();

        // === 图层/纹理预览 ===
        VBox layerSection = buildLayerSection();

        TitledPane packPane = titled("材质选择区", packSection);
        TitledPane screenPane = titled("场景", screenSection);
        TitledPane nodePane = titled("控件区 · 节点可见性", nodeSection);
        TitledPane layerPane = titled("图层 · 纹理预览", layerSection);

        // 默认展开哪些：材质、控件、图层展开；场景如果只有一个就折叠
        screenPane.setExpanded(false);
        packPane.setExpanded(true);
        nodePane.setExpanded(true);
        layerPane.setExpanded(true);

        VBox container = new VBox(2, packPane, screenPane, nodePane, layerPane);
        VBox.setVgrow(nodePane, Priority.NEVER);
        VBox.setVgrow(layerPane, Priority.NEVER);

        ScrollPane scroll = new ScrollPane(container);
        scroll.setFitToWidth(true);
        scroll.setPadding(new Insets(6));
        scroll.setPrefWidth(320);
        scroll.setMinWidth(260);
        return scroll;
    }

    private TitledPane titled(String title, javafx.scene.Node content) {
        TitledPane pane = new TitledPane(title, content);
        pane.setCollapsible(true);
        pane.setAnimated(true);
        return pane;
    }

    private VBox buildPackSection() {
        // 历史工作区下拉
        workspaceBox.setPrefWidth(Double.MAX_VALUE);
        workspaceBox.setPromptText("历史工作区");
        workspaceBox.setTooltip(new Tooltip("记住用过的资源包组合，选中即切换"));
        workspaceBox.valueProperty().addListener((o, old, value) -> {
            if (updatingWorkspaces || value == null || value.packs().equals(packs)) {
                return;
            }
            packs.clear();
            packs.addAll(value.packs());
            refreshPacksLabel();
            persistPacks();
            reload();
            restartWatchers();
        });

        Button manageButton = new Button("管理资源包…");
        manageButton.setMaxWidth(Double.MAX_VALUE);
        manageButton.setOnAction(e -> editPacks());

        packsLabel.setWrapText(true);
        packsLabel.setStyle("-fx-text-fill: #8a8a92; -fx-font-size: 11px;");

        VBox box = new VBox(6,
                new Label("历史工作区"),
                workspaceBox,
                manageButton,
                packsLabel);
        box.setPadding(new Insets(6));
        return box;
    }

    private VBox buildScreenSection() {
        screenBox.setPrefWidth(Double.MAX_VALUE);
        screenBox.valueProperty().addListener((o, old, value) -> {
            if (updatingScreens || value == null) {
                return;
            }
            screenIndex = value.index();
            applyScene();
        });

        VBox box = new VBox(6,
                new Label("当前场景"),
                screenBox);
        box.setPadding(new Insets(6));
        return box;
    }

    private VBox buildNodeSection() {
        // === 节点列表（TreeTable + 可见性 CheckBox）===
        // 第一列：可见性 CheckBox。group 行返回空 cell 让展开箭头独占；叶子行返回 CheckBox。
        TreeTableColumn<NodeRow, Boolean> visibleCol = new TreeTableColumn<>("可见");
        visibleCol.setPrefWidth(38);
        visibleCol.setMinWidth(34);
        visibleCol.setMaxWidth(48);
        visibleCol.setResizable(false);
        visibleCol.setCellValueFactory(data -> {
            NodeRow row = data.getValue().getValue();
            if (row == null || row.group()) {
                return null;
            }
            // 每次被调用时从 hiddenNodes 读最新状态作为初始值
            return new ReadOnlyBooleanWrapper(!hiddenNodes.contains(row.node()));
        });
        // 自定义 cell：group 行返回空，叶子行给一个手动绑定的 CheckBox
        visibleCol.setCellFactory(col -> new TreeTableCell<NodeRow, Boolean>() {
            private final CheckBox checkBox = new CheckBox();

            {
                checkBox.setOnAction(e -> {
                    NodeRow r = getTreeTableRow() == null ? null : getTreeTableRow().getItem();
                    if (r != null && !r.group()) {
                        BlitNode n = r.node();
                        if (checkBox.isSelected()) {
                            hiddenNodes.remove(n);
                        } else {
                            hiddenNodes.add(n);
                        }
                        applyScene();
                    }
                });
            }

            @Override
            protected void updateItem(Boolean item, boolean empty) {
                super.updateItem(item, empty);
                NodeRow row = getTreeTableRow() == null ? null : getTreeTableRow().getItem();
                if (empty || row == null || row.group() || item == null) {
                    setGraphic(null);
                    setText(null);
                } else {
                    checkBox.setSelected(item);
                    setGraphic(checkBox);
                    setText(null);
                }
            }
        });

        TreeTableColumn<NodeRow, String> indexColumn = new TreeTableColumn<>("#");
        indexColumn.setCellValueFactory(data -> {
            NodeRow row = data.getValue().getValue();
            return new ReadOnlyStringWrapper(row == null || row.group()
                    ? "" : String.valueOf(row.index()));
        });
        indexColumn.setPrefWidth(34);
        indexColumn.setMinWidth(28);
        indexColumn.setMaxWidth(48);

        TreeTableColumn<NodeRow, String> textureColumn = new TreeTableColumn<>("纹理");
        textureColumn.setCellValueFactory(data -> {
            NodeRow row = data.getValue().getValue();
            return new ReadOnlyStringWrapper(row == null || !row.group()
                    ? "" : shortName(row.texture()));
        });
        textureColumn.setPrefWidth(100);

        TreeTableColumn<NodeRow, String> posColumn = new TreeTableColumn<>("dst");
        posColumn.setCellValueFactory(data -> {
            NodeRow row = data.getValue().getValue();
            return new ReadOnlyStringWrapper(row == null || row.node() == null ? ""
                    : rect(row.node().dstX(), row.node().dstY(),
                    row.node().dstW(), row.node().dstH()));
        });
        posColumn.setPrefWidth(96);

        table.getColumns().setAll(List.of(visibleCol, indexColumn, textureColumn, posColumn));
        table.setColumnResizePolicy(TreeTableView.CONSTRAINED_RESIZE_POLICY);
        table.setShowRoot(false);
        table.setPlaceholder(new Label("没有节点"));
        table.setRowFactory(view -> new TreeTableRow<>() {
            @Override
            protected void updateItem(NodeRow row, boolean empty) {
                super.updateItem(row, empty);
                if (empty || row == null) {
                    setStyle("");
                } else if (row.group()) {
                    setStyle("-fx-font-weight: bold;"
                            + (missingSet.contains(row.texture()) ? "-fx-text-fill: #e0913c;" : ""));
                } else {
                    setStyle(missingSet.contains(row.texture()) ? "-fx-text-fill: #e0913c;" : "");
                }
            }
        });
        table.getSelectionModel().selectedItemProperty().addListener((o, old, item) -> {
            if (updatingTable || item == null) {
                return;
            }
            NodeRow row = item.getValue();
            if (row == null || row.group()) {
                // 选中分组只做展开/收起，不干扰画布上的当前元素
                return;
            }
            selected = row.node();
            redraw();
            updateSheet();
        });

        // 工具栏：全部显示 / 全部隐藏
        Button showAll = new Button("全部显示");
        showAll.setOnAction(e -> {
            hiddenNodes.clear();
            applyScene();
        });
        Button hideAll = new Button("全部隐藏");
        hideAll.setOnAction(e -> {
            if (scene != null) {
                hiddenNodes.addAll(scene.nodes());
                applyScene();
            }
        });
        HBox row = new HBox(4, showAll, hideAll);

        VBox box = new VBox(4, row, table);
        VBox.setVgrow(table, Priority.ALWAYS);
        box.setPadding(new Insets(6));
        return box;
    }

    private VBox buildLayerSection() {
        Label textureTitle = new Label("源纹理（红框 = 当前元素，蓝框 = 同图其它引用）");
        textureTitle.setStyle("-fx-text-fill: #8a8a92; -fx-font-size: 11px;");

        sheet.setPrefHeight(180);
        sheet.setMinHeight(100);

        sheetInfo.setStyle("-fx-text-fill: #c8c8ce; -fx-font-size: 11px;");
        sheetInfo.setWrapText(true);

        // === 调试选项 ===
        // 「无」= 游戏物理分辨率 1:1；另外两个按逻辑像素合成，用于对照"被压缩后"的样子
        scaleBox.getItems().setAll(
                new ScaleModeItem(Compositor.ScaleMode.NONE, "无（游戏 1:1）"),
                new ScaleModeItem(Compositor.ScaleMode.NEAREST, "直接（最近邻）"),
                new ScaleModeItem(Compositor.ScaleMode.SMOOTH, "平滑（双线性）"));
        scaleBox.getSelectionModel().selectFirst();
        scaleBox.setPrefWidth(Double.MAX_VALUE);
        scaleBox.setTooltip(new Tooltip("「无」按 GUI 缩放的物理分辨率合成，和游戏 1:1；"
                + "最近邻/双线性按逻辑像素合成，用于对照"));

        scaleBox.valueProperty().addListener((o, old, value) -> {
            if (value != null) {
                rerender();
            }
        });

        nineSliceBox.setTooltip(new Tooltip("对发生缩放的节点画 3×3 分割线，标出被拉伸的边与越界源矩形"));
        nineSliceBox.selectedProperty().addListener((o, old, value) -> redraw());
        sliceSpinner.setPrefWidth(70);
        sliceSpinner.setEditable(true);
        sliceSpinner.valueProperty().addListener((o, old, value) -> redraw());

        HBox debugRow = new HBox(8, new Label("缩放采样"), scaleBox);
        HBox nineRow = new HBox(8, nineSliceBox, new Label("边框"), sliceSpinner);

        gridBox.selectedProperty().addListener((o, old, value) -> redraw());
        pixelBox.selectedProperty().addListener((o, old, value) -> redraw());

        Region debugSep = new Region();
        HBox.setHgrow(debugSep, Priority.ALWAYS);

        VBox box = new VBox(6,
                textureTitle,
                sheet,
                sheetInfo,
                new Separator(),
                debugRow,
                nineRow);
        VBox.setVgrow(sheet, Priority.ALWAYS);
        box.setPadding(new Insets(6));
        return box;
    }

    // ---------------------------------------------------------------- 底部状态栏 + 缩放控制

    private HBox buildStatusBar() {
        status.setStyle("-fx-text-fill: #b8b8be;");

        // 左侧：状态信息
        Region leftSpacer = new Region();
        HBox.setHgrow(leftSpacer, Priority.ALWAYS);

        // 右侧：缩放控制
        Button zoomOut = new Button("−");
        zoomOut.setStyle("-fx-font-weight: bold;");
        zoomOut.setPrefSize(28, 22);
        zoomOut.setOnAction(e -> setZoom(Math.max(0.25, zoom - 0.5), true));

        Button zoomReset = new Button("100%");
        zoomReset.setPrefSize(48, 22);
        zoomReset.setOnAction(e -> setZoom(1.0, true));

        Button zoomIn = new Button("+");
        zoomIn.setStyle("-fx-font-weight: bold;");
        zoomIn.setPrefSize(28, 22);
        zoomIn.setOnAction(e -> setZoom(Math.min(16, zoom + 0.5), true));

        zoomSlider.setPrefWidth(150);
        zoomSlider.setBlockIncrement(0.25);
        zoomSlider.setMajorTickUnit(1);
        zoomSlider.setMinorTickCount(3);
        zoomSlider.valueProperty().addListener((o, old, value) -> {
            if (updatingZoom) {
                return;
            }
            setZoom(value.doubleValue(), true);
        });
        zoomLabel.setMinWidth(44);
        zoomLabel.setTooltip(new Tooltip("1.00x = 游戏物理像素 1:1（合成图已按 GUI 缩放放大）"));

        HBox zoomGroup = new HBox(4, zoomOut, zoomReset, zoomSlider, zoomLabel, zoomIn);
        zoomGroup.setAlignment(Pos.CENTER_LEFT);

        HBox bar = new HBox(8, status, leftSpacer, zoomGroup);
        bar.setPadding(new Insets(4, 10, 4, 10));
        bar.setAlignment(Pos.CENTER_LEFT);
        return bar;
    }

    private void installShortcuts(Scene fxScene) {
        // 菜单加速器已覆盖主要快捷键；额外注册 Ctrl+滚轮缩放由 canvas 处理
    }

    private void installDragAndDrop(BorderPane root) {
        root.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles()) {
                e.acceptTransferModes(TransferMode.COPY);
            }
            e.consume();
        });
        root.setOnDragDropped(e -> {
            boolean handled = false;
            boolean packsChanged = false;
            for (File file : e.getDragboard().getFiles()) {
                Path path = file.toPath();
                if (Files.isDirectory(path) && Files.isDirectory(path.resolve("assets"))) {
                    packs.add(0, path);
                    packsChanged = true;
                    handled = true;
                } else if (file.getName().endsWith(".json")) {
                    load(path);
                    handled = true;
                }
            }
            if (packsChanged) {
                refreshPacksLabel();
                persistPacks();
                reload();
                restartWatchers();
            }
            e.setDropCompleted(handled);
            e.consume();
        });
    }

    // ---------------------------------------------------------------- 载入与合成

    private void chooseManifest() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("选择 manifest.json");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("manifest", "*.json"));
        Path initial = manifestPath != null ? manifestPath.getParent() : Path.of(System.getProperty("user.home"));
        if (initial != null && Files.isDirectory(initial)) {
            chooser.setInitialDirectory(initial.toFile());
        }
        File file;
        beginModal();
        try {
            file = chooser.showOpenDialog(stage);
        } finally {
            endModal();
        }
        if (file != null) {
            load(file.toPath());
        }
    }

    private void editPacks() {
        List<Path> updated;
        beginModal();
        try {
            updated = PackDialog.show(stage, packs);
        } finally {
            endModal();
        }
        if (updated.size() == packs.size() && updated.equals(packs)) {
            return;
        }
        packs.clear();
        packs.addAll(updated);
        refreshPacksLabel();
        persistPacks();
        reload();
        restartWatchers();
    }

    /**
     * 同一个 scene 用两套资源包各合成一张，左右并排看补丁改了哪些像素。
     */
    private void comparePacks() {
        if (scene == null) {
            status.setText("先载入 manifest 再对比");
            return;
        }
        CompareDialog.Choice choice;
        beginModal();
        try {
            choice = CompareDialog.show(stage, packs);
        } finally {
            endModal();
        }
        if (choice == null) {
            return;
        }
        try {
            CompareWindow.open(stage, scene, choice.left(), choice.right(), choice.highlight());
        } catch (IOException e) {
            status.setText("对比失败：" + e.getMessage());
        }
    }

    private void load(Path file) {
        manifestPath = file.toAbsolutePath().normalize();
        screenIndex = 0;
        hiddenNodes.clear();
        initialFitDone = false;
        if (config == null) {
            config = EditorConfig.load(manifestPath);
            if (packs.isEmpty()) {
                packs.addAll(config.packs());
            }
            ensureDefaultPack();
            persistPacks();
        }
        reload();
        restartWatchers();
    }

    /**
     * 采集器会把 manifest 用到的纹理快照到同目录的 {@code default/}。
     * 把它作为最低优先级包补上，编辑器打开即可看到画面，不必手动导入原版材质。
     */
    private void ensureDefaultPack() {
        if (manifestPath == null || manifestPath.getParent() == null) {
            return;
        }
        Path snapshot = manifestPath.getParent().resolve("default");
        if (Files.isDirectory(snapshot.resolve("assets")) && !packs.contains(snapshot)) {
            packs.add(snapshot);
        }
    }

    /**
     * 把当前包列表写回配置，并记入历史工作区。
     */
    private void persistPacks() {
        if (config == null) {
            return;
        }
        config.setPacks(packs);
        config.remember(packs);
        config.save();
        refreshWorkspaces();
    }

    private void refreshWorkspaces() {
        updatingWorkspaces = true;
        workspaceBox.getItems().clear();
        if (config != null) {
            for (EditorConfig.Workspace workspace : config.workspaces()) {
                workspaceBox.getItems().add(new WorkspaceItem(workspace.packs()));
            }
        }
        for (WorkspaceItem item : workspaceBox.getItems()) {
            if (item.packs().equals(packs)) {
                workspaceBox.getSelectionModel().select(item);
                break;
            }
        }
        workspaceBox.setDisable(workspaceBox.getItems().isEmpty());
        updatingWorkspaces = false;
    }

    private void reload() {
        // 这次重载已经把最新文件读进来了，延后标记可以清掉，避免关闭对话框后再跑一遍
        reloadDeferred = false;
        if (manifestPath == null) {
            return;
        }
        try {
            manifest = ManifestReader.read(manifestPath);
            // 收集所有 ScreenScene，过滤掉未来的其他 Scene 类型
            List<ScreenScene> list = new ArrayList<>();
            for (com.viewmyui.core.manifest.Scene s : manifest.screens()) {
                if (s instanceof ScreenScene ss) {
                    list.add(ss);
                }
            }
            screenList = List.copyOf(list);
            if (screenList.isEmpty()) {
                status.setText("manifest 里没有任何 screen 场景");
                return;
            }
            screenIndex = Math.min(screenIndex, screenList.size() - 1);
            refreshScreenBox();
            applyScene();
        } catch (IOException | RuntimeException e) {
            status.setText("加载失败：" + e.getMessage());
        }
    }

    private void refreshScreenBox() {
        updatingScreens = true;
        screenBox.getItems().clear();
        for (int i = 0; i < screenList.size(); i++) {
            screenBox.getItems().add(new ScreenItem(i, screenList.get(i).title()));
        }
        screenBox.getSelectionModel().select(Math.min(screenIndex, screenBox.getItems().size() - 1));
        screenBox.setDisable(screenBox.getItems().size() <= 1);
        updatingScreens = false;
    }

    /**
     * 构造一个"过滤后的 Scene"，hiddenNodes 不参与合成。
     * 这样不用改 core 模块就能实现节点可见性开关。
     */
    private com.viewmyui.core.manifest.Scene filteredScene() {
        if (scene == null || hiddenNodes.isEmpty()) {
            return scene;
        }
        final com.viewmyui.core.manifest.Scene original = scene;
        final List<BlitNode> visible = original.nodes().stream()
                .filter(n -> !hiddenNodes.contains(n))
                .toList();
        return new com.viewmyui.core.manifest.Scene() {
            @Override public String kind() { return original.kind(); }
            @Override public List<BlitNode> nodes() { return visible; }
            @Override public int width() { return original.width(); }
            @Override public int height() { return original.height(); }
            @Override public double guiScale() { return original.guiScale(); }
        };
    }

    private void applyScene() {
        if (manifest == null) {
            return;
        }
        String selectedKey = key(selected);
        scene = Scenes.withComputedBounds(screenList.get(screenIndex));
        // 换了 scene 就清空隐藏列表——上一屏的节点在这一屏里不存在
        hiddenNodes.retainAll(scene.nodes());
        resolver = new PackResolver(packs);
        textureCache.clear();

        com.viewmyui.core.manifest.Scene renderScene = filteredScene();
        try {
            composite = new Compositor(resolver, scaleMode()).render(renderScene);
        } catch (IOException e) {
            status.setText("合成失败：" + e.getMessage());
            return;
        }
        fxImage = FxImages.toFx(composite);

        computeMissing();

        // 只要存在 源矩形 ≠ 目标矩形 的节点，三种方式就会画出不同的像素
        boolean scaled = false;
        for (BlitNode node : scene.nodes()) {
            if (node.scaling().type() == com.viewmyui.core.manifest.GuiScaling.Type.NINE_SLICE
                    || node.dstW() != node.srcW() || node.dstH() != node.srcH()) {
                scaled = true;
                break;
            }
        }
        scaleBox.setDisable(!scaled);
        scaleBox.setTooltip(new Tooltip(scaled
                ? "「无」= 按 GUI " + scaleText(Math.max(1, scene.guiScale()))
                + "x 的物理分辨率合成（和游戏一致）；最近邻/双线性 = 按逻辑像素合成，用于对照"
                : "当前场景没有缩放节点，三种方式结果一致"));

        rebuildTable();

        selected = null;
        if (selectedKey != null) {
            for (BlitNode node : scene.nodes()) {
                if (key(node).equals(selectedKey)) {
                    selected = node;
                    selectRow(node);
                    break;
                }
            }
        }
        hovered = null;
        redraw();
        updateSheet();

        if (!initialFitDone) {
            initialFitDone = true;
            Platform.runLater(this::fitIfOverflowing);
        }
    }

    /**
     * 首次载入时如果 2x 放不下就自动缩到能看全，避免一打开只看到左上角。
     */
    private void fitIfOverflowing() {
        if (scene == null || scrollPane == null) {
            return;
        }
        double viewWidth = scrollPane.getViewportBounds().getWidth();
        double viewHeight = scrollPane.getViewportBounds().getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        if (composite.getWidth() * zoom > viewWidth || composite.getHeight() * zoom > viewHeight) {
            fitToWindow();
        }
    }

    private void computeMissing() {
        Set<String> missing = new HashSet<>();
        for (BlitNode node : scene.nodes()) {
            if (resolver.resolve(node.texture()) == null) {
                missing.add(node.texture());
            }
        }
        missingSet = Set.copyOf(missing);
        missingTextures = new ArrayList<>(missing);
        Collections.sort(missingTextures);
        missingCount = missingTextures.size();
    }

    /**
     * 节点列表按纹理分组：一张精灵图下挂所有引用它的节点，找图时不用在几百行里翻。
     */
    private void rebuildTable() {
        Map<String, List<NodeRow>> grouped = new LinkedHashMap<>();
        for (int i = 0; i < scene.nodes().size(); i++) {
            BlitNode node = scene.nodes().get(i);
            grouped.computeIfAbsent(node.texture(), key -> new ArrayList<>())
                    .add(new NodeRow(node.texture(), i, node));
        }

        TreeItem<NodeRow> root = new TreeItem<>();
        rowItems.clear();
        updatingTable = true;
        for (Map.Entry<String, List<NodeRow>> entry : grouped.entrySet()) {
            TreeItem<NodeRow> group = new TreeItem<>(new NodeRow(entry.getKey(), -1, null));
            group.setExpanded(expandedGroups.contains(entry.getKey()));
            group.expandedProperty().addListener((o, old, value) -> {
                if (value) {
                    expandedGroups.add(entry.getKey());
                } else {
                    expandedGroups.remove(entry.getKey());
                }
            });
            for (NodeRow row : entry.getValue()) {
                TreeItem<NodeRow> item = new TreeItem<>(row);
                group.getChildren().add(item);
                rowItems.put(row.node(), item);
            }
            root.getChildren().add(group);
        }
        table.setRoot(root);
        updatingTable = false;
    }

    private Compositor.ScaleMode scaleMode() {
        ScaleModeItem item = scaleBox.getValue();
        return item == null ? Compositor.ScaleMode.NONE : item.mode();
    }

    /**
     * 只换采样方式时重新合成，不重建节点树、不动选中状态。
     */
    private void rerender() {
        if (scene == null) {
            return;
        }
        try {
            composite = new Compositor(resolver, scaleMode()).render(filteredScene());
        } catch (IOException e) {
            status.setText("合成失败：" + e.getMessage());
            return;
        }
        fxImage = FxImages.toFx(composite);
        redraw();
        updateSheet();
    }

    // ---------------------------------------------------------------- 绘制

    private void redraw() {
        if (fxImage == null || scene == null) {
            return;
        }
        // 合成图是物理分辨率（逻辑像素 × guiScale），节点坐标都要先乘 renderScale 才能对上
        double unit = zoom * renderScale();
        double width = composite.getWidth() * zoom;
        double height = composite.getHeight() * zoom;
        canvas.setWidth(width);
        canvas.setHeight(height);

        GraphicsContext g = canvas.getGraphicsContext2D();
        g.clearRect(0, 0, width, height);

        double cell = Math.max(8, zoom * 4);
        for (double y = 0; y < height; y += cell) {
            for (double x = 0; x < width; x += cell) {
                boolean dark = ((int) (x / cell) + (int) (y / cell)) % 2 == 0;
                g.setFill(dark ? Color.rgb(32, 32, 36) : Color.rgb(44, 44, 50));
                g.fillRect(x, y, cell, cell);
            }
        }

        g.setImageSmoothing(false);
        g.drawImage(fxImage, 0, 0, width, height);

        if (pixelBox.isSelected() && zoom >= 3) {
            g.setLineWidth(1);
            g.setStroke(Color.color(1, 1, 1, 0.10));
            for (double x = 0; x <= width; x += zoom) {
                double px = Math.floor(x) + 0.5;
                g.strokeLine(px, 0, px, height);
            }
            for (double y = 0; y <= height; y += zoom) {
                double py = Math.floor(y) + 0.5;
                g.strokeLine(0, py, width, py);
            }
        }

        if (gridBox.isSelected()) {
            g.setLineWidth(1);
            for (BlitNode node : scene.nodes()) {
                if (hiddenNodes.contains(node)) {
                    continue;
                }
                g.setStroke(resolver.resolve(node.texture()) == null
                        ? Color.color(1.0, 0.55, 0.1, 0.75)
                        : Color.color(0.1, 0.6, 1.0, 0.40));
                g.strokeRect(node.dstX() * unit + 0.5, node.dstY() * unit + 0.5,
                        node.dstW() * unit - 1, node.dstH() * unit - 1);
            }
        }

        if (nineSliceBox.isSelected()) {
            drawNineSlice(g);
        }

        BlitNode active = activeNode();
        if (hovered != null && hovered != selected) {
            g.setLineWidth(2);
            g.setStroke(Color.rgb(255, 214, 64));
            g.strokeRect(hovered.dstX() * unit, hovered.dstY() * unit,
                    hovered.dstW() * unit, hovered.dstH() * unit);
        }
        if (active != null) {
            g.setLineWidth(2);
            g.setStroke(active == selected ? Color.rgb(255, 64, 64) : Color.rgb(255, 160, 64));
            g.strokeRect(active.dstX() * unit, active.dstY() * unit,
                    active.dstW() * unit, active.dstH() * unit);
        }

        updateStatus();
    }

    /**
     * 九宫格校验：对发生缩放的节点画 3×3 分割线，中心区就是被拉伸的部分。
     * 源矩形越界时用红框标出——这种节点在游戏里会采样到图外，是补丁最容易踩的坑。
     */
    private void drawNineSlice(GraphicsContext g) {
        Integer value = sliceSpinner.getValue();
        int border = value == null ? 4 : value;
        g.setLineWidth(1);

        for (BlitNode node : scene.nodes()) {
            if (hiddenNodes.contains(node)) {
                continue;
            }
            boolean hasMetadata = node.scaling().type()
                    == com.viewmyui.core.manifest.GuiScaling.Type.NINE_SLICE;
            if (!hasMetadata && node.dstW() == node.srcW() && node.dstH() == node.srcH()) {
                continue;
            }
            BufferedImage texture = texture(node.texture());
            if (texture == null) {
                continue;
            }

            double unit = zoom * renderScale();
            double x = node.dstX() * unit;
            double y = node.dstY() * unit;
            double w = node.dstW() * unit;
            double h = node.dstH() * unit;
            double bxzL;
            double bxzR;
            double byzT;
            double byzB;
            if (hasMetadata) {
                // 1.21.1 精灵图自带真实边框：角块保持源像素，目标里就是 border × 倍率
                bxzL = node.scaling().left() * unit;
                bxzR = node.scaling().right() * unit;
                byzT = node.scaling().top() * unit;
                byzB = node.scaling().bottom() * unit;
            } else {
                // 普通 blit 没有元数据，按「边框占源图的比例」估一个可视分割线
                int bx = Math.max(1, Math.round(border * node.dstW() / (float) node.srcW()));
                int by = Math.max(1, Math.round(border * node.dstH() / (float) node.srcH()));
                bxzL = bx * unit;
                bxzR = bxzL;
                byzT = by * unit;
                byzB = byzT;
            }
            if (w <= bxzL + bxzR || h <= byzT + byzB) {
                continue;
            }

            g.setFill(Color.color(1.0, 0.55, 0.1, 0.10));
            g.fillRect(x + bxzL, y + byzT, w - bxzL - bxzR, h - byzT - byzB);

            g.setStroke(Color.color(0.3, 0.8, 1.0, 0.85));
            g.strokeLine(x + bxzL + 0.5, y, x + bxzL + 0.5, y + h);
            g.strokeLine(x + w - bxzR + 0.5, y, x + w - bxzR + 0.5, y + h);
            g.strokeLine(x, y + byzT + 0.5, x + w, y + byzT + 0.5);
            g.strokeLine(x, y + h - byzB + 0.5, x + w, y + h - byzB + 0.5);

            if (node.srcX() < 0 || node.srcY() < 0
                    || node.srcX() + node.srcW() > texture.getWidth()
                    || node.srcY() + node.srcH() > texture.getHeight()) {
                g.setStroke(Color.color(1.0, 0.25, 0.25, 0.9));
                g.setLineWidth(2);
                g.strokeRect(x + 1, y + 1, Math.max(1, w - 2), Math.max(1, h - 2));
                g.setLineWidth(1);
            }
        }
    }

    private void hover(double px, double py) {
        BlitNode hit = pick(px, py);
        if (hit == hovered) {
            return;
        }
        hovered = hit;
        redraw();
        updateSheet();
    }

    private BlitNode pick(double px, double py) {
        if (scene == null) {
            return null;
        }
        double unit = zoom * renderScale();
        double x = px / unit;
        double y = py / unit;
        BlitNode top = null;
        for (BlitNode node : scene.nodes()) {
            if (hiddenNodes.contains(node)) {
                continue;
            }
            if (x >= node.dstX() && x < node.dstX() + node.dstW()
                    && y >= node.dstY() && y < node.dstY() + node.dstH()) {
                if (top == null || node.z() >= top.z()) {
                    top = node;
                }
            }
        }
        return top;
    }

    private void updateStatus() {
        if (scene == null) {
            return;
        }
        int visibleCount = (int) scene.nodes().stream()
                .filter(n -> !hiddenNodes.contains(n)).count();
        String text = String.format("%d / %d 节点可见 · 缺失纹理 %d 个 · %d×%d（合成 %sx）· %.2fx",
                visibleCount, scene.nodes().size(), missingCount, scene.width(), scene.height(),
                scaleText(renderScale()), zoom);
        status.setText(text);
        if (missingTextures.isEmpty()) {
            status.setTooltip(null);
        } else {
            Tooltip tooltip = new Tooltip("缺失：\n" + String.join("\n", missingTextures));
            tooltip.setStyle("-fx-font-size: 11px;");
            status.setTooltip(tooltip);
        }
    }

    private void updateSheet() {
        BlitNode active = activeNode();
        if (active == null) {
            sheet.clear(scene == null ? "载入 manifest 后显示源纹理" : "悬停或点击画布上的元素");
            sheetInfo.setText("—");
            return;
        }
        BufferedImage texture = texture(active.texture());
        List<BlitNode> references = new ArrayList<>();
        for (BlitNode node : scene.nodes()) {
            if (node.texture().equals(active.texture())) {
                references.add(node);
            }
        }
        sheet.show(texture, active, references);

        PackResolver.Hit hit = resolver.resolveHit(active.texture());
        String origin = hit == null ? "未找到" : name(hit.root());
        int textureWidth = texture == null ? 0 : texture.getWidth();
        int textureHeight = texture == null ? 0 : texture.getHeight();
        sheetInfo.setText(String.format("%s · %d×%d · 来自 %s%nsrc=(%d,%d,%d,%d)  dst=(%d,%d,%d,%d)  z=%d",
                shortName(active.texture()), textureWidth, textureHeight, origin,
                active.srcX(), active.srcY(), active.srcW(), active.srcH(),
                active.dstX(), active.dstY(), active.dstW(), active.dstH(), active.z()));
    }

    private void fitToWindow() {
        if (scene == null || scrollPane == null) {
            return;
        }
        double viewWidth = scrollPane.getViewportBounds().getWidth() - 16;
        double viewHeight = scrollPane.getViewportBounds().getHeight() - 16;
        if (viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        double fit = Math.min(viewWidth / composite.getWidth(), viewHeight / composite.getHeight());
        // 按 0.25 步进取整，既能铺满又不会因为小数缩放把像素拉花
        setZoom(Math.max(0.25, Math.floor(fit * 4) / 4.0), true);
    }

    private void selectRow(BlitNode node) {
        TreeItem<NodeRow> item = rowItems.get(node);
        if (item == null) {
            return;
        }
        updatingTable = true;
        TreeItem<NodeRow> group = item.getParent();
        if (group != null) {
            group.setExpanded(true);
            expandedGroups.add(group.getValue().texture());
        }
        table.getSelectionModel().select(item);
        table.scrollTo(table.getRow(item));
        updatingTable = false;
    }

    private void exportPng() {
        if (composite == null) {
            status.setText("还没有可导出的合成图");
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("导出合成图");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG", "*.png"));
        if (manifestPath != null && manifestPath.getParent() != null) {
            chooser.setInitialDirectory(manifestPath.getParent().toFile());
        }
        chooser.setInitialFileName((scene == null ? "preview" : scene.id()) + ".png");
        File out;
        beginModal();
        try {
            out = chooser.showSaveDialog(stage);
        } finally {
            endModal();
        }
        if (out == null) {
            return;
        }
        try {
            ImageIO.write(composite, "png", out);
            status.setText("已导出 " + out.getAbsolutePath());
        } catch (IOException e) {
            status.setText("导出失败：" + e.getMessage());
        }
    }

    /**
     * 切图参考图：每张精灵图导出一张标注了所有 src 矩形的 PNG，画师直接照着改。
     */
    private void exportReference() {
        if (scene == null) {
            status.setText("先载入 manifest 再导出参考图");
            return;
        }
        DirectoryChooser chooser = new DirectoryChooser();
        chooser.setTitle("选择参考图输出目录");
        if (manifestPath != null && manifestPath.getParent() != null) {
            chooser.setInitialDirectory(manifestPath.getParent().toFile());
        }
        File dir;
        beginModal();
        try {
            dir = chooser.showDialog(stage);
        } finally {
            endModal();
        }
        if (dir == null) {
            return;
        }
        try {
            int count = ReferenceExport.export(dir.toPath(), scene, resolver);
            status.setText("已导出 " + count + " 张参考图 → " + dir.getAbsolutePath());
        } catch (IOException e) {
            status.setText("参考图导出失败：" + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 资源

    private BufferedImage texture(String location) {
        if (textureCache.containsKey(location)) {
            return textureCache.get(location);
        }
        BufferedImage image = null;
        Path file = resolver.resolve(location);
        if (file != null) {
            try {
                image = ImageIO.read(file.toFile());
            } catch (IOException ignored) {
                // 坏图按缺失处理
            }
        }
        textureCache.put(location, image);
        return image;
    }

    private BlitNode activeNode() {
        return selected != null ? selected : hovered;
    }

    /**
     * 合成图相对逻辑像素的倍率。
     *
     * <p>「无」与游戏一致：1 个逻辑像素 = guiScale 个真实像素；另外两种按逻辑像素合成（倍率 1）。
     */
    private double renderScale() {
        if (scene == null) {
            return 1;
        }
        // 1.21.1 的自动 GUI 缩放可能是 2.5，不能再用 int 截断
        return scaleMode() == Compositor.ScaleMode.NONE ? Math.max(1, scene.guiScale()) : 1;
    }

    /** 2 → "2"，2.5 → "2.5"，避免界面上出现 "2.0x" 这种噪音 */
    private static String scaleText(double scale) {
        String text = String.format(java.util.Locale.ROOT, "%.2f", scale);
        text = text.replaceAll("0+$", "").replaceAll("\\.$", "");
        return text.isEmpty() ? "1" : text;
    }

    private void refreshPacksLabel() {
        if (packs.isEmpty()) {
            packsLabel.setText("资源包：未添加（游戏内按 F9 会导出默认材质快照 default/）");
            return;
        }
        packsLabel.setText("资源包：" + packs.stream().map(EditorApp::name)
                .collect(Collectors.joining("  >  ")));
    }

    // ---------------------------------------------------------------- 热重载

    private void restartWatchers() {
        // 代次一变，旧线程即使还在目录遍历里，回到循环时也会自行退出
        int generation = watchGeneration.incrementAndGet();
        WatchService old;
        synchronized (watchLock) {
            old = activeWatchService;
            activeWatchService = null;
        }
        // 关掉旧 service 能立刻唤醒阻塞在 poll 上的旧线程，不必等 500ms 超时
        closeQuietly(old);
        if (watchThread != null) {
            watchThread.interrupt();
            watchThread = null;
        }

        List<Path> roots = new ArrayList<>();
        if (manifestPath != null && manifestPath.getParent() != null) {
            roots.add(manifestPath.getParent());
        }
        roots.addAll(packs);
        if (roots.isEmpty()) {
            return;
        }
        watchThread = new Thread(() -> watchLoop(generation, List.copyOf(roots)), "viewmyui-watch");
        watchThread.setDaemon(true);
        watchThread.start();
    }

    private void watchLoop(int generation, List<Path> roots) {
        AtomicInteger budget = new AtomicInteger(MAX_WATCH_DIRS);
        WatchService service = null;
        try {
            service = FileSystems.getDefault().newWatchService();
            synchronized (watchLock) {
                // 创建期间可能已经被新一轮重启取代，此时直接放弃这个 service
                if (generation != watchGeneration.get()) {
                    closeQuietly(service);
                    return;
                }
                activeWatchService = service;
            }
            for (Path root : roots) {
                registerTree(root, service, budget, 0, generation);
            }
            while (generation == watchGeneration.get()) {
                WatchKey key = service.poll(500, TimeUnit.MILLISECONDS);
                if (key == null) {
                    continue;
                }
                boolean changed = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (generation != watchGeneration.get()) {
                        return;
                    }
                    if (!(key.watchable() instanceof Path dir) || !(event.context() instanceof Path name)) {
                        changed = true;
                        continue;
                    }
                    // 自己写配置不算资源变更，否则每次切换工作区都会多触发一次重载
                    if (name.getFileName().toString().equals(EditorConfig.FILE_NAME)) {
                        continue;
                    }
                    changed = true;
                    Path child = dir.resolve(name);
                    if (Files.isDirectory(child)) {
                        registerTree(child, service, budget, 0, generation);
                    }
                }
                key.reset();
                if (changed) {
                    // 合并连续写入（PS 保存一张图会产生多个事件）
                    Thread.sleep(250);
                    if (generation == watchGeneration.get()) {
                        scheduleReload();
                    }
                }
            }
        } catch (InterruptedException | ClosedWatchServiceException ignored) {
            // 被新一轮监听替换：interrupt 或关闭 service 都会走到这里
        } catch (IOException e) {
            int current = watchGeneration.get();
            Platform.runLater(() -> {
                if (current == watchGeneration.get()) {
                    status.setText("目录监听失败：" + e.getMessage());
                }
            });
        } finally {
            synchronized (watchLock) {
                if (activeWatchService == service) {
                    activeWatchService = null;
                }
            }
            closeQuietly(service);
        }
    }

    /**
     * 把一次重载排到 FX 线程：多个文件事件共用同一个排队标记，
     * 避免保存一张图产生的事件流把 FX 线程淹没在全量合成里。
     */
    private void scheduleReload() {
        if (!reloadQueued.compareAndSet(false, true)) {
            return;
        }
        Platform.runLater(() -> {
            reloadQueued.set(false);
            if (modalDepth > 0) {
                // 模态对话框的嵌套事件循环里不要换场景，等它关掉
                reloadDeferred = true;
                return;
            }
            reload();
        });
    }

    /**
     * 打开模态对话框/原生文件选择器前调用；期间到达的热重载会被推迟。
     */
    private void beginModal() {
        modalDepth++;
    }

    /**
     * 模态窗口关闭后调用。延后的重载用 {@code runLater} 再排一次，
     * 让当前按钮/对话框的回调先跑完（例如资源包列表已经改完）再合成。
     */
    private void endModal() {
        if (modalDepth > 0) {
            modalDepth--;
        }
        if (modalDepth == 0 && reloadDeferred) {
            Platform.runLater(() -> {
                if (modalDepth == 0 && reloadDeferred) {
                    reload();
                }
            });
        }
    }

    private static void closeQuietly(WatchService service) {
        if (service == null) {
            return;
        }
        try {
            service.close();
        } catch (IOException | ClosedWatchServiceException ignored) {
            // 已经关掉了
        }
    }

    private void registerTree(Path root, WatchService service, AtomicInteger budget, int depth, int generation)
            throws IOException {
        if (generation != watchGeneration.get()
                || depth > 8 || budget.get() <= 0 || !Files.isDirectory(root)) {
            return;
        }
        budget.decrementAndGet();
        try {
            root.register(service, StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
        } catch (IOException ignored) {
            return;
        }
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.toList()) {
                if (Files.isDirectory(child)) {
                    registerTree(child, service, budget, depth + 1, generation);
                }
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private static String key(BlitNode node) {
        if (node == null) {
            return null;
        }
        return node.texture() + '|' + node.srcX() + ',' + node.srcY() + ',' + node.srcW() + ',' + node.srcH()
                + '|' + node.dstX() + ',' + node.dstY() + ',' + node.dstW() + ',' + node.dstH()
                + '|' + node.z();
    }

    private static String name(Path path) {
        Path fileName = path.getFileName();
        return fileName == null ? path.toString() : fileName.toString();
    }

    private static String shortName(String texture) {
        int slash = texture.lastIndexOf('/');
        return slash < 0 ? texture : texture.substring(slash + 1);
    }

    private static String rect(int x, int y, int width, int height) {
        return x + "," + y + "," + width + "," + height;
    }

    private record NodeRow(String texture, int index, BlitNode node) {
        boolean group() {
            return node == null;
        }
    }

    private record ScaleModeItem(Compositor.ScaleMode mode, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    private record ScreenItem(int index, String title) {
        @Override
        public String toString() {
            return index + " · " + title;
        }
    }

    private record WorkspaceItem(List<Path> packs) {
        @Override
        public String toString() {
            if (packs.isEmpty()) {
                return "（空）";
            }
            String text = packs.stream().map(EditorApp::name).collect(Collectors.joining(" > "));
            return text.length() > 44 ? text.substring(0, 43) + "…" : text;
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
