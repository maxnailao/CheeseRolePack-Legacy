package com.cheese.rolepack.content.item;

import io.wifi.starrailexpress.api.SRERole;
import io.wifi.starrailexpress.cca.SREGameWorldComponent;
import io.wifi.starrailexpress.client.SREClient;
import io.wifi.starrailexpress.content.item.api.SREItemProperties.HeldLikeRevolver;
import io.wifi.starrailexpress.index.SREDataComponentTypes;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.level.Level;
import com.cheese.rolepack.init.ModItems;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * RPG-7 火箭筒（移植自 Ricord / noellesroles）。
 * - 右键发射火箭弹（直线无下坠飞行，射程超过 500 格自然消失，带真实尾焰烟柱，命中方块/实体引爆）
 * - 左键装填（最高 1 发，自动消耗背包中的火箭弹）
 * - 初始无弹药，装填后模型显示炮弹部分（通过 custom_model_data 切换模型）
 * - 持枪动作用左轮手枪的抬手动作（{@link HeldLikeRevolver}）
 */
public class Rpg7Item extends Item implements HeldLikeRevolver {
    public static final int MAX_AMMO = 1;

    /** 火箭弹飞行速度（格/tick，默认 4.0 = 80 格/秒） */
    public static float ROCKET_SPEED = 4.0f;
    /** 火箭弹下坠（0 = 完全无下坠，匀速直线飞行） */
    public static double ROCKET_GRAVITY = 0.0;
    /** 火箭弹最大飞行距离（格）：超过该距离未命中时自然消失（不引爆） */
    public static double MAX_RANGE = 500.0;
    /** 爆炸半径（可动态调整，默认同 C4） */
    public static float BLAST_RADIUS = 7.0f;
    /** 射击冷却（tick）：普通模式炮管冷却 */
    public static int COOLDOWN_TICKS = 20 * 3;
    /** 冒险模式（非创造）射击后的炮管冷却（tick）：30 秒 */
    public static final int ADVENTURE_COOLDOWN_TICKS = 20 * 3;
    /** 换弹耗时（tick）：5 秒 */
    public static final int RELOAD_TICKS = 20 * 1;
    /**
     * 单次火箭弹击杀可获得的金币上限。
     *
     * <p>火箭弹爆炸是范围伤害，会同时对多名玩家结算击杀奖励，
     * 所以这个上限是**按每次击杀逐个**扣的（与手雷的
     * {@code grenadeMaxMoneyReward} 是"整颗雷总额"不同 —— 火箭弹的奖励走的是
     * 通用击杀奖励链路，每名受害者一次）。</p>
     *
     * <p><b>注意：</b>真正用这个常量封顶的逻辑在 StarRailExpress 本体
     * （{@code io.wifi.starrailexpress.api.GameMode#killPlayer}）里，
     * 本附加模组无法修改，所以本模组只保留常量本身（详见移植报告）。</p>
     */
    public static final int MAX_MONEY_PER_KILL = 350;

    /** 按游戏模式取炮管冷却：冒险模式 30 秒，其余用默认值 */
    public static int cooldownTicksFor(Player player) {
        return (player != null && !player.isCreative()) ? ADVENTURE_COOLDOWN_TICKS : COOLDOWN_TICKS;
    }

    public Rpg7Item(Properties settings) {
        super(settings.stacksTo(1));
    }

    @Override
    public @NotNull InteractionResultHolder<ItemStack> use(@NotNull Level world, @NotNull Player user,
            @NotNull InteractionHand hand) {
        ItemStack stack = user.getItemInHand(hand);

        if (user.isSpectator() || !user.isAlive()) {
            return InteractionResultHolder.fail(stack);
        }
        // 安全时间内不能开火（开局已上好冷却，这里只是兜底，静默失败）
        if (isInSafeTime(user)) {
            return InteractionResultHolder.fail(stack);
        }
        if (user.getCooldowns().isOnCooldown(stack.getItem())) {
            return InteractionResultHolder.fail(stack);
        }

        if (getAmmoCount(stack) <= 0) {
            if (world.isClientSide) {
                user.displayClientMessage(
                        Component.translatable("message.cheeserolepack.rpg7.empty").withStyle(ChatFormatting.RED),
                        true);
            }
            return InteractionResultHolder.fail(stack);
        }

        if (world.isClientSide) {
            SREGameWorldComponent gameComponent = SREClient.gameComponent;
            if (gameComponent != null) {
                SRERole role = gameComponent.getRole(user);
                if (role != null && !role.onUseGun(user)) {
                    return InteractionResultHolder.fail(stack);
                }
            }
            // 后坐力
            user.setXRot(user.getXRot() - 3);
            ClientPlayNetworking.send(new Rpg7ShootPayload(Rpg7ShootPayload.Action.SHOOT));
        } else {
            SREGameWorldComponent gameComponent = SREGameWorldComponent.KEY.get(world);
            SRERole role = gameComponent.getRole(user);
            if (role != null && !role.onUseGun(user)) {
                return InteractionResultHolder.fail(stack);
            }
        }

        return InteractionResultHolder.consume(stack);
    }

    // === 弹药管理 ===

    public static int getAmmoCount(ItemStack stack) {
        return stack.getOrDefault(SREDataComponentTypes.AMMO_COUNT, 0);
    }

    public static void setAmmoCount(ItemStack stack, int count) {
        int clamped = Math.min(count, MAX_AMMO);
        stack.set(SREDataComponentTypes.AMMO_COUNT, clamped);
        updateModelData(stack, clamped > 0);
    }

    /** 依据是否装填切换 custom_model_data（1=显示炮弹，0=隐藏炮弹） */
    public static void updateModelData(ItemStack stack, boolean loaded) {
        stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(loaded ? 1 : 0));
    }

    // === 换弹（由客户端 MouseHandlerMixin 在左键时调用） ===

    public static void tryReloadFromClient(Player user) {
        ItemStack stack = user.getMainHandItem();
        if (!stack.is(ModItems.RPG7))
            return;
        if (isInSafeTime(user)) {
            return;
        }
        if (user.getCooldowns().isOnCooldown(stack.getItem()))
            return;
        if (getAmmoCount(stack) >= MAX_AMMO)
            return;

        boolean hasAmmo = false;
        for (int i = 0; i < user.getInventory().getContainerSize(); i++) {
            if (user.getInventory().getItem(i).is(ModItems.RPG7_AMMO)) {
                hasAmmo = true;
                break;
            }
        }
        if (!hasAmmo)
            return;

        ClientPlayNetworking.send(new Rpg7ShootPayload(Rpg7ShootPayload.Action.RELOAD));
        user.getCooldowns().addCooldown(ModItems.RPG7, RELOAD_TICKS);
    }

    // === Tooltip / 耐久条 ===

    @Override
    public void appendHoverText(@NotNull ItemStack stack, @NotNull TooltipContext context,
            @NotNull List<Component> tooltip, @NotNull TooltipFlag flag) {
        tooltip.add(Component.translatable("item.cheeserolepack.rpg7.ammo", getAmmoCount(stack), MAX_AMMO)
                .withStyle(ChatFormatting.GRAY));
    }

    @Override
    public boolean isBarVisible(@NotNull ItemStack stack) {
        return true;
    }

    @Override
    public int getBarWidth(@NotNull ItemStack stack) {
        return getAmmoCount(stack) > 0 ? 13 : 0;
    }

    @Override
    public int getBarColor(@NotNull ItemStack stack) {
        return 0xFFAA00;
    }

    /** 是否处于「安全时间」（SRE 的 SAFE_TIME 效果）。 */
    public static boolean isInSafeTime(Player player) {
        return player != null && player.hasEffect(org.agmas.noellesroles.init.ModEffects.SAFE_TIME);
    }

    /**
     * 安全时间内把 RPG-7 压进<b>原版物品冷却</b>（时长 = 安全时间剩余），并给出提示。
     *
     * <p>和地雷的保护同一套逻辑：物品栏上会出现原版冷却遮罩，玩家一眼看出「现在不能用」。</p>
     */
    public static void applySafeTimeCooldown(Player player, ItemStack stack) {
        if (player == null || stack == null) {
            return;
        }
        int ticks = 100;
        try {
            var instance = player.getEffect(org.agmas.noellesroles.init.ModEffects.SAFE_TIME);
            if (instance != null) {
                ticks = Math.max(20, instance.getDuration());
            }
        } catch (Throwable ignored) {
        }
        player.getCooldowns().addCooldown(stack.getItem(), ticks);
        player.displayClientMessage(
                Component.translatable("message.cheeserolepack.rpg7.safe_time"), true);
    }
}
