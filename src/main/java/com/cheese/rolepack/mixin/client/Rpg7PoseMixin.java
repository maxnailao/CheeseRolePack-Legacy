package com.cheese.rolepack.mixin.client;

import com.cheese.rolepack.client.RollAnimState;
import com.cheese.rolepack.init.ModItems;
import com.cheese.rolepack.role.OtakuRoleData;
import io.wifi.starrailexpress.api.data.RoleData;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * RPG-7 第三人称<b>双手肩扛准直握持</b>姿势。
 *
 * <p>SRE 的 {@code BipedEntityModelMixin#holdGun}（面向左轮单手手枪）会把持枪手臂向内扭转
 * {@code -0.3 rad}（约 17.2°）并下压 {@code +0.1 rad}，且副手垂落。
 * 这在长筒 RPG-7 上会导致炮管斜指侧前方，与激光束方向严重脱节。</p>
 *
 * <p>本 Mixin 以更高优先级（{@code priority = 1200}）在 {@link HumanoidModel#setupAnim} 尾部覆盖：</p>
 * <ul>
 *   <li><b>主手（握主握把）</b>：{@code yRot = head.yRot}、{@code xRot = -PI/2 + head.xRot}、{@code zRot = 0}，
 *       零偏角严格对齐视线中心，使第三人称 RPG-7 炮管与激光器红线完全平行一致；</li>
 *   <li><b>副手（托护木/副握把）</b>：向前并向内自然托扶炮管前中段，形成双手肩扛持筒姿势。</li>
 * </ul>
 */
@Mixin(value = HumanoidModel.class, priority = 1200)
public class Rpg7PoseMixin {

    @Inject(method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V",
            at = @At("TAIL"), require = 0)
    private void cheeserolepack$twoHandedRpg7Pose(LivingEntity entity, float limbSwing, float limbSwingAmount,
            float ageInTicks, float netHeadYaw, float headPitch, CallbackInfo ci) {
        if (!(entity instanceof Player player) || cheeserolepack$isOtakuRolling(player)) {
            return;
        }
        boolean holdingMain = player.getMainHandItem().is(ModItems.RPG7);
        boolean holdingOff = !holdingMain && player.getOffhandItem().is(ModItems.RPG7);
        if (!holdingMain && !holdingOff) {
            return;
        }

        HumanoidModel<?> model = (HumanoidModel<?>) (Object) this;
        boolean rightHanded = player.getMainArm() == HumanoidArm.RIGHT;
        boolean holdingRight = (holdingMain == rightHanded);

        ModelPart primaryArm = holdingRight ? model.rightArm : model.leftArm;
        ModelPart supportArm = holdingRight ? model.leftArm : model.rightArm;

        float headYaw = model.head.yRot;
        float headPitchRad = model.head.xRot;

        // 主手严格对准视线中心（去掉 SRE 左轮的 -0.3F 内拧与 +0.1F 下压）
        primaryArm.yRot = headYaw;
        primaryArm.xRot = -Mth.HALF_PI + headPitchRad;
        primaryArm.zRot = 0.0F;

        // 副手抬起并向内跨托护木/副握把，实现贴合炮身的双手握持
        supportArm.yRot = headYaw + (holdingRight ? 0.68F : -0.68F);
        supportArm.xRot = -Mth.HALF_PI + headPitchRad + 0.06F;
        supportArm.zRot = holdingRight ? -0.10F : 0.10F;
    }

    @Unique
    private static boolean cheeserolepack$isOtakuRolling(Player player) {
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
