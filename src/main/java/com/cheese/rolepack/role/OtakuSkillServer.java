package com.cheese.rolepack.role;

import com.cheese.rolepack.CheeseRolePack;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.level.ServerPlayer;

/**
 * 「肥宅」的服务端 tick 驱动。
 *
 * <p>每 tick 遍历所有玩家，只对<b>正在扮演肥宅</b>的人执行
 * {@link OtakuRole#tickPlayer}（缓慢维持、任务计数、滚动物理、冷却递减）。</p>
 *
 * <p>用全局 tick 而不是职业自带 tick 事件的原因：滚动需要每 tick 连续施加
 * 速度与碰撞处理，用全局 tick 最直接，也方便在职业未分配时安全跳过。</p>
 */
final class OtakuSkillServer {

    private OtakuSkillServer() {
    }

    static void register() {
        OtakuKnockbackTracker.register();
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            OtakuKnockbackTracker.tick(server);
            for (var level : server.getAllLevels()) {
                for (ServerPlayer player : level.players()) {
                    try {
                        if (!OtakuRole.isOtaku(player)) {
                            // 不是肥宅：如果他身上还有我们挂的滚动状态，清掉
                            OtakuRoleData stale = OtakuRole.dataOf(player);
                            if (stale != null && stale.isRolling()) {
                                OtakuRole.endRoll(player, stale);
                            }
                            continue;
                        }
                        OtakuRoleData data = OtakuRole.dataOf(player);
                        if (data != null) {
                            OtakuRole.tickPlayer(player, data);
                        }
                    } catch (Throwable t) {
                        // 单个玩家出错不能影响整局
                        CheeseRolePack.LOGGER.debug("[肥宅] tick 异常（已忽略）", t);
                    }
                }
            }
        });
    }
}
