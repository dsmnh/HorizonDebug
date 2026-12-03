package dev.dsmnh.horizon.debug.api;

import net.minecraft.block.Block;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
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

    /** 单次填充的方块数上限，避免一条请求把主线程占满数秒。 */
    private static final int MAX_FILL = 32768;

    private WorldOps() {
    }

    static Object handle(MinecraftServer server, String action, Map<String, Object> args) {
        if ("blocks".equals(action)) return blocks(server, args);
        if ("light".equals(action)) return light(server, args);
        if ("entities".equals(action)) return entities(server, args);
        if ("meteor".equals(action)) return meteor(server, args);
        if ("meteors".equals(action)) return meteors();
        if ("set".equals(action) || "fill".equals(action)) return setBlock(server, args);
        if ("tile".equals(action)) return tile(server, args);
        if ("container".equals(action)) return container(server, args);
        if ("explode".equals(action)) return explode(server, args);
        if ("time".equals(action)) return time(server, args);
        if ("weather".equals(action)) return weather(server, args);
        if ("chunk".equals(action)) return chunk(server, args);
        if ("spawn".equals(action)) return spawnEntity(server, args);
        if ("kill".equals(action)) return killEntities(server, args);
        throw new ApiException("UNKNOWN_OP", "未知 world op：" + action);
    }

    // ------------------------------------------------------------ 写入

    /**
     * 写入方块：单点或一次填充。
     *
     * <p>{@code world.set x/y/z block=<注册名> [meta=0]} 写单点；
     * 另给 {@code x2/y2/z2} 时按区域填充，体积上限 {@link #MAX_FILL}。
     * 写入后调用 {@code markBlockForUpdate}，避免客户端停留在旧外观。</p>
     */
    private static Object setBlock(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] from = centre(args);
        String key = Json.str(args, "block", Json.str(args, "id", null));
        if (key == null || key.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 block");
        Block block = (Block) Block.blockRegistry.getObject(key);
        if (block == null) throw new ApiException("NOT_FOUND", "未知方块 " + key);
        Integer metaArg = Json.integer(args, "meta");
        int meta = metaArg == null ? 0 : metaArg.intValue();

        int[] to = new int[] { from[0], from[1], from[2] };
        if (Json.num(args, "x2") != null && Json.num(args, "y2") != null && Json.num(args, "z2") != null) {
            to[0] = (int) Math.floor(Json.num(args, "x2").doubleValue());
            to[1] = (int) Math.floor(Json.num(args, "y2").doubleValue());
            to[2] = (int) Math.floor(Json.num(args, "z2").doubleValue());
        }
        long volume = (long) (Math.abs(to[0] - from[0]) + 1)
                * (Math.abs(to[1] - from[1]) + 1)
                * (Math.abs(to[2] - from[2]) + 1);
        if (volume > MAX_FILL) {
            throw new ApiException("BAD_ARGS", "填充体积 " + volume + " 超过上限 " + MAX_FILL);
        }

        boolean notify = Json.bool(args, "notify", true);
        int written = 0;
        for (int x = Math.min(from[0], to[0]); x <= Math.max(from[0], to[0]); x++) {
            for (int y = Math.min(from[1], to[1]); y <= Math.max(from[1], to[1]); y++) {
                if (y < 0 || y > 255) continue;
                for (int z = Math.min(from[2], to[2]); z <= Math.max(from[2], to[2]); z++) {
                    world.setBlock(x, y, z, block, meta, notify ? 3 : 2);
                    written++;
                }
            }
        }
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "block", key, "meta", Integer.valueOf(meta),
                "from", Json.obj("x", Integer.valueOf(from[0]), "y", Integer.valueOf(from[1]),
                        "z", Integer.valueOf(from[2])),
                "to", Json.obj("x", Integer.valueOf(to[0]), "y", Integer.valueOf(to[1]),
                        "z", Integer.valueOf(to[2])),
                "written", Integer.valueOf(written),
                "notify", Boolean.valueOf(notify));
    }

    /**
     * 读方块实体的全部可读字段，或写入其中某个字段。
     *
     * <p>GT 的机器状态大量挂在方块实体的字段上（配方进度、输出槽、能量），
     * 用它能不借助界面直接核对服务端状态。写字段按声明类型转换。</p>
     */
    private static Object tile(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        net.minecraft.tileentity.TileEntity tile = world.getTileEntity(c[0], c[1], c[2]);
        if (tile == null) {
            return Json.obj("dim", Integer.valueOf(world.provider.dimensionId),
                    "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                    "tileEntity", null);
        }
        String field = Json.str(args, "field", null);
        String value = Json.str(args, "value", null);
        if (field != null && value != null) {
            try {
                Field f = findField(tile.getClass(), field);
                if (f == null) throw new ApiException("NOT_FOUND", "字段 " + field);
                f.setAccessible(true);
                f.set(tile, convert(f.getType(), value));
                tile.markDirty();
                return Json.obj("x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]),
                        "z", Integer.valueOf(c[2]), "field", field,
                        "value", String.valueOf(f.get(tile)));
            } catch (ApiException e) {
                throw e;
            } catch (Throwable t) {
                throw new ApiException("INTERNAL", "写入方块实体字段失败：" + t);
            }
        }
        List<Object> fields = new ArrayList<Object>();
        Class<?> type = tile.getClass();
        int shown = 0;
        while (type != null && type != Object.class && shown < 60) {
            Field[] all = type.getDeclaredFields();
            for (int i = 0; i < all.length && shown < 60; i++) {
                Field f = all[i];
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    fields.add(Json.obj("name", f.getName(), "type", f.getType().getSimpleName(),
                            "value", abbreviate(String.valueOf(f.get(tile)))));
                    shown++;
                } catch (Throwable ignored) {
                    // 不可读字段跳过
                }
            }
            type = type.getSuperclass();
        }
        Map<String, Object> result = Json.obj(
                "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                "tileEntity", tile.getClass().getName(),
                "nbt", abbreviate(nbtOf(tile)),
                "fields", fields);
        return result;
    }

    /** 读写任意容器的槽位内容（箱子、机器输出槽等） */
    private static Object container(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        Object inv = world.getTileEntity(c[0], c[1], c[2]);
        if (inv == null) throw new ApiException("NOT_FOUND", "该坐标没有方块实体");
        if (!(inv instanceof net.minecraft.inventory.IInventory)) {
            throw new ApiException("NOT_FOUND", "该方块实体不是容器：" + inv.getClass().getName());
        }
        net.minecraft.inventory.IInventory container = (net.minecraft.inventory.IInventory) inv;
        Integer slotArg = Json.integer(args, "slot");
        String item = Json.str(args, "item", null);
        if (slotArg != null && item != null) {
            try {
                if ("empty".equalsIgnoreCase(item)) {
                    container.setInventorySlotContents(slotArg.intValue(), null);
                    container.markDirty();
                    return Json.obj("slot", slotArg, "item", null);
                }
                Object obj = net.minecraft.item.Item.itemRegistry.getObject(item);
                if (!(obj instanceof net.minecraft.item.Item)) {
                    throw new ApiException("NOT_FOUND", "未知物品 " + item);
                }
                Integer count = Json.integer(args, "count");
                Integer meta = Json.integer(args, "meta");
                net.minecraft.item.ItemStack stack = new net.minecraft.item.ItemStack(
                        (net.minecraft.item.Item) obj,
                        count == null ? 1 : count.intValue(),
                        meta == null ? 0 : meta.intValue());
                container.setInventorySlotContents(slotArg.intValue(), stack);
                container.markDirty();
                return Json.obj("slot", slotArg, "item", item,
                        "count", Integer.valueOf(stack.stackSize), "meta", Integer.valueOf(stack.getItemDamage()));
            } catch (ApiException e) {
                throw e;
            } catch (Throwable t) {
                throw new ApiException("INTERNAL", "写入容器失败：" + t);
            }
        }
        List<Object> items = new ArrayList<Object>();
        for (int i = 0; i < container.getSizeInventory(); i++) {
            net.minecraft.item.ItemStack stack = container.getStackInSlot(i);
            if (stack == null) continue;
            items.add(Json.obj("slot", Integer.valueOf(i),
                    "item", String.valueOf(net.minecraft.item.Item.itemRegistry.getNameForObject(stack.getItem())),
                    "count", Integer.valueOf(stack.stackSize),
                    "meta", Integer.valueOf(stack.getItemDamage()),
                    "name", stack.getDisplayName()));
        }
        return Json.obj(
                "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                "size", Integer.valueOf(container.getSizeInventory()),
                "used", Integer.valueOf(items.size()),
                "items", items);
    }

    /** 触发一次爆炸，返回被炸出的掉落物数量与耗时 */
    private static Object explode(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        Double power = Json.num(args, "power");
        float strength = power == null ? 4.0F : power.floatValue();
        if (strength < 0.0F || strength > 200.0F) {
            throw new ApiException("BAD_ARGS", "power 必须在 0..200");
        }
        boolean fire = Json.bool(args, "fire", false);
        boolean breakBlocks = Json.bool(args, "break", true);
        long t0 = System.currentTimeMillis();
        net.minecraft.world.Explosion explosion = new net.minecraft.world.Explosion(
                world, null, (double) c[0] + 0.5D, (double) c[1] + 0.5D, (double) c[2] + 0.5D,
                strength);
        explosion.isFlaming = fire;
        explosion.isSmoking = breakBlocks;
        explosion.doExplosionA();
        explosion.doExplosionB(true);
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "x", Integer.valueOf(c[0]), "y", Integer.valueOf(c[1]), "z", Integer.valueOf(c[2]),
                "power", Float.valueOf(strength),
                "fire", Boolean.valueOf(fire),
                "break", Boolean.valueOf(breakBlocks),
                "ms", Long.valueOf(System.currentTimeMillis() - t0));
    }

    /** 读取或设置世界时间（{@code set=day|noon|night|midnight|数字}） */
    private static Object time(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        String set = Json.str(args, "set", null);
        Long absolute = Json.integer(args, "ticks") == null ? null
                : Long.valueOf(Json.integer(args, "ticks").longValue());
        if (set != null || absolute != null) {
            long value;
            if (absolute != null) {
                value = absolute.longValue();
            } else if ("day".equalsIgnoreCase(set)) {
                value = 1000L;
            } else if ("noon".equalsIgnoreCase(set)) {
                value = 6000L;
            } else if ("night".equalsIgnoreCase(set)) {
                value = 13000L;
            } else if ("midnight".equalsIgnoreCase(set)) {
                value = 18000L;
            } else {
                try {
                    value = Long.parseLong(set);
                } catch (NumberFormatException e) {
                    throw new ApiException("BAD_ARGS", "未知时间档位 " + set);
                }
            }
            world.setWorldTime(value);
        }
        long total = world.getWorldTime();
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "time", Long.valueOf(total),
                "day", Long.valueOf(total / 24000L),
                "phase", Long.valueOf(total % 24000L),
                "raining", Boolean.valueOf(world.isRaining()),
                "thundering", Boolean.valueOf(world.isThundering()));
    }

    /** 读取或设置天气（{@code state=clear|rain|thunder}，{@code ticks} 为持续时长） */
    private static Object weather(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        String state = Json.str(args, "state", null);
        // rain=true|false / thunder=true|false 与 state=rain|clear 等价，state 优先
        if (state == null) {
            if (args.containsKey("rain")) {
                state = Json.bool(args, "rain", false) ? "rain" : "clear";
            } else if (args.containsKey("thunder")) {
                state = Json.bool(args, "thunder", false) ? "thunder" : "clear";
            }
        }
        if (state != null) {
            Integer ticks = Json.integer(args, "ticks");
            int duration = ticks == null ? 6000 : ticks.intValue();
            if ("clear".equalsIgnoreCase(state)) {
                world.getWorldInfo().setRaining(false);
                world.getWorldInfo().setThundering(false);
                world.getWorldInfo().setRainTime(0);
                world.getWorldInfo().setThunderTime(0);
            } else if ("rain".equalsIgnoreCase(state) || "thunder".equalsIgnoreCase(state)) {
                world.getWorldInfo().setRaining(true);
                world.getWorldInfo().setRainTime(duration);
                boolean thunder = "thunder".equalsIgnoreCase(state);
                world.getWorldInfo().setThundering(thunder);
                world.getWorldInfo().setThunderTime(thunder ? duration : 0);
            } else {
                throw new ApiException("BAD_ARGS", "未知天气 " + state);
            }
        }
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "raining", Boolean.valueOf(world.isRaining()),
                "thundering", Boolean.valueOf(world.isThundering()),
                "rainTime", Integer.valueOf(world.getWorldInfo().getRainTime()),
                "thunderTime", Integer.valueOf(world.getWorldInfo().getThunderTime()));
    }

    /** 区块状态：是否已加载、是否有实体与方块实体，可强制加载或卸载 */
    private static Object chunk(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        int cx = c[0] >> 4;
        int cz = c[2] >> 4;
        String action = Json.str(args, "action", "info");
        if ("load".equalsIgnoreCase(action)) {
            world.theChunkProviderServer.loadChunk(cx, cz);
        } else if ("unload".equalsIgnoreCase(action)) {
            world.theChunkProviderServer.unloadChunksIfNotNearSpawn(cx, cz);
        }
        boolean loaded = world.theChunkProviderServer.chunkExists(cx, cz);
        net.minecraft.world.chunk.Chunk chunk = loaded
                ? world.getChunkFromChunkCoords(cx, cz) : null;
        int entities = 0;
        int tiles = 0;
        if (chunk != null) {
            entities = chunk.entityLists == null ? 0 : countChunkEntities(chunk);
            tiles = chunk.chunkTileEntityMap == null ? 0 : chunk.chunkTileEntityMap.size();
        }
        return Json.obj(
                "dim", Integer.valueOf(world.provider.dimensionId),
                "chunkX", Integer.valueOf(cx), "chunkZ", Integer.valueOf(cz),
                "loaded", Boolean.valueOf(loaded),
                "entities", Integer.valueOf(entities),
                "tileEntities", Integer.valueOf(tiles),
                "action", action);
    }

    private static int countChunkEntities(net.minecraft.world.chunk.Chunk chunk) {
        int sum = 0;
        for (int i = 0; i < chunk.entityLists.length; i++) {
            if (chunk.entityLists[i] != null) sum += chunk.entityLists[i].size();
        }
        return sum;
    }

    /** 生成一个实体（物品、生物或投掷物） */
    private static Object spawnEntity(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        String kind = Json.str(args, "type", Json.str(args, "entity", null));
        if (kind == null || kind.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 type");
        Entity entity;
        if ("item".equalsIgnoreCase(kind)) {
            String item = Json.str(args, "item", null);
            if (item == null) throw new ApiException("BAD_ARGS", "生成物品需要 item");
            Object obj = net.minecraft.item.Item.itemRegistry.getObject(item);
            if (!(obj instanceof net.minecraft.item.Item)) throw new ApiException("NOT_FOUND", "未知物品 " + item);
            Integer count = Json.integer(args, "count");
            Integer meta = Json.integer(args, "meta");
            entity = new net.minecraft.entity.item.EntityItem(world,
                    (double) c[0] + 0.5D, (double) c[1] + 0.5D, (double) c[2] + 0.5D,
                    new net.minecraft.item.ItemStack((net.minecraft.item.Item) obj,
                            count == null ? 1 : count.intValue(),
                            meta == null ? 0 : meta.intValue()));
        } else if ("bolt".equalsIgnoreCase(kind) || "lightning".equalsIgnoreCase(kind)) {
            entity = new net.minecraft.entity.effect.EntityLightningBolt(world,
                    (double) c[0], (double) c[1], (double) c[2]);
        } else {
            entity = spawnLiving(world, kind, c);
        }
        world.spawnEntityInWorld(entity);
        return Json.obj("type", entity.getClass().getName(), "name", entity.getCommandSenderName(),
                "id", Integer.valueOf(entity.getEntityId()),
                "x", Double.valueOf(round(entity.posX)), "y", Double.valueOf(round(entity.posY)),
                "z", Double.valueOf(round(entity.posZ)));
    }

    /** 按注册名生成生物：优先走实体注册表，失败时退回 1.7.10 的类名映射 */
    private static Entity spawnLiving(WorldServer world, String kind, int[] c) {
        try {
            Class<?> clazz = (Class<?>) EntityList.stringToClassMapping.get(kind);
            if (clazz == null) {
                clazz = (Class<?>) EntityList.stringToClassMapping.get(kind.toLowerCase(java.util.Locale.ROOT));
            }
            if (clazz == null) throw new ApiException("NOT_FOUND", "未知实体 " + kind);
            java.lang.reflect.Constructor<?> ctor = clazz.getConstructor(
                    net.minecraft.world.World.class);
            Object created = ctor.newInstance(world);
            if (!(created instanceof Entity)) throw new ApiException("NOT_FOUND", "不是实体 " + kind);
            Entity entity = (Entity) created;
            entity.setPosition((double) c[0] + 0.5D, (double) c[1], (double) c[2] + 0.5D);
            return entity;
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "生成实体失败：" + t);
        }
    }

    /** 清除半径内的实体；{@code type=item} 只清掉落物，{@code type=all} 清全部非玩家 */
    private static Object killEntities(MinecraftServer server, Map<String, Object> args) {
        WorldServer world = world(server, args);
        int[] c = centre(args);
        int radius = radius(args);
        String type = Json.str(args, "type", "all");
        AxisAlignedBB box = AxisAlignedBB.getBoundingBox(
                (double) (c[0] - radius), (double) (c[1] - radius), (double) (c[2] - radius),
                (double) (c[0] + radius + 1), (double) (c[1] + radius + 1), (double) (c[2] + radius + 1));
        List<Entity> found = world.getEntitiesWithinAABBExcludingEntity((Entity) null, box);
        int killed = 0;
        int skipped = 0;
        for (Entity e : found) {
            if (e instanceof net.minecraft.entity.player.EntityPlayer) {
                skipped++;
                continue;
            }
            if ("item".equalsIgnoreCase(type) && !(e instanceof net.minecraft.entity.item.EntityItem)) {
                skipped++;
                continue;
            }
            e.setDead();
            killed++;
        }
        return Json.obj("killed", Integer.valueOf(killed), "skipped", Integer.valueOf(skipped),
                "radius", Integer.valueOf(radius), "type", type);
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

    private static String abbreviate(String s) {
        if (s == null) return "null";
        return s.length() <= 400 ? s : s.substring(0, 400) + "…";
    }

    /** 方块实体的 NBT 文本；writeToNBT 是 void，需要先把标签传进去再取文本 */
    private static String nbtOf(net.minecraft.tileentity.TileEntity tile) {
        try {
            net.minecraft.nbt.NBTTagCompound tag = new net.minecraft.nbt.NBTTagCompound();
            tile.writeToNBT(tag);
            return tag.toString();
        } catch (Throwable t) {
            return "<" + t.getClass().getSimpleName() + ">";
        }
    }

    private static Field findField(Class<?> type, String name) {
        Class<?> cur = type;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    /** 按声明类型把文本转成字段值，供 {@code world.tile} 写字段使用 */
    private static Object convert(Class<?> type, String raw) {
        if (type == int.class || type == Integer.class) return Integer.valueOf((int) Double.parseDouble(raw));
        if (type == long.class || type == Long.class) return Long.valueOf((long) Double.parseDouble(raw));
        if (type == float.class || type == Float.class) return Float.valueOf((float) Double.parseDouble(raw));
        if (type == double.class || type == Double.class) return Double.valueOf(Double.parseDouble(raw));
        if (type == boolean.class || type == Boolean.class) {
            return Boolean.valueOf("on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw) || "1".equals(raw));
        }
        if (type == byte.class || type == Byte.class) return Byte.valueOf((byte) Double.parseDouble(raw));
        if (type == short.class || type == Short.class) return Short.valueOf((short) Double.parseDouble(raw));
        if (type == String.class) return raw;
        return raw;
    }
}
