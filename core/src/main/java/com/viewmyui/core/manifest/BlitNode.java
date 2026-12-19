package com.viewmyui.core.manifest;

/**
 * 一次 2D 纹理绘制调用（{@code blit} / {@code blitSprite} / 图集精灵……）。
 *
 * <p>源矩形用<b>纹理像素</b>，目标矩形用<b>界面像素</b>，两者刻意分离——
 * 这是 Minecraft {@code GuiGraphics.blit} 的真实语义，也是还原缩放关系的关键。
 *
 * <p>1.21.1 的精灵图（{@code blitSprite}）在采集时已按约定路径解析成普通纹理，
 * 源矩形就是整张图；缩放语义放在 {@link #scaling()}。
 * 1.20.1 的 manifest 没有这个字段，读出来是 {@link GuiScaling#STRETCH}，
 * 因此同一份编辑器代码可以同时吃两代采集结果。
 *
 * <h2>着色与混合（schema v3 起）</h2>
 * {@link #tint()} 是 ARGB 打包 int，默认 {@code 0xFFFFFFFF}（完全白色、不染色）。
 * Minecraft 把 tint 当"逐通道乘法"：源像素 × tint 颜色 = 最终颜色，
 * 所以 {@code 0x00FFFFFF} 会把画面整体压成黑色、{@code 0xFF8080FF} 会让画面偏暗。
 * {@link #blend()} 当前固定是 {@code "normal"}（源 alpha 叠加），记录字段预留未来拓展。
 */
public record BlitNode(
        String texture,
        int srcX, int srcY, int srcW, int srcH,
        int dstX, int dstY, int dstW, int dstH,
        int z,
        GuiScaling scaling,
        int tint,
        String blend) {

    public static final int NO_TINT = 0xFFFFFFFF;
    public static final String DEFAULT_BLEND = "normal";

    public BlitNode {
        if (scaling == null) {
            scaling = GuiScaling.STRETCH;
        }
        if (tint == 0) {
            tint = NO_TINT;
        }
        if (blend == null) {
            blend = DEFAULT_BLEND;
        }
    }

    /** tint 不是纯白时是否真的需要做着色乘法 */
    public boolean needsTint() {
        return tint != NO_TINT;
    }

    /**
     * 1.20.1 / schema v1 的形态：无缩放 / 着色元数据，按默认值。
     */
    public BlitNode(String texture,
                    int srcX, int srcY, int srcW, int srcH,
                    int dstX, int dstY, int dstW, int dstH,
                    int z) {
        this(texture, srcX, srcY, srcW, srcH, dstX, dstY, dstW, dstH, z,
                GuiScaling.STRETCH, NO_TINT, DEFAULT_BLEND);
    }

    /** schema v2：有 scaling，无 tint。 */
    public BlitNode(String texture,
                    int srcX, int srcY, int srcW, int srcH,
                    int dstX, int dstY, int dstW, int dstH,
                    int z,
                    GuiScaling scaling) {
        this(texture, srcX, srcY, srcW, srcH, dstX, dstY, dstW, dstH, z,
                scaling, NO_TINT, DEFAULT_BLEND);
    }
}
