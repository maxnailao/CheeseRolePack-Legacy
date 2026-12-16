package com.cheese.rolepack.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import io.wifi.starrailexpress.client.SREClient;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.OptionalDouble;

/**
 * 两种地雷穿墙透视渲染的共享工具：
 * <ul>
 *   <li>统一的细线条半透明穿墙 {@link #XRAY_LINES}（2.0px，不再用 4.0px 纯不透明红块糊视野）；</li>
 *   <li>平滑距离衰减（近处清晰、远处淡成轻提示点）；</li>
 *   <li>智能防遮挡迷你文字标签：仅在距离 ≤ 20 格且视线朝向地雷附近时无黑底淡入，移开视线自动消失；</li>
 *   <li>统一的可见性门槛（杀手阵营 / 杀手中立，或开启直觉的死亡观察者）。</li>
 * </ul>
 */
final class MineOutlineRenderHelper {

    /** 穿墙细线框：2.0px 半透明，干净不挡视野。 */
    static final RenderType XRAY_LINES = RenderType.create("cheeserolepack_mine_xray_lines",
            DefaultVertexFormat.POSITION_COLOR_NORMAL,
            VertexFormat.Mode.LINES, 2048, false, false,
            RenderType.CompositeState.builder()
                    .setShaderState(RenderStateShard.RENDERTYPE_LINES_SHADER)
                    .setLineState(new RenderStateShard.LineStateShard(OptionalDouble.of(2.0)))
                    .setLayeringState(RenderStateShard.VIEW_OFFSET_Z_LAYERING)
                    .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
                    .setWriteMaskState(RenderStateShard.COLOR_WRITE)
                    .setCullState(RenderStateShard.NO_CULL)
                    .setDepthTestState(RenderStateShard.NO_DEPTH_TEST)
                    .createCompositeState(false));

    /** 透视最大可见距离（格）。 */
    static final double MAX_RENDER_DISTANCE = 64.0D;
    static final double MAX_RENDER_DISTANCE_SQR = MAX_RENDER_DISTANCE * MAX_RENDER_DISTANCE;

    /** 智能迷你标签的显示距离与视线夹角门槛。 */
    private static final double LABEL_FULL_DISTANCE = 12.0D;
    private static final double LABEL_MAX_DISTANCE = 20.0D;
    private static final double LABEL_FULL_COS = Math.cos(Math.toRadians(12.0D));
    private static final double LABEL_MIN_COS = Math.cos(Math.toRadians(24.0D));
    private static final float LABEL_SCALE = 0.014F;

    private MineOutlineRenderHelper() {
    }

    /**
     * 当前玩家能否看到地雷透视：对局进行中，且属于杀手阵营/杀手中立，或为开启直觉的观察者。
     */
    static boolean canSeeMineOutline(Minecraft client) {
        if (client.player == null) {
            return false;
        }
        SREGameWorldComponent gameComponent = SREClient.gameComponent;
        if (gameComponent == null || !gameComponent.isRunning()) {
            return false;
        }
        if (isSpectatorWithInstinct(client.player)) {
            return true;
        }
        return gameComponent.isKillerTeam(client.player);
    }

    /** 观察者（旁观模式或已死亡）且开启直觉。 */
    private static boolean isSpectatorWithInstinct(Player player) {
        if (player == null) {
            return false;
        }
        if (!player.isSpectator() && player.isAlive()) {
            return false;
        }
        try {
            return SREClient.isInstinctEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 根据到摄像机的距离计算柔和透明度：
     * 0~14 格保持 {@code nearAlpha}，14~40 格过渡到 {@code midAlpha}，40~64 格渐隐到 {@code farAlpha}。
     */
    static float distanceAlpha(double distSqr, float nearAlpha, float midAlpha, float farAlpha) {
        double dist = Math.sqrt(Math.max(0.0D, distSqr));
        if (dist <= 14.0D) {
            return nearAlpha;
        }
        if (dist <= 40.0D) {
            float t = (float) ((dist - 14.0D) / 26.0D);
            return Mth.lerp(t, nearAlpha, midAlpha);
        }
        float t = (float) Mth.clamp((dist - 40.0D) / 24.0D, 0.0D, 1.0D);
        return Mth.lerp(t, midAlpha, farAlpha);
    }

    /** 往线框缓冲追加一条线段，自动计算归一化法线并跳过零长线段。 */
    static void addLine(PoseStack.Pose pose, VertexConsumer builder,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float r, float g, float b, float a) {
        float nx = x2 - x1;
        float ny = y2 - y1;
        float nz = z2 - z1;
        float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1.0E-5F) {
            return;
        }
        nx /= len;
        ny /= len;
        nz /= len;
        builder.addVertex(pose, x1, y1, z1).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
        builder.addVertex(pose, x2, y2, z2).setColor(r, g, b, a).setNormal(pose, nx, ny, nz);
    }

    /** 立即冲刷自定义的穿墙线条批处理。 */
    static void flushLines(MultiBufferSource consumers) {
        if (consumers instanceof MultiBufferSource.BufferSource bufferSource) {
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            bufferSource.endBatch(XRAY_LINES);
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
        }
    }

    /** 立即冲刷文字标签批处理（AFTER_TRANSLUCENT 之后 vanilla 不会再自动 flush）。 */
    static void flushLabels(MultiBufferSource consumers) {
        if (consumers instanceof MultiBufferSource.BufferSource bufferSource) {
            RenderSystem.disableDepthTest();
            RenderSystem.depthMask(false);
            bufferSource.endBatch();
            RenderSystem.depthMask(true);
            RenderSystem.enableDepthTest();
        }
    }

    /**
     * 智能防遮挡迷你标签：只有玩家距离 ≤ 20 格且视线朝向该地雷附近（夹角 ≤ 24°）时，
     * 才在地雷正上方淡入极小、无黑底的半透明文字，避免满屏文字遮挡视野。
     */
    static void renderSmartLabel(PoseStack matrices, MultiBufferSource consumers, Camera camera,
            double worldX, double worldY, double worldZ, Component label, int rgbColor) {
        Vec3 camPos = camera.getPosition();
        double dx = worldX - camPos.x;
        double dy = worldY - camPos.y;
        double dz = worldZ - camPos.z;
        double distSqr = dx * dx + dy * dy + dz * dz;
        if (distSqr < 0.04D || distSqr > LABEL_MAX_DISTANCE * LABEL_MAX_DISTANCE) {
            return;
        }

        double dist = Math.sqrt(distSqr);
        Vector3f look = camera.getLookVector();
        double dot = (dx * look.x + dy * look.y + dz * look.z) / dist;
        if (dot <= LABEL_MIN_COS) {
            return;
        }

        float angleFade = (float) Mth.clamp((dot - LABEL_MIN_COS) / (LABEL_FULL_COS - LABEL_MIN_COS), 0.0D, 1.0D);
        float distFade = dist <= LABEL_FULL_DISTANCE
                ? 1.0F
                : (float) Mth.clamp((LABEL_MAX_DISTANCE - dist) / (LABEL_MAX_DISTANCE - LABEL_FULL_DISTANCE), 0.0D, 1.0D);
        float alpha = 0.82F * angleFade * distFade;
        int alphaInt = Math.round(alpha * 255.0F);
        // Minecraft Font 对极低 alpha (<4) 会回退为完全不透明，因此设安全阈值避免闪烁
        if (alphaInt < 24) {
            return;
        }

        Font font = Minecraft.getInstance().font;
        int argb = (alphaInt << 24) | (rgbColor & 0x00FFFFFF);

        matrices.pushPose();
        matrices.translate(dx, dy, dz);
        matrices.mulPose(camera.rotation());
        matrices.scale(LABEL_SCALE, -LABEL_SCALE, LABEL_SCALE);

        Matrix4f pose = matrices.last().pose();
        float x = -font.width(label) * 0.5F;
        font.drawInBatch(label, x, 0.0F, argb, true, pose, consumers,
                Font.DisplayMode.SEE_THROUGH, 0, LightTexture.FULL_BRIGHT);
        matrices.popPose();
    }
}
