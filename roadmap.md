# Minecraft 模组 UI 补丁预览器 — 技术路线图

> **目标**：让材质包 / UI 补丁作者在**不启动游戏、不反复重载资源包**的前提下，按游戏内的真实布局拼接并预览模组 UI。
> 当前定向（2026-12-19）：技术栈全 Java；**Minecraft 1.20.1 + Forge** 与 **Minecraft 1.21.1 + NeoForge** 共用同一份 `core` / `editor`。

---

## 1. 架构与硬约束

```
 forge (1.20.1) ──┐                  ┌── editor (JavaFX)
                  ├──→ core ←───────┤
 1211/forge (1.21.1) ──┘                  └── core 合成 + CLI 无头导出
```

| 模块 | 职责 | 形态 |
|---|---|---|
| `core` | manifest 解析 / 资源包叠加 / 九宫格计算 / 合成出 `BufferedImage` | 纯 Java，**零 Minecraft 依赖**（硬约束） |
| `forge` | 1.20.1 采集：Mixin 拦 `innerBlit`；F9 落盘；F10 拉起编辑器 | Forge 薄壳 |
| `1211/forge` | 1.21.1 采集：额外覆盖 `blitSprite` / atlas sprite；v2 manifest | NeoForge 薄壳 |
| `editor` | JavaFX 独立进程：画布、图层树、缩放采样、九宫格校验、对比、热重载 | 独立进程，内嵌在模组 jar 里 |

**核心产物不是截图，而是 UI Manifest**：把「画什么、画在哪、用什么纹理的哪一块」从纹理内容里解耦，换任意资源包都能立即预览。

---

## 2. 不变量（写代码时不能打破的坑）

下面这些是实机踩出来的硬约束，不是可选偏好。

### 2.1 进程模型

- 编辑器**必须是独立进程**（JavaFX 抢 GL 上下文 / 触发游戏自动暂停）；模组只负责 `ProcessBuilder` 拉起。
- 模组侧处理 stdout/stderr，管道缓冲满会让子进程假死；显式 `directory(...)` 指定工作目录；用 `Process.isAlive()` + 锁文件防重复启动。
- 通信通道：manifest 走「文件 + `WatchService`」——零依赖、跨版本零维护、崩溃可恢复；反向指令按需加 `127.0.0.1` HTTP，不提前建设。

### 2.2 Mixin 注册（Forge 1.20.1）

Forge 1.20.1 不认 `mods.toml` 的 `[[mixins]]`，两种声明方式都是静默忽略：

- **dev 环境**：`runs { client { args '--mixin', 'viewmyui.mixins.json' } }`
- **正式 jar**：`jar { manifest { attributes(['MixinConfigs': 'viewmyui.mixins.json']) } }`

**不引入 MixinGradle、不用 refmap**：1.17+ 只混淆成员名，`@Inject` 同时写官方名与 SRG 名即可（例：`innerBlit` / `m_280444_`）。

### 2.3 采集帧边界

用 `TickEvent.RenderTickEvent.START` 清空，**不是** `new GuiGraphics` 构造器——模组会在渲染中途再 `new GuiGraphics`，中途清帧会把 HUD 之外的内容整段清掉。采集器始终记录「最后一帧」，按 F9 立刻落盘，不需要开始/结束两段热键。

### 2.4 热键

`KeyMapping.consumeClick()` 在 GUI 打开时收不到按键。改监听 `InputEvent.Key`（原始按键，不受界面拦截），取 `action == GLFW_PRESS`，延迟到下一个 `ClientTickEvent.END` 执行。键位仍取自 `KeyMapping`（玩家可在「选项 → 控制」改绑）；`KeyBindsScreen` 中跳过，避免改键时误触发。

### 2.5 缩放采样

编辑器默认档按 `guiScale` 物理分辨率合成画布：1 逻辑像素 = `guiScale` 屏幕像素，32×32 源图到 16 逻辑像素在 GUI 2x 下自然 1:1，与游戏逐像素一致。

残留缩放**必须手写 GL 最近邻**：`sx = floor((dx + 0.5) * srcW / dstW)`，不要用 `AffineTransformOp(TYPE_NEAREST_NEIGHBOR)`——32→10 / 32→20 这类非整数倍下它会在某些边界差一个 texel。

### 2.6 编辑器分发

编辑器（含四平台 JavaFX）内嵌在模组 jar 的 `META-INF/viewmyui/editor/`；查找顺序：

1. `-Dviewmyui.editor=<路径>`（调试覆盖）
2. 环境变量 `VIEWMYUI_EDITOR`
3. **jar 内嵌解压后**（带内容哈希的版本目录，避免升模组覆盖运行中进程）
4. `<gameDir>/viewmyui/editor`（手动外置）

解压只走 `getResourceAsStream(...)`，不猜模组 jar 的磁盘路径（Forge 可能挂在 union filesystem）；先写临时目录再原子改名，崩溃 / 双开不留半个 `lib/`。

### 2.7 热重载线程安全

WatchService 监听线程重启时**不能只靠一个布尔标志**（旧线程可能正卡在不可中断的目录遍历里，回来时看到标志又变回 true 就继续存活）：

- 用 `AtomicInteger watchGeneration` 代次令牌，每次重启递增，旧线程在循环、事件处理、递归注册各处检查代次退出。
- 关掉旧的 `WatchService` 唤醒阻塞在 `poll` 上的旧线程，不必等 500ms 超时。
- 文件事件合并：`AtomicBoolean reloadQueued`，保存一张图产生的事件风暴不会把 FX 线程淹没在全量合成里。
- 模态窗口保护：`showAndWait()` 期间到达的热重载推迟到窗口关闭后再跑一次，避免嵌套事件循环里重建场景。

---

## 3. Manifest Schema

### v1（1.20.1 采集器）

```jsonc
{
  "schemaVersion": 1,
  "meta": { "minecraft": "1.20.1", "guiScale": 3, "window": [854, 480] },
  "screens": [{
    "id": "...", "size": [320, 240],
    "nodes": [{
      "type": "blit",
      "texture": "examplemod:textures/gui/main.png",
      "src": [0, 0, 8, 8],       // 纹理像素
      "dst": [10, 10, 8, 8],     // 界面像素
      "tint": "#FFFFFFFF", "blend": "normal", "z": 0
    }]
  }]
}
```

### v2（1.21.1 采集器，向下兼容 v1）

- `guiScale` 改为 **double**（自动缩放常见 2.5）。
- 精灵图节点写 `type: "sprite"` + `sprite` 名 + `scaling`（`stretch` / `tile` / `nine_slice`），`Compositor` 新增九块绘制与 tile 裁剪平铺。
- 画布按 `ceil(width × guiScale)` 放大。

---

## 4. 当前状态（2026-12-19）

### ✅ 已完成

| 模块 | 说明 |
|---|---|
| 1.20.1 采集 | `GuiGraphics.innerBlit` + `RenderTickEvent.START` 帧边界，F9 落盘 v1 manifest |
| 1.21.1 采集 | 额外覆盖 `blitSprite`（整图 / 局部）与 `blit(..., TextureAtlasSprite)`，v2 manifest |
| 编辑器 | JavaFX：画布 / 树状节点表 / 源纹理面板 / 资源包优先级 / 自由缩放（0.25–16）/ 九宫格校验 / 并排对比 + 洋红差异高亮 / 切图参考图导出 / 热重载 / 模态窗口保护 |
| 默认材质快照 | F9 把 manifest 引用的纹理流式快照到 `viewmyui/default/assets/`（标准资源包结构），编辑器自动挂为最低优先级 |
| 工作区记忆 | `editor-config.json` 记录包列表 + 最近 12 组历史工作区（下拉切换） |
| 编辑器内嵌分发 | 模组 jar 带编辑器 + 四平台 JavaFX，首次 F10 自解压启动 |
| 双版本构建 / CI | `./gradlew build` 一次出两个模组；`build-1201.yml` / `build-1211.yml` 独立 workflow |
| CLI 无头模式 | `--export`（导出 PNG）、`--compare`（并排对比）、`--references`（切图参考图） |

### ⚠️ 已知限制

| 项 | 影响 |
|---|---|
| `enableScissor` 未采集 | 裁剪会影响可见性，1.20.1 / 1.21.1 都未覆盖 |
| 非 `GuiGraphics` 自绘路径 | 极少数模组自己绑纹理 + `RenderSystem`，采集不到 |
| Tint / Blend 颜色 | manifest 未记录，编辑器看到的是未着色版本 |
| Linux ARM / Windows ARM | JavaFX 17/21 在 Maven Central 上不发布，需用外置编辑器 |
| 缩放采样（残留） | 非整数倍按 GL 规则手写最近邻，仍有极少见边界差异需实机抽检 |

---

## 5. 下一步（按优先级）

1. **资源包元信息**：读 `pack.mcmeta` 的 `pack_format` 提示版本不匹配；支持一个包继承另一个包。落在 `editor` + `core`。
2. **1.21.1 实机抽检**：用真实模组界面（如 TFC 1.21.1）确认 sprite / nine_slice 采集与游戏看到的画面一致。
3. **enableScissor 采集**：补进两个采集器 Mixin。

模组侧始终保持薄壳，以上全部收口在 `core` / `editor`。

---

## 6. 暂不做的事（明确边界）

- 静态分析降级路径（jar → Vineflower → 解析 `blit` 常量）——没有运行环境时再做，不是当前瓶颈。
- 状态机（normal / hover / pressed）与动画纹理（`.mcmeta` animation）——收益低，优先保持 MVP 简洁。
- 字体渲染近似预览——成本不低，大多数补丁不会改字体。
- 游戏内半透明 Overlay 对比——几十行能做，但玩家诉求远弱于离线预览 + 并排对比。
- jpackage 自带 runtime（降级为可选优化，内嵌分发已够用）。
- 不做 UI 自动重绘、不做模组汉化、不追求覆盖所有模组。
