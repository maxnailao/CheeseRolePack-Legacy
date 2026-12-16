package com.cheese.rolepack.mixin.client;

import com.cheese.rolepack.client.RollAnimState;
import com.cheese.rolepack.role.OtakuRoleData;
import io.wifi.starrailexpress.api.data.RoleData;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.PlayerModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 滚动时的「圆球躯干 + 环抱四肢」姿势。
 *
 * <ul>
 *   <li>翻滚期间隐藏原版方正躯干（{@code body} 与 {@link PlayerModel#jacket}），
 *       改由 {@link com.cheese.rolepack.client.render.OtakuRollSphereLayer} 在躯干中心绘制带皮肤贴图的 3D 圆球；</li>
 *   <li>将头、双臂、双腿的位置与角度微调至贴合圆球外表面（低头收下巴、双臂抱球、双腿微收），避免四肢陷入球体内部；</li>
 *   <li>由于同款皮肤的所有玩家共用同一个 {@link PlayerModel} 实例，每次 {@code setupAnim} 入口处
 *       都会把上次翻滚改过的部位坐标恢复到初始 {@link PartPose}，确保不影响其它玩家或结束后的正常渲染。</li>
 * </ul>
 */
@Mixin(HumanoidModel.class)
public class OtakuRollPoseMixin {

    /** 标记该模型实例上一次 setupAnim 是否被翻滚逻辑改过部位偏移。 */
    @Unique
    private boolean cheeserolepack$modifiedForRoll = false;

    @Inject(method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V",
            at = @At("HEAD"), require = 0)
    private void cheeserolepack$restoreInitialOffsets(LivingEntity entity, float limbSwing, float limbSwingAmount,
            float ageInTicks, float netHeadYaw, float headPitch, CallbackInfo ci) {
        if (!this.cheeserolepack$modifiedForRoll) {
            return;
        }
        HumanoidModel<?> model = (HumanoidModel<?>) (Object) this;
        cheeserolepack$restorePosition(model.head);
        cheeserolepack$restorePosition(model.hat);
        cheeserolepack$restorePosition(model.body);
        cheeserolepack$restorePosition(model.rightArm);
        cheeserolepack$restorePosition(model.leftArm);
        cheeserolepack$restorePosition(model.rightLeg);
        cheeserolepack$restorePosition(model.leftLeg);
        if (!entity.isSpectator()) {
            model.body.visible = true;
            if (model instanceof PlayerModel<?> playerModel && entity instanceof Player p) {
                playerModel.jacket.visible = p.isModelPartShown(PlayerModelPart.JACKET);
            }
        }
        this.cheeserolepack$modifiedForRoll = false;
    }

    // 注意描述符必须写泛型擦除后的版本：HumanoidModel<T extends LivingEntity>
    // 的 setupAnim 真实描述符是 (Lnet/minecraft/world/entity/LivingEntity;FFFFF)V。
    @Inject(method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V",
            at = @At("TAIL"), require = 0)
    private void cheeserolepack$curlPose(LivingEntity entity, float limbSwing, float limbSwingAmount,
            float ageInTicks, float netHeadYaw, float headPitch, CallbackInfo ci) {
        if (!(entity instanceof Player player) || !cheeserolepack$isRolling(player)) {
            return;
        }
        HumanoidModel<?> model = (HumanoidModel<?>) (Object) this;
        this.cheeserolepack$modifiedForRoll = true;

        // 隐藏方正躯干与外套，由 OtakuRollSphereLayer 绘制圆球躯干
        model.body.visible = false;
        model.body.xRot = 0.0F;
        model.body.yRot = 0.0F;
        model.body.zRot = 0.0F;
        if (model instanceof PlayerModel<?> playerModel) {
            playerModel.jacket.visible = false;
        }

        // 头部贴合在圆球顶部（球心 y=6px，半径 7.68px，球顶约 y=-1.68px），略微低头收下巴
        model.head.x = 0.0F;
        model.head.y = -1.2F;
        model.head.z = -1.2F;
        model.head.xRot = 0.35F;
        model.head.yRot = 0.0F;
        model.head.zRot = 0.0F;
        model.hat.copyFrom(model.head);

        // 双臂移到圆球两侧表面并向前环抱肚皮（外扩避免穿模进球体内部）
        model.rightArm.x = -7.6F;
        model.rightArm.y = 3.8F;
        model.rightArm.z = -0.8F;
        model.rightArm.xRot = -1.05F;
        model.rightArm.yRot = -0.45F;
        model.rightArm.zRot = 0.25F;

        model.leftArm.x = 7.6F;
        model.leftArm.y = 3.8F;
        model.leftArm.z = -0.8F;
        model.leftArm.xRot = -1.05F;
        model.leftArm.yRot = 0.45F;
        model.leftArm.zRot = -0.25F;

        // 双腿紧贴圆球下缘向前微收
        model.rightLeg.x = -3.0F;
        model.rightLeg.y = 12.6F;
        model.rightLeg.z = -1.2F;
        model.rightLeg.xRot = -1.15F;
        model.rightLeg.yRot = 0.22F;
        model.rightLeg.zRot = 0.12F;

        model.leftLeg.x = 3.0F;
        model.leftLeg.y = 12.6F;
        model.leftLeg.z = -1.2F;
        model.leftLeg.xRot = -1.15F;
        model.leftLeg.yRot = -0.22F;
        model.leftLeg.zRot = -0.12F;
    }

    @Unique
    private static void cheeserolepack$restorePosition(ModelPart part) {
        if (part == null) {
            return;
        }
        PartPose initial = part.getInitialPose();
        part.x = initial.x;
        part.y = initial.y;
        part.z = initial.z;
    }

    @Unique
    private static boolean cheeserolepack$isRolling(Player player) {
        // 优先用服务端广播的动画状态（这样别人也看得见）；本地玩家再兜底读职业数据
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
