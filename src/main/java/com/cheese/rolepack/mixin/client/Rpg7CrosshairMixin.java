package com.cheese.rolepack.mixin.client;

import com.cheese.rolepack.init.ModItems;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * 手持 RPG-7 时隐藏原版与 SRE 准星，纯靠红色镭射瞄准器落点红点瞄准。
 *
 * <p>使用 {@code priority = 1200} + {@link WrapMethod} 包装在 SRE 的
 * {@code InGameHudMixin#tmm$renderCrosshair}（默认 priority 1000）外层，
 * 确保无论在大厅/创造（原版准星）还是局内（SRE 自定义准星）都能稳定隐藏。</p>
 */
@Mixin(value = Gui.class, priority = 1200)
public class Rpg7CrosshairMixin {

    @Shadow
    @Final
    private Minecraft minecraft;

    @WrapMethod(method = "renderCrosshair")
    private void cheeserolepack$hideCrosshairWhenHoldingRpg7(
            GuiGraphics guiGraphics, DeltaTracker deltaTracker, Operation<Void> original) {
        LocalPlayer player = this.minecraft.player;
        if (player != null && !player.isSpectator()
                && (player.getMainHandItem().is(ModItems.RPG7) || player.getOffhandItem().is(ModItems.RPG7))) {
            return;
        }
        original.call(guiGraphics, deltaTracker);
    }
}
