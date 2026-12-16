package com.cheese.rolepack.role;

import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * 「肉蛋葱鸡」技能的物理与碰撞引擎。
 *
 * <h2>相较旧版低级模型的升级点</h2>
 * <ol>
 *   <li><b>法线反射式撞墙</b>：使用 MC 真实方块碰撞盒（{@link Entity#collideBoundingBox}）分轴 + 对角探测求取真实撞击法线
 *       {@code (nx, nz)}，执行镜面反射 {@code v' = v_t·μ - e·(v·n)·n} —— 斜蹭走廊墙会像台球一样自然折射滑行，
 *       不再 180° 倒飞；同时自动忽略地面 0.5 格台阶/楼梯、彻底杜绝贴墙二次反射卡死；</li>
 *   <li><b>连续扫掠球体撞人 + 动量交换</b>：用上一 tick 到本 tick 的水平运动线段与目标玩家圆柱包围盒做连续扫掠检测，
 *       并校检竖直重叠（不穿楼板）与旁观者过滤；基于相对接近速度 {@code (v_self - v_other)·n} 计算法向冲击与切向带偏，
 *       附加每目标 0.5 秒冷却防止多 tick 叠加击飞，且支持<b>双肥宅肉球对撞弹性反弹</b>；</li>
 *   <li><b>高速可控转向</b>：将 WASD 输入拆分为速度平行分量与侧向/刹车分量，满速时依然能丝滑拐弯与减速，
 *       同时保留肉球的冰面惯性手感；</li>
 *   <li><b>落地峰值弹跳与顶棚反弹</b>：追踪滞空峰值下落速度、稳定着陆后自动重置弹跳上限，并处理撞天花板回落。</li>
 * </ol>
 */
final class OtakuRollPhysics {

    /** 滚动最高水平速度（格/tick）。 */
    static final double MAX_ROLL_SPEED = 0.45D;

    /** 每 tick 基础加速度。 */
    private static final double ROLL_ACCEL = 0.045D;

    /** 地面每 tick 速度保持率（冰面惯性手感）。 */
    private static final double GROUND_FRICTION = 0.992D;

    /** 空中每 tick 速度保持率。 */
    private static final double AIR_FRICTION = 0.995D;

    /** 高速侧向转弯系数（保留惯性漂移感，但满速不再锁死转向）。 */
    private static final double LATERAL_TURN_SCALE = 0.78D;

    /** 触发撞墙反射所需的最小法向撞击速度（防止静止贴墙误触发）。 */
    private static final double MIN_WALL_IMPACT_SPEED = 0.045D;

    /** 撞墙法向弹性恢复系数区间（轻蹭 0.62，满速正撞 0.92）。 */
    private static final double WALL_RESTITUTION_MIN = 0.62D;
    private static final double WALL_RESTITUTION_MAX = 0.92D;

    /** 撞墙切向速度保留率（沿墙擦碰时保留大部分前进动量）。 */
    private static final double WALL_TANGENTIAL_KEEP = 0.94D;

    /** 撞墙防连跳冷却 tick。 */
    private static final int WALL_BOUNCE_COOLDOWN_TICKS = 2;

    /** 落地弹跳：竖直方向能量保留比例。 */
    private static final double VERTICAL_RESTITUTION = 0.65D;

    /** 每次弹跳后下一次允许的最大起跳速度衰减系数。 */
    private static final double VERTICAL_BOUNCE_DECAY = 0.85D;

    /** 触发落地弹跳所需的最小下落速度。 */
    private static final double VERTICAL_MIN_FALL = 0.28D;

    /** 连续贴地达到该 tick 数后重置弹跳上限，允许再次从高处跳下弹跳。 */
    private static final int GROUNDED_RESET_TICKS = 3;

    /** 撞人所需的最低水平速度。 */
    private static final double HIT_MIN_SPEED = 0.08D;

    /** 相对法向接近速度低于该值不发生撞击（不会撞飞身后或背向跑更快的人）。 */
    private static final double HIT_MIN_APPROACH = 0.06D;

    /** 撞飞普通玩家的法向推力区间（随相对撞击速度线性插值）。 */
    private static final double HIT_PUSH_MIN = 0.30D;
    private static final double HIT_PUSH_MAX = 1.32D;

    /** 撞人单目标冷却 tick（0.5 秒），避免贴身多 tick 连续叠加推力。 */
    private static final int HIT_COOLDOWN_TICKS = 10;

    /** 基础球体半径（与客户端圆球躯干视觉尺寸一致，自动乘以实体缩放）。 */
    private static final double BASE_BALL_RADIUS = 0.50D;

    /** 额外碰撞容差，补偿客户端/服务端网络延迟。 */
    private static final double HIT_CONTACT_MARGIN = 0.18D;

    private OtakuRollPhysics() {
    }

    /** 开始滚动时初始化物理状态。 */
    static void initRoll(ServerPlayer player, OtakuRoleData data) {
        data.setRollVelocity(0.0D, 0.0D);
        data.clearRollPhysicsState();
        data.setRollPrevPos(player.getX(), player.getZ());
        data.setRollLastVy(player.getDeltaMovement().y);
    }

    /** 执行单 tick 滚动物理、撞墙反射、弹跳与玩家刚体碰撞。 */
    static void step(ServerPlayer player, OtakuRoleData data) {
        data.tickWallBounceCooldown();
        data.tickHitCooldowns();
        data.tickRollInputAge();

        double vx = data.getRollVelX();
        double vz = data.getRollVelZ();
        double vy = player.getDeltaMovement().y;

        // 1) 真实法线探测 + 镜面反射撞墙
        double[] afterWall = resolveWallBounce(player, data, vx, vz);
        vx = afterWall[0];
        vz = afterWall[1];

        // 2) 惯性阻尼（地面冰面手感 / 空中略低阻力）
        double friction = player.onGround() ? GROUND_FRICTION : AIR_FRICTION;
        vx *= friction;
        vz *= friction;

        // 3) 物理分解转向与加速（满速仍可侧向转弯与反向刹车，撞墙后短暂削弱转向保留弹开感）
        double[] afterSteer = applySteering(player, data, vx, vz);
        vx = afterSteer[0];
        vz = afterSteer[1];

        // 4) 水平限速
        double speed = Math.hypot(vx, vz);
        if (speed > MAX_ROLL_SPEED) {
            double k = MAX_ROLL_SPEED / speed;
            vx *= k;
            vz *= k;
        }

        // 5) 连续扫掠球体-玩家碰撞（含动量交换、切向带偏与双肥宅对撞）
        if (player.level() instanceof ServerLevel level) {
            double[] afterPlayers = resolvePlayerCollisions(player, data, level, vx, vz);
            vx = afterPlayers[0];
            vz = afterPlayers[1];
        }

        // 6) 竖直落地弹跳 & 顶棚反弹
        vy = resolveVerticalBounce(player, data, vy);

        // 写回速度与位置历史
        data.setRollVelocity(vx, vz);
        data.setRollPrevPos(player.getX(), player.getZ());
        player.setDeltaMovement(vx, vy, vz);
        player.hurtMarked = true;
    }

    // ======================= 1. 真实法线撞墙反射 =======================

    private static double[] resolveWallBounce(ServerPlayer player, OtakuRoleData data, double vx, double vz) {
        if (data.getWallBounceCooldown() > 0) {
            return new double[]{vx, vz};
        }
        double speed = Math.hypot(vx, vz);
        if (speed < MIN_WALL_IMPACT_SPEED) {
            return new double[]{vx, vz};
        }

        AABB box = player.getBoundingBox();
        // 贴地时抬高探测盒底面 0.52 格以平滑滚上 0.5 格台阶/楼梯；滞空时保留 0.08 格避免漏判悬空壁
        double minY = player.onGround() ? (box.minY + 0.52D) : (box.minY + 0.08D);
        double maxY = Math.max(box.maxY - 0.04D, minY + (player.onGround() ? 0.12D : 0.20D));
        AABB probeBox = new AABB(box.minX, minY, box.minZ, box.maxX, maxY, box.maxZ);

        double nx = 0.0D;
        double nz = 0.0D;

        // 独立探测 X 轴墙面（Z 方向微缩 0.02 防止平行贴墙误触发）
        if (Math.abs(vx) > 1.0E-4D) {
            double probeX = Math.copySign(Math.max(Math.abs(vx), 0.10D), vx);
            AABB xBox = probeBox.deflate(0.0D, 0.0D, 0.02D);
            Vec3 clippedX = Entity.collideBoundingBox(player, new Vec3(probeX, 0.0D, 0.0D),
                    xBox, player.level(), List.of());
            double gapX = Math.abs(clippedX.x);
            double maxContactGap = Math.max(0.12D, Math.abs(vx) * 0.55D);
            if (gapX < Math.abs(probeX) - 1.0E-4D && gapX <= maxContactGap) {
                nx = -Math.signum(vx);
            }
        }

        // 独立探测 Z 轴墙面（X 方向微缩 0.02 防止平行贴墙误触发）
        if (Math.abs(vz) > 1.0E-4D) {
            double probeZ = Math.copySign(Math.max(Math.abs(vz), 0.10D), vz);
            AABB zBox = probeBox.deflate(0.02D, 0.0D, 0.0D);
            Vec3 clippedZ = Entity.collideBoundingBox(player, new Vec3(0.0D, 0.0D, probeZ),
                    zBox, player.level(), List.of());
            double gapZ = Math.abs(clippedZ.z);
            double maxContactGap = Math.max(0.12D, Math.abs(vz) * 0.55D);
            if (gapZ < Math.abs(probeZ) - 1.0E-4D && gapZ <= maxContactGap) {
                nz = -Math.signum(vz);
            }
        }

        // 若单轴未命中但对角路径撞到了外墙拐角/细柱子，再做一次完整斜向扫掠
        if (nx == 0.0D && nz == 0.0D) {
            Vec3 clippedDiag = Entity.collideBoundingBox(player, new Vec3(vx, 0.0D, vz),
                    probeBox, player.level(), List.of());
            double lossX = Math.abs(vx) - Math.abs(clippedDiag.x);
            double lossZ = Math.abs(vz) - Math.abs(clippedDiag.z);
            double gapDiag = Math.hypot(clippedDiag.x, clippedDiag.z);
            if ((lossX > 1.0E-3D || lossZ > 1.0E-3D) && gapDiag <= Math.max(0.14D, speed * 0.60D)) {
                if (lossX > lossZ * 1.25D) {
                    nx = -Math.signum(vx);
                } else if (lossZ > lossX * 1.25D) {
                    nz = -Math.signum(vz);
                } else {
                    nx = -Math.signum(vx);
                    nz = -Math.signum(vz);
                }
            }
        }

        // 多人服位置同步兜底：若实体已报告水平碰撞且某轴实际位移明显停滞，补判法线
        if (nx == 0.0D && nz == 0.0D && player.horizontalCollision && data.hasRollPrevPos()) {
            double actualDx = player.getX() - data.getRollPrevX();
            double actualDz = player.getZ() - data.getRollPrevZ();
            boolean xStalled = Math.abs(vx) > 0.08D && Math.abs(actualDx) < Math.abs(vx) * 0.25D;
            boolean zStalled = Math.abs(vz) > 0.08D && Math.abs(actualDz) < Math.abs(vz) * 0.25D;
            if (xStalled) {
                nx = -Math.signum(vx);
            }
            if (zStalled) {
                nz = -Math.signum(vz);
            }
        }

        double nLen = Math.hypot(nx, nz);
        if (nLen < 1.0E-5D) {
            return new double[]{vx, vz};
        }
        nx /= nLen;
        nz /= nLen;

        // 仅当速度确实指向墙面内部（v · n < -MIN_WALL_IMPACT_SPEED）才执行反射，彻底杜绝卡墙连弹
        double vn = vx * nx + vz * nz;
        if (vn >= -MIN_WALL_IMPACT_SPEED) {
            return new double[]{vx, vz};
        }

        double impactNormalSpeed = -vn;
        double ratio = clamp01(impactNormalSpeed / MAX_ROLL_SPEED);
        double restitution = WALL_RESTITUTION_MIN + (WALL_RESTITUTION_MAX - WALL_RESTITUTION_MIN) * ratio;

        // 镜面反射：法向按弹性系数反向，切向保留大部分速度实现沿墙折射滑行
        double vtx = vx - vn * nx;
        double vtz = vz - vn * nz;
        double newVx = vtx * WALL_TANGENTIAL_KEEP - vn * restitution * nx;
        double newVz = vtz * WALL_TANGENTIAL_KEEP - vn * restitution * nz;

        data.setWallBounceCooldown(WALL_BOUNCE_COOLDOWN_TICKS);
        if (impactNormalSpeed >= 0.12D) {
            int grace = (int) Math.round(3.0D + 6.0D * ratio);
            data.setBounceGrace(Math.max(data.getBounceGrace(), grace));
        }

        // 撞墙音效与粒子反馈（随法向撞击力度变化）
        if (impactNormalSpeed >= 0.10D && player.level() instanceof ServerLevel level) {
            double hitX = player.getX() - nx * (player.getBbWidth() * 0.5D);
            double hitY = player.getY() + 0.45D * player.getScale();
            double hitZ = player.getZ() - nz * (player.getBbWidth() * 0.5D);
            float vol = (float) (0.35D + 0.55D * ratio);
            float pitch = (float) (0.72D + 0.25D * ratio);
            level.playSound(null, hitX, hitY, hitZ, SoundEvents.SLIME_SQUISH, SoundSource.PLAYERS, vol, pitch);
            int puff = 3 + (int) Math.round(7.0D * ratio);
            level.sendParticles(ParticleTypes.CLOUD, hitX, hitY, hitZ, puff, 0.12D, 0.12D, 0.12D, 0.04D);
        }

        return new double[]{newVx, newVz};
    }

    // ======================= 2. 物理分解转向与加速 =======================

    private static double[] applySteering(ServerPlayer player, OtakuRoleData data, double vx, double vz) {
        double controlScale = 1.0D;
        if (data.getBounceGrace() > 0) {
            data.tickBounceGrace();
            // 反弹保护期内保留 25% 微调手感，既不瞬间抵消反弹又不会完全失控
            controlScale = 0.25D;
        }

        float forward = data.getRollInputForward();
        float strafe = data.getRollInputStrafe();
        if (Math.abs(forward) < 0.01F && Math.abs(strafe) < 0.01F) {
            forward = player.zza;
            strafe = player.xxa;
        }
        if (Math.abs(forward) <= 0.01F && Math.abs(strafe) <= 0.01F) {
            return new double[]{vx, vz};
        }

        Vec3 wish = inputDirection(player, forward, strafe, ROLL_ACCEL * controlScale);
        double curSpeed = Math.hypot(vx, vz);
        if (curSpeed < 1.0E-4D) {
            return new double[]{vx + wish.x, vz + wish.z};
        }

        // 将期望加速度分解为「沿当前速度方向」和「垂直侧向转弯」两个分量
        double velHatX = vx / curSpeed;
        double velHatZ = vz / curSpeed;
        double along = wish.x * velHatX + wish.z * velHatZ;
        double perpX = wish.x - along * velHatX;
        double perpZ = wish.z - along * velHatZ;

        // 仅限制同向继续加速超过最高速；反向刹车与侧向转弯永远有效
        double scaledAlong = along > 0.0D
                ? along * Math.max(0.0D, 1.0D - curSpeed / MAX_ROLL_SPEED)
                : along;

        double newVx = vx + scaledAlong * velHatX + perpX * LATERAL_TURN_SCALE;
        double newVz = vz + scaledAlong * velHatZ + perpZ * LATERAL_TURN_SCALE;
        return new double[]{newVx, newVz};
    }

    // ======================= 3. 连续扫掠球体-玩家碰撞 =======================

    private static double[] resolvePlayerCollisions(ServerPlayer player, OtakuRoleData data,
            ServerLevel level, double vx, double vz) {
        double speed = Math.hypot(vx, vz);
        if (speed < HIT_MIN_SPEED) {
            return new double[]{vx, vz};
        }

        double curX = player.getX();
        double curZ = player.getZ();
        double segStartX = data.hasRollPrevPos() ? data.getRollPrevX() : curX;
        double segStartZ = data.hasRollPrevPos() ? data.getRollPrevZ() : curZ;
        double segEndX = curX + vx;
        double segEndZ = curZ + vz;

        double selfScale = player.getScale();
        double ballRadius = BASE_BALL_RADIUS * selfScale;
        double ballMinY = player.getY() - 0.15D;
        double ballMaxY = player.getY() + Math.max(player.getBbHeight(), 0.90D * selfScale) + 0.15D;
        double selfMass = selfScale > 1.05F ? 3.4D : 2.6D;

        for (ServerPlayer other : level.players()) {
            if (other == player || !other.isAlive() || other.isSpectator()) {
                continue;
            }
            if (data.isHitOnCooldown(other.getUUID())) {
                continue;
            }

            // 竖直重叠判定：不跨楼层/天花板隔空撞人
            double otherMinY = other.getY();
            double otherMaxY = otherMinY + other.getBbHeight();
            if (otherMinY > ballMaxY || otherMaxY < ballMinY) {
                continue;
            }

            double otherRadius = Math.max(0.30D, other.getBbWidth() * 0.5D);
            double hitRadius = ballRadius + otherRadius + HIT_CONTACT_MARGIN;

            // 连续扫掠：求目标 XZ 中心到球体运动线段 [segStart, segEnd] 的最近点
            double ox = other.getX();
            double oz = other.getZ();
            double abX = segEndX - segStartX;
            double abZ = segEndZ - segStartZ;
            double abLenSq = abX * abX + abZ * abZ;
            double t = abLenSq > 1.0E-8D
                    ? clamp01(((ox - segStartX) * abX + (oz - segStartZ) * abZ) / abLenSq)
                    : 0.0D;
            double closestX = segStartX + abX * t;
            double closestZ = segStartZ + abZ * t;

            double dx = ox - closestX;
            double dz = oz - closestZ;
            double distSq = dx * dx + dz * dz;
            if (distSq > hitRadius * hitRadius) {
                continue;
            }

            // 碰撞法线（由球心指向目标；中心重合时退回速度方向）
            double nx;
            double nz;
            if (distSq > 1.0E-6D) {
                double dist = Math.sqrt(distSq);
                nx = dx / dist;
                nz = dz / dist;
            } else {
                double curSpd = Math.hypot(vx, vz);
                if (curSpd < 1.0E-5D) {
                    continue;
                }
                nx = vx / curSpd;
                nz = vz / curSpd;
            }

            OtakuRoleData otherData = OtakuRole.isOtaku(other) ? OtakuRole.dataOf(other) : null;
            boolean otherRolling = otherData != null && otherData.isRolling();

            double otherVx = otherRolling ? otherData.getRollVelX() : other.getDeltaMovement().x;
            double otherVz = otherRolling ? otherData.getRollVelZ() : other.getDeltaMovement().z;

            // 相对接近速度：仅当球体确实在向目标逼近时才触发碰撞
            double vRelN = (vx - otherVx) * nx + (vz - otherVz) * nz;
            if (vRelN < HIT_MIN_APPROACH) {
                continue;
            }

            double impactRatio = clamp01(vRelN / MAX_ROLL_SPEED);
            if (otherRolling) {
                // 双肥宅「肉蛋葱鸡」对撞：等重弹性台球对弹！
                double otherMass = other.getScale() > 1.05F ? 3.4D : 2.6D;
                double restitution = 0.92D;
                double impulse = (1.0D + restitution) * vRelN / (1.0D / selfMass + 1.0D / otherMass);

                vx -= (impulse / selfMass) * nx;
                vz -= (impulse / selfMass) * nz;

                double newOtherVx = otherVx + (impulse / otherMass) * nx;
                double newOtherVz = otherVz + (impulse / otherMass) * nz;
                double otherSpeed = Math.hypot(newOtherVx, newOtherVz);
                if (otherSpeed > MAX_ROLL_SPEED * 1.15D) {
                    double k = (MAX_ROLL_SPEED * 1.15D) / otherSpeed;
                    newOtherVx *= k;
                    newOtherVz *= k;
                }
                otherData.setRollVelocity(newOtherVx, newOtherVz);
                otherData.setBounceGrace(Math.max(otherData.getBounceGrace(), 6));
                otherData.markHitCooldown(player.getUUID(), HIT_COOLDOWN_TICKS);
                other.setDeltaMovement(newOtherVx, Math.max(other.getDeltaMovement().y, 0.22D), newOtherVz);
                other.hurtMarked = true;

                data.setBounceGrace(Math.max(data.getBounceGrace(), 6));
                data.markHitCooldown(other.getUUID(), HIT_COOLDOWN_TICKS);
                // 双肉球对撞互相记录击飞归因，避免把队友弹下虚空逃避小脑惩罚
                OtakuKnockbackTracker.recordPush(other, player);
                OtakuKnockbackTracker.recordPush(player, other);
            } else {
                // 撞飞普通玩家：法向主推力 + 轻微切向带偏（擦边撞会斜向弹飞）
                double pushMag = HIT_PUSH_MIN + (HIT_PUSH_MAX - HIT_PUSH_MIN) * impactRatio;
                double vSelfN = vx * nx + vz * nz;
                double vSelfTanX = vx - vSelfN * nx;
                double vSelfTanZ = vz - vSelfN * nz;

                double pushX = nx * pushMag + vSelfTanX * 0.22D;
                double pushZ = nz * pushMag + vSelfTanZ * 0.22D;
                double lift = 0.22D + 0.30D * impactRatio;

                other.push(pushX, lift, pushZ);
                other.hurtMarked = true;
                // 记录撞击击飞归因：若目标被撞下虚空且为好人，触发原生小脑惩罚
                OtakuKnockbackTracker.recordPush(other, player);

                // 肉球自身承受按质量比衰减的轻微反冲与擦边偏转（巨化状态下更沉、更难被阻挡）
                double recoilFactor = 0.22D * (2.6D / selfMass);
                vx -= vRelN * recoilFactor * nx;
                vz -= vRelN * recoilFactor * nz;

                data.markHitCooldown(other.getUUID(), HIT_COOLDOWN_TICKS);
            }

            // 碰撞接触点音效与粒子
            double midX = (curX + ox) * 0.5D;
            double midY = Math.max(player.getY(), other.getY()) + 0.55D;
            double midZ = (curZ + oz) * 0.5D;
            float vol = (float) (0.55D + 0.45D * impactRatio);
            float pitch = otherRolling ? 0.78F : (float) (0.85D + 0.25D * impactRatio);
            level.playSound(null, midX, midY, midZ,
                    otherRolling ? SoundEvents.SLIME_SQUISH : SoundEvents.PLAYER_ATTACK_KNOCKBACK,
                    SoundSource.PLAYERS, vol, pitch);
            int particles = 4 + (int) Math.round(8.0D * impactRatio);
            level.sendParticles(ParticleTypes.CRIT, midX, midY, midZ, particles, 0.20D, 0.20D, 0.20D, 0.08D);
            level.sendParticles(ParticleTypes.CLOUD, midX, midY, midZ, 3, 0.15D, 0.10D, 0.15D, 0.03D);
        }

        return new double[]{vx, vz};
    }

    // ======================= 4. 竖直落地与顶棚弹跳 =======================

    private static double resolveVerticalBounce(ServerPlayer player, OtakuRoleData data, double vy) {
        double lastVy = data.getRollLastVy();

        if (!player.onGround()) {
            data.setRollGroundedTicks(0);
            if (vy < 0.0D && -vy > data.getRollPeakFallSpeed()) {
                data.setRollPeakFallSpeed(-vy);
            }
            // 撞到低矮车厢顶棚：柔和向下弹回，防止粘顶
            if (player.verticalCollision && lastVy > 0.16D && vy <= 0.01D) {
                vy = -lastVy * 0.45D;
                if (player.level() instanceof ServerLevel level) {
                    level.playSound(null, player.getX(), player.getY() + player.getBbHeight(), player.getZ(),
                            SoundEvents.SLIME_SQUISH, SoundSource.PLAYERS, 0.40F, 0.95F);
                }
            }
            data.setRollLastVy(vy);
            return vy;
        }

        // 落地瞬间：取峰值下落速度与上一 tick 速度较大者，避免网络帧抖动漏弹
        double impactFall = Math.max(data.getRollPeakFallSpeed(), Math.max(0.0D, -lastVy));
        if (impactFall >= VERTICAL_MIN_FALL) {
            double bounce = Math.min(impactFall * VERTICAL_RESTITUTION, data.getRollBounceCap());
            if (bounce > 0.12D) {
                data.setRollBounceCap(bounce * VERTICAL_BOUNCE_DECAY);
                data.setRollPeakFallSpeed(0.0D);
                data.setRollGroundedTicks(0);
                data.setRollLastVy(bounce);
                if (player.level() instanceof ServerLevel level) {
                    float ratio = (float) clamp01(impactFall / 0.85D);
                    level.playSound(null, player.getX(), player.getY(), player.getZ(),
                            SoundEvents.SLIME_SQUISH, SoundSource.PLAYERS, 0.45F + 0.40F * ratio, 0.70F + 0.25F * ratio);
                    level.sendParticles(ParticleTypes.CLOUD, player.getX(), player.getY() + 0.1D, player.getZ(),
                            4 + Math.round(5.0F * ratio), 0.22D, 0.04D, 0.22D, 0.04D);
                }
                return bounce;
            }
        }

        // 稳定贴地若干 tick 后重置弹跳上限，方便同一次技能里二次从高台滚落再次弹跳
        int grounded = data.getRollGroundedTicks() + 1;
        data.setRollGroundedTicks(grounded);
        if (grounded >= GROUNDED_RESET_TICKS) {
            data.setRollBounceCap(Double.MAX_VALUE);
            data.setRollPeakFallSpeed(0.0D);
        }
        data.setRollLastVy(vy);
        return vy;
    }

    // ======================= 工具方法 =======================

    private static Vec3 inputDirection(Player player, float forward, float strafe, double scale) {
        double lenSqr = forward * forward + strafe * strafe;
        if (lenSqr < 1.0E-7D) {
            return Vec3.ZERO;
        }
        double norm = lenSqr > 1.0D ? Math.sqrt(lenSqr) : 1.0D;
        float yaw = player.getYRot();
        float sin = (float) Math.sin(Math.toRadians(yaw));
        float cos = (float) Math.cos(Math.toRadians(yaw));
        double x = (strafe * cos - forward * sin) / norm;
        double z = (forward * cos + strafe * sin) / norm;
        return new Vec3(x * scale, 0.0D, z * scale);
    }

    private static double clamp01(double value) {
        return Math.max(0.0D, Math.min(1.0D, value));
    }
}
