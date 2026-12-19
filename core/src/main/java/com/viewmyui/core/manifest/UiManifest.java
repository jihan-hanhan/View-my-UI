package com.viewmyui.core.manifest;

import java.util.List;

/**
 * UI / 物件布局清单。工具的核心产物：把"画什么、画在哪、用哪块纹理、用什么着色"
 * 从"纹理内容"中解耦。
 *
 * <h3>Schema 演进</h3>
 * <ul>
 *   <li>v1（1.20.1）：只有 {@code blit} 节点，无 tint / scaling；顶层数组叫 {@code screens}。</li>
 *   <li>v2（1.21.1）：新增 {@code sprite} / {@code scaling}，{@code guiScale} 升级为 double。</li>
 *   <li>v3（当前）：{@link BlitNode} 加 tint / blend；顶层升级为多态 {@link Scene}，
 *       JSON 同时接受 {@code screens}（兼容）与 {@code scenes}（新写法）。</li>
 * </ul>
 *
 * @param capturedFrom {@code runtime} | {@code static-decompile} | {@code manual}
 */
public record UiManifest(
        int schemaVersion,
        Meta meta,
        List<Scene> scenes) {

    public UiManifest {
        scenes = List.copyOf(scenes);
    }

    /** 向后兼容的别名：v1/v2 时代都叫 screens */
    public List<Scene> screens() {
        return scenes;
    }

    /**
     * @param guiScale 1.21.1 起是 double（自动缩放可能是 2.5），1.20.1 的整数会被原样读入
     */
    public record Meta(
            String minecraft,
            String loader,
            String modId,
            double guiScale,
            String capturedFrom) {
    }
}
