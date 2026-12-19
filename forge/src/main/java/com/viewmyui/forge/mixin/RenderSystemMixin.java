package com.viewmyui.forge.mixin;

import com.viewmyui.forge.capture.BlitRecorder;
import net.minecraft.client.renderer.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 捕获 {@code RenderSystem.setShaderColor(r,g,b,a)} 的调用。
 *
 * <p>Minecraft 用它设置全局的着色乘数——后续所有 {@code blit} 都会对源像素做
 * {@code src * color / 255} 的乘法。GUI 中 tinted sprite（按钮按下变色、进度条等）
 * 全靠这个方法驱动。采集器把每次设进去的 ARGB 存进每个节点，编辑器才能还原。
 *
 * <p>{@code require = 0}：若版本升级导致描述符变化，宁可静默失效也不要让游戏崩。
 */
@Mixin(RenderSystem.class)
public class RenderSystemMixin {

    @Inject(
            method = {
                    "setShaderColor(FFFF)V",
                    "m_166984_(FFFF)V"
            },
            at = @At("HEAD"),
            require = 0
    )
    private static void viewmyui$captureShaderColor(float r, float g, float b, float a, CallbackInfo ci) {
        BlitRecorder.INSTANCE.setShaderColor(r, g, b, a);
    }
}
