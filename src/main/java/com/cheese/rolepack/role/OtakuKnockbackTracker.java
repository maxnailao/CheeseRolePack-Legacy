package com.cheese.rolepack.role;

import io.wifi.starrailexpress.event.EarlyKillPlayer;
import io.wifi.starrailexpress.game.GameConstants;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 肥宅击飞（炸鸡礼花击飞 + 「肉蛋葱鸡」滚动撞击）的虚空/坠落击杀归因追踪器。
 *
 * <p>当玩家被炸鸡或滚动撞飞并在归因窗口内坠落虚空/掉出列车（{@code fell_out_of_train}、
 * {@code fall_damage}、{@code cant_swim_drowned}、{@code swim_in_lava}）身亡时，
 * 通过 SRE 官方事件 {@link EarlyKillPlayer#FIND_KILLER_EVENT} 将真实击杀者归因给击飞者，
 * 从而完整接入 SRE / Noellesroles 原生 {@code XiaoNaoHandler} 小脑惩罚流程：</p>
 * <ul>
 *   <li>好人将好人撞下虚空：自动触发原生小脑惩罚（扣杀违规记录 + {@code shot_innocent} 处决 + 遵守服务器 {@code accidentalKillPunishment} 配置与特殊职业豁免）；</li>
 *   <li>好人将杀手/中立撞下虚空：不触发小脑惩罚，且正常计入击杀归因；</li>
 *   <li>若被击飞者在实体地面安全站立/行走超过 1.5 秒，自动清除归因，避免后续自己失足跳车误罚。</li>
 * </ul>
 */
public final class OtakuKnockbackTracker {

    /** 击飞归因最长持续时间（8 秒 = 160 tick，与 SRE 噪音制造者一致）。 */
    private static final long MAX_ATTRIBUTION_TICKS = 8L * 20L;

    /** 刚被击飞后的起飞宽限期（0.5 秒），避免击飞当帧尚未离地就被误判为安全落地。 */
    private static final long INITIAL_LAUNCH_GRACE_TICKS = 10L;

    /** 在地面连续安全停留满 1.5 秒（30 tick）后清除归因（允许擦碰护栏/车顶后再滑落虚空仍正常归因）。 */
    private static final int SAFE_GROUNDED_CLEAR_TICKS = 30;

    private static final class PushRecord {
        final UUID pusherUuid;
        final long pushTick;
        final long expiryTick;
        int safeGroundedTicks;

        PushRecord(UUID pusherUuid, long pushTick, long expiryTick) {
            this.pusherUuid = pusherUuid;
            this.pushTick = pushTick;
            this.expiryTick = expiryTick;
        }
    }

    private static final Map<UUID, PushRecord> ACTIVE_PUSHES = new ConcurrentHashMap<>();

    private static boolean registered = false;

    private OtakuKnockbackTracker() {
    }

    /** 注册 SRE 的 {@link EarlyKillPlayer#FIND_KILLER_EVENT} 归因回调（幂等）。 */
    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        EarlyKillPlayer.FIND_KILLER_EVENT.register(OtakuKnockbackTracker::findTrueKiller);
    }

    /**
     * 记录一次击飞事件（由炸鸡击飞或肉蛋葱鸡滚动撞击调用）。
     *
     * @param victim 被击飞的玩家
     * @param pusher 施加击飞的玩家
     */
    public static void recordPush(ServerPlayer victim, ServerPlayer pusher) {
        if (victim == null || pusher == null || victim == pusher) {
            return;
        }
        if (!victim.isAlive() || victim.isSpectator()) {
            return;
        }
        long now = victim.serverLevel().getGameTime();
        ACTIVE_PUSHES.put(victim.getUUID(), new PushRecord(pusher.getUUID(), now, now + MAX_ATTRIBUTION_TICKS));
    }

    /** 每服务端 tick 维护归因窗口：过期清理 + 安全落地恢复清理。 */
    public static void tick(MinecraftServer server) {
        if (ACTIVE_PUSHES.isEmpty()) {
            return;
        }
        var it = ACTIVE_PUSHES.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            ServerPlayer victim = server.getPlayerList().getPlayer(entry.getKey());
            if (victim == null || !victim.isAlive() || victim.isSpectator()) {
                it.remove();
                continue;
            }
            PushRecord record = entry.getValue();
            long now = victim.serverLevel().getGameTime();
            if (now > record.expiryTick) {
                it.remove();
                continue;
            }
            if (now - record.pushTick >= INITIAL_LAUNCH_GRACE_TICKS) {
                if (victim.onGround()) {
                    record.safeGroundedTicks++;
                    if (record.safeGroundedTicks >= SAFE_GROUNDED_CLEAR_TICKS) {
                        it.remove();
                    }
                } else {
                    record.safeGroundedTicks = 0;
                }
            }
        }
    }

    /** SRE {@code EarlyKillPlayer.FIND_KILLER_EVENT} 处理器。 */
    private static Player findTrueKiller(Player victim, Player originalKiller,
            ResourceLocation deathReason, boolean force) {
        if (!(victim instanceof ServerPlayer serverVictim) || !isVoidOrFallDeath(deathReason)) {
            return null;
        }
        PushRecord record = ACTIVE_PUSHES.get(serverVictim.getUUID());
        if (record == null) {
            return null;
        }
        long now = serverVictim.serverLevel().getGameTime();
        if (now > record.expiryTick) {
            ACTIVE_PUSHES.remove(serverVictim.getUUID());
            return null;
        }
        // 不在此处提前移除：若 killPlayer 被拦截后同 tick 走 forceKillPlayer 兜底，仍需命中归因；
        // 玩家死亡变成旁观者后，tick() 会在同 tick 末尾立刻清理该记录。
        Player pusher = serverVictim.serverLevel().getPlayerByUUID(record.pusherUuid);
        if (!(pusher instanceof ServerPlayer) || pusher == serverVictim) {
            return null;
        }
        return pusher;
    }

    /** 判断死因是否属于被撞下虚空 / 掉出列车 / 坠落 / 落水岩浆等环境地形击杀。 */
    private static boolean isVoidOrFallDeath(ResourceLocation reason) {
        if (reason == null) {
            return false;
        }
        if (GameConstants.DeathReasons.FELL_OUT_OF_TRAIN.equals(reason)
                || GameConstants.DeathReasons.FALL_DAMAGE.equals(reason)
                || GameConstants.DeathReasons.CANNOT_SWIM.equals(reason)
                || GameConstants.DeathReasons.LAVA.equals(reason)) {
            return true;
        }
        String path = reason.getPath();
        return "fell_out_of_train".equals(path)
                || "fall_damage".equals(path)
                || "cant_swim_drowned".equals(path)
                || "swim_in_lava".equals(path);
    }
}
