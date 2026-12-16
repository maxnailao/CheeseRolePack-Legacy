package com.cheese.rolepack.client.render;

import com.cheese.rolepack.client.RollAnimState;
import com.cheese.rolepack.role.OtakuRoleData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import io.wifi.starrailexpress.api.data.RoleData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.RenderLayerParent;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.player.PlayerModelPart;

/**
 * 肥宅「肉蛋葱鸡」技能期间的<b>圆球躯干渲染层</b>。
 *
 * <p>配合 {@code OtakuRollPoseMixin}（翻滚时隐藏方正的 {@code body} / {@code jacket} 并让头手脚环抱球体）
 * 与 {@code OtakuRollAnimationMixin}（以躯干球心为旋转中心贴地滚动），在玩家躯干中心位置
 * 使用玩家自身的皮肤躯干贴图（64×64 皮肤的 {@code u=[16..40], v=[20..32]} 连续 360° 环带）
 * 绘制一颗带真实光照法线与受击闪红效果的 3D 圆球；若玩家开启了外套层（{@link PlayerModelPart#JACKET}），
 * 额外包裹一层略大的半透明外套球面（{@code u=[16..40], v=[36..48]}）。</p>
 */
public final class OtakuRollSphereLayer
        extends RenderLayer<AbstractClientPlayer, PlayerModel<AbstractClientPlayer>> {

    /** 模型空间（16px = 1.0F，+Y 向下）下标准躯干盒 y∈[0, 0.75] 的几何中心。 */
    public static final float TORSO_CENTER_Y = 0.375F;

    /** 基础躯干圆球半径（模型空间单位：0.48F ≈ 7.68 像素，直径约 15.4 像素）。 */
    public static final float BODY_RADIUS = 0.48F;

    /** 外套层圆球半径（略大于本体球，模拟原版第二层皮肤浮起厚度）。 */
    private static final float JACKET_RADIUS = 0.505F;

    /** 纬向分段数（从顶极到底极）。 */
    private static final int LAT_SEGMENTS = 14;

    /** 经向分段数（与皮肤躯干环带 24 像素周长对齐，每列精准对应一圈经线）。 */
    private static final int LON_SEGMENTS = 24;

    // 标准 64x64 玩家皮肤躯干 360° 连续环带 UV：右(16..20) → 正面(20..28) → 左(28..32) → 背面(32..40)
    private static final float U_MIN = 16.0F / 64.0F;
    private static final float U_SPAN = 24.0F / 64.0F;
    private static final float BODY_V_MIN = 20.0F / 64.0F;
    private static final float BODY_V_SPAN = 12.0F / 64.0F;
    private static final float JACKET_V_MIN = 36.0F / 64.0F;
    private static final float JACKET_V_SPAN = 12.0F / 64.0F;

    /** 预计算单位球网格顶点/法线（避免每帧重复三角函数运算）。 */
    private static final float[][] UNIT_X = new float[LAT_SEGMENTS + 1][LON_SEGMENTS + 1];
    private static final float[][] UNIT_Y = new float[LAT_SEGMENTS + 1][LON_SEGMENTS + 1];
    private static final float[][] UNIT_Z = new float[LAT_SEGMENTS + 1][LON_SEGMENTS + 1];
    private static final float[] U_COORDS = new float[LON_SEGMENTS + 1];
    private static final float[] V_FRACS = new float[LAT_SEGMENTS + 1];

    static {
        for (int lon = 0; lon <= LON_SEGMENTS; lon++) {
            float t = (float) lon / (float) LON_SEGMENTS;
            U_COORDS[lon] = U_MIN + U_SPAN * t;
        }
        for (int lat = 0; lat <= LAT_SEGMENTS; lat++) {
            float vFrac = (float) lat / (float) LAT_SEGMENTS;
            V_FRACS[lat] = vFrac;
            double theta = Math.PI * vFrac;
            double sinTheta = Math.sin(theta);
            double cosTheta = Math.cos(theta);
            for (int lon = 0; lon <= LON_SEGMENTS; lon++) {
                // phi 从 -30°（右后接缝 u=16）转满 360° 到 330°（u=40）：
                //   u=18 -> 右侧(-X), u=24 -> 正面(-Z), u=30 -> 左侧(+X), u=36 -> 背面(+Z)
                double phi = -Math.PI / 6.0D + (Math.PI * 2.0D * lon) / LON_SEGMENTS;
                UNIT_X[lat][lon] = (float) (-Math.cos(phi) * sinTheta);
                UNIT_Y[lat][lon] = (float) (-cosTheta);
                UNIT_Z[lat][lon] = (float) (-Math.sin(phi) * sinTheta);
            }
        }
    }

    public OtakuRollSphereLayer(RenderLayerParent<AbstractClientPlayer, PlayerModel<AbstractClientPlayer>> parent) {
        super(parent);
    }

    @Override
    public void render(PoseStack poseStack, MultiBufferSource bufferSource, int packedLight,
            AbstractClientPlayer player, float limbSwing, float limbSwingAmount,
            float partialTick, float ageInTicks, float netHeadYaw, float headPitch) {
        if (player.isSpectator() || !isRolling(player)) {
            return;
        }

        Minecraft client = Minecraft.getInstance();
        boolean bodyVisible = !player.isInvisible();
        boolean translucent = !bodyVisible && client.player != null && !player.isInvisibleTo(client.player);
        if (!bodyVisible && !translucent) {
            return;
        }

        ResourceLocation skin = player.getSkin().texture();
        int overlay = LivingEntityRenderer.getOverlayCoords(player, 0.0F);
        int alpha = translucent ? 38 : 255;

        poseStack.pushPose();
        poseStack.translate(0.0F, TORSO_CENTER_Y, 0.0F);

        // 1) 基础躯干球体
        RenderType bodyType = translucent
                ? RenderType.itemEntityTranslucentCull(skin)
                : RenderType.entitySolid(skin);
        renderTexturedSphere(poseStack, bufferSource.getBuffer(bodyType),
                BODY_RADIUS, BODY_V_MIN, BODY_V_SPAN, packedLight, overlay, alpha);

        // 2) 外套第二层皮肤球体（若玩家开启外套显示）
        if (player.isModelPartShown(PlayerModelPart.JACKET)) {
            RenderType jacketType = RenderType.entityTranslucent(skin);
            renderTexturedSphere(poseStack, bufferSource.getBuffer(jacketType),
                    JACKET_RADIUS, JACKET_V_MIN, JACKET_V_SPAN, packedLight, overlay, alpha);
        }

        poseStack.popPose();
    }

    private static void renderTexturedSphere(PoseStack poseStack, VertexConsumer consumer,
            float radius, float vMin, float vSpan, int packedLight, int overlay, int alpha) {
        PoseStack.Pose pose = poseStack.last();
        for (int lat = 0; lat < LAT_SEGMENTS; lat++) {
            float v0 = vMin + vSpan * V_FRACS[lat];
            float v1 = vMin + vSpan * V_FRACS[lat + 1];

            for (int lon = 0; lon < LON_SEGMENTS; lon++) {
                float u0 = U_COORDS[lon];
                float u1 = U_COORDS[lon + 1];

                // 逆时针正面绕序：(lat, lon) -> (lat+1, lon) -> (lat+1, lon+1) -> (lat, lon+1)
                emitVertex(consumer, pose, lat, lon, radius, u0, v0, packedLight, overlay, alpha);
                emitVertex(consumer, pose, lat + 1, lon, radius, u0, v1, packedLight, overlay, alpha);
                emitVertex(consumer, pose, lat + 1, lon + 1, radius, u1, v1, packedLight, overlay, alpha);
                emitVertex(consumer, pose, lat, lon + 1, radius, u1, v0, packedLight, overlay, alpha);
            }
        }
    }

    private static void emitVertex(VertexConsumer consumer, PoseStack.Pose pose,
            int lat, int lon, float radius, float u, float v, int packedLight, int overlay, int alpha) {
        float nx = UNIT_X[lat][lon];
        float ny = UNIT_Y[lat][lon];
        float nz = UNIT_Z[lat][lon];
        consumer.addVertex(pose, nx * radius, ny * radius, nz * radius)
                .setColor(255, 255, 255, alpha)
                .setUv(u, v)
                .setOverlay(overlay)
                .setLight(packedLight)
                .setNormal(pose, nx, ny, nz);
    }

    private static boolean isRolling(Player player) {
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
