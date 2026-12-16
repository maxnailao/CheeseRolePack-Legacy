package com.cheese.rolepack.client.render;

import com.cheese.rolepack.content.block.ClaymoreMineBlock;
import com.cheese.rolepack.content.entity.ClaymoreMineEntity;
import com.cheese.rolepack.init.ModBlocks;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

import java.util.List;

/**
 * 阔剑地雷实体的渲染器。
 *
 * <ul>
 *   <li>雷体模型复用 {@code models/block/claymore_mine.json}（固定传 {@code ARMED=false}，
 *       不再叠加旧的 106 块阶梯假激光方块模型）；</li>
 *   <li>已布防（{@code entity.isArmed()}）时，按 {@link ClaymoreMineEntity#computeLaserBeams}
 *       现场绘制 2 条带内芯+外晕的真实自发光红色激光束，遇实心方块自动截断并在落点画出红色激光点。</li>
 * </ul>
 */
public class ClaymoreMineEntityRenderer extends EntityRenderer<ClaymoreMineEntity> {

    /** 自发光半透明激光束 RenderType：正常做深度测试（会被墙和人遮挡），但不写深度缓冲，光晕叠层柔和自然。 */
    private static final RenderType LASER_BEAM_TYPE = RenderType.create(
            "cheeserolepack_claymore_laser_beam",
            DefaultVertexFormat.POSITION_COLOR,
            VertexFormat.Mode.QUADS,
            1536,
            false,
            false,
            RenderType.CompositeState.builder()
                    .setShaderState(RenderStateShard.POSITION_COLOR_SHADER)
                    .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
                    .setWriteMaskState(RenderStateShard.COLOR_WRITE)
                    .setCullState(RenderStateShard.NO_CULL)
                    .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
                    .createCompositeState(false));

    /** 外层红色光晕半宽（格）。 */
    private static final float OUTER_HALF_WIDTH = 0.015F;

    /** 内层高亮激光芯半宽（格）。 */
    private static final float CORE_HALF_WIDTH = 0.0045F;

    /** 发射口发光镜片半径（格）。 */
    private static final float EMITTER_RADIUS = 0.014F;

    /** 激光打到墙面时的外晕与红点半径（格）。 */
    private static final float HIT_DOT_OUTER_RADIUS = 0.036F;
    private static final float HIT_DOT_INNER_RADIUS = 0.015F;

    private final BlockRenderDispatcher blockRenderer;

    public ClaymoreMineEntityRenderer(EntityRendererProvider.Context context) {
        super(context);
        this.blockRenderer = context.getBlockRenderDispatcher();
        // 不要影子：地雷是贴地的小物件，投影会让它看起来「浮在地上」
        this.shadowRadius = 0.0F;
        this.shadowStrength = 0.0F;
    }

    /** 兜底：即使别处改了 shadowRadius，这里也强制返回 0，彻底不画影子。 */
    @Override
    protected float getShadowRadius(ClaymoreMineEntity entity) {
        return 0.0F;
    }

    /**
     * 扩展视锥裁剪盒：地雷本体刚移出画面边缘但激光仍在视野内时，依然继续渲染激光。
     */
    @Override
    public boolean shouldRender(ClaymoreMineEntity entity, Frustum frustum, double camX, double camY, double camZ) {
        if (super.shouldRender(entity, frustum, camX, camY, camZ)) {
            return true;
        }
        return entity.isArmed()
                && frustum.isVisible(entity.getBoundingBox().inflate(ClaymoreMineEntity.LASER_RANGE + 0.3D));
    }

    @Override
    public void render(ClaymoreMineEntity entity, float entityYaw, float partialTick, PoseStack poseStack,
            MultiBufferSource bufferSource, int packedLight) {
        // 固定 ARMED=false：只渲染阔剑本体模型，激光改由下面程序化绘制真实发光光束
        BlockState bodyState = ModBlocks.CLAYMORE_MINE.defaultBlockState()
                .setValue(ClaymoreMineBlock.ARMED, false)
                .setValue(ClaymoreMineBlock.FACING, Direction.NORTH);

        poseStack.pushPose();
        // 先绕实体原点旋转，再平移半格使方块中心严格落在实体位置
        poseStack.mulPose(Axis.YP.rotationDegrees(modelRotationDegrees(entity.getYaw())));
        poseStack.translate(-0.5D, 0.0D, -0.5D);
        this.blockRenderer.renderSingleBlock(bodyState, poseStack, bufferSource, packedLight, OverlayTexture.NO_OVERLAY);
        poseStack.popPose();

        // 已布防：绘制 2 条真实自发光红色激光束（与服务端触发判定共用同一套射线）
        if (entity.isArmed()) {
            renderRealLasers(entity, partialTick, poseStack, bufferSource);
        }

        super.render(entity, entityYaw, partialTick, poseStack, bufferSource, packedLight);
    }

    private static void renderRealLasers(ClaymoreMineEntity entity, float partialTick,
            PoseStack poseStack, MultiBufferSource bufferSource) {
        List<ClaymoreMineEntity.LaserBeam> beams = entity.computeLaserBeams(entity.level());
        if (beams.isEmpty()) {
            return;
        }
        VertexConsumer consumer = bufferSource.getBuffer(LASER_BEAM_TYPE);
        Matrix4f matrix = poseStack.last().pose();

        double entityX = entity.getX();
        double entityY = entity.getY();
        double entityZ = entity.getZ();

        // 轻微的高频呼吸脉动，让激光看起来像通电的真实红外传感器
        float time = (entity.level().getGameTime() % 24000L) + partialTick;
        float pulse = 0.92F + 0.08F * (float) Math.sin(time * 0.35F);

        for (ClaymoreMineEntity.LaserBeam beam : beams) {
            float sx = (float) (beam.start().x - entityX);
            float sy = (float) (beam.start().y - entityY);
            float sz = (float) (beam.start().z - entityZ);
            float ex = (float) (beam.end().x - entityX);
            float ey = (float) (beam.end().y - entityY);
            float ez = (float) (beam.end().z - entityZ);

            float dx = ex - sx;
            float dy = ey - sy;
            float dz = ez - sz;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1.0E-4F) {
                continue;
            }
            float dirX = dx / len;
            float dirZ = dz / len;
            // 水平侧向单位向量（激光是水平的，正交基就是 side=(−dirZ, 0, dirX) 与 up=(0, 1, 0)）
            float sideX = -dirZ;
            float sideZ = dirX;

            // 命中实心方块时整段保持高亮度；悬空末端略微柔和衰减，模拟真实激光在空气中的散射
            float outerStartAlpha = 0.38F * pulse;
            float outerEndAlpha = (beam.hitBlock() ? 0.32F : 0.10F) * pulse;
            float coreStartAlpha = 0.95F * pulse;
            float coreEndAlpha = (beam.hitBlock() ? 0.88F : 0.35F) * pulse;

            // 外层红色光晕（水平 + 竖直十字双面，任意视角都饱满立体）
            addBeamCross(consumer, matrix, sx, sy, sz, ex, ey, ez, sideX, sideZ, OUTER_HALF_WIDTH,
                    1.0F, 0.08F, 0.08F, outerStartAlpha,
                    1.0F, 0.06F, 0.06F, outerEndAlpha);

            // 内层高亮红白光芯
            addBeamCross(consumer, matrix, sx, sy, sz, ex, ey, ez, sideX, sideZ, CORE_HALF_WIDTH,
                    1.0F, 0.58F, 0.48F, coreStartAlpha,
                    1.0F, 0.32F, 0.25F, coreEndAlpha);

            // 发射口传感器红光点
            addEmitterGlow(consumer, matrix, sx, sy, sz, sideX, sideZ, EMITTER_RADIUS,
                    1.0F, 0.35F, 0.28F, 0.85F * pulse);

            // 激光打到墙面 / 门板时的贴面红点
            if (beam.hitBlock() && beam.hitNormal() != null) {
                addWallHitDot(consumer, matrix, ex, ey, ez, beam.hitNormal(), pulse);
            }
        }

        if (bufferSource instanceof MultiBufferSource.BufferSource batch) {
            batch.endBatch(LASER_BEAM_TYPE);
        }
    }

    /** 绘制一对相互垂直的激光光带（水平面 + 竖直面）。 */
    private static void addBeamCross(VertexConsumer consumer, Matrix4f matrix,
            float sx, float sy, float sz, float ex, float ey, float ez,
            float sideX, float sideZ, float halfWidth,
            float sr, float sg, float sb, float sa,
            float er, float eg, float eb, float ea) {
        // 水平光带（±side）
        float ox = sideX * halfWidth;
        float oz = sideZ * halfWidth;
        addQuad(consumer, matrix,
                sx - ox, sy, sz - oz, sr, sg, sb, sa,
                sx + ox, sy, sz + oz, sr, sg, sb, sa,
                ex + ox, ey, ez + oz, er, eg, eb, ea,
                ex - ox, ey, ez - oz, er, eg, eb, ea);

        // 竖直光带（±Y）
        addQuad(consumer, matrix,
                sx, sy - halfWidth, sz, sr, sg, sb, sa,
                sx, sy + halfWidth, sz, sr, sg, sb, sa,
                ex, ey + halfWidth, ez, er, eg, eb, ea,
                ex, ey - halfWidth, ez, er, eg, eb, ea);
    }

    /** 发射口微小发光体（正交十字小面片）。 */
    private static void addEmitterGlow(VertexConsumer consumer, Matrix4f matrix,
            float x, float y, float z, float sideX, float sideZ, float r,
            float cr, float cg, float cb, float ca) {
        float ox = sideX * r;
        float oz = sideZ * r;
        addQuad(consumer, matrix,
                x - ox, y - r, z - oz, cr, cg, cb, ca,
                x + ox, y - r, z + oz, cr, cg, cb, ca,
                x + ox, y + r, z + oz, cr, cg, cb, ca,
                x - ox, y + r, z - oz, cr, cg, cb, ca);
    }

    /** 激光命中方块表面时，沿表面法线略微抬起 0.004 格画外晕 + 高亮红点。 */
    private static void addWallHitDot(VertexConsumer consumer, Matrix4f matrix,
            float x, float y, float z, Vec3 normal, float pulse) {
        float nx = (float) normal.x;
        float ny = (float) normal.y;
        float nz = (float) normal.z;

        // 稍微离墙，防止和方块表面 Z-fighting 闪烁
        float cx = x + nx * 0.004F;
        float cy = y + ny * 0.004F;
        float cz = z + nz * 0.004F;

        // 构造与法线垂直的两个切向单位向量 u、v
        float ux, uy, uz;
        if (Math.abs(ny) < 0.9F) {
            ux = -nz;
            uy = 0.0F;
            uz = nx;
            float uLen = (float) Math.sqrt(ux * ux + uz * uz);
            if (uLen > 1.0E-5F) {
                ux /= uLen;
                uz /= uLen;
            }
        } else {
            ux = 1.0F;
            uy = 0.0F;
            uz = 0.0F;
        }
        // v = n × u
        float vx = ny * uz - nz * uy;
        float vy = nz * ux - nx * uz;
        float vz = nx * uy - ny * ux;

        // 外层红晕
        addTangentQuad(consumer, matrix, cx, cy, cz, ux, uy, uz, vx, vy, vz,
                HIT_DOT_OUTER_RADIUS, 1.0F, 0.10F, 0.10F, 0.45F * pulse);
        // 内层亮红白核心点（再向前抬 0.001 格）
        addTangentQuad(consumer, matrix, cx + nx * 0.001F, cy + ny * 0.001F, cz + nz * 0.001F,
                ux, uy, uz, vx, vy, vz,
                HIT_DOT_INNER_RADIUS, 1.0F, 0.72F, 0.62F, 0.96F * pulse);
    }

    private static void addTangentQuad(VertexConsumer consumer, Matrix4f matrix,
            float cx, float cy, float cz,
            float ux, float uy, float uz,
            float vx, float vy, float vz,
            float radius, float r, float g, float b, float a) {
        float uxr = ux * radius;
        float uyr = uy * radius;
        float uzr = uz * radius;
        float vxr = vx * radius;
        float vyr = vy * radius;
        float vzr = vz * radius;
        addQuad(consumer, matrix,
                cx - uxr - vxr, cy - uyr - vyr, cz - uzr - vzr, r, g, b, a,
                cx + uxr - vxr, cy + uyr - vyr, cz + uzr - vzr, r, g, b, a,
                cx + uxr + vxr, cy + uyr + vyr, cz + uzr + vzr, r, g, b, a,
                cx - uxr + vxr, cy - uyr + vyr, cz - uzr + vzr, r, g, b, a);
    }

    private static void addQuad(VertexConsumer consumer, Matrix4f matrix,
            float x1, float y1, float z1, float r1, float g1, float b1, float a1,
            float x2, float y2, float z2, float r2, float g2, float b2, float a2,
            float x3, float y3, float z3, float r3, float g3, float b3, float a3,
            float x4, float y4, float z4, float r4, float g4, float b4, float a4) {
        consumer.addVertex(matrix, x1, y1, z1).setColor(r1, g1, b1, a1);
        consumer.addVertex(matrix, x2, y2, z2).setColor(r2, g2, b2, a2);
        consumer.addVertex(matrix, x3, y3, z3).setColor(r3, g3, b3, a3);
        consumer.addVertex(matrix, x4, y4, z4).setColor(r4, g4, b4, a4);
    }

    /**
     * 把「模型 -Z 朝北」的模型转到实体正面所需的 {@code Axis.YP} 旋转角度（度）。
     */
    public static float modelRotationDegrees(float yaw) {
        return 180.0F - yaw;
    }

    @SuppressWarnings("deprecation")
    @Override
    public ResourceLocation getTextureLocation(ClaymoreMineEntity entity) {
        return TextureAtlas.LOCATION_BLOCKS;
    }
}
