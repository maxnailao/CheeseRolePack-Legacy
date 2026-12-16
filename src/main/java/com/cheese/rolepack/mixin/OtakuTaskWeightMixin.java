package com.cheese.rolepack.mixin;

import com.cheese.rolepack.role.OtakuRole;
import com.cheese.rolepack.role.OtakuTaskSelector;
import io.wifi.starrailexpress.cca.SREPlayerTaskComponent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

/**
 * 覆盖交互方块随机发任务路径（{@code EntityInteractionBlockEntity#generateRandomTask(ServerPlayer)}），
 * 与 {@link OtakuRegularTaskWeightMixin} 共用同一套三桶加权规则：
 * <b>50% 吃喝（EAT / DRINK）、40% 锻炼（EXERCISE）、10% 其它任务</b>。
 */
@Mixin(targets = "io.wifi.starrailexpress.content.block_entity.EntityInteractionBlockEntity")
public class OtakuTaskWeightMixin {

    @Unique
    private static final ThreadLocal<ServerPlayer> CHEESEROLEPACK$CURRENT_PLAYER = new ThreadLocal<>();

    @Redirect(method = "generateRandomTask", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/RandomSource;nextInt(I)I"))
    private static int cheeserolepack$weightedTaskIndex(RandomSource random, int bound) {
        ServerPlayer player = CHEESEROLEPACK$CURRENT_PLAYER.get();
        if (player == null || bound <= 1 || !OtakuRole.isOtaku(player)) {
            return random.nextInt(bound);
        }
        try {
            List<SREPlayerTaskComponent.Task> candidates = cheeserolepack$candidatesFor(player, bound);
            if (!candidates.isEmpty()) {
                int picked = OtakuTaskSelector.pickIndex(random, candidates);
                if (picked >= 0 && picked < bound) {
                    return picked;
                }
            }
        } catch (Throwable ignored) {
            // 任何异常都退回原版均匀随机
        }
        return random.nextInt(bound);
    }

    /** 重建 SRE 的候选列表顺序：可用任务里去掉玩家已经有的。 */
    @Unique
    private static List<SREPlayerTaskComponent.Task> cheeserolepack$candidatesFor(ServerPlayer player, int bound) {
        List<SREPlayerTaskComponent.Task> available =
                new ArrayList<>(SREPlayerTaskComponent.Task.getAvailableTasksList());
        if (available.isEmpty()) {
            return List.of();
        }
        SREPlayerTaskComponent component = SREPlayerTaskComponent.KEY.get(player);
        if (component != null) {
            available.removeIf(component.tasks::containsKey);
        }
        if (available.isEmpty()) {
            // 与 SRE 一致：全都做过就退回完整列表
            available = new ArrayList<>(SREPlayerTaskComponent.Task.getAvailableTasksList());
        }
        // 防御：长度必须与 bound 对齐，否则放弃加权（返回空 → 调用方回退随机）
        if (available.size() != bound) {
            return List.of();
        }
        return available;
    }

    @Inject(method = "generateRandomTask", require = 0, at = @At("HEAD"))
    private static void cheeserolepack$capturePlayer(ServerPlayer player, CallbackInfoReturnable<Object> cir) {
        CHEESEROLEPACK$CURRENT_PLAYER.set(player);
    }

    @Inject(method = "generateRandomTask", require = 0, at = @At("RETURN"))
    private static void cheeserolepack$clearPlayer(ServerPlayer player, CallbackInfoReturnable<Object> cir) {
        CHEESEROLEPACK$CURRENT_PLAYER.remove();
    }
}
