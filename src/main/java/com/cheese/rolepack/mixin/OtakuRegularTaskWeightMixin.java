package com.cheese.rolepack.mixin;

import com.cheese.rolepack.role.OtakuRole;
import io.wifi.starrailexpress.cca.SREPlayerTaskComponent;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 覆盖 SRE 常规任务抽取路径（{@link SREPlayerTaskComponent#generateTaskInternal}），
 * 让「肥宅」在开局分配与任务刷新时优先抽到吃喝任务。
 *
 * <p>概率分配：当候选池同时包含「吃/喝」与其他任务时，
 * <b>吃喝任务合计占 80%</b>（EAT / DRINK），其余任务合计占 20%
 * （其中锻炼任务 {@code EXERCISE} 在非吃喝池内的权重压低至 1/3）。</p>
 */
@Mixin(SREPlayerTaskComponent.class)
public class OtakuRegularTaskWeightMixin {

    /** 吃喝任务（EAT + DRINK）在候选池同时有其它任务时的总概率。 */
    @Unique
    private static final float EAT_DRINK_PROBABILITY = 0.80F;

    /** 锻炼任务在「非吃喝」候选池中的相对缩放。 */
    @Unique
    private static final float EXERCISE_SCALE = 1.0F / 3.0F;

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Redirect(
            method = "generateTaskInternal",
            require = 0,
            at = @At(value = "INVOKE", target = "Ljava/util/Collections;shuffle(Ljava/util/List;)V")
    )
    private void cheeserolepack$otakuWeightedPick(List<?> entries) {
        SREPlayerTaskComponent self = (SREPlayerTaskComponent) (Object) this;
        Player player = self.getPlayer();
        if (player == null || player.level().isClientSide || entries == null || entries.size() <= 1
                || !OtakuRole.isOtaku(player)) {
            Collections.shuffle(entries);
            return;
        }

        try {
            List<Map.Entry<SREPlayerTaskComponent.Task, Float>> eatDrink = new ArrayList<>();
            List<Map.Entry<SREPlayerTaskComponent.Task, Float>> others = new ArrayList<>();
            float originalTotal = 0.0F;

            for (Object obj : entries) {
                if (!(obj instanceof Map.Entry<?, ?> entry)
                        || !(entry.getKey() instanceof SREPlayerTaskComponent.Task task)
                        || !(entry.getValue() instanceof Float weightObj)) {
                    Collections.shuffle(entries);
                    return;
                }
                float w = Math.max(0.0F, weightObj);
                originalTotal += w;
                Map.Entry<SREPlayerTaskComponent.Task, Float> typed =
                        (Map.Entry<SREPlayerTaskComponent.Task, Float>) entry;
                if (task == SREPlayerTaskComponent.Task.EAT || task == SREPlayerTaskComponent.Task.DRINK) {
                    eatDrink.add(typed);
                } else {
                    others.add(typed);
                }
            }

            SREPlayerTaskComponent.Task chosen = pickForOtaku(player.getRandom(), eatDrink, others);
            if (chosen == null) {
                Collections.shuffle(entries);
                return;
            }

            // SRE 随后会用 [0, originalTotal) 的 random 逐个减去 entry.getValue()，
            // 放入一个权重大于 originalTotal 的单项即可确定性地命中 chosen。
            entries.clear();
            ((List) entries).add(new AbstractMap.SimpleEntry<>(chosen, Math.max(1.0F, originalTotal + 100.0F)));
        } catch (Exception ignored) {
            Collections.shuffle(entries);
        }
    }

    @Unique
    private static SREPlayerTaskComponent.Task pickForOtaku(
            RandomSource random,
            List<Map.Entry<SREPlayerTaskComponent.Task, Float>> eatDrink,
            List<Map.Entry<SREPlayerTaskComponent.Task, Float>> others) {
        boolean hasEatDrink = sumWeight(eatDrink, false) > 0.0F;
        boolean hasOthers = sumWeight(others, true) > 0.0F;

        if (hasEatDrink && hasOthers) {
            return random.nextFloat() < EAT_DRINK_PROBABILITY
                    ? pickFromBucket(random, eatDrink, false)
                    : pickFromBucket(random, others, true);
        }
        if (hasEatDrink) {
            return pickFromBucket(random, eatDrink, false);
        }
        if (hasOthers) {
            return pickFromBucket(random, others, true);
        }
        return null;
    }

    @Unique
    private static float sumWeight(List<Map.Entry<SREPlayerTaskComponent.Task, Float>> bucket, boolean scaleExercise) {
        float sum = 0.0F;
        for (var entry : bucket) {
            float w = Math.max(0.0F, entry.getValue());
            if (scaleExercise && entry.getKey() == SREPlayerTaskComponent.Task.EXERCISE) {
                w *= EXERCISE_SCALE;
            }
            sum += w;
        }
        return sum;
    }

    @Unique
    private static SREPlayerTaskComponent.Task pickFromBucket(
            RandomSource random,
            List<Map.Entry<SREPlayerTaskComponent.Task, Float>> bucket,
            boolean scaleExercise) {
        float total = sumWeight(bucket, scaleExercise);
        if (total <= 0.0F) {
            return null;
        }
        float roll = random.nextFloat() * total;
        for (var entry : bucket) {
            float w = Math.max(0.0F, entry.getValue());
            if (scaleExercise && entry.getKey() == SREPlayerTaskComponent.Task.EXERCISE) {
                w *= EXERCISE_SCALE;
            }
            roll -= w;
            if (roll <= 0.0F) {
                return entry.getKey();
            }
        }
        return bucket.get(bucket.size() - 1).getKey();
    }
}
