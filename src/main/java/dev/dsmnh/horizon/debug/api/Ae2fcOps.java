package dev.dsmnh.horizon.debug.api;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import dev.dsmnh.horizon.debug.bot.FakePlayerFactory;

/**
 * AE2 流体合成（ae2fc）容器同步的观测与驱动类 op：{@code ae2fc.*}。
 *
 * <p>生产服曾出现「点击流体接口窗口后服务端主线程停在发包，随即被看门狗重启」的事故：
 * 容器每次同步都重建整份流体映射并向每个观察者发包一次，其中一次写入阻塞即拖住主线程。
 * 这些 op 用反射构造真实的服务端容器与方块实体，直接驱动该同步方法，
 * 用于在没有客户端的情况下核对 HorizonFix 的流体同步守卫。</p>
 *
 * <p>同步方法与运行中的服务端共用同一条线程，因此单次 op 内的连续调用都落在同一个 tick，
 * 只能观察节流与去重的一次性效果；跨 tick 的对照由 {@code ae2fc.trace} 提供，
 * 它每 tick 驱动一次，结束后用 {@code ae2fc.last} 读回汇总。</p>
 */
public final class Ae2fcOps {

    /** 单次 op 最多驱动的同步次数，避免脚本误传把主线程拖住。 */
    private static final int MAX_CALLS = 5000;

    /** 跨 tick 驱动的最长 tick 数。 */
    private static final int MAX_TICKS = 600;

    /** 同步方法在运行期的名称：正式环境使用 SRG 名，开发环境为 MCP 名。 */
    private static final String[] DETECT_NAMES = { "func_75142_b", "detectAndSendChanges" };

    /** 正在进行的跨 tick 驱动任务。 */
    private static Trace RUNNING;

    /** 最近一次跨 tick 驱动的结果文本。 */
    private static String lastResult = "尚未执行";

    private Ae2fcOps() {
    }

    static Object handle(MinecraftServer server, String action, Map<String, Object> args) {
        if ("fluidsync".equals(action)) return fluidSync(args, false);
        if ("breaker".equals(action)) return fluidSync(args, true);
        if ("trace".equals(action)) return trace(args);
        if ("last".equals(action)) return Json.obj("last", lastResult);
        if ("guard".equals(action)) return Json.obj("guard", guardSummary());
        throw new ApiException("UNKNOWN_OP", "未知 ae2fc op：" + action);
    }

    // ------------------------------------------------------------ 单 tick 驱动

    /**
     * 构造一个流体接口容器并连续驱动若干次同步。
     *
     * <p>参数：{@code name} 假玩家名（缺省取第一个在线假玩家）、{@code calls} 同步次数（默认 20，
     * 上限 {@value #MAX_CALLS}）、{@code fluid} 预先灌入容器的流体名（如 {@code water}、
     * {@code lava}，缺省保持空容器）、{@code mb} 灌入数量（默认 1000 毫桶）。</p>
     *
     * <p>{@code breaker} 为真时，驱动之前先记一次超过阈值的发送耗时，用于验证熔断分支。</p>
     */
    private static Object fluidSync(Map<String, Object> args, boolean triggerBreaker) {
        EntityPlayerMP player = player(args);
        String name = player.getCommandSenderName();
        int calls = intArg(args, "calls", 20, 1, MAX_CALLS);
        String fluidName = Json.str(args, "fluid", null);
        int mb = intArg(args, "mb", 1000, 1, Integer.MAX_VALUE);

        Object tile = newTile();
        Container container = newContainer(player, tile);
        Method detect = detectMethod(container.getClass());
        if (fluidName != null) {
            fill(tile, fluidName, mb);
        }

        String guardBefore = guardSummary();
        if (triggerBreaker) {
            markStalled(player);
        }
        long t0 = System.nanoTime();
        try {
            // 加入观察者会立即触发一次同步，这一次同样计入守卫统计。
            container.addCraftingToCrafters(player);
            for (int i = 0; i < calls; i++) {
                detect.invoke(container);
            }
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "驱动流体同步失败：" + cause(t));
        }
        long ms = (System.nanoTime() - t0) / 1000000L;

        return Json.obj(
                "bot", name,
                "calls", Integer.valueOf(calls),
                "fluid", fluidName == null ? "空" : fluidName,
                "mb", Integer.valueOf(fluidName == null ? 0 : mb),
                "ms", Long.valueOf(ms),
                "guardBefore", guardBefore,
                "guardAfter", guardSummary());
    }

    // ------------------------------------------------------------ 跨 tick 驱动

    /**
     * 启动跨 tick 驱动：每个服务端 tick 调用一次同步，用于观察节流与去重在真实 tick 推进下的表现。
     *
     * <p>参数：{@code name} 假玩家名、{@code ticks} 持续 tick 数（默认 40，上限 {@value #MAX_TICKS}）、
     * {@code fluid} 灌入的流体名、{@code mb} 灌入数量、{@code mutate} 为真时每 tick 改变一次流体量
     * （让每次同步的内容都不同，从而绕过内容去重）。结束后用 {@code ae2fc.last} 读回汇总。</p>
     */
    private static Object trace(Map<String, Object> args) {
        if (RUNNING != null) {
            throw new ApiException("BUSY", "已有一轮跨 tick 驱动在进行，先用 ae2fc.last 读回结果");
        }
        EntityPlayerMP player = player(args);
        int ticks = intArg(args, "ticks", 40, 1, MAX_TICKS);
        String fluidName = Json.str(args, "fluid", "water");
        int mb = intArg(args, "mb", 1000, 1, Integer.MAX_VALUE);
        boolean mutate = Json.bool(args, "mutate", false);

        Object tile = newTile();
        Container container = newContainer(player, tile);
        Method detect = detectMethod(container.getClass());
        fill(tile, fluidName, mb);

        try {
            container.addCraftingToCrafters(player);
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "登记观察者失败：" + cause(t));
        }

        RUNNING = new Trace(player, tile, container, detect, fluidName, mb, ticks, mutate, guardSummary());
        lastResult = "进行中：" + ticks + " tick，流体 " + fluidName + (mutate ? "（每 tick 变化）" : "（保持不变）");
        return Json.obj("scheduled", Integer.valueOf(ticks), "bot", player.getCommandSenderName(),
                "fluid", fluidName, "mb", Integer.valueOf(mb), "mutate", Boolean.valueOf(mutate));
    }

    /**
     * 由 {@code FakePlayerTick} 在每个服务端 tick 末尾调用，推进跨 tick 驱动。
     *
     * <p>没有进行中的任务时立即返回，不产生任何开销。</p>
     */
    public static void onTick() {
        Trace trace = RUNNING;
        if (trace == null) return;
        try {
            if (trace.mutate) {
                // 交替两种装量，使每次同步的流体映射内容都不同。
                trace.mb = trace.mb == 1000 ? 2000 : 1000;
                fill(trace.tile, trace.fluid, trace.mb);
            }
            trace.detect.invoke(trace.container);
        } catch (Throwable t) {
            lastResult = "中断：" + cause(t);
            RUNNING = null;
            return;
        }
        trace.done++;
        if (trace.done >= trace.ticks) {
            lastResult = "完成 " + trace.done + " tick，流体 " + trace.fluid
                    + (trace.mutate ? "（每 tick 变化）" : "（保持不变）")
                    + "；开始前 " + trace.guardBefore + "；结束后 " + guardSummary();
            RUNNING = null;
        }
    }

    // ------------------------------------------------------------ 构造与工具

    private static EntityPlayerMP player(Map<String, Object> args) {
        String name = Json.str(args, "name", null);
        if (name == null) {
            List<String> names = FakePlayerFactory.names();
            if (names.isEmpty()) {
                throw new ApiException("NO_BOT", "没有在线假玩家，先调用 bot.spawn");
            }
            name = names.get(0);
        }
        EntityPlayerMP player = FakePlayerFactory.player(name);
        if (player == null) {
            throw new ApiException("NOT_FOUND", "假玩家不存在：" + name);
        }
        return player;
    }

    private static int intArg(Map<String, Object> args, String key, int def, int min, int max) {
        Integer want = Json.integer(args, key);
        int value = want == null ? def : want.intValue();
        if (value < min || value > max) {
            throw new ApiException("BAD_ARGS", key + " 必须在 " + min + ".." + max);
        }
        return value;
    }

    /** 构造一个未接入世界的流体接口方块实体；它的构造器不访问世界与网格。 */
    private static Object newTile() {
        try {
            return Class.forName("com.glodblock.github.common.tile.TileFluidInterface").newInstance();
        } catch (ClassNotFoundException e) {
            throw new ApiException("NO_MOD", "未安装 AE2 流体合成（ae2fc）");
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "构造流体接口方块实体失败：" + cause(t));
        }
    }

    private static Container newContainer(EntityPlayerMP player, Object tile) {
        try {
            Class<?> hostClass = Class.forName("com.glodblock.github.inventory.IDualHost");
            Class<?> containerClass = Class
                    .forName("com.glodblock.github.client.gui.container.ContainerFluidInterface");
            Constructor<?> ctor = containerClass.getConstructor(InventoryPlayer.class, hostClass);
            return (Container) ctor.newInstance(new InventoryPlayer(player), tile);
        } catch (ClassNotFoundException e) {
            throw new ApiException("NO_MOD", "未安装 AE2 流体合成（ae2fc）");
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "构造流体接口容器失败：" + cause(t));
        }
    }

    /** 往容器的第一个流体槽灌入指定流体。 */
    private static void fill(Object tile, String fluidName, int mb) {
        Fluid fluid = FluidRegistry.getFluid(fluidName);
        if (fluid == null) {
            throw new ApiException("BAD_ARGS", "未知流体：" + fluidName);
        }
        try {
            Object inventory = tile.getClass().getMethod("getInternalFluid").invoke(tile);
            Class<?> stackClass = Class.forName("appeng.util.item.AEFluidStack");
            Object stack = stackClass.getMethod("create", Object.class)
                    .invoke(null, new FluidStack(fluid, mb));
            Class<?> fluidStackClass = Class.forName("appeng.api.storage.data.IAEFluidStack");
            inventory.getClass().getMethod("setFluidInSlot", int.class, fluidStackClass)
                    .invoke(inventory, Integer.valueOf(0), stack);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "灌入流体失败：" + cause(t));
        }
    }

    /** 记一次超过阈值的发送耗时，触发守卫的熔断分支。 */
    private static void markStalled(EntityPlayerMP player) {
        try {
            Class<?> guard = Class.forName("dev.dsmnh.horizon.fix.sync.FluidSyncGuard");
            guard.getMethod("recordSendTime", EntityPlayerMP.class, long.class)
                    .invoke(null, player, Long.valueOf(60000L));
        } catch (ClassNotFoundException e) {
            throw new ApiException("NO_MOD", "未安装 HorizonFix 流体同步守卫");
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "记录阻塞耗时失败：" + cause(t));
        }
    }

    /** 在类层次上按 {@link #DETECT_NAMES} 的顺序查找同步方法。 */
    private static Method detectMethod(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (String candidate : DETECT_NAMES) {
                try {
                    Method m = c.getDeclaredMethod(candidate);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {
                    // 继续尝试下一个名称与上一层父类
                }
            }
        }
        throw new ApiException("NO_METHOD", "未找到流体接口的同步方法");
    }

    private static Throwable cause(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }

    // ------------------------------------------------------------ 守卫统计

    /**
     * 读取同步守卫的统计文本。
     *
     * <p>守卫位于 HorizonFix，本模组不依赖它，因此按类名反射读取；
     * 未安装或版本不含守卫时返回说明文本。</p>
     */
    private static String guardSummary() {
        try {
            Class<?> guard = Class.forName("dev.dsmnh.horizon.fix.sync.FluidSyncGuard");
            return String.valueOf(guard.getMethod("summary").invoke(null));
        } catch (ClassNotFoundException e) {
            return "未安装 HorizonFix 流体同步守卫";
        } catch (Throwable t) {
            return "读取守卫统计失败：" + t;
        }
    }

    /** 一轮跨 tick 驱动任务的状态。 */
    private static final class Trace {

        final EntityPlayerMP player;
        final Object tile;
        final Container container;
        final Method detect;
        final String fluid;
        final int ticks;
        final boolean mutate;
        final String guardBefore;
        int mb;
        int done;

        Trace(EntityPlayerMP player, Object tile, Container container, Method detect,
                String fluid, int mb, int ticks, boolean mutate, String guardBefore) {
            this.player = player;
            this.tile = tile;
            this.container = container;
            this.detect = detect;
            this.fluid = fluid;
            this.mb = mb;
            this.ticks = ticks;
            this.mutate = mutate;
            this.guardBefore = guardBefore;
        }
    }
}
