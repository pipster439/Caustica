package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.Window;
import dev.comfyfluffy.caustica.rt.RtComposite;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Renders a non-blocking status banner while RT pipelines compile on the background worker thread,
 * keeping the main loop responsive to window events.
 */
@Mixin(Gui.class)
public abstract class GuiMixin {
	@Shadow
	@Final
	private Minecraft minecraft;

	@WrapOperation(
			method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;applyCursor(Lcom/mojang/blaze3d/platform/Window;)V"))
	private void caustica$extractPipelineCompileBanner(GuiGraphicsExtractor graphics, Window window,
			Operation<Void> original) {
		if (RtComposite.INSTANCE.isWorldPipelineCompiling() && this.minecraft != null && this.minecraft.font != null) {
			String text = RtComposite.INSTANCE.worldPipelineCompileStatusText();
			Font font = this.minecraft.font;
			int textWidth = font.width(text);
			int padX = 10;
			int padY = 6;
			int boxW = textWidth + padX * 2;
			int boxH = font.lineHeight + padY * 2;
			int x = (graphics.guiWidth() - boxW) / 2;
			int y = 14;
			graphics.nextStratum();
			graphics.fill(x, y, x + boxW, y + boxH, 0xCC10141A);
			graphics.fill(x, y, x + boxW, y + 1, 0xFF4FA3FF);
			graphics.fill(x, y + boxH - 1, x + boxW, y + boxH, 0xFF283548);
			graphics.text(font, text, x + padX, y + padY, 0xFFF2F6FC, true);
		}
		original.call(graphics, window);
	}
}
