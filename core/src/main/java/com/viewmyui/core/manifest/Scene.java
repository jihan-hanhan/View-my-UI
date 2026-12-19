package com.viewmyui.core.manifest;

import java.util.List;

/**
 * 一次采集产生的"场景"——可以是 GUI Screen（现有）、3D 模型预览（未来）、
 * HUD Overlay 等。每种 Scene 可以携带不同类型的绘制节点，但都暴露
 * {@link #nodes()} 让合成器一视同仁地渲染。
 *
 * <h3>为何抽象</h3>
 * 之前 manifest 里字段名就叫 {@code screens}，隐含"这个清单只描述 GUI"。
 * 把它升级为多态 Scene 后，同一份 {@link com.viewmyui.core.render.Compositor}
 * 就能按节点类型分派，不必为每种采集物重写一套合成器。
 *
 * <h3>拓展约定</h3>
 * <ul>
 *   <li>JSON 里每个 scene 元素带 {@code kind} 字段，缺省为 {@code "screen"}；</li>
 *   <li>当前只实现了 {@link ScreenScene}；{@code "model"} 等未来类型读取时会被跳过。</li>
 * </ul>
 */
public interface Scene {

    /** 场景类型标识，写在 manifest 的 {@code kind} 里 */
    String kind();

    /** 场景内可合成的绘制节点，按 z 排序 */
    List<BlitNode> nodes();

    /** 场景逻辑宽（GUI 为 guiScale 前尺寸，Model 可按包围盒估算） */
    int width();

    /** 场景逻辑高 */
    int height();

    /** 渲染时的缩放倍率；GUI 取自游戏 guiScale，其他场景默认 1 */
    double guiScale();
}
