package com.cheese.rolepack.mixin;

import com.cheese.rolepack.role.OtakuRole;
import com.cheese.rolepack.role.OtakuTaskSelector;
import io.wifi.starrailexpress.cca.SREPlayerTaskComponent;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 覆盖 SRE 常规任务抽取路径（{@link SREPlayerTaskComponent#generateTaskInternal}），
 * 让「肥宅」在开局分配、常规刷新与并行任务刷新时严格按三桶概率抽取：
 * <b>50% 吃喝（EAT / DRINK）、40% 锻炼（EXERCISE）、10% 其它任务</b>。
 */
@Mixin(SREPlayerTaskComponent.class)
public class OtakuRegularTaskWeightMixin {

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
            List<Map.Entry<SREPlayerTaskComponent.Task, Float>> typedEntries = new ArrayList<>(entries.size());
            float originalTotal = 0.0F;

            for (Object obj : entries) {
                if (!(obj instanceof Map.Entry<?, ?> entry)
                        || !(entry.getKey() instanceof SREPlayerTaskComponent.Task)
                        || !(entry.getValue() instanceof Float weightObj)) {
                    Collections.shuffle(entries);
                    return;
                }
                originalTotal += Math.max(0.0F, weightObj);
                typedEntries.add((Map.Entry<SREPlayerTaskComponent.Task, Float>) entry);
            }

            SREPlayerTaskComponent.Task chosen = OtakuTaskSelector.pickWeighted(player.getRandom(), typedEntries);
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
}
