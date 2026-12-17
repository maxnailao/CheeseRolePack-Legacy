package com.cheese.rolepack.client.render;

import com.cheese.rolepack.init.ModItems;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import io.wifi.starrailexpress.index.SREBlocks;
import io.wifi.starrailexpress.index.TMMBlocks;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.agmas.noellesroles.init.ModEffects;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * RPG-7 战术红色镭射瞄准器渲染器（参考 RicordRailExpress 的 {@code SniperLaserDotRenderer}）。
 *
 * <ul>
 *   <li><b>落点红点（全员可见）</b>：采用加法混合（Additive Blend）三层径向发光圆盘（外层柔红晕 + 中层鲜红核心 + 中心高光白红点），
 *       自动穿透透明屏障/灯光方块并精确求交插值后的实体包围盒，距离自适应缩放且不产生 Z-fighting；</li>
 *   <li><b>类现实角度可见激光束</b>：第一人称持枪者本人、以及从侧面/背后观察的玩家<b>只看到落点红点</b>，不渲染破坏观感的错位悬浮红线；
 *       仅当观察者处于炮口前方扇区且大致正对炮口时，才像现实世界前向散射一样隐约浮现整条细锐红线，
 *       被几乎正对瞄准时炮口额外闪现微弱的红色镭射镜片眩光。</li>
 * </ul>
 */
public final class Rpg7LaserRenderer {

    private static final double MAX_LASER_RANGE = 200.0D;
    private static final double MAX_HOLDER_DISTANCE_SQR = 220.0D * 220.0D;
    private static final int MAX_BARRIER_SKIPS = 8;
    private static final int CIRCLE_SEGMENTS = 14;
    private static final float[] CIRCLE_COS = new float[CIRCLE_SEGMENTS + 1];
    private static final float[] CIRCLE_SIN = new float[CIRCLE_SEGMENTS + 1];

    static {
        for (int i = 0; i <= CIRCLE_SEGMENTS; i++) {
            double a = (Math.PI * 2.0D * i) / CIRCLE_SEGMENTS;
            CIRCLE_COS[i] = (float) Math.cos(a);
            CIRCLE_SIN[i] = (float) Math.sin(a);
        }
    }

    private record LaserTrace(Vec3 muzzlePos, Vec3 hitPos, Vec3 rayDir,
            boolean hideBeamForViewer, boolean hitEntity) {
    }

    private Rpg7LaserRenderer() {
    }

    /** 注册到 {@code WorldRenderEvents.AFTER_TRANSLUCENT}。 */
    public static void render(WorldRenderContext context) {
        Minecraft client = Minecraft.getInstance();
        ClientLevel level = client.level;
        LocalPlayer viewer = client.player;
        PoseStack poseStack = context.matrixStack();
        if (level == null || viewer == null || poseStack == null) {
            return;
        }
        // 失明 / 黑暗 / 黑屏期间不绘制激光
        if (isVisionObscured(viewer)) {
            return;
        }

        Vec3 camPos = context.camera().getPosition();
        float partialTick = client.getTimer().getGameTimeDeltaPartialTick(true);
        boolean firstPerson = client.options.getCameraType().isFirstPerson();
        List<LaserTrace> traces = null;

        for (Player holder : level.players()) {
            if (!holder.isAlive() || holder.isSpectator()) {
                continue;
            }
            boolean isLocal = holder == viewer;
            if (!isLocal && holder.isInvisible()) {
                continue;
            }
            if (!isLocal && holder.distanceToSqr(camPos) > MAX_HOLDER_DISTANCE_SQR) {
                continue;
            }

            ItemStack mainHand = holder.getMainHandItem();
            ItemStack offHand = holder.getOffhandItem();
            boolean holdingMain = mainHand.is(ModItems.RPG7);
            boolean holdingOff = !holdingMain && offHand.is(ModItems.RPG7);
            if (!holdingMain && !holdingOff) {
                continue;
            }

            // 本地玩家第一人称绝不画光束（只画精准落点红点）；第三人称或他人视角按角度显现
            boolean hideBeam = isLocal && firstPerson;
            LaserTrace trace = traceLaser(level, holder, holdingMain, partialTick, hideBeam);
            if (trace != null) {
                if (traces == null) {
                    traces = new ArrayList<>(2);
                }
                traces.add(trace);
            }
        }

        if (traces == null || traces.isEmpty()) {
            return;
        }

        Vector3f camLookF = context.camera().getLookVector();
        Vec3 camLook = new Vec3(camLookF.x(), camLookF.y(), camLookF.z()).normalize();
        float pulse = 0.94F + 0.06F * Mth.sin((System.currentTimeMillis() % 6283L) * 0.012F);

        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ZERO
        );
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);

        BufferBuilder builder = Tesselator.getInstance()
                .begin(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.POSITION_COLOR);
        boolean hasGeometry = false;

        for (LaserTrace trace : traces) {
            // 1. 落点三层光学红点（所有人、任何角度可见；命中实体时略微收紧半径更贴合人体）
            if (trace.hitPos != null) {
                double dist = camPos.distanceTo(trace.hitPos);
                float baseRadius = trace.hitEntity
                        ? (float) Mth.clamp(0.044D + dist * 0.0018D, 0.044D, 0.17D)
                        : (float) Mth.clamp(0.052D + dist * 0.0021D, 0.052D, 0.21D);

                // 向观察者方向微偏，避免贴墙或贴玩家皮肤时 Z-fighting
                Vec3 toCam = camPos.subtract(trace.hitPos);
                double surfaceOffset = trace.hitEntity ? 0.042D : 0.028D;
                Vec3 renderPos = toCam.lengthSqr() > 1.0E-6D
                        ? trace.hitPos.add(toCam.normalize().scale(surfaceOffset))
                        : trace.hitPos;

                poseStack.pushPose();
                poseStack.translate(renderPos.x - camPos.x, renderPos.y - camPos.y, renderPos.z - camPos.z);
                poseStack.mulPose(context.camera().rotation());
                Matrix4f dotMatrix = poseStack.last().pose();

                addGlowDisc(builder, dotMatrix, baseRadius * 2.2F * pulse, 1.0F, 0.06F, 0.06F, 0.44F, 0.0F);
                addGlowDisc(builder, dotMatrix, baseRadius * 1.0F, 1.0F, 0.12F, 0.12F, 0.96F, 0.16F);
                addGlowDisc(builder, dotMatrix, baseRadius * 0.40F, 1.0F, 0.85F, 0.85F, 1.0F, 0.35F);

                poseStack.popPose();
                hasGeometry = true;
            }

            // 2. 特定角度（观察者正视炮口且处于炮口前向扇区）才隐约显现整条红线 + 炮口红光眩光
            if (!trace.hideBeamForViewer) {
                Vec3 beamStart = trace.muzzlePos;
                Vec3 beamEnd = trace.hitPos != null ? trace.hitPos : beamStart.add(trace.rayDir.scale(MAX_LASER_RANGE));
                if (beamEnd.distanceToSqr(beamStart) > 0.25D) {
                    Vec3 camToMuzzle = beamStart.subtract(camPos);
                    double distToMuzzle = camToMuzzle.length();
                    if (distToMuzzle > 0.4D) {
                        Vec3 camToMuzzleDir = camToMuzzle.scale(1.0D / distToMuzzle);
                        // 观察者面向炮口的程度（正看 RPG 时接近 1.0）
                        double viewerFacingGun = camLook.dot(camToMuzzleDir);
                        // 炮口指向观察者的程度（正对观察者时接近 1.0）
                        double gunAimingAtViewer = trace.rayDir.dot(camToMuzzleDir.scale(-1.0D));

                        float facingFactor = smoothstep(0.28F, 0.88F, (float) viewerFacingGun);
                        float aimFactor = smoothstep(0.20F, 0.94F, (float) gunAimingAtViewer);
                        // 越贴近正面直视炮口，红外线束越明显；侧看或背对几乎不可见
                        float beamVisibility = facingFactor * aimFactor;

                        if (beamVisibility > 0.015F) {
                            poseStack.pushPose();
                            Matrix4f worldMatrix = poseStack.last().pose();

                            Vec3 p0 = beamStart.subtract(camPos);
                            Vec3 p1 = beamEnd.subtract(camPos);

                            // 外层细淡空气散射红晕
                            addBeamRibbon(builder, worldMatrix, p0, p1,
                                    0.012F,
                                    1.0F, 0.08F, 0.08F,
                                    0.14F * beamVisibility * pulse,
                                    0.05F * beamVisibility * pulse);
                            // 内层细锐红外线芯
                            addBeamRibbon(builder, worldMatrix, p0, p1,
                                    0.004F,
                                    1.0F, 0.28F, 0.28F,
                                    0.34F * beamVisibility * pulse,
                                    0.15F * beamVisibility * pulse);

                            poseStack.popPose();
                            hasGeometry = true;

                            // 几乎正对观察者时，炮口镭射发射器产生微弱的红光眩光
                            float glintFactor = smoothstep(0.72F, 0.985F, (float) gunAimingAtViewer)
                                    * smoothstep(0.45F, 0.92F, (float) viewerFacingGun);
                            if (glintFactor > 0.02F) {
                                float glintRadius = (float) Mth.clamp(0.09D + distToMuzzle * 0.003D, 0.09D, 0.28D)
                                        * (0.6F + 0.4F * glintFactor) * pulse;
                                poseStack.pushPose();
                                poseStack.translate(p0.x, p0.y, p0.z);
                                poseStack.mulPose(context.camera().rotation());
                                Matrix4f glintMatrix = poseStack.last().pose();

                                addGlowDisc(builder, glintMatrix, glintRadius * 1.9F,
                                        1.0F, 0.08F, 0.08F, 0.30F * glintFactor, 0.0F);
                                addGlowDisc(builder, glintMatrix, glintRadius * 0.55F,
                                        1.0F, 0.72F, 0.72F, 0.55F * glintFactor, 0.0F);

                                poseStack.popPose();
                            }
                        }
                    }
                }
            }
        }

        if (hasGeometry) {
            BufferUploader.drawWithShader(builder.buildOrThrow());
        } else {
            var mesh = builder.build();
            if (mesh != null) {
                mesh.close();
            }
        }

        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableBlend();
    }

    /** 面向摄像机的丝带光束（两个三角形，近炮口略亮、向落点柔和衰减）。 */
    private static void addBeamRibbon(BufferBuilder builder, Matrix4f matrix,
            Vec3 p0, Vec3 p1, float halfWidth,
            float r, float g, float b, float startAlpha, float endAlpha) {
        Vec3 seg = p1.subtract(p0);
        if (seg.lengthSqr() < 1.0E-6D) {
            return;
        }
        Vec3 mid = p0.add(p1).scale(0.5D);
        Vec3 side = seg.cross(mid);
        if (side.lengthSqr() < 1.0E-8D) {
            side = seg.cross(new Vec3(0.0D, 1.0D, 0.0D));
            if (side.lengthSqr() < 1.0E-8D) {
                side = seg.cross(new Vec3(1.0D, 0.0D, 0.0D));
            }
        }
        side = side.normalize().scale(halfWidth);

        float x0a = (float) (p0.x - side.x), y0a = (float) (p0.y - side.y), z0a = (float) (p0.z - side.z);
        float x0b = (float) (p0.x + side.x), y0b = (float) (p0.y + side.y), z0b = (float) (p0.z + side.z);
        float x1a = (float) (p1.x - side.x), y1a = (float) (p1.y - side.y), z1a = (float) (p1.z - side.z);
        float x1b = (float) (p1.x + side.x), y1b = (float) (p1.y + side.y), z1b = (float) (p1.z + side.z);

        builder.addVertex(matrix, x0a, y0a, z0a).setColor(r, g, b, startAlpha);
        builder.addVertex(matrix, x0b, y0b, z0b).setColor(r, g, b, startAlpha);
        builder.addVertex(matrix, x1b, y1b, z1b).setColor(r, g, b, endAlpha);

        builder.addVertex(matrix, x0a, y0a, z0a).setColor(r, g, b, startAlpha);
        builder.addVertex(matrix, x1b, y1b, z1b).setColor(r, g, b, endAlpha);
        builder.addVertex(matrix, x1a, y1a, z1a).setColor(r, g, b, endAlpha);
    }

    /** 径向渐隐圆盘（中心亮、边缘渐透，配合加法混合呈现真实激光红点质感）。 */
    private static void addGlowDisc(BufferBuilder builder, Matrix4f matrix, float radius,
            float r, float g, float b, float centerAlpha, float edgeAlpha) {
        for (int i = 0; i < CIRCLE_SEGMENTS; i++) {
            float x0 = CIRCLE_COS[i] * radius;
            float y0 = CIRCLE_SIN[i] * radius;
            float x1 = CIRCLE_COS[i + 1] * radius;
            float y1 = CIRCLE_SIN[i + 1] * radius;

            builder.addVertex(matrix, 0.0F, 0.0F, 0.0F).setColor(r, g, b, centerAlpha);
            builder.addVertex(matrix, x0, y0, 0.0F).setColor(r, g, b, edgeAlpha);
            builder.addVertex(matrix, x1, y1, 0.0F).setColor(r, g, b, edgeAlpha);
        }
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Mth.clamp((x - edge0) / (edge1 - edge0), 0.0F, 1.0F);
        return t * t * (3.0F - 2.0F * t);
    }

    private static boolean isVisionObscured(LocalPlayer player) {
        return player.hasEffect(MobEffects.BLINDNESS)
                || player.hasEffect(MobEffects.DARKNESS)
                || player.hasEffect(MobEffects.UNLUCK)
                || player.hasEffect(MobEffects.RAID_OMEN)
                || player.hasEffect(ModEffects.BLACK_MONITOR);
    }

    private static LaserTrace traceLaser(Level level, Player shooter, boolean holdingMain,
            float partialTick, boolean hideBeamForViewer) {
        Vec3 eye = shooter.getEyePosition(partialTick);
        Vec3 dir = shooter.getViewVector(partialTick).normalize();
        Vec3 end = eye.add(dir.scale(MAX_LASER_RANGE));

        // 按新版 RPG-7 模型 + Rpg7PoseMixin 双手准直握持（主手零偏角严格对齐视线 dir）
        // 精确计算左上方 10:30 导轨位战术激光器红光发射镜片（模型坐标 x=5.175, y=9.12, z=-1.24）的世界位置：
        //   1) 肩关节锚点随身体朝向 yBodyRot 水平偏移，竖直位置随站立/潜行与实体缩放计算；
        //   2) 手臂从肩关节沿视线方向 dir 笔直伸出，叠加手部偏移与 thirdperson (scale=0.84, trans=[0,2.2,2.2])：
        //      - 前向 dir：+0.586 (手) + 0.326 (模型+镜片) = +0.912
        //      - 侧向 right：+handSign*0.059 (ItemInHandLayer 右手外偏 +1/16) - 0.139 (激光器在模型 -X 侧)
        //      - 垂直 localUp：+0.117 (手) + 0.193 (显示抬升+镜片) = +0.310
        Vec3 worldUp = new Vec3(0.0D, 1.0D, 0.0D);
        Vec3 right = dir.cross(worldUp);
        right = right.lengthSqr() > 1.0E-6D ? right.normalize() : new Vec3(1.0D, 0.0D, 0.0D);
        Vec3 localUp = right.cross(dir).normalize();
        boolean rightHanded = shooter.getMainArm() == HumanoidArm.RIGHT;
        double handSign = (holdingMain == rightHanded) ? 1.0D : -1.0D;
        double entityScale = shooter.getScale();

        // 身体右侧单位向量（使用插值后的 yBodyRot，转头不转身时肩关节依然精准贴合模型！）
        float bodyYawRad = (float) Math.toRadians(Mth.rotLerp(partialTick, shooter.yBodyRotO, shooter.yBodyRot));
        Vec3 bodyRight = new Vec3(-Math.cos(bodyYawRad), 0.0D, -Math.sin(bodyYawRad));
        double shoulderDrop = (shooter.isCrouching() ? 0.27D : 0.33D) * entityScale;
        Vec3 shoulderPos = new Vec3(eye.x, eye.y - shoulderDrop, eye.z)
                .add(bodyRight.scale(handSign * 0.293D * entityScale));

        Vec3 muzzlePos = shoulderPos
                .add(dir.scale(0.912D * entityScale))
                .add(right.scale((handSign * 0.059D - 0.139D) * entityScale))
                .add(localUp.scale(0.310D * entityScale));

        // 1. 方块射线检测（跳过透明屏障/灯光方块，避免激光半空被隐形方块挡住）
        Vec3 clipStart = eye;
        Vec3 blockHitPos = null;
        double closestDistSqr = MAX_LASER_RANGE * MAX_LASER_RANGE;

        for (int skip = 0; skip < MAX_BARRIER_SKIPS; skip++) {
            BlockHitResult blockHit = level.clip(new ClipContext(
                    clipStart, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, shooter));
            if (blockHit.getType() == HitResult.Type.MISS) {
                break;
            }
            if (isBarrierBlock(level, blockHit.getBlockPos())) {
                clipStart = blockHit.getLocation().add(dir.scale(0.2D));
                if (clipStart.distanceToSqr(eye) >= closestDistSqr) {
                    break;
                }
                continue;
            }
            blockHitPos = blockHit.getLocation();
            closestDistSqr = eye.distanceToSqr(blockHitPos);
            break;
        }

        // 2. 精确实体包围盒求交（按当前帧插值平移包围盒，红点精准贴合移动玩家的头/胸/四肢）
        Vec3 traceEnd = blockHitPos != null ? blockHitPos : end;
        double maxTraceDist = Math.sqrt(closestDistSqr);
        AABB searchBox = shooter.getBoundingBox().expandTowards(traceEnd.subtract(eye)).inflate(1.0D);
        Vec3 entityHitPos = null;

        for (Entity candidate : level.getEntities(shooter, searchBox,
                e -> e != shooter && e.isAlive() && !e.isSpectator() && e.isPickable())) {
            // 快速垂直距离剪枝
            double rx = candidate.getX() - eye.x;
            double ry = (candidate.getY() + candidate.getBbHeight() * 0.5D) - eye.y;
            double rz = candidate.getZ() - eye.z;
            double proj = rx * dir.x + ry * dir.y + rz * dir.z;
            if (proj < -1.5D || proj > maxTraceDist + 1.5D) {
                continue;
            }
            double px = rx - dir.x * proj;
            double py = ry - dir.y * proj;
            double pz = rz - dir.z * proj;
            double rad = Math.max(candidate.getBbWidth(), candidate.getBbHeight()) + 0.75D;
            if (px * px + py * py + pz * pz > rad * rad) {
                continue;
            }

            Vec3 lerpedPos = candidate.getPosition(partialTick);
            Vec3 delta = lerpedPos.subtract(candidate.position());
            AABB box = candidate.getBoundingBox().move(delta).inflate(0.03D);

            Optional<Vec3> clip = box.clip(eye, traceEnd);
            if (clip.isPresent()) {
                double d2 = eye.distanceToSqr(clip.get());
                if (d2 < closestDistSqr) {
                    closestDistSqr = d2;
                    maxTraceDist = Math.sqrt(d2);
                    entityHitPos = clip.get();
                }
            } else if (box.contains(eye)) {
                closestDistSqr = 0.0D;
                maxTraceDist = 0.0D;
                entityHitPos = eye.add(dir.scale(0.25D));
            }
        }

        if (entityHitPos != null) {
            return new LaserTrace(muzzlePos, entityHitPos.subtract(dir.scale(0.015D)), dir, hideBeamForViewer, true);
        }
        if (blockHitPos != null) {
            return new LaserTrace(muzzlePos, blockHitPos.subtract(dir.scale(0.02D)), dir, hideBeamForViewer, false);
        }
        return new LaserTrace(muzzlePos, null, dir, hideBeamForViewer, false);
    }

    private static boolean isBarrierBlock(Level level, BlockPos pos) {
        return level.getBlockState(pos).is(Blocks.BARRIER)
                || level.getBlockState(pos).is(Blocks.LIGHT)
                || level.getBlockState(pos).is(SREBlocks.TRAIN_LIGHT)
                || level.getBlockState(pos).is(SREBlocks.REMOTE_REDSTONE)
                || level.getBlockState(pos).is(TMMBlocks.BARRIER_PANEL)
                || level.getBlockState(pos).is(TMMBlocks.LIGHT_BARRIER);
    }
}
