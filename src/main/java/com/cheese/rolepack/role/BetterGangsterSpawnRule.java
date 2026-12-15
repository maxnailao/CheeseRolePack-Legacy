package com.cheese.rolepack.role;

import com.cheese.rolepack.CheeseRolePack;
import io.wifi.starrailexpress.api.SRERole;
import io.wifi.starrailexpress.api.TMMRoles;
import io.wifi.starrailexpress.cca.SRERoleWorldComponent;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import org.agmas.harpymodloader.Harpymodloader;
import org.agmas.harpymodloader.events.OnGamePlayerRolesConfirm;
import org.agmas.noellesroles.role.ModRoles;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 「更好的悍匪」的生成规则：<b>与悍匪互斥 + 与钳工绑定</b>。
 *
 * <h2>一、钳工是谁</h2>
 * <p>钳工 = {@code org.agmas.noellesroles.role.ModRoles.FITTER}，id = {@code noellesroles:fitter}
 * （{@code Noellesroles.id("fitter")}），平民阵营，初始物品是拆弹钳 {@code ModItems.PLIERS}。</p>
 *
 * <h2>二、两条规则怎么实现</h2>
 * <ol>
 *   <li><b>绑定（后置补派）</b>：<b>刻意不注册</b>原生 {@code Harpymodloader.addOccupationRole(更好的悍匪, 钳工)}。
 *       原因是部分服务器为避免钳工单独进轮选/随机转职池而禁用 {@code noellesroles:fitter}，
 *       此时 {@code habitrain_lottery} 的自选职业卡会在 {@code SelfSelectRoleHook#resolveCompanion}
 *       检查伴生职业的禁用状态并退回主职业卡。改由 {@link OnGamePlayerRolesConfirm} 的后置阶段
 *       （{@link #POST_CONFIRM_PHASE}，排在 {@link Event#DEFAULT_PHASE} 之后）统一兜底补派 1 名钳工：
 *       无论是自然随机刷新还是职业卡自选出「更好的悍匪」，都能在避开受保护玩家的前提下稳定补出钳工。</li>
 *   <li><b>互斥（单向 opposing + 后处理）</b>：给本职业单向登记对立职业 {@code ModRoles.GANGSTERS}
 *       （兼顾介绍页展示、SRE {@code removeOpposingJobs} 与自选卡对立冲突检测），
 *       并在 {@link #POST_CONFIRM_PHASE} 里确定性地把未受保护的原版悍匪改成平民。</li>
 * </ol>
 *
 * <p><b>插在哪个事件</b>：{@code OnGamePlayerRolesConfirm}（harpymodloader）在
 * {@code SREMurderGameMode#assignRole} 里、{@code SREGameWorldComponent#addRole} 提交之前触发，
 * 拿到的是可以随便改的 {@code Map<Player, SRERole>}，所以改派之后玩家拿到的初始物品、
 * 商店余额、职业数据都是按<b>新职业</b>走的 —— 不会出现「职业是平民、背包里还留着 C4」的残留。</p>
 *
 * <p><b>幂等</b>：每个分支都先判断条件再动手，改完之后条件不再成立；
 * 整个流程包在 try/catch 里，任何异常只 {@code warn}，绝不影响开局。</p>
 */
public final class BetterGangsterSpawnRule {

    /** 是否启用「与钳工绑定」。关掉只影响补钳工，不影响互斥。 */
    public static final boolean BIND_WITH_FITTER = true;

    /** 是否启用「与悍匪互斥」。 */
    public static final boolean EXCLUSIVE_WITH_GANGSTERS = true;

    /** 钳工的 id（{@code noellesroles:fitter}），仅用于日志/排查。 */
    public static final ResourceLocation FITTER_ID = ModRoles.FITTER_ID;

    /** 悍匪的 id（{@code noellesroles:gangsters}），仅用于日志/排查。 */
    public static final ResourceLocation GANGSTERS_ID = ModRoles.GANGSTERS_ID;

    /**
     * 后置确认阶段：排在 {@link Event#DEFAULT_PHASE} 之后，确保 {@code habitrain_lottery} 的
     * {@code SelfSelectRoleHook} 等默认阶段监听器先落位，本规则再对最终「更好的悍匪」做互斥与补钳工。
     */
    public static final ResourceLocation POST_CONFIRM_PHASE = CheeseRolePack.id("post_confirm_better_gangster");

    /** 介绍页的「关联内容」只登记一次。 */
    private static boolean relatedRolesDone;

    /** 可选反射桥接 habitrain_core 的 RoleAssignmentProtectionApi（无编译期硬依赖）。 */
    private static volatile boolean protectionApiResolved;
    private static @Nullable Method protectionIsProtected;
    private static @Nullable Method protectionMarkProtected;

    private BetterGangsterSpawnRule() {
    }

    /** 注册生成规则（在 {@link BetterGangsterRole#register()} 里调用一次，此时职业实例已存在）。 */
    public static void register() {
        ensureRelatedRoles();
        // 分配落盘前的确定性后处理（排在 DEFAULT_PHASE 之后，兼容自选卡后置补钳工）
        try {
            OnGamePlayerRolesConfirm.EVENT.addPhaseOrdering(Event.DEFAULT_PHASE, POST_CONFIRM_PHASE);
            OnGamePlayerRolesConfirm.EVENT.register(POST_CONFIRM_PHASE, BetterGangsterSpawnRule::beforeAssignRole);
            CheeseRolePack.LOGGER.info("[生成规则] 已挂接 OnGamePlayerRolesConfirm（{}：互斥 + 后置补钳工）",
                    POST_CONFIRM_PHASE);
        } catch (Throwable t) {
            CheeseRolePack.LOGGER.warn("[生成规则] 挂接 OnGamePlayerRolesConfirm 失败", t);
        }
    }

    /**
     * 在职业介绍页（U 键 GUI）的「关联内容」里登记<b>悍匪</b>与<b>钳工</b>，让玩家能直接跳转查看。
     *
     * <p>用的是 SRE 原生的 {@code SRERole#addBothRelatedRole(SRERole...)}：其注释写明「用于职业介绍」，
     * 只影响介绍页展示，<b>不参与生成逻辑</b>（生成只看 occupationRoles / opposingRoles）。</p>
     */
    private static void ensureRelatedRoles() {
        if (relatedRolesDone) {
            return;
        }
        SRERole self = BetterGangsterRole.role();
        if (self == null) {
            return;
        }
        SRERole gangsters = ModRoles.GANGSTERS;
        SRERole fitter = ModRoles.FITTER;
        if (gangsters == null || fitter == null) {
            CheeseRolePack.LOGGER.debug("[生成规则] 悍匪/钳工职业尚未注册，介绍页关联内容下次再登记");
            return;
        }
        try {
            // 对立职业：单向登记「悍匪」——介绍页会显示在「对立职业」区块，
            // 同时让 SRE 原生 removeOpposingJobs 在生成阶段确定性地移除悍匪
            // （它移除的是 opposingRoles 里被引用的那一方；悍匪身上没有引用我们，所以绝不会反向移除我们）。
            self.addOpposingRole(gangsters);
            // 双向关联：钳工（钳工与更好的悍匪的介绍页可互相跳转，不写入 occupationRoles）
            self.addBothRelatedRole(fitter);
            relatedRolesDone = true;
            CheeseRolePack.LOGGER.info("[生成规则] 介绍页已登记：对立职业=悍匪（{}）、关联职业=钳工（{}）",
                    GANGSTERS_ID, FITTER_ID);
        } catch (Throwable t) {
            CheeseRolePack.LOGGER.warn("[生成规则] 登记介绍页关联/对立职业失败", t);
        }
    }

    /** 事件入口：任何异常都只 warn，绝不让开局崩。 */
    private static void beforeAssignRole(ServerLevel level, Map<Player, SRERole> plan) {
        try {
            ensureRelatedRoles();
            enforce(level, plan);
        } catch (Throwable t) {
            CheeseRolePack.LOGGER.warn("[生成规则] 处理职业分配计划时出错（已忽略，不影响开局）", t);
        }
    }

    /**
     * 真正干活的地方（拆出来便于测试 / 复用）。
     *
     * <p>顺序很关键：<b>先做互斥</b>（把未受保护的悍匪改成平民，于是多出一个平民），
     * <b>再做绑定</b>（正好可以把这个新平民改成钳工）。这样「只有一个杀手位 + 一个平民位」的极端局面
     * 也能一步到位：更好的悍匪 + 平民 → 更好的悍匪 + 钳工。</p>
     */
    public static void enforce(@Nullable ServerLevel level, @Nullable Map<Player, SRERole> plan) {
        SRERole self = BetterGangsterRole.role();
        if (plan == null || plan.isEmpty() || self == null) {
            return;
        }

        // 1) 互斥：两者同时出现 → 保留更好的悍匪，把未受保护的悍匪改成平民
        if (EXCLUSIVE_WITH_GANGSTERS) {
            List<Player> gangsters = playersWithRole(plan, ModRoles.GANGSTERS);
            if (!gangsters.isEmpty() && !playersWithRole(plan, self).isEmpty()) {
                SRERole civilian = TMMRoles.CIVILIAN;
                for (Player player : gangsters) {
                    if (isProtectedTarget(player)) {
                        CheeseRolePack.LOGGER.info(
                                "[生成规则] {} 的悍匪身份处于保护状态（职业卡/强制），跳过互斥改派",
                                player.getName().getString());
                        continue;
                    }
                    CheeseRolePack.LOGGER.warn(
                            "[生成规则] 更好的悍匪与悍匪同局出现，把 {} 由悍匪改派为平民（保留更好的悍匪）",
                            player.getName().getString());
                    plan.put(player, civilian);
                }
            }
        }

        // 2) 钳工去重：若场上存在多个钳工，优先保留受保护的钳工，把多余未受保护的改回平民
        if (BIND_WITH_FITTER) {
            List<Player> fitters = playersWithRole(plan, ModRoles.FITTER);
            if (fitters.size() > 1) {
                fitters.sort((a, b) -> Boolean.compare(isProtectedTarget(b), isProtectedTarget(a)));
                for (int i = 1; i < fitters.size(); i++) {
                    Player extra = fitters.get(i);
                    if (isProtectedTarget(extra)) {
                        continue;
                    }
                    CheeseRolePack.LOGGER.warn("[生成规则] 计划里出现了 {} 个钳工，把 {} 改回平民（钳工保持唯一）",
                            fitters.size(), extra.getName().getString());
                    plan.put(extra, TMMRoles.CIVILIAN);
                }
            }
        }

        // 3) 绑定：有更好的悍匪就补派 1 名钳工（跳过已被职业卡/强制保护的玩家）
        if (BIND_WITH_FITTER) {
            List<Player> betterGangsters = playersWithRole(plan, self);
            if (betterGangsters.isEmpty()) {
                return;   // 本局没有更好的悍匪，不用管钳工
            }
            if (!playersWithRole(plan, ModRoles.FITTER).isEmpty()) {
                return;   // 钳工已经在场，什么都不用做
            }
            if (ModRoles.FITTER == null) {
                CheeseRolePack.LOGGER.warn("[生成规则] 钳工职业（{}）未就绪，跳过补钳工", FITTER_ID);
                return;
            }
            Player chosen = pickCivilianToConvert(plan);
            if (chosen == null) {
                // 极端情况：没有未被保护的可改派平民。绝不改杀手阵营、也绝不顶掉他人职业卡或取消更好的悍匪
                CheeseRolePack.LOGGER.warn(
                        "[生成规则] 本局有更好的悍匪但没有任何可改派的未受保护平民，放弃补钳工（更好的悍匪保留）");
                return;
            }
            SRERole previous = plan.get(chosen);
            CheeseRolePack.LOGGER.info("[生成规则] 更好的悍匪在场但缺少钳工，把 {}（{}）改派为钳工",
                    chosen.getName().getString(),
                    previous == null ? "null" : String.valueOf(previous.identifier()));
            plan.put(chosen, ModRoles.FITTER);
            markProtectedTarget(chosen);
        }
    }

    /**
     * 挑一个玩家改派成钳工，优先级从高到低：
     * <ol>
     *   <li><b>普通平民</b>（{@link TMMRoles#CIVILIAN} / {@link TMMRoles#DISCOVERY_CIVILIAN}）—— 首选，
     *       不影响任何机制；</li>
     *   <li><b>其它平民阵营角色</b>（非杀手阵营、非中立、非义警）—— 次选，会打乱一点本局配置；</li>
     *   <li>都没有 → 返回 {@code null}（<b>绝不</b>挑杀手阵营 / 中立角色 / 受保护的职业卡玩家）。</li>
     * </ol>
     * 已死亡 / 旁观 / 受保护（自选卡 / 阵营卡 / 强制身份）的玩家一律跳过。
     */
    public static @Nullable Player pickCivilianToConvert(@NotNull Map<Player, SRERole> plan) {
        // 第一优先：普通平民
        for (Map.Entry<Player, SRERole> entry : plan.entrySet()) {
            if (!isEligibleTarget(entry.getKey())) {
                continue;
            }
            SRERole role = entry.getValue();
            if (sameRole(role, TMMRoles.CIVILIAN) || sameRole(role, TMMRoles.DISCOVERY_CIVILIAN)) {
                return entry.getKey();
            }
        }
        // 第二优先：其它平民阵营角色（非杀手 / 非中立 / 非义警）
        for (Map.Entry<Player, SRERole> entry : plan.entrySet()) {
            if (!isEligibleTarget(entry.getKey())) {
                continue;
            }
            SRERole role = entry.getValue();
            if (role == null || sameRole(role, ModRoles.FITTER) || sameRole(role, ModRoles.GANGSTERS)) {
                continue;
            }
            if (isPlainInnocent(role)) {
                CheeseRolePack.LOGGER.info("[生成规则] 没有普通平民可改，退而改派平民阵营角色 {}", role.identifier());
                return entry.getKey();
            }
        }
        return null;
    }

    /** 该玩家能否作为改派目标（活着、非旁观且未被职业卡/强制身份保护）。 */
    private static boolean isEligibleTarget(@Nullable Player player) {
        return player != null && !player.isSpectator() && player.isAlive() && !isProtectedTarget(player);
    }

    /**
     * 玩家当前槽位是否受保护（可选 {@code habitrain_core} 职业分配保护表，含自选卡/伴生/阵营卡/预分配，
     * 或上游 {@code /forceRole} 强制身份表）。
     */
    private static boolean isProtectedTarget(@Nullable Player player) {
        if (player == null) {
            return false;
        }
        UUID uuid = player.getUUID();
        if (isProtectedInCore(uuid)) {
            return true;
        }
        try {
            return Harpymodloader.FORCED_MODDED_ROLE_FLIP != null
                    && Harpymodloader.FORCED_MODDED_ROLE_FLIP.containsKey(uuid);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureProtectionApiResolved() {
        if (protectionApiResolved) {
            return;
        }
        synchronized (BetterGangsterSpawnRule.class) {
            if (protectionApiResolved) {
                return;
            }
            try {
                if (FabricLoader.getInstance().isModLoaded("habitrain_core")) {
                    Class<?> api = Class.forName("com.habitrain.core.api.role.v2.RoleAssignmentProtectionApi");
                    protectionIsProtected = api.getMethod("isProtected", UUID.class);
                    protectionMarkProtected = api.getMethod("markProtected", UUID.class);
                }
            } catch (Throwable ignored) {
                protectionIsProtected = null;
                protectionMarkProtected = null;
            } finally {
                protectionApiResolved = true;
            }
        }
    }

    private static boolean isProtectedInCore(@Nullable UUID uuid) {
        if (uuid == null) {
            return false;
        }
        ensureProtectionApiResolved();
        Method method = protectionIsProtected;
        if (method == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(method.invoke(null, uuid));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void markProtectedTarget(@Nullable Player player) {
        if (player == null) {
            return;
        }
        ensureProtectionApiResolved();
        Method method = protectionMarkProtected;
        if (method == null) {
            return;
        }
        try {
            method.invoke(null, player.getUUID());
        } catch (Throwable ignored) {
        }
    }

    /** 是不是「非杀手阵营、非中立、非义警」的普通平民阵营角色。 */
    private static boolean isPlainInnocent(@Nullable SRERole role) {
        if (role == null) {
            return false;
        }
        try {
            if (SRERoleWorldComponent.isKillerTeamRoleStatic(role)) {
                return false;
            }
            return !role.isNeutrals() && !role.isVigilanteTeam();
        } catch (Throwable ignored) {
            // 拿不到阵营信息时宁可不动
            return false;
        }
    }

    /** 按实例或规范 ID 判断两个职业是否相同。 */
    private static boolean sameRole(@Nullable SRERole a, @Nullable SRERole b) {
        if (a == null || b == null) {
            return false;
        }
        if (a == b) {
            return true;
        }
        return a.identifier() != null && a.identifier().equals(b.identifier());
    }

    /** 计划里所有拥有指定职业的玩家（快照，可安全遍历 / 修改计划）。 */
    private static List<Player> playersWithRole(@NotNull Map<Player, SRERole> plan, @Nullable SRERole role) {
        List<Player> result = new ArrayList<>();
        if (role == null) {
            return result;
        }
        for (Map.Entry<Player, SRERole> entry : plan.entrySet()) {
            if (sameRole(entry.getValue(), role)) {
                result.add(entry.getKey());
            }
        }
        return result;
    }
}
