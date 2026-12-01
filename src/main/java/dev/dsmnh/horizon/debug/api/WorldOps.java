package dev.dsmnh.horizon.debug.api;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.WorldServer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 世界观测与触发类 op：{@code world.*}。
 *
 * <p>这些 op 让脚本无需真实玩家即可核对服务端的世界状态：区域内的方块构成、光照、
 * 实体清单，以及直接触发一次血魔法坠星落点。</p>
 *
 * <p>所有方法都必须在服务端主线程执行，调用方是 {@link ApiServer#drain(MinecraftServer)}。</p>
 */
final class WorldOps {

    /** 单次区域扫描的边长上限，防止脚本一次拉出上百万格把主线程拖住。 */
    private static final int MAX_RADIUS = 48;

    private WorldOps() {
    }

    static Object handle(MinecraftServer server, String action, Map<String, Object> args) {
        if ("blocks".equals(action)) return blocks(server, args);
        if ("light".equals(action)) return light(server, args);
        if ("entities".equals(action)) return entities(server, args);
        if ("meteor".equals(action)) return meteor(server, args);
        if ("meteors".equals(action)) return meteors();
        throw new ApiException("UNKNOWN_OP", "未知 world op：" + action);
    }

    // ------------------------------------------------------------ 方块

    /** 区域内方块直方图，按数量降序，用于核对陨石落点的方块构成。 */
    private static Object blocks(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        int radius = radius(args);
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        int air = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    int x = c[0] + dx;
                    int y = c[1] + dy;
                    int z = c[2] + dz;
                    if (y < 0 || y > 255) continue;
                    Block block = world.getBlock(x, y, z);
                    if (block == null || block == net.minecraft.init.Blocks.air) {
                        air++;
                        continue;
                    }
                    String name = name(block) + ':' + world.getBlockMetadata(x, y, z);
                    Integer old = counts.get(name);
                    counts.put(name, Integer.valueOf(old == null ? 1 : old.intValue() + 1));
                }
            }
        }
        List<Map.Entry<String, Integer>> sorted = new ArrayList<Map.Entry<String, Integer>>(counts.entrySet());
        Collections.sort(sorted, new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return b.getValue().intValue() - a.getValue().intValue();
            }
        });
        List<Object> items = new ArrayList<Object>();
        int limit = limit(args, 40);
        for (int i = 0; i < sorted.size() && i < limit; i++) {
            Map.Entry<String, Integer> e = sorted.get(i);
            items.add(Json.obj("block", e.getKey(), "count", e.getValue()));
        }
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                "radius", Integer.valueOf(radius),
                "air", Integer.valueOf(air),
                "distinct", Integer.valueOf(sorted.size()),
                "total", Integer.valueOf(air + countOf(counts)),
                "items", items);
    }

    private static int countOf(Map<String, Integer> counts) {
        int sum = 0;
        for (Integer v : counts.values()) sum += v.intValue();
        return sum;
    }

    // ------------------------------------------------------------ 光照

    /** 采样若干点的天空光与方块光，用于核对批量写入后是否重新计算过光照。 */
    private static Object light(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        int radius = radius(args);
        int step = Math.max(1, radius / 4);
        List<Object> samples = new ArrayList<Object>();
        for (int dy = -radius; dy <= radius; dy += step) {
            int y = c[1] + dy;
            if (y < 0 || y > 255) continue;
            int x = c[0];
            int z = c[2];
            samples.add(Json.obj(
                    "x", Integer.valueOf(x), "y", Integer.valueOf(y), "z", Integer.valueOf(z),
                    "sky", Integer.valueOf(world.getSavedLightValue(EnumSkyBlock.Sky, x, y, z)),
                    "block", Integer.valueOf(world.getSavedLightValue(EnumSkyBlock.Block, x, y, z)),
                    "raw", Integer.valueOf(world.getBlockLightValue(x, y, z))));
        }
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                "samples", samples);
    }

    // ------------------------------------------------------------ 实体

    /** 区域内实体清单，用于核对爆炸伤害与击退。 */
    @SuppressWarnings("unchecked")
    private static Object entities(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        int radius = radius(args);
        AxisAlignedBB box = AxisAlignedBB.getBoundingBox(
                (double) (c[0] - radius), (double) (c[1] - radius), (double) (c[2] - radius),
                (double) (c[0] + radius + 1), (double) (c[1] + radius + 1), (double) (c[2] + radius + 1));
        List<Entity> found = world.getEntitiesWithinAABBExcludingEntity((Entity) null, box);
        List<Object> items = new ArrayList<Object>();
        for (Entity e : found) {
            Map<String, Object> one = Json.obj(
                    "type", e.getClass().getSimpleName(),
                    "name", e.getCommandSenderName(),
                    "x", Double.valueOf(round(e.posX)),
                    "y", Double.valueOf(round(e.posY)),
                    "z", Double.valueOf(round(e.posZ)),
                    "dist", Double.valueOf(round(Math.sqrt(e.getDistanceSq((double) c[0], (double) c[1],
                            (double) c[2])))),
                    "alive", Boolean.valueOf(!e.isDead),
                    "dead", Boolean.valueOf(e.isDead));
            if (e instanceof net.minecraft.entity.EntityLivingBase) {
                net.minecraft.entity.EntityLivingBase living = (net.minecraft.entity.EntityLivingBase) e;
                one.put("hp", Double.valueOf(round(living.getHealth())));
                one.put("maxHp", Double.valueOf(round(living.getMaxHealth())));
                one.put("hurt", Double.valueOf(round(living.hurtTime)));
            }
            items.add(one);
        }
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                "radius", Integer.valueOf(radius),
                "count", Integer.valueOf(items.size()),
                "items", items);
    }

    // ------------------------------------------------------------ 坠星

    /** 列出已注册的陨石及其半径，便于脚本按半径挑选落点规模。 */
    private static Object meteors() {
        Class<?> registry;
        Class<?> meteorClass;
        try {
            registry = Class.forName("WayofTime.alchemicalWizardry.common.summoning.meteor.MeteorRegistry");
            meteorClass = Class.forName("WayofTime.alchemicalWizardry.common.summoning.meteor.Meteor");
        } catch (ClassNotFoundException e) {
            throw new ApiException("NO_MOD", "未安装血魔法");
        }
        try {
            List<?> list = (List<?>) registry.getField("meteorList").get(null);
            List<Object> items = new ArrayList<Object>();
            for (int i = 0; i < list.size(); i++) {
                Object one = list.get(i);
                Map<String, Object> row = Json.obj(
                        "id", Integer.valueOf(i),
                        "radius", meteorClass.getField("radius").get(one),
                        "cost", meteorClass.getField("cost").get(one),
                        "fillerChance", meteorClass.getField("fillerChance").get(one));
                Object focus = meteorClass.getField("focusItem").get(one);
                row.put("focus", focus == null ? null : String.valueOf(focus));
                items.add(row);
            }
            return Json.obj("count", Integer.valueOf(items.size()), "items", items);
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "读取陨石注册表失败：" + t);
        }
    }

    /**
     * 直接触发一次坠星落点。
     *
     * <p>血魔法没有提供触发命令，{@code MeteorRegistry.createMeteorImpact} 却是公开静态方法；
     * 这里用反射调用它，避免让本模组在编译期依赖血魔法。</p>
     *
     * <p>参数：{@code x/y/z} 落点，{@code meteor} 为陨石 id（缺省取注册表第一项），
     * {@code index} 与 {@code meteor} 等价。</p>
     */
    private static Object meteor(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        Class<?> registry;
        Class<?> meteorClass;
        try {
            registry = Class.forName("WayofTime.alchemicalWizardry.common.summoning.meteor.MeteorRegistry");
            meteorClass = Class.forName("WayofTime.alchemicalWizardry.common.summoning.meteor.Meteor");
        } catch (ClassNotFoundException e) {
            throw new ApiException("NO_MOD", "未安装血魔法");
        }
        try {
            Field listField = registry.getField("meteorList");
            List<?> meteors = (List<?>) listField.get(null);
            if (meteors == null || meteors.isEmpty()) {
                throw new ApiException("NO_METEOR", "陨石注册表为空，检查 config/BloodMagic/meteors");
            }
            Integer want = Json.integer(args, "meteor");
            if (want == null) want = Json.integer(args, "index");
            int id = want == null ? 0 : want.intValue();
            if (id < 0 || id >= meteors.size()) {
                throw new ApiException("BAD_ARGS", "陨石 id 越界，可选 0.." + (meteors.size() - 1));
            }
            Object meteor = meteors.get(id);
            int radius = ((Integer) meteorClass.getField("radius").get(meteor)).intValue();
            Method impact = registry.getMethod("createMeteorImpact", net.minecraft.world.World.class,
                    int.class, int.class, int.class, int.class, List.class);
            long t0 = System.currentTimeMillis();
            impact.invoke(null, world, Integer.valueOf(c[0]), Integer.valueOf(c[1]), Integer.valueOf(c[2]),
                    Integer.valueOf(id), new ArrayList<Object>());
            long ms = System.currentTimeMillis() - t0;
            return Json.obj(
                    "dim", Integer.valueOf(world.provider.dimensionId),
                    "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                    "meteor", Integer.valueOf(id),
                    "radius", Integer.valueOf(radius),
                    "count", Integer.valueOf(meteors.size()),
                    "ms", Long.valueOf(ms));
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "触发坠星失败：" + t);
        }
    }

    // ------------------------------------------------------------ 公共

    private static WorldServer world(MinecraftServer server, Map<String, Object> args) {
        Integer dim = Json.integer(args, "dim");
        WorldServer world = server.worldServerForDimension(dim == null ? 0 : dim.intValue());
        if (world == null) throw new ApiException("BAD_ARGS", "维度未加载：" + dim);
        return world;
    }

    private static int[] centre(Map<String, Object> args) {
        Double x = Json.num(args, "x");
        Double y = Json.num(args, "y");
        Double z = Json.num(args, "z");
        if (x == null || y == null || z == null) throw new ApiException("BAD_ARGS", "缺少 x/y/z");
        return new int[] { (int) Math.floor(x.doubleValue()), (int) Math.floor(y.doubleValue()),
                (int) Math.floor(z.doubleValue()) };
    }

    private static int radius(Map<String, Object> args) {
        Integer r = Json.integer(args, "radius");
        int radius = r == null ? 16 : r.intValue();
        if (radius < 0 || radius > MAX_RADIUS) {
            throw new ApiException("BAD_ARGS", "radius 必须在 0.." + MAX_RADIUS);
        }
        return radius;
    }

    private static int limit(Map<String, Object> args, int def) {
        Integer v = Json.integer(args, "limit");
        return v == null ? def : v.intValue();
    }

    private static String name(Block block) {
        Object registered = Block.blockRegistry.getNameForObject(block);
        return registered == null ? String.valueOf(block) : registered.toString();
    }

    private static double round(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }
}
