package dev.dsmnh.horizon.debug.bot;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.ai.attributes.IAttribute;
import net.minecraft.entity.ai.attributes.IAttributeInstance;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.DamageSource;
import net.minecraft.world.World;
import net.minecraft.world.WorldSettings.GameType;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 假玩家的扩展状态面：Forge 扩展属性读写、玩家 NBT、属性、药水、掉落与拾取、统计。
 *
 * <p>本类与 {@link FakePlayerActions} 分开，原因是这两部分关心的问题不同：
 * 前者负责「移动、交互、命令」这类动作，这里负责「读取和改写玩家身上挂着的数据」。
 * 数据面是验证跨服同步的主要手段 —— 服务端模组把哪些内容序列化进数据库，
 * 这里就能按同样的路径把内容读出来比对，无需真人客户端配合。</p>
 *
 * <p>所有方法都必须在服务端主线程调用。</p>
 */
final class BotExtOps {

    /** 单次列出的字段上限，避免把整个对象图打进响应 */
    private static final int MAX_FIELDS = 60;
    /** 单个字段值的文本上限 */
    private static final int MAX_VALUE_CHARS = 200;

    private BotExtOps() {
    }

    /**
     * 分派一个扩展动作。
     *
     * @param action 动作名（小写）
     * @param bot    目标假玩家
     * @param args   args[0] 为假玩家名，其后为参数
     * @return {@code ok: ...} 或 {@code <err>: ...}；返回 {@code null} 表示本类不处理该动作
     */
    static String handle(String action, FakePlayerFactory.Bot bot, String[] args) {
        if ("extprop".equals(action)) return extProp(bot, args);
        if ("data".equals(action)) return data(bot, args);
        if ("nbt".equals(action)) return nbt(bot, args);
        if ("attr".equals(action)) return attribute(bot, args);
        if ("effect".equals(action)) return effect(bot, args);
        if ("drop".equals(action)) return drop(bot, args);
        if ("pickup".equals(action)) return pickup(bot, args);
        if ("achieve".equals(action)) return achieve(bot, args);
        if ("heal".equals(action)) return heal(bot, args);
        if ("damage".equals(action)) return damage(bot, args);
        if ("extprops".equals(action)) return extPropNames(bot);
        return null;
    }

    // ------------------------------------------------------------ 扩展属性

    /** 列出玩家身上已注册的全部 Forge 扩展属性名 */
    private static String extPropNames(FakePlayerFactory.Bot bot) {
        Map<String, Object> props = extendedProperties(bot.player);
        StringBuilder sb = new StringBuilder();
        sb.append("ok: name=").append(bot.name).append(" count=").append(props.size());
        for (Map.Entry<String, Object> e : props.entrySet()) {
            sb.append('\n').append("  ").append(e.getKey())
              .append(" -> ").append(e.getValue() == null ? "null" : e.getValue().getClass().getName());
        }
        if (props.isEmpty()) sb.append('\n').append("  （没有扩展属性）");
        return sb.toString();
    }

    /**
     * 读写任意 Forge 扩展属性。
     *
     * <p>用法：{@code bot.extprop <name> <属性名> [字段路径] [新值]}。字段路径用点号分层，
     * 数组下标写成 {@code [n]}，例如 {@code extendedInventory.inventoryStacks[1]}。
     * 省略字段路径时列出该属性的全部字段；只给路径不给新值时为读取。</p>
     *
     * <p>新值按字段声明的类型自动转换，因此不需要额外的类型参数。</p>
     */
    private static String extProp(FakePlayerFactory.Bot bot, String[] args) {
        if (args.length < 2) {
            return "usage: bot extprop <name> <属性名|*> [字段路径] [新值|empty]";
        }
        String propName = args[1];
        if ("*".equals(propName)) return extPropNames(bot);

        Map<String, Object> props = extendedProperties(bot.player);
        Object prop = props.get(propName);
        if (prop == null) {
            StringBuilder sb = new StringBuilder("not-found: 属性 ").append(propName).append("，已注册的有：");
            for (String key : props.keySet()) sb.append(' ').append(key);
            return sb.toString();
        }

        String path = args.length >= 3 && !" ".equals(args[2]) ? args[2] : null;
        if (path == null || path.isEmpty() || "-".equals(path)) return dumpFields(bot, propName, prop);

        if (args.length < 4) {
            try {
                Object value = resolvePath(prop, path);
                return "ok: " + propName + "." + path + " = " + text(value);
            } catch (Throwable t) {
                return "bad-path: " + path + " -> " + describe(t);
            }
        }

        String raw = args[3];
        try {
            Object parent = resolveParent(prop, path);
            String leaf = leafOf(path);
            if ("empty".equalsIgnoreCase(raw) || "null".equalsIgnoreCase(raw)) {
                setField(parent, leaf, null);
                return "ok: " + propName + "." + path + " = 空";
            }
            Object value = convert(settableType(parent, leaf), raw);
            setField(parent, leaf, value);
            return "ok: " + propName + "." + path + " = " + text(resolvePath(prop, path));
        } catch (Throwable t) {
            return "bad-args: 写入 " + path + " 失败 -> " + describe(t);
        }
    }

    /** 列出对象自身的全部字段与当前值 */
    private static String dumpFields(FakePlayerFactory.Bot bot, String propName, Object prop) {
        StringBuilder sb = new StringBuilder();
        sb.append("ok: ").append(bot.name).append(' ').append(propName)
          .append(" class=").append(prop.getClass().getName());
        int shown = 0;
        Class<?> type = prop.getClass();
        while (type != null && type != Object.class && shown < MAX_FIELDS) {
            Field[] fields = type.getDeclaredFields();
            for (int i = 0; i < fields.length && shown < MAX_FIELDS; i++) {
                Field f = fields[i];
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    sb.append('\n').append("  ").append(f.getName())
                      .append(" (").append(simpleName(f.getType())).append(") = ")
                      .append(abbreviate(summarize(f.get(prop))));
                    shown++;
                } catch (Throwable ignored) {
                    // 个别字段在 1.7.10 上不可访问，跳过即可
                }
            }
            type = type.getSuperclass();
        }
        return sb.toString();
    }

    /**
     * 按 PlayerDataSQL 的同一路径取每个扩展属性的序列化结果。
     *
     * <p>服务端模组存库时调用 {@code saveNBTData(NBTTagCompound)} 再压缩；
     * 这里调的是同一个方法，因此 {@code bytes} 与服务端实际写入数据库的字节数一一对应。
     * 加 {@code full=true} 时额外返回 NBT 文本，用于逐字段比对。</p>
     */
    private static String data(FakePlayerFactory.Bot bot, String[] args) {
        boolean full = args.length >= 2 && ("full".equalsIgnoreCase(args[1]) || "on".equalsIgnoreCase(args[1]));
        boolean onlyGiven = args.length >= 2 && !full;
        String only = onlyGiven ? args[1] : null;

        Map<String, Object> props = extendedProperties(bot.player);
        StringBuilder sb = new StringBuilder();
        sb.append("ok: name=").append(bot.name).append(" props=").append(props.size());
        for (Map.Entry<String, Object> e : props.entrySet()) {
            if (only != null && !only.equals(e.getKey())) continue;
            Object prop = e.getValue();
            if (prop == null) {
                sb.append('\n').append("  ").append(e.getKey()).append(" = null");
                continue;
            }
            NBTTagCompound tag = new NBTTagCompound();
            String err = null;
            try {
                Method save = findMethod(prop.getClass(), "saveNBTData", NBTTagCompound.class);
                if (save == null) throw new NoSuchMethodException("saveNBTData");
                save.setAccessible(true);
                save.invoke(prop, tag);
            } catch (Throwable t) {
                err = describe(t);
            }
            String snbt = tag.toString();
            sb.append('\n').append("  ").append(e.getKey())
              .append(" size=").append(snbt.length())
              .append(" keys=").append(tag.func_150296_c().size());
            if (err != null) {
                sb.append(" ERROR=").append(err);
            } else if (full) {
                sb.append('\n').append("    ").append(abbreviate1000(snbt));
            }
        }
        return sb.toString();
    }

    /** 玩家的 ForgeData 根标签，可选按路径取子标签 */
    private static String nbt(FakePlayerFactory.Bot bot, String[] args) {
        NBTTagCompound root = bot.player.getEntityData();
        if (root == null) return "not-found: ForgeData";
        String path = args.length >= 2 ? args[1] : null;
        if (path != null && !path.isEmpty() && !"-".equals(path)) {
            NBTTagCompound cur = root;
            String[] parts = path.split("\\.");
            for (int i = 0; i < parts.length; i++) {
                if (!cur.hasKey(parts[i])) {
                    List<String> keys = new ArrayList<String>();
                    for (Object key : cur.func_150296_c()) keys.add(String.valueOf(key));
                    return "not-found: " + path + "，当前层有 " + keys;
                }
                if (i == parts.length - 1) {
                    return "ok: " + path + " = " + abbreviate(String.valueOf(cur.getTag(parts[i])));
                }
                NBTTagCompound next = cur.getCompoundTag(parts[i]);
                if (next == null) return "bad-path: " + path + " 在第 " + i + " 层不是复合标签";
                cur = next;
            }
        }
        return "ok: ForgeData keys=" + root.func_150296_c().size()
                + "\n  " + abbreviate1000(root.toString());
    }

    // ------------------------------------------------------------ 属性与药水

    /** 读取或改写实体属性（例如 generic.maxHealth） */
    private static String attribute(FakePlayerFactory.Bot bot, String[] args) {
        EntityPlayerMP p = bot.player;
        if (args.length < 2) return "usage: bot attr <name> [属性名] [新值]";
        if ("*".equals(args[1])) {
            StringBuilder sb = new StringBuilder("ok: " + bot.name);
            Collection<IAttributeInstance> all = p.getAttributeMap().getAllAttributes();
            for (IAttributeInstance one : all) {
                sb.append('\n').append("  ").append(one.getAttribute().getAttributeUnlocalizedName())
                  .append(" base=").append(round(one.getBaseValue()))
                  .append(" value=").append(round(one.getAttributeValue()));
            }
            return sb.toString();
        }
        String name = args[1];
        IAttribute attribute = attributeOf(name, p);
        if (attribute == null) return "not-found: 属性 " + name;
        IAttributeInstance inst = p.getEntityAttribute(attribute);
        if (inst == null) return "not-found: 属性 " + name;
        if (args.length < 3) {
            return "ok: " + name + " base=" + round(inst.getBaseValue())
                    + " value=" + round(inst.getAttributeValue());
        }
        double v = Double.parseDouble(args[2]);
        inst.setBaseValue(v);
        if (p.getHealth() > p.getMaxHealth()) p.setHealth(p.getMaxHealth());
        return "ok: " + name + " base=" + round(inst.getBaseValue())
                + " value=" + round(inst.getAttributeValue())
                + " maxHealth=" + round(p.getMaxHealth());
    }

    /**
     * 按名字找属性。
     *
     * <p>接受三种写法：完整解本地化名（{@code generic.maxHealth}）、去掉前缀的短名
     * （{@code maxHealth}）、以及注册名的任意大小写。短名与完整名都先查这张固定表，
     * 查不到再遍历该实体的属性表按后缀匹配，因此模组新增的属性也能直接使用。</p>
     */
    private static IAttribute attributeOf(String name, EntityPlayerMP player) {
        IAttribute direct = attributeByTable(name);
        if (direct != null) return direct;
        String lower = name.toLowerCase(Locale.ROOT);
        Collection<IAttributeInstance> all = player.getAttributeMap().getAllAttributes();
        for (IAttributeInstance one : all) {
            String key = one.getAttribute().getAttributeUnlocalizedName().toLowerCase(Locale.ROOT);
            if (key.equals(lower) || key.endsWith("." + lower)) return one.getAttribute();
        }
        return null;
    }

    private static IAttribute attributeByTable(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if ("generic.maxhealth".equals(lower) || "maxhealth".equals(lower)) {
            return SharedMonsterAttributes.maxHealth;
        }
        if ("generic.movementspeed".equals(lower) || "movementspeed".equals(lower)) {
            return SharedMonsterAttributes.movementSpeed;
        }
        if ("generic.attackdamage".equals(lower) || "attackdamage".equals(lower)) {
            return SharedMonsterAttributes.attackDamage;
        }
        if ("generic.followrange".equals(lower) || "followrange".equals(lower)) {
            return SharedMonsterAttributes.followRange;
        }
        if ("generic.knockbackresistance".equals(lower) || "knockbackresistance".equals(lower)) {
            return SharedMonsterAttributes.knockbackResistance;
        }
        return null;
    }

    /**
     * 把参数解析成药水 id：先按数字，失败后按名字查 {@link Potion#potionTypes}。
     *
     * <p>名字比较忽略大小写并允许省略 {@code potion.} 前缀与下划线，
     * 因此 {@code speed}、{@code moveSpeed}、{@code potion.moveSpeed} 都能命中。</p>
     */
    /** 药水名的常见写法到 id 的别名表（1.7.10 的 getPotionName 返回本地化键，与常用名不完全一致） */
    private static final Map<String, Integer> POTION_ALIAS = new LinkedHashMap<String, Integer>();
    static {
        POTION_ALIAS.put("speed", Integer.valueOf(1));
        POTION_ALIAS.put("movespeed", Integer.valueOf(1));
        POTION_ALIAS.put("haste", Integer.valueOf(3));
        POTION_ALIAS.put("digspeed", Integer.valueOf(3));
        POTION_ALIAS.put("jump", Integer.valueOf(8));
        POTION_ALIAS.put("jumpboost", Integer.valueOf(8));
        POTION_ALIAS.put("nausea", Integer.valueOf(9));
        POTION_ALIAS.put("confusion", Integer.valueOf(9));
        POTION_ALIAS.put("resistance", Integer.valueOf(11));
        POTION_ALIAS.put("damageresistance", Integer.valueOf(11));
        POTION_ALIAS.put("absorption", Integer.valueOf(22));
        POTION_ALIAS.put("saturation", Integer.valueOf(23));
        POTION_ALIAS.put("healthboost", Integer.valueOf(21));
    }

    /** 统一药水名的写法：小写、去 potion. 前缀、去下划线与空格 */
    private static String normalizePotionName(String raw) {
        return raw.toLowerCase(Locale.ROOT)
                .replace("potion.", "")
                .replace("tile.", "")
                .replace("_", "")
                .replace(" ", "");
    }

    /** 把 {@code -} 占位或不可解析的值折成默认值，供可选位置参数使用 */
    private static int intOr(String raw, int def) {
        if (raw == null || raw.isEmpty() || "-".equals(raw)) return def;
        try {
            return (int) Double.parseDouble(raw);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static int potionId(String raw) {
        if (raw == null || raw.isEmpty() || "-".equals(raw)) return -1;
        try {
            return (int) Double.parseDouble(raw);
        } catch (NumberFormatException ignored) {
            // 不是数字，按名字找
        }
        String want = normalizePotionName(raw);
        Integer alias = POTION_ALIAS.get(want);
        if (alias != null) return alias.intValue();
        for (int i = 0; i < Potion.potionTypes.length; i++) {
            Potion one = Potion.potionTypes[i];
            if (one == null) continue;
            if (normalizePotionName(one.getName()).equals(want)) return i;
        }
        return -1;
    }

    /** 药水效果的增删查 */
    private static String effect(FakePlayerFactory.Bot bot, String[] args) {
        EntityPlayerMP p = bot.player;
        if (args.length < 2) return "usage: bot effect <name> <list|add|remove|clear> [id] [秒] [等级]";
        String sub = args[1].toLowerCase(Locale.ROOT);
        if ("list".equals(sub)) {
            Collection<PotionEffect> list = p.getActivePotionEffects();
            StringBuilder sb = new StringBuilder("ok: " + bot.name + " count=" + list.size());
            for (PotionEffect one : list) {
                sb.append('\n').append("  ").append(one.getPotionID())
                  .append(" amp=").append(one.getAmplifier())
                  .append(" dur=").append(one.getDuration());
            }
            return sb.toString();
        }
        if ("clear".equals(sub)) {
            Collection<PotionEffect> list = new ArrayList<PotionEffect>(p.getActivePotionEffects());
            for (PotionEffect one : list) p.removePotionEffect(one.getPotionID());
            return "ok: " + bot.name + " 已清除 " + list.size() + " 个药水效果";
        }
        if ("add".equals(sub)) {
            if (args.length < 3) return "usage: bot effect <name> add <药水id|药水名> [秒] [等级]";
            int id = potionId(args[2]);
            if (id < 0) return "bad-args: 未知药水 " + args[2];
            int seconds = args.length >= 4 ? intOr(args[3], 30) : 30;
            int amp = args.length >= 5 ? intOr(args[4], 0) : 0;
            if (Potion.potionTypes[id] == null) return "bad-args: 药水 id 越界 " + id;
            p.addPotionEffect(new PotionEffect(id, seconds * 20, amp));
            return "ok: " + bot.name + " 药水 " + id + " 秒=" + seconds + " 等级=" + amp;
        }
        if ("remove".equals(sub)) {
            if (args.length < 3) return "usage: bot effect <name> remove <药水id|药水名>";
            int id = potionId(args[2]);
            if (id < 0) return "bad-args: 未知药水 " + args[2];
            p.removePotionEffect(id);
            return "ok: " + bot.name + " 已移除药水 " + id;
        }
        return "bad-args: 未知子命令 " + sub;
    }

    // ------------------------------------------------------------ 掉落与拾取

    /**
     * 把背包内容丢出。
     *
     * <p>原版 {@code dropPlayerItemWithRandomChoice} 是受保护方法且带随机初速，
     * 这里直接生成 {@link EntityItem}，位置与速度完全可控，便于脚本核对落地物。</p>
     */
    private static String drop(FakePlayerFactory.Bot bot, String[] args) {
        EntityPlayerMP p = bot.player;
        String mode = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "hand";
        ItemStack[] main = p.inventory.mainInventory;
        ItemStack[] armor = p.inventory.armorInventory;
        int dropped = 0;
        World world = p.worldObj;
        if ("hand".equals(mode)) {
            ItemStack held = p.getHeldItem();
            if (held == null) return "empty-hand: " + bot.name;
            spawnItem(world, p, held);
            p.inventory.mainInventory[p.inventory.currentItem] = null;
            dropped = 1;
        } else if ("all".equals(mode) || "inv".equals(mode)) {
            if (main != null) {
                for (int i = 0; i < main.length; i++) {
                    if (main[i] == null) continue;
                    spawnItem(world, p, main[i]);
                    main[i] = null;
                    dropped++;
                }
            }
            if (armor != null) {
                for (int i = 0; i < armor.length; i++) {
                    if (armor[i] == null) continue;
                    spawnItem(world, p, armor[i]);
                    armor[i] = null;
                    dropped++;
                }
            }
        } else {
            int slot = (int) Double.parseDouble(mode);
            if (main == null || slot < 0 || slot >= main.length) return "bad-slot: " + mode;
            if (main[slot] == null) return "empty-slot: " + slot;
            spawnItem(world, p, main[slot]);
            main[slot] = null;
            dropped = 1;
        }
        p.inventory.markDirty();
        return "ok: " + bot.name + " 已丢出 " + dropped + " 件";
    }

    private static void spawnItem(World world, EntityPlayerMP p, ItemStack stack) {
        EntityItem item = new EntityItem(world, p.posX, p.posY + 1.0D, p.posZ,
                new ItemStack(stack.getItem(), stack.stackSize, stack.getItemDamage()));
        item.motionX = 0.0D;
        item.motionY = 0.0D;
        item.motionZ = 0.0D;
        item.delayBeforeCanPickup = 0;
        world.spawnEntityInWorld(item);
    }

    /** 拾取半径内的掉落物 */
    @SuppressWarnings("unchecked")
    private static String pickup(FakePlayerFactory.Bot bot, String[] args) {
        double radius = args.length >= 2 ? Double.parseDouble(args[1]) : 4.0D;
        EntityPlayerMP p = bot.player;
        AxisAlignedBB box = p.boundingBox.expand(radius, radius, radius);
        List<EntityItem> found = p.worldObj.getEntitiesWithinAABB(EntityItem.class, box);
        int taken = 0;
        for (EntityItem item : found) {
            ItemStack stack = item.getEntityItem();
            if (stack == null) {
                item.setDead();
                continue;
            }
            int before = stack.stackSize;
            boolean ok = p.inventory.addItemStackToInventory(stack);
            if (ok || stack.stackSize != before) taken++;
            if (stack.stackSize <= 0) item.setDead();
        }
        p.inventory.markDirty();
        return "ok: " + bot.name + " 附近 " + found.size() + " 个掉落物，拾取 " + taken;
    }

    // ------------------------------------------------------------ 统计与状态

    /** 增加统计值（成就走同一接口：成就也是 StatBase） */
    private static String achieve(FakePlayerFactory.Bot bot, String[] args) {
        if (args.length < 2) return "usage: bot achieve <name> <统计id> [次数]";
        String key = args[1];
        int amount = args.length >= 3 ? intOr(args[2], 1) : 1;
        net.minecraft.stats.StatBase stat = net.minecraft.stats.StatList.func_151177_a(key);
        if (stat == null) {
            // 允许按数字 id 取：mineBlockStatArray / objectUseStats 等按方块物品 id 索引
            try {
                int id = Integer.parseInt(key);
                if (id >= 0 && id < net.minecraft.stats.StatList.objectCraftStats.length
                        && net.minecraft.stats.StatList.objectCraftStats[id] != null) {
                    stat = net.minecraft.stats.StatList.objectCraftStats[id];
                }
            } catch (NumberFormatException ignored) {
                // 不是数字，保持 null
            }
        }
        if (stat == null) {
            // 成就名常被写成 minecraft.buildWorkBench 或成就的本地化键，两种都试
            String alt = key.startsWith("achievement.") ? key
                    : (key.indexOf('.') >= 0 ? key.replaceFirst("^[^.]*[.]", "achievement.") : "achievement." + key);
            stat = net.minecraft.stats.StatList.func_151177_a(alt);
        }
        if (stat == null) return "not-found: 统计 " + key;
        bot.player.addStat(stat, amount);
        return "ok: " + bot.name + " 统计 " + key + " +=" + amount
                + " 当前=" + readStat(bot.player, stat);
    }

    /** 一次性设置血量、饥饿、经验、模式、飞行与着火 */
    private static String heal(FakePlayerFactory.Bot bot, String[] args) {
        EntityPlayerMP p = bot.player;
        StringBuilder sb = new StringBuilder("ok: " + bot.name);
        if (args.length >= 2 && !"-".equals(args[1])) {
            p.setHealth((float) Double.parseDouble(args[1]));
            sb.append(" hp=").append(round(p.getHealth()));
        }
        if (args.length >= 3 && !"-".equals(args[2])) {
            setFood(p, (int) Double.parseDouble(args[2]));
            sb.append(" food=").append(p.getFoodStats().getFoodLevel());
        }
        if (args.length >= 4 && !"-".equals(args[3])) {
            p.experienceLevel = (int) Double.parseDouble(args[3]);
            sb.append(" level=").append(p.experienceLevel);
        }
        if (args.length >= 5 && !"-".equals(args[4])) {
            String mode = args[4].toLowerCase(Locale.ROOT);
            GameType type = "creative".equals(mode) ? GameType.CREATIVE
                    : "adventure".equals(mode) ? GameType.ADVENTURE
                    : GameType.SURVIVAL;   // 1.7.10 没有旁观者模式
            p.theItemInWorldManager.setGameType(type);
            sb.append(" gameType=").append(type.getName());
        }
        if (args.length >= 6 && !"-".equals(args[5])) {
            boolean on = "on".equalsIgnoreCase(args[5]) || "true".equalsIgnoreCase(args[5]);
            p.capabilities.allowFlying = on;
            p.capabilities.isFlying = on;
            p.sendPlayerAbilities();
            sb.append(" fly=").append(on);
        }
        if (args.length >= 7 && !"-".equals(args[6])) {
            int seconds = (int) Double.parseDouble(args[6]);
            if (seconds > 0) p.setFire(seconds); else p.extinguish();
            sb.append(" fire=").append(seconds);
        }
        if (args.length == 1 || allPlaceholder(args)) {
            // 一个值都不给视为「全部回满」：血量、饥饿、着火一次处理干净
            p.setHealth(p.getMaxHealth());
            setFood(p, 20);
            p.extinguish();
            sb.append(" 已回满 hp=").append(round(p.getHealth()))
              .append(" food=").append(p.getFoodStats().getFoodLevel());
        }
        return sb.toString();
    }

    /**
     * 设置饥饿值。
     *
     * <p>{@code FoodStats} 在运行时的成员名随映射环境变化（开发名 {@code setFoodLevel}
     * 与 SRG 名都可能不匹配），此处按「已知方法名 → 同签名字段」两级兜底，
     * 避免单个映射差异让整条调试链路不可用。</p>
     */
    private static void setFood(EntityPlayerMP p, int value) {
        Object stats = p.getFoodStats();
        // 先直接写字段：setFoodLevel 带 needFood 守卫，往下调饥饿值时会被拦掉，
        // 而调试场景需要能任意设定，因此字段写入优先。
        String[] fields = {"foodLevel", "field_75127_a"};
        for (int i = 0; i < fields.length; i++) {
            try {
                Field field = stats.getClass().getDeclaredField(fields[i]);
                field.setAccessible(true);
                field.setInt(stats, value);
                return;
            } catch (Throwable ignored) {
                // 换下一个字段名
            }
        }
        String[] names = {"setFoodLevel", "func_75114_a", "setFood"};
        for (int i = 0; i < names.length; i++) {
            try {
                Method m = stats.getClass().getMethod(names[i], int.class);
                m.invoke(stats, Integer.valueOf(value));
                return;
            } catch (Throwable ignored) {
                // 换下一个方法名
            }
        }
    }

    /** 参数表里是否全是占位符（调用方用 - 表示不改该项） */
    private static boolean allPlaceholder(String[] args) {
        for (int i = 1; i < args.length; i++) {
            if (!"-".equals(args[i])) return false;
        }
        return true;
    }

    /** 施加伤害，用于验证死亡、重生与保护类逻辑 */
    private static String damage(FakePlayerFactory.Bot bot, String[] args) {
        EntityPlayerMP p = bot.player;
        float amount = args.length >= 2 ? (float) Double.parseDouble(args[1]) : 1.0F;
        String kind = args.length >= 3 ? args[2].toLowerCase(Locale.ROOT) : "generic";
        DamageSource source = "generic".equals(kind) ? DamageSource.generic
                : "magic".equals(kind) ? DamageSource.magic
                : "fire".equals(kind) ? DamageSource.inFire
                : "explosion".equals(kind) ? DamageSource.setExplosionSource(null)
                : "out".equals(kind) ? DamageSource.outOfWorld
                : DamageSource.generic;
        float before = p.getHealth();
        p.attackEntityFrom(source, amount);
        return "ok: " + bot.name + " hp " + round(before) + " -> " + round(p.getHealth())
                + " dead=" + (p.isDead || p.getHealth() <= 0.0F);
    }

    // ------------------------------------------------------------ 反射工具

    /** 取玩家身上的扩展属性表；字段名在 1.7.10 不同来源下不统一，按类型扫描 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extendedProperties(EntityPlayerMP p) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        Class<?> type = p.getClass();
        while (type != null && type != Object.class) {
            Field[] fields = type.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (!Map.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    Object value = f.get(p);
                    if (!(value instanceof Map)) continue;
                    Map<Object, Object> map = (Map<Object, Object>) value;
                    boolean ours = false;
                    for (Object key : map.keySet()) {
                        if (key instanceof String) ours = true;
                    }
                    if (!ours) continue;
                    for (Map.Entry<Object, Object> e : map.entrySet()) {
                        result.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    if (!result.isEmpty()) return result;
                } catch (Throwable ignored) {
                    // 不可访问的 Map 字段继续找下一个
                }
            }
            type = type.getSuperclass();
        }
        // 兜底：按名字逐个试已知的扩展属性名
        for (String name : new String[] { "GCPlayerStats", "BackpackProperty", "Baubles", "ThirstMod" }) {
            try {
                Object one = p.getExtendedProperties(name);
                if (one != null) result.put(name, one);
            } catch (Throwable ignored) {
                // 该属性未注册
            }
        }
        return result;
    }

    /** 按 a.b[0].c 解析路径 */
    private static Object resolvePath(Object root, String path) throws Exception {
        String[] parts = path.split("\\.");
        Object cur = root;
        for (int i = 0; i < parts.length; i++) {
            if (cur == null) {
                throw new NoSuchFieldException("路径 " + path + " 在第 " + i + " 段之前已为 null");
            }
            cur = step(cur, parts[i]);
            // 最后一段允许为 null：读一个空槽位属于正常查询，不是路径错误
            if (cur == null && i < parts.length - 1) {
                throw new NoSuchFieldException("路径 " + path + " 在第 " + i + " 段为 null");
            }
        }
        return cur;
    }

    /** 解析到最后一段之前 */
    private static Object resolveParent(Object root, String path) throws Exception {
        int cut = path.lastIndexOf('.');
        if (cut < 0) return root;
        return resolvePath(root, path.substring(0, cut));
    }

    private static String leafOf(String path) {
        int cut = path.lastIndexOf('.');
        return cut < 0 ? path : path.substring(cut + 1);
    }

    private static Object step(Object target, String segment) throws Exception {
        String name = segment;
        int index = -1;
        int bracket = segment.indexOf('[');
        if (bracket >= 0) {
            name = segment.substring(0, bracket);
            int close = segment.indexOf(']', bracket);
            index = Integer.parseInt(segment.substring(bracket + 1, close < 0 ? segment.length() : close));
        }
        Object value = name.isEmpty() ? target : getField(target, name);
        if (index < 0) return value;
        if (value instanceof Object[]) return ((Object[]) value)[index];
        if (value instanceof int[]) return Integer.valueOf(((int[]) value)[index]);
        if (value instanceof double[]) return Double.valueOf(((double[]) value)[index]);
        if (value instanceof boolean[]) return Boolean.valueOf(((boolean[]) value)[index]);
        // 背包类容器常常是 List（TiC、Baubles 等），按同样的下标语义支持
        if (value instanceof List) return ((List<?>) value).get(index);
        throw new NoSuchFieldException("第 " + name + " 段不是数组也不是列表，实际类型 "
                + (value == null ? "null" : value.getClass().getName()));
    }

    private static Object getField(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        // 叶子可能是数组下标
        int bracket = name.indexOf('[');
        if (bracket >= 0) {
            String arrayName = name.substring(0, bracket);
            int close = name.indexOf(']', bracket);
            int index = Integer.parseInt(name.substring(bracket + 1, close < 0 ? name.length() : close));
            Object array = getField(target, arrayName);
            if (array instanceof Object[]) {
                ((Object[]) array)[index] = value;
                return;
            }
            if (array instanceof int[]) {
                ((int[]) array)[index] = ((Number) value).intValue();
                return;
            }
            if (array instanceof double[]) {
                ((double[]) array)[index] = ((Number) value).doubleValue();
                return;
            }
            if (array instanceof boolean[]) {
                ((boolean[]) array)[index] = ((Boolean) value).booleanValue();
                return;
            }
            throw new NoSuchFieldException(arrayName + " 不是数组");
        }
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            try {
                Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    /** 取叶子字段的声明类型，用于推断新值类型 */
    private static Class<?> settableType(Object parent, String leaf) throws Exception {
        int bracket = leaf.indexOf('[');
        if (bracket >= 0) {
            String arrayName = leaf.substring(0, bracket);
            return getField(parent, arrayName).getClass().getComponentType();
        }
        Class<?> type = parent.getClass();
        while (type != null && type != Object.class) {
            try {
                Field f = type.getDeclaredField(leaf);
                f.setAccessible(true);
                return f.getType();
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(leaf);
    }

    /** 按声明的字段类型把字符串转成目标值 */
    private static Object convert(Class<?> type, String raw) {
        if (type == null) return raw;
        if (type == ItemStack.class) {
            Object obj = Item.itemRegistry.getObject(raw);
            if (!(obj instanceof Item)) throw new IllegalArgumentException("未知物品 " + raw);
            return new ItemStack((Item) obj, 1, 0);
        }
        if (type == int.class || type == Integer.class) {
            return Integer.valueOf((int) Double.parseDouble(raw));
        }
        if (type == long.class || type == Long.class) return Long.valueOf((long) Double.parseDouble(raw));
        if (type == float.class || type == Float.class) return Float.valueOf((float) Double.parseDouble(raw));
        if (type == double.class || type == Double.class) return Double.valueOf(Double.parseDouble(raw));
        if (type == boolean.class || type == Boolean.class) {
            return Boolean.valueOf("on".equalsIgnoreCase(raw) || "true".equalsIgnoreCase(raw) || "1".equals(raw));
        }
        if (type == String.class) return raw;
        if (type.isEnum()) {
            Object[] constants = type.getEnumConstants();
            for (int i = 0; i < constants.length; i++) {
                if (String.valueOf(constants[i]).equalsIgnoreCase(raw)) return constants[i];
            }
            throw new IllegalArgumentException("枚举值 " + raw + " 不在 " + type.getSimpleName());
        }
        if (byte.class == type || Byte.class == type) return Byte.valueOf((byte) Double.parseDouble(raw));
        if (short.class == type || Short.class == type) return Short.valueOf((short) Double.parseDouble(raw));
        throw new IllegalArgumentException("不支持的字段类型 " + type.getName());
    }

    /** 读统计当前值：1.7.10 的入口挂在玩家管理器的统计文件上，字段名随实现变化，按类型扫描 */
    private static int readStat(EntityPlayerMP player, net.minecraft.stats.StatBase stat) {
        try {
            Object manager = net.minecraft.server.MinecraftServer.getServer().getConfigurationManager();
            Class<?> type = manager.getClass();
            while (type != null && type != Object.class) {
                java.lang.reflect.Field[] fields = type.getDeclaredFields();
                for (int i = 0; i < fields.length; i++) {
                    if (!net.minecraft.stats.StatFileWriter.class.isAssignableFrom(fields[i].getType())) {
                        continue;
                    }
                    fields[i].setAccessible(true);
                    Object writer = fields[i].get(manager);
                    if (writer == null) continue;
                    Method read = findMethod(writer.getClass(), "readStat",
                            net.minecraft.stats.StatBase.class);
                    if (read == null) continue;
                    read.setAccessible(true);
                    return ((Integer) read.invoke(writer, stat)).intValue();
                }
                type = type.getSuperclass();
            }
        } catch (Throwable ignored) {
            // 取不到就按 0 报
        }
        return 0;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) {
        Class<?> cur = type;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static String summarize(Object value) {
        if (value == null) return "null";
        if (value instanceof ItemStack) return itemText((ItemStack) value);
        if (value instanceof Object[]) {
            Object[] array = (Object[]) value;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < array.length && i < 12; i++) {
                if (i > 0) sb.append(", ");
                sb.append(array[i] == null ? "-" : (array[i] instanceof ItemStack
                        ? itemText((ItemStack) array[i]) : String.valueOf(array[i])));
            }
            if (array.length > 12) sb.append(", …");
            return sb.append(']').toString();
        }
        return String.valueOf(value);
    }

    private static String text(Object value) {
        return abbreviate(summarize(value));
    }

    private static String itemText(ItemStack stack) {
        if (stack == null) return "空";
        return stack.getDisplayName() + 'x' + stack.stackSize
                + '(' + stack.getItem().getUnlocalizedName() + '@' + stack.getItemDamage() + ')';
    }

    private static String simpleName(Class<?> type) {
        if (type.isArray()) return simpleName(type.getComponentType()) + "[]";
        String name = type.getName();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }

    private static String abbreviate(String s) {
        if (s == null) return "null";
        return s.length() <= MAX_VALUE_CHARS ? s : s.substring(0, MAX_VALUE_CHARS) + "…";
    }

    private static String abbreviate1000(String s) {
        return s.length() <= 1000 ? s : s.substring(0, 1000) + "…";
    }

    private static double round(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        Throwable cause = t.getCause() == null ? t : t.getCause();
        if (cause.getMessage() != null) sb.append(": ").append(cause.getMessage());
        return sb.toString();
    }
}
