package com.cheese.rolepack.client.render;

import com.cheese.rolepack.content.entity.ClaymoreMineEntity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * 阔剑地雷的<b>轻量级战术透视</b>渲染器。
 *
 * <p>相比旧版把 Blockbench 模型拆出 ~911 条 4px 纯红粗线（远处糊成一团严重挡视野），
 * 新版只画 ~28 条语义清晰的细半透明线：</p>
 * <ul>
 *   <li>立式微弧阔剑雷体 + 双支架腿（橙红色，2.0px，距离渐隐）；</li>
 *   <li>2 条与实际判定完全一致的裁切激光线 + 末端小十字标记（一眼看清朝向与危险区）；</li>
 *   <li>视线看向地雷且在 20 格内时，正上方柔和淡入无黑底迷你标签「阔剑地雷」。</li>
 * </ul>
 */
public final class ClaymoreMineOutlineRenderer {

    private static final Component LABEL = Component.translatable("overlay.cheeserolepack.claymore_mine");

    /** 阔剑主体配色：柔和警戒橙红（不刺眼，且与反人员地雷的琥珀橙清晰区分）。 */
    private static final float BODY_R = 1.0F;
    private static final float BODY_G = 0.28F;
    private static final float BODY_B = 0.22F;

    /** 透视激光线配色：偏柔淡红，提示朝向与触发范围而不抢主视野。 */
    private static final float LASER_R = 1.0F;
    private static final float LASER_G = 0.36F;
    private static final float LASER_B = 0.30F;

    /** 迷你标签文字色（柔珊瑚红）。 */
    private static final int LABEL_RGB = 0xFF6B5B;

    private ClaymoreMineOutlineRenderer() {
    }

    /** 注册到 {@code WorldRenderEvents.AFTER_TRANSLUCENT}。 */
    public static void render(WorldRenderContext context) {
        Minecraft client = Minecraft.getInstance();
        if (client.player == null || client.level == null) {
            return;
        }
        MultiBufferSource consumers = context.consumers();
        PoseStack matrices = context.matrixStack();
        Level level = context.world();
        if (consumers == null || matrices == null || level == null) {
            return;
        }
        if (!MineOutlineRenderHelper.canSeeMineOutline(client)) {
            return;
        }

        Camera camera = context.camera();
        Vec3 cameraPos = camera.getPosition();
        VertexConsumer builder = null;
        List<ClaymoreMineEntity> visibleMines = null;

        for (ClaymoreMineEntity mine : level.getEntitiesOfClass(ClaymoreMineEntity.class,
                client.player.getBoundingBox().inflate(MineOutlineRenderHelper.MAX_RENDER_DISTANCE))) {
            if (!mine.isArmed()) {
                continue;
            }
            double distSqr = mine.distanceToSqr(cameraPos);
            if (distSqr > MineOutlineRenderHelper.MAX_RENDER_DISTANCE_SQR) {
                continue;
            }
            if (builder == null) {
                builder = consumers.getBuffer(MineOutlineRenderHelper.XRAY_LINES);
                visibleMines = new ArrayList<>();
            }
            visibleMines.add(mine);

            float bodyAlpha = MineOutlineRenderHelper.distanceAlpha(distSqr, 0.78F, 0.44F, 0.20F);
            float laserAlpha = MineOutlineRenderHelper.distanceAlpha(distSqr, 0.52F, 0.28F, 0.10F);

            renderClaymoreSilhouette(matrices, builder, mine, cameraPos, bodyAlpha);
            renderLaserPreview(matrices, builder, mine, level, cameraPos, laserAlpha);
        }

        if (builder != null) {
            MineOutlineRenderHelper.flushLines(consumers);
        }

        // 智能迷你标签：仅当视线靠近地雷且距离 ≤ 20 格时淡入
        if (visibleMines != null) {
            for (ClaymoreMineEntity mine : visibleMines) {
                MineOutlineRenderHelper.renderSmartLabel(matrices, consumers, camera,
                        mine.getX(), mine.getY() + 0.46D, mine.getZ(), LABEL, LABEL_RGB);
            }
            MineOutlineRenderHelper.flushLabels(consumers);
        }
    }

    /**
     * 绘制极简立式微弧阔剑主体轮廓 + 两条支撑腿（共 20 条线，与实体模型精确对齐）。
     *
     * <p>本地坐标约定：+Z 为雷体正前方（沿 {@code frontVector()}），+X 为右侧，+Y 为向上。</p>
     */
    private static void renderClaymoreSilhouette(PoseStack matrices, VertexConsumer builder,
            ClaymoreMineEntity mine, Vec3 cameraPos, float alpha) {
        Vec3 front = mine.frontVector();
        float fx = (float) front.x;
        float fz = (float) front.z;
        float rx = -fz;
        float rz = fx;

        float ox = (float) (mine.getX() - cameraPos.x);
        float oy = (float) (mine.getY() - cameraPos.y);
        float oz = (float) (mine.getZ() - cameraPos.z);

        PoseStack.Pose pose = matrices.last();

        // 弧面雷体关键点（对齐 claymore_mine.json：宽 0.33、高 0.07~0.29、厚 ~0.14）
        float yBot = 0.07F;
        float yTop = 0.29F;
        float halfW = 0.165F;
        float frontMid = 0.085F;
        float frontWing = 0.055F;
        float backZ = -0.055F;

        // 正面 3 个弧形控制点（左翼、中凸、右翼）
        float flx = ox - rx * halfW + fx * frontWing;
        float flz = oz - rz * halfW + fz * frontWing;
        float fcx = ox + fx * frontMid;
        float fcz = oz + fz * frontMid;
        float frx = ox + rx * halfW + fx * frontWing;
        float frz = oz + rz * halfW + fz * frontWing;

        // 背面左右角
        float blx = ox - rx * halfW + fx * backZ;
        float blz = oz - rz * halfW + fz * backZ;
        float brx = ox + rx * halfW + fx * backZ;
        float brz = oz + rz * halfW + fz * backZ;

        // 顶边（微弧正面 + 两侧 + 背面）
        MineOutlineRenderHelper.addLine(pose, builder, flx, oy + yTop, flz, fcx, oy + yTop, fcz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, fcx, oy + yTop, fcz, frx, oy + yTop, frz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, frx, oy + yTop, frz, brx, oy + yTop, brz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, brx, oy + yTop, brz, blx, oy + yTop, blz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, blx, oy + yTop, blz, flx, oy + yTop, flz, BODY_R, BODY_G, BODY_B, alpha);

        // 底边
        MineOutlineRenderHelper.addLine(pose, builder, flx, oy + yBot, flz, fcx, oy + yBot, fcz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, fcx, oy + yBot, fcz, frx, oy + yBot, frz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, frx, oy + yBot, frz, brx, oy + yBot, brz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, brx, oy + yBot, brz, blx, oy + yBot, blz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, blx, oy + yBot, blz, flx, oy + yBot, flz, BODY_R, BODY_G, BODY_B, alpha);

        // 4 条竖直棱
        MineOutlineRenderHelper.addLine(pose, builder, flx, oy + yBot, flz, flx, oy + yTop, flz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, frx, oy + yBot, frz, frx, oy + yTop, frz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, blx, oy + yBot, blz, blx, oy + yTop, blz, BODY_R, BODY_G, BODY_B, alpha);
        MineOutlineRenderHelper.addLine(pose, builder, brx, oy + yBot, brz, brx, oy + yTop, brz, BODY_R, BODY_G, BODY_B, alpha);

        // 双剪刀支撑腿（贴地，立式阔剑的经典轮廓特征）
        float legAlpha = alpha * 0.85F;
        float legX = 0.115F;
        float legFootForward = 0.085F;
        float legFootBack = -0.075F;
        float lTopX = ox - rx * legX;
        float lTopZ = oz - rz * legX;
        float rTopX = ox + rx * legX;
        float rTopZ = oz + rz * legX;
        MineOutlineRenderHelper.addLine(pose, builder,
                lTopX, oy + yBot, lTopZ,
                lTopX + fx * legFootForward, oy, lTopZ + fz * legFootForward,
                BODY_R, BODY_G, BODY_B, legAlpha);
        MineOutlineRenderHelper.addLine(pose, builder,
                lTopX, oy + yBot, lTopZ,
                lTopX + fx * legFootBack, oy, lTopZ + fz * legFootBack,
                BODY_R, BODY_G, BODY_B, legAlpha);
        MineOutlineRenderHelper.addLine(pose, builder,
                rTopX, oy + yBot, rTopZ,
                rTopX + fx * legFootForward, oy, rTopZ + fz * legFootForward,
                BODY_R, BODY_G, BODY_B, legAlpha);
        MineOutlineRenderHelper.addLine(pose, builder,
                rTopX, oy + yBot, rTopZ,
                rTopX + fx * legFootBack, oy, rTopZ + fz * legFootBack,
                BODY_R, BODY_G, BODY_B, legAlpha);
    }

    /** 绘制与实际触发判定一致的 2 条轻量化透视激光线，让杀手/观察者一眼看清地雷朝向。 */
    private static void renderLaserPreview(PoseStack matrices, VertexConsumer builder,
            ClaymoreMineEntity mine, Level level, Vec3 cameraPos, float alpha) {
        if (alpha <= 0.05F) {
            return;
        }
        PoseStack.Pose pose = matrices.last();
        List<ClaymoreMineEntity.LaserBeam> beams = mine.computeLaserBeams(level);
        for (ClaymoreMineEntity.LaserBeam beam : beams) {
            float sx = (float) (beam.start().x - cameraPos.x);
            float sy = (float) (beam.start().y - cameraPos.y);
            float sz = (float) (beam.start().z - cameraPos.z);
            float ex = (float) (beam.end().x - cameraPos.x);
            float ey = (float) (beam.end().y - cameraPos.y);
            float ez = (float) (beam.end().z - cameraPos.z);

            MineOutlineRenderHelper.addLine(pose, builder,
                    sx, sy, sz, ex, ey, ez,
                    LASER_R, LASER_G, LASER_B, alpha);

            // 激光落点微十字，一眼看清截断位置（尺寸很小，绝不挡视野）
            float tick = 0.032F;
            float tipAlpha = alpha * 1.15F;
            MineOutlineRenderHelper.addLine(pose, builder,
                    ex, ey - tick, ez, ex, ey + tick, ez,
                    LASER_R, LASER_G, LASER_B, Math.min(1.0F, tipAlpha));
        }
    }
}
