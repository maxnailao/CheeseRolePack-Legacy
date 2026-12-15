package com.cheese.rolepack.content.entity;

import com.cheese.rolepack.CheeseRolePack;
import com.cheese.rolepack.content.item.Rpg7Item;
import com.cheese.rolepack.content.item.Rpg7ShootPayload;
import com.cheese.rolepack.init.ModEntities;
import com.cheese.rolepack.init.ModItems;
import com.cheese.rolepack.init.ModSounds;
import io.wifi.starrailexpress.game.GameUtils;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.jetbrains.annotations.Nullable;

/**
 * RPG-7 火箭弹抛射物（移植自 Ricord / noellesroles）。
 * <ul>
 *   <li>匀速直线飞行（完全无下坠、无空气阻力衰减），连续喷射尾焰、火星与浓密烟柱；</li>
 *   <li>飞行距离超过 {@link Rpg7Item#MAX_RANGE}（500 格）未命中时自然消失（不引爆）；</li>
 *   <li>命中方块或实体后引爆：C4 范围、严格不穿墙（视线被实体方块遮挡即无效），
 *       附带白闪、火球、水平冲击波环、火星弹片与上升浓烟柱，范围内存活玩家被击杀；</li>
 *   <li>渲染见 {@link Rpg7RocketRenderer}（复用火箭弹物品模型）。</li>
 * </ul>
 */
public class Rpg7RocketEntity extends AbstractArrow {

    /** 粒子远距广播半径（格），覆盖整张对局地图。 */
    private static final double VFX_VISIBLE_RANGE = 256.0D;

    /** 飞行尾迹每 tick 的插值采样段数（4 格/tick ÷ 8 = 每 0.5 格一个采样点，彻底消除断层）。 */
    private static final int TRAIL_INTERP_STEPS = 8;

    /** 极端兜底存活时间（60 秒），防止速度为 0 时实体永存。 */
    private static final int MAX_FLIGHT_TICKS = 20 * 60;

    /** 发射起点坐标，用于精确计算已飞行距离（超过 500 格自然消失）。 */
    private @Nullable Vec3 originPos;

    /** 恒定飞行速度向量：用于抵消 AbstractArrow 默认的 0.99 空气阻力，保持真正匀速直线飞行。 */
    private @Nullable Vec3 flightVelocity;

    public Rpg7RocketEntity(EntityType<? extends AbstractArrow> entityType, Level level) {
        super(entityType, level);
        this.pickup = Pickup.DISALLOWED;
        this.setNoGravity(true);
    }

    public Rpg7RocketEntity(EntityType<? extends AbstractArrow> entityType, LivingEntity owner, Level level) {
        super(entityType, owner, level, ModItems.RPG7_AMMO.getDefaultInstance(), null);
        this.pickup = Pickup.DISALLOWED;
        this.setNoGravity(true);
    }

    /** 记录发射起点。 */
    public void markLaunchOrigin(Vec3 pos) {
        this.originPos = pos;
    }

    @Override
    protected double getDefaultGravity() {
        return Rpg7Item.ROCKET_GRAVITY;
    }

    @Override
    protected float getWaterInertia() {
        return Rpg7Item.ROCKET_GRAVITY <= 0.0D ? 1.0F : super.getWaterInertia();
    }

    @Override
    public void shoot(double x, double y, double z, float velocity, float inaccuracy) {
        super.shoot(x, y, z, velocity, inaccuracy);
        this.flightVelocity = this.getDeltaMovement();
        this.setNoGravity(Rpg7Item.ROCKET_GRAVITY <= 0.0D);
    }

    @Override
    public void tick() {
        Vec3 prevPos = this.position();
        if (this.originPos == null) {
            this.originPos = prevPos;
        }
        if (this.flightVelocity == null && this.getDeltaMovement().lengthSqr() > 1.0E-6D) {
            this.flightVelocity = this.getDeltaMovement();
        }

        // 同步无重力状态（若动态调过 ROCKET_GRAVITY 也能即时生效）
        boolean zeroDrop = Rpg7Item.ROCKET_GRAVITY <= 0.0D;
        if (this.isNoGravity() != zeroDrop) {
            this.setNoGravity(zeroDrop);
        }

        super.tick();
        if (this.isRemoved()) {
            return;
        }

        // 抵消 AbstractArrow 每 tick 乘 0.99 的空气阻力，保证完全无下坠且能匀速飞满 500 格
        if (!this.inGround && zeroDrop && this.flightVelocity != null) {
            this.setDeltaMovement(this.flightVelocity);
        }

        if (this.level().isClientSide) {
            if (!this.inGround) {
                spawnFlightTrail(prevPos, this.position());
            }
            return;
        }

        // 服务端：射出超过 MAX_RANGE（500 格）或超兜底时间 → 自然消失（不引爆）
        double maxRange = Rpg7Item.MAX_RANGE;
        if (this.originPos.distanceToSqr(this.position()) > maxRange * maxRange
                || this.tickCount > MAX_FLIGHT_TICKS) {
            if (this.level() instanceof ServerLevel serverLevel) {
                spawnBurnoutPuff(serverLevel, this.position());
            }
            this.discard();
        }
    }

    /**
     * 客户端真实火箭飞行尾迹：沿本 tick 轨迹密集插值生成尾焰、浓烟柱与高温火星，并叠加轻微推进器呼啸声。
     */
    private void spawnFlightTrail(Vec3 from, Vec3 to) {
        Vec3 delta = to.subtract(from);
        double dist = delta.length();
        Vec3 dir;
        if (dist > 1.0E-4D) {
            dir = delta.scale(1.0D / dist);
        } else if (this.flightVelocity != null && this.flightVelocity.lengthSqr() > 1.0E-6D) {
            dir = this.flightVelocity.normalize();
        } else {
            return;
        }

        Level level = this.level();
        RandomSource random = this.random;

        // 沿 4 格/tick 的飞行段插值 8 个点，把烟带拉成连续丝带而不是稀疏圆点
        for (int i = 0; i < TRAIL_INTERP_STEPS; i++) {
            double t = (double) i / (double) TRAIL_INTERP_STEPS;
            // 偏移到火箭尾部喷口处
            double px = from.x + delta.x * t - dir.x * 0.45D;
            double py = from.y + delta.y * t - dir.y * 0.45D;
            double pz = from.z + delta.z * t - dir.z * 0.45D;

            // 1) 持续滞空的厚重尾烟带（每 2 步生成 1 个远距可见篝火烟，形成逼真火箭弹道烟柱）
            if ((i & 1) == 0) {
                double sx = (random.nextDouble() - 0.5D) * 0.025D - dir.x * 0.015D;
                double sy = 0.008D + (random.nextDouble() - 0.5D) * 0.015D;
                double sz = (random.nextDouble() - 0.5D) * 0.025D - dir.z * 0.015D;
                level.addAlwaysVisibleParticle(ParticleTypes.CAMPFIRE_COSY_SMOKE, true, px, py, pz, sx, sy, sz);
            }

            // 2) 喷口紧邻的高速乱流黑灰烟
            double tx = (random.nextDouble() - 0.5D) * 0.04D - dir.x * 0.08D;
            double ty = (random.nextDouble() - 0.5D) * 0.04D - dir.y * 0.08D;
            double tz = (random.nextDouble() - 0.5D) * 0.04D - dir.z * 0.08D;
            level.addAlwaysVisibleParticle(ParticleTypes.SMOKE, true, px, py, pz, tx, ty, tz);

            // 3) 灼热尾焰核心（靠近当前喷口后半段）
            if (i >= TRAIL_INTERP_STEPS - 4) {
                double fx = -dir.x * 0.20D + (random.nextDouble() - 0.5D) * 0.035D;
                double fy = -dir.y * 0.20D + (random.nextDouble() - 0.5D) * 0.035D;
                double fz = -dir.z * 0.20D + (random.nextDouble() - 0.5D) * 0.035D;
                level.addAlwaysVisibleParticle(
                        i >= TRAIL_INTERP_STEPS - 2 ? ParticleTypes.FLAME : ParticleTypes.SMALL_FLAME,
                        true, px, py, pz, fx, fy, fz);
            }
        }

        // 4) 高温推进剂火星（从尾喷口向后溅出并受重力自然下坠）
        double nozzleX = to.x - dir.x * 0.5D;
        double nozzleY = to.y - dir.y * 0.5D;
        double nozzleZ = to.z - dir.z * 0.5D;
        level.addParticle(ParticleTypes.LAVA, true, nozzleX, nozzleY, nozzleZ,
                -dir.x * 0.15D + (random.nextDouble() - 0.5D) * 0.08D,
                -dir.y * 0.15D + (random.nextDouble() - 0.5D) * 0.08D,
                -dir.z * 0.15D + (random.nextDouble() - 0.5D) * 0.08D);

        // 5) 火箭引擎高速掠过时的燃烧呼啸声（仅本地微弱环境音）
        if (this.tickCount % 3 == 0) {
            level.playLocalSound(to.x, to.y, to.z, SoundEvents.FIRE_AMBIENT,
                    SoundSource.PLAYERS, 0.55F, 1.65F, false);
        }
    }

    /** 超过最大射程燃尽消失时的一小团余烟（无爆炸伤害）。 */
    private static void spawnBurnoutPuff(ServerLevel level, Vec3 pos) {
        sendLongRangeParticles(level, ParticleTypes.CAMPFIRE_COSY_SMOKE,
                pos.x, pos.y, pos.z, 6, 0.25D, 0.25D, 0.25D, 0.02D);
        sendLongRangeParticles(level, ParticleTypes.SMOKE,
                pos.x, pos.y, pos.z, 10, 0.3D, 0.3D, 0.3D, 0.04D);
    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        if (this.originPos != null) {
            tag.putDouble("OriginX", this.originPos.x);
            tag.putDouble("OriginY", this.originPos.y);
            tag.putDouble("OriginZ", this.originPos.z);
        }
        if (this.flightVelocity != null) {
            tag.putDouble("FlightVelX", this.flightVelocity.x);
            tag.putDouble("FlightVelY", this.flightVelocity.y);
            tag.putDouble("FlightVelZ", this.flightVelocity.z);
        }
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        if (tag.contains("OriginX")) {
            this.originPos = new Vec3(tag.getDouble("OriginX"), tag.getDouble("OriginY"), tag.getDouble("OriginZ"));
        }
        if (tag.contains("FlightVelX")) {
            this.flightVelocity = new Vec3(
                    tag.getDouble("FlightVelX"), tag.getDouble("FlightVelY"), tag.getDouble("FlightVelZ"));
        }
    }

    @Override
    protected void onHitEntity(EntityHitResult result) {
        if (this.level().isClientSide) {
            return;
        }
        explode();
    }

    @Override
    protected void onHitBlock(BlockHitResult result) {
        if (this.level().isClientSide) {
            return;
        }
        explode();
    }

    @Override
    protected ItemStack getDefaultPickupItem() {
        return ModItems.RPG7_AMMO.getDefaultInstance();
    }

    /** 服务端引爆：C4 范围、严格不穿墙、多层真实爆炸特效。 */
    private void explode() {
        if (this.isRemoved()) {
            return;
        }
        ServerLevel level = (ServerLevel) this.level();
        Vec3 center = this.position();

        // 分层爆炸音效：压低音调的重型爆炸主音 + 高能爆裂冲击声
        level.playSound(null, center.x, center.y, center.z, SoundEvents.GENERIC_EXPLODE,
                SoundSource.BLOCKS, 5.0f, 0.75f);
        level.playSound(null, center.x, center.y, center.z, SoundEvents.FIREWORK_ROCKET_LARGE_BLAST,
                SoundSource.BLOCKS, 4.0f, 0.60f);

        spawnExplosionEffects(level, center);

        double radius = Rpg7Item.BLAST_RADIUS;
        Player attacker = this.getOwner() instanceof Player p ? p : null;
        // 本次爆炸的赏金封顶基准：整次爆炸**只取一次**，炸死多人合计也不超过 MAX_MONEY_PER_KILL
        int balanceBefore = balanceOf(attacker);

        for (ServerPlayer victim : level.players()) {
            if (!victim.isAlive() || victim.isSpectator() || victim.isCreative()) {
                continue;
            }
            if (victim.distanceToSqr(center) > radius * radius) {
                continue;
            }
            if (!hasClearLineOfSight(level, center, victim)) {
                continue;
            }
            // ———— 赏金封顶 350（对齐 RKD 对 SRE 的补丁，但不需要修改 SRE 本体）————
            // SRE 在 GameUtils.killPlayer 内部对「可使用杀手特性」的 killer 同步调用
            // SREPlayerShopComponent#addToBalance(gift)，gift = 事件加成 + 每杀赏金。
            // RKD 是在 SRE 源码里把 gift 夹到 350；附加模组改不了 SRE，
            // 于是改为「击杀前后对余额做差，超出部分回退」，玩家最终到手的金额与封顶结果一致。
            GameUtils.killPlayer(victim, true, attacker, CheeseRolePack.id("rpg_explosion"));
        }
        // 整次爆炸在这里统一结算封顶（而不是每名受害者各封顶一次）
        capExplosionReward(attacker, balanceBefore);
        this.discard();
    }

    /**
     * 多层真实爆炸特效（256 格远距可见）：
     * 瞬时白闪 → 核心火球 → 贴地水平冲击波环 → 飞溅火星弹片 → 翻滚浓烟与滞空上升烟柱。
     */
    private static void spawnExplosionEffects(ServerLevel level, Vec3 center) {
        double cx = center.x;
        double cy = center.y;
        double cz = center.z;

        // 1) 爆心瞬时白闪（高能装药引爆感）
        sendLongRangeParticles(level, ParticleTypes.FLASH, cx, cy + 0.3D, cz, 3, 0.35D, 0.35D, 0.35D, 0.0D);

        // 2) 核心火球与翻滚爆轰球
        sendLongRangeParticles(level, ParticleTypes.EXPLOSION_EMITTER, cx, cy + 0.2D, cz, 2, 0.6D, 0.4D, 0.6D, 0.1D);
        sendLongRangeParticles(level, ParticleTypes.EXPLOSION, cx, cy + 0.5D, cz, 14, 2.0D, 1.1D, 2.0D, 0.05D);
        sendLongRangeParticles(level, ParticleTypes.FLAME, cx, cy + 0.3D, cz, 90, 0.9D, 0.6D, 0.9D, 0.32D);
        sendLongRangeParticles(level, ParticleTypes.SMALL_FLAME, cx, cy + 0.4D, cz, 50, 1.2D, 0.8D, 1.2D, 0.22D);

        // 3) 贴地水平冲击波环（24 方向向外高速横扫的白色气浪 + 气尘）
        final int ringSegments = 24;
        for (int i = 0; i < ringSegments; i++) {
            double angle = (Math.PI * 2.0D * i) / ringSegments;
            double cos = Math.cos(angle);
            double sin = Math.sin(angle);
            // count = 0 时，(dx, dy, dz) * speed 为精确速度向量
            sendLongRangeParticles(level, ParticleTypes.CLOUD,
                    cx + cos * 0.5D, cy + 0.25D, cz + sin * 0.5D,
                    0, cos, 0.04D, sin, 0.68D);
            if ((i & 1) == 0) {
                sendLongRangeParticles(level, ParticleTypes.POOF,
                        cx + cos * 0.8D, cy + 0.35D, cz + sin * 0.8D,
                        0, cos, 0.12D, sin, 0.50D);
            }
        }

        // 4) 炽热飞溅弹片与火星（受重力呈抛物线飞散）
        sendLongRangeParticles(level, ParticleTypes.LAVA, cx, cy + 0.4D, cz, 45, 1.1D, 0.6D, 1.1D, 0.25D);

        // 5) 爆炸区翻滚黑灰浓烟
        sendLongRangeParticles(level, ParticleTypes.LARGE_SMOKE, cx, cy + 0.6D, cz, 75, 2.4D, 1.2D, 2.4D, 0.10D);
        sendLongRangeParticles(level, ParticleTypes.SMOKE, cx, cy + 0.5D, cz, 55, 2.0D, 1.0D, 2.0D, 0.16D);

        // 6) 滞空上升蘑菇烟柱（爆炸后在空中缓缓升腾持续数秒）
        final int plumeCount = 12;
        for (int i = 0; i < plumeCount; i++) {
            double angle = (Math.PI * 2.0D * i) / plumeCount;
            double r = (i % 2 == 0) ? 0.55D : 1.15D;
            double px = cx + Math.cos(angle) * r;
            double pz = cz + Math.sin(angle) * r;
            double py = cy + 0.4D + (i % 3) * 0.45D;
            sendLongRangeParticles(level, ParticleTypes.CAMPFIRE_COSY_SMOKE,
                    px, py, pz,
                    0, Math.cos(angle) * 0.03D, 0.09D + (i % 3) * 0.025D, Math.sin(angle) * 0.03D, 1.0D);
        }
    }

    /** 发射瞬间特效：炮口焰 + 经典 RPG-7 后喷尾焰/尾烟（Backblast，纯视觉无伤害）。 */
    private static void spawnLaunchEffects(ServerLevel level, Vec3 eye, Vec3 look) {
        // 炮口火光与火焰
        Vec3 muzzle = eye.add(look.scale(0.85D)).add(0.0D, -0.1D, 0.0D);
        sendLongRangeParticles(level, ParticleTypes.FLASH, muzzle.x, muzzle.y, muzzle.z, 1, 0.0D, 0.0D, 0.0D, 0.0D);
        sendLongRangeParticles(level, ParticleTypes.FLAME, muzzle.x, muzzle.y, muzzle.z, 10, 0.12D, 0.12D, 0.12D, 0.08D);
        sendLongRangeParticles(level, ParticleTypes.LAVA, muzzle.x, muzzle.y, muzzle.z, 5, 0.1D, 0.1D, 0.1D, 0.05D);

        // 后喷尾焰/尾烟（沿 -look 方向喷向射手身后）
        Vec3 back = eye.subtract(look.scale(0.95D)).add(0.0D, -0.15D, 0.0D);
        for (int i = 0; i < 6; i++) {
            double spreadX = (level.random.nextDouble() - 0.5D) * 0.35D;
            double spreadY = (level.random.nextDouble() - 0.5D) * 0.25D;
            double spreadZ = (level.random.nextDouble() - 0.5D) * 0.35D;
            sendLongRangeParticles(level, ParticleTypes.CLOUD,
                    back.x, back.y, back.z,
                    0, -look.x + spreadX, -look.y + spreadY, -look.z + spreadZ, 0.32D);
        }
        sendLongRangeParticles(level, ParticleTypes.CAMPFIRE_COSY_SMOKE,
                back.x, back.y, back.z, 5, 0.25D, 0.2D, 0.25D, 0.04D);
        sendLongRangeParticles(level, ParticleTypes.SMALL_FLAME,
                back.x, back.y, back.z, 6, 0.15D, 0.15D, 0.15D, 0.06D);
    }

    /** 向 256 格内的玩家广播远距粒子（突破原版 32 格粒子可见距离限制）。 */
    private static void sendLongRangeParticles(ServerLevel level, ParticleOptions particle,
            double x, double y, double z, int count, double dx, double dy, double dz, double speed) {
        double maxDistSqr = VFX_VISIBLE_RANGE * VFX_VISIBLE_RANGE;
        for (ServerPlayer player : level.players()) {
            if (player.distanceToSqr(x, y, z) <= maxDistSqr) {
                level.sendParticles(player, particle, true, x, y, z, count, dx, dy, dz, speed);
            }
        }
    }

    /** 读杀手当前余额；任何异常/拿不到都返回 -1，表示「不参与封顶」。 */
    private static int balanceOf(Player player) {
        if (player == null) {
            return -1;
        }
        try {
            return io.wifi.starrailexpress.cca.SREPlayerShopComponent.KEY.get(player).balance;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** 若「这一次爆炸」让杀手总收入超过 Rpg7Item.MAX_MONEY_PER_KILL，则把超出部分一次性回退。 */
    private static void capExplosionReward(Player killer, int balanceBefore) {
        if (killer == null || balanceBefore < 0) {
            return;
        }
        try {
            io.wifi.starrailexpress.cca.SREPlayerShopComponent shop =
                    io.wifi.starrailexpress.cca.SREPlayerShopComponent.KEY.get(killer);
            int gained = shop.balance - balanceBefore;
            if (gained > Rpg7Item.MAX_MONEY_PER_KILL) {
                shop.setBalance(balanceBefore + Rpg7Item.MAX_MONEY_PER_KILL);
                CheeseRolePack.LOGGER.info("[RPGReward] {} 本次火箭弹爆炸共获得 {}，超过单次上限 {}，已封顶",
                        killer.getName().getString(), gained, Rpg7Item.MAX_MONEY_PER_KILL);
            }
        } catch (Throwable ignored) {
            // 拿不到商店组件时静默跳过，绝不影响爆炸本身
        }
    }
    /** 从爆炸中心到目标（眼睛或身体中心）做射线检测，任一畅通即视为可命中（不穿墙）。 */
    private static boolean hasClearLineOfSight(ServerLevel level, Vec3 from, ServerPlayer victim) {
        Vec3 eye = victim.getEyePosition();
        Vec3 body = victim.position().add(0.0, victim.getBbHeight() * 0.5, 0.0);
        return clearLine(level, from, eye) || clearLine(level, from, body);
    }

    private static boolean clearLine(ServerLevel level, Vec3 from, Vec3 to) {
        BlockHitResult hit = level.clip(new ClipContext(from, to,
                ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty()));
        return hit.getType() == HitResult.Type.MISS;
    }

    // === 服务端射击 / 装填入口（由 Rpg7ShootPayload 调用） ===

    public static void handleAction(ServerPlayer player, Rpg7ShootPayload.Action action) {
        ItemStack stack = player.getMainHandItem();
        if (!stack.is(ModItems.RPG7)) {
            return;
        }
        // 安全时间：服务端权威拦截（开火与装填都禁用），静默返回
        if (Rpg7Item.isInSafeTime(player)) {
            return;
        }
        switch (action) {
            case SHOOT -> handleShoot(player, stack);
            case RELOAD -> handleReload(player, stack);
        }
    }

    private static void handleShoot(ServerPlayer player, ItemStack stack) {
        if (player.getCooldowns().isOnCooldown(stack.getItem())) {
            return;
        }
        if (Rpg7Item.getAmmoCount(stack) <= 0) {
            return;
        }

        if (!player.isCreative()) {
            Rpg7Item.setAmmoCount(stack, Rpg7Item.getAmmoCount(stack) - 1);
        }
        // 炮管冷却：冒险模式 30 秒，其余用默认值
        player.getCooldowns().addCooldown(stack.getItem(), Rpg7Item.cooldownTicksFor(player));

        ServerLevel level = player.serverLevel();
        Vec3 look = player.getLookAngle();
        Vec3 eye = player.getEyePosition();

        Rpg7RocketEntity rocket = new Rpg7RocketEntity(ModEntities.RPG7_ROCKET, player, level);
        Vec3 spawnPos = new Vec3(eye.x + look.x * 0.5, eye.y + look.y * 0.5 - 0.1, eye.z + look.z * 0.5);
        rocket.setPos(spawnPos.x, spawnPos.y, spawnPos.z);
        rocket.markLaunchOrigin(spawnPos);
        rocket.shoot(look.x, look.y, look.z, Rpg7Item.ROCKET_SPEED, 0);
        level.addFreshEntity(rocket);

        // 发射瞬间炮口焰 + 经典 RPG-7 尾喷烟
        spawnLaunchEffects(level, eye, look);

        // 狙击枪式的全场音效：可听半径已在 ModSounds 里固定为 512 格，
        // 这里再把音量拉高（4.0 = 远距离也够响），音调略降一点更像「大枪」。
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
                ModSounds.RPG7_SHOOT, SoundSource.PLAYERS, 4.0F, 0.9F);
    }

    private static void handleReload(ServerPlayer player, ItemStack stack) {
        if (player.getCooldowns().isOnCooldown(stack.getItem())) {
            return;
        }
        if (Rpg7Item.getAmmoCount(stack) >= Rpg7Item.MAX_AMMO) {
            return;
        }

        boolean hasAmmo = false;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            ItemStack inv = player.getInventory().getItem(i);
            if (inv.is(ModItems.RPG7_AMMO)) {
                if (!player.isCreative()) {
                    inv.shrink(1);
                }
                hasAmmo = true;
                break;
            }
        }
        if (!hasAmmo) {
            return;
        }

        Rpg7Item.setAmmoCount(stack, 1);
        // 换弹后进入换弹冷却（5 秒）。以前这里不加冷却，只有客户端那份 1 秒的冷却，
        // 于是服务端可以被连续触发换弹 —— 两端都按 RELOAD_TICKS 对齐。
        player.getCooldowns().addCooldown(stack.getItem(), Rpg7Item.RELOAD_TICKS);
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.ARMOR_EQUIP_IRON, SoundSource.PLAYERS, 0.6f, 1f);
    }
}
