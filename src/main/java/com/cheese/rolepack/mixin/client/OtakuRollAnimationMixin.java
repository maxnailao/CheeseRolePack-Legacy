package com.cheese.rolepack.mixin.client;

import com.cheese.rolepack.client.OtakuRollSpin;
import com.cheese.rolepack.client.RollAnimState;
import com.cheese.rolepack.client.render.OtakuRollSphereLayer;
import com.cheese.rolepack.role.OtakuRoleData;
import com.mojang.blaze3d.vertex.PoseStack;
import io.wifi.starrailexpress.api.data.RoleData;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 「肉蛋葱鸡」的连续翻滚动画 —— 以<b>圆球躯干几何中心</b>为轴心贴地纯滚动。
 *
 * <h2>旋转中心对齐</h2>
 * <p>{@link Player} 在 {@code LivingEntityRenderer#render} 中的模型空间变换是
 * {@code scale(-1,-1,1) · scale(0.9375) · translate(0,-1.501,0)}，因此躯干球心
 * {@code y_model = 0.375} 在实体空间（脚底为 0，+Y 向上）的高度为
 * {@code (1.501 - 0.375) * 0.9375 ≈ 1.0556} 格。
 * 先把球心平移到原点、缩放并绕世界纯滚四元数旋转，再抬到离地约一倍球半径的高度
 * ({@link #ROLL_GROUND_CENTER_Y})，即可让圆球绕自身质心无偏心贴地翻滚，并自动兼容巨化缩放。</p>
 */
@Mixin(LivingEntityRenderer.class)
public class OtakuRollAnimationMixin {

    /** 躯干球心在实体空间中的高度（相对脚底，单位：格）。 */
    @Unique
    private static final double TORSO_CENTER_Y = (1.501D - OtakuRollSphereLayer.TORSO_CENTER_Y) * 0.9375D;

    /** 滚动时的整体缩放（圆球实际世界半径 ≈ 0.48 * 0.9375 * 1.05 ≈ 0.47 格，外套层 ≈ 0.50 格）。 */
    @Unique
    private static final float ROLL_SCALE = 1.05F;

    /** 翻滚时球心离地高度（约等于外套圆球半径，让圆球刚好贴着地面滚）。 */
    @Unique
    private static final double ROLL_GROUND_CENTER_Y = 0.52D;

    /** 滚动时的轻微起伏幅度（格）：与旋转同周期，增加肉球弹性感。 */
    @Unique
    private static final double ROLL_LIFT = 0.04D;

    @Inject(method = "setupRotations", at = @At("TAIL"), require = 0)
    private void cheeserolepack$rollAnimation(LivingEntity entity, PoseStack poseStack, float ageInTicks,
            float rotationYaw, float partialTick, float scale, CallbackInfo ci) {
        if (!(entity instanceof Player player) || !cheeserolepack$isRolling(player)) {
            return;
        }

        // 把世界坐标系累积的纯滚动四元数 W 经由实体朝向 Y 共轭回局部坐标系：R = Y^-1 · W · Y
        Quaternionf w = OtakuRollSpin.getRotation(player);
        Quaternionf y = new Quaternionf()
                .rotateY((float) Math.toRadians(180.0D - rotationYaw));
        Quaternionf rotation = new Quaternionf(y).conjugate()
                .mul(w)
                .mul(y);

        double phase = Math.toRadians(OtakuRollSpin.getTotalDegrees(player));
        double lift = Math.sin(phase) * ROLL_LIFT;

        // PoseStack 变换从下往上作用于顶点：
        // 1) 把躯干球心移到原点  2) 缩放  3) 绕球心旋转  4) 抬到地面上方一倍半径处
        poseStack.translate(0.0D, ROLL_GROUND_CENTER_Y + lift, 0.0D);
        poseStack.mulPose(rotation);
        poseStack.scale(ROLL_SCALE, ROLL_SCALE, ROLL_SCALE);
        poseStack.translate(0.0D, -TORSO_CENTER_Y, 0.0D);
    }

    @Unique
    private static boolean cheeserolepack$isRolling(Player player) {
        try {
            if (RollAnimState.isRolling(player)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        OtakuRoleData data = RoleData.getNullable(OtakuRoleData.class, player);
        return data != null && data.isRolling();
    }
}
