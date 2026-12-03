package dev.dsmnh.horizon.debug.api;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.relauncher.FMLRelaunchLog;
import net.minecraft.block.Block;
import net.minecraft.item.Item;
import net.minecraft.server.MinecraftServer;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系统级 op：模组清单、模组配置、插件清单、控制台命令、GC 与字典查询。
 *
 * <p>这些 op 的共同点是「不针对某个假玩家，也不改世界」，用于回答
 * 「这个环境到底加载了什么、某个配置项当前是什么值、控制台命令返回什么」。</p>
 *
 * <p>所有方法都必须在服务端主线程执行。</p>
 */
final class SystemOps {

    /** 配置项清单的返回条数上限 */
    private static final int MAX_CONFIG_LINES = 400;

    private SystemOps() {
    }

    static Object handle(MinecraftServer server, String action, Map<String, Object> args) {
        if ("list".equals(action) || "mods".equals(action)) return modList(args);
        if ("config".equals(action)) return modConfig(args);
        if ("plugins".equals(action) || "bukkit".equals(action)) return plugins(server);
        if ("cmd".equals(action) || "command".equals(action)) return command(server, args);
        if ("gc".equals(action)) return gc();
        if ("item".equals(action)) return itemLookup(args);
        if ("block".equals(action)) return blockLookup(args);
        if ("entity".equals(action)) return entityLookup(args);
        if ("configs".equals(action)) return configFiles();
        throw new ApiException("UNKNOWN_OP", "未知 system op：" + action);
    }

    // ------------------------------------------------------------ 模组

    /** 已加载模组清单，可按 id 或名字过滤 */
    private static Object modList(Map<String, Object> args) {
        String kw = Json.str(args, "q", "");
        String lower = kw == null ? "" : kw.toLowerCase(java.util.Locale.ROOT);
        List<Object> items = new ArrayList<Object>();
        for (ModContainer mod : Loader.instance().getActiveModList()) {
            String id = mod.getModId();
            String name = mod.getName();
            if (!lower.isEmpty()
                    && !id.toLowerCase(java.util.Locale.ROOT).contains(lower)
                    && !name.toLowerCase(java.util.Locale.ROOT).contains(lower)) continue;
            items.add(Json.obj(
                    "id", id,
                    "name", name,
                    "version", mod.getVersion(),
                    "class", mod.getMod() == null ? null : mod.getMod().getClass().getName()));
        }
        return Json.obj("count", Integer.valueOf(items.size()), "items", items);
    }

    /** 列出模组的配置文件（config 目录下的 cfg），可选按名字过滤 */
    private static Object configFiles() {
        List<Object> items = new ArrayList<Object>();
        File dir = new File("config");
        collectConfigs(dir, items, 0);
        return Json.obj("dir", dir.getAbsolutePath(), "count", Integer.valueOf(items.size()), "items", items);
    }

    private static void collectConfigs(File dir, List<Object> out, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 4) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (int i = 0; i < files.length && out.size() < MAX_CONFIG_LINES; i++) {
            File f = files[i];
            if (f.isDirectory()) {
                collectConfigs(f, out, depth + 1);
            } else if (f.getName().endsWith(".cfg") || f.getName().endsWith(".json")
                    || f.getName().endsWith(".yml") || f.getName().endsWith(".yaml")
                    || f.getName().endsWith(".properties")) {
                out.add(Json.obj("path", f.getPath(), "size", Long.valueOf(f.length())));
            }
        }
    }

    /**
     * 读取模组配置项。
     *
     * <p>1.7.10 的 Forge 配置由 {@code Configuration} 持有，模组的配置对象通常挂在
     * 模组主类实例的字段上；这里先反射找 {@code Configuration} 字段，再按 key 取值。
     * 找不到配置对象时退回直接解析 cfg 文件文本。</p>
     */
    private static Object modConfig(Map<String, Object> args) {
        String modId = Json.str(args, "mod", null);
        String key = Json.str(args, "key", null);
        String file = Json.str(args, "file", null);
        if (file != null && !file.isEmpty()) {
            return readConfigFile(file, key);
        }
        if (modId == null || modId.isEmpty()) {
            throw new ApiException("BAD_ARGS", "缺少 mod 或 file");
        }
        ModContainer found = null;
        for (ModContainer mod : Loader.instance().getActiveModList()) {
            if (modId.equalsIgnoreCase(mod.getModId())) {
                found = mod;
                break;
            }
        }
        if (found == null) throw new ApiException("NOT_FOUND", "未加载模组 " + modId);
        Object modInstance = found.getMod();
        if (modInstance == null) throw new ApiException("NOT_FOUND", "模组 " + modId + " 没有实例");

        List<Field> configFields = new ArrayList<Field>();
        Class<?> type = modInstance.getClass();
        while (type != null && type != Object.class) {
            Field[] all = type.getDeclaredFields();
            for (int i = 0; i < all.length; i++) {
                if (confClass != null && confClass.isAssignableFrom(all[i].getType())) {
                    configFields.add(all[i]);
                }
            }
            type = type.getSuperclass();
        }
        if (configFields.isEmpty()) {
            throw new ApiException("NOT_FOUND", "模组 " + modId + " 的实例上没有 Configuration 字段");
        }
        List<Object> items = new ArrayList<Object>();
        for (int i = 0; i < configFields.size(); i++) {
            Field f = configFields.get(i);
            try {
                f.setAccessible(true);
                Object conf = f.get(modInstance);
                if (conf == null) continue;
                items.addAll(readConfiguration(conf, key));
            } catch (Throwable ignored) {
                // 该字段不可读，继续下一个
            }
        }
        return Json.obj("mod", modId, "count", Integer.valueOf(items.size()), "items", items);
    }

    private static Class<?> confClass;

    static {
        try {
            confClass = Class.forName("net.minecraftforge.common.config.Configuration");
        } catch (Throwable ignored) {
            confClass = null;
        }
    }

    /** 把 Configuration 的 categories / 键值展开成清单 */
    private static List<Object> readConfiguration(Object conf, String keyFilter) {
        List<Object> items = new ArrayList<Object>();
        try {
            Method getCategories = conf.getClass().getMethod("getCategoryNames");
            Collection<?> categories = (Collection<?>) getCategories.invoke(conf);
            for (Object category : categories) {
                Method getKeys = conf.getClass().getMethod("getCategory", String.class);
                Object cat = getKeys.invoke(conf, String.valueOf(category));
                if (cat == null) continue;
                Method keyList = cat.getClass().getMethod("getKeys");
                @SuppressWarnings("unchecked")
                Collection<String> keys = (Collection<String>) keyList.invoke(cat);
                for (String key : keys) {
                    if (keyFilter != null && !keyFilter.isEmpty() && !key.contains(keyFilter)) continue;
                    Method getProperty = conf.getClass().getMethod("get", String.class, String.class);
                    Object prop = getProperty.invoke(conf, String.valueOf(category), key);
                    if (prop == null) continue;
                    Method getString = prop.getClass().getMethod("getString");
                    items.add(Json.obj("category", String.valueOf(category), "key", key,
                            "value", String.valueOf(getString.invoke(prop))));
                }
            }
        } catch (Throwable ignored) {
            // 配置类版本差异，交给文件回退
        }
        return items;
    }

    /** 直接按文本读 cfg 文件，形如 {@code key=value}，忽略注释行 */
    private static Object readConfigFile(String path, String keyFilter) {
        File file = new File(path);
        if (!file.isAbsolute()) file = new File("config", path);
        if (!file.isFile()) throw new ApiException("NOT_FOUND", "配置文件 " + path);
        List<Object> items = new ArrayList<Object>();
        String section = "";
        try {
            List<String> lines = java.nio.file.Files.readAllLines(file.toPath(),
                    java.nio.charset.StandardCharsets.UTF_8);
            for (String raw : lines) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("[") && line.contains("]")) {
                    section = line.substring(1, line.indexOf(']'));
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                if (keyFilter != null && !keyFilter.isEmpty() && !key.contains(keyFilter)) continue;
                items.add(Json.obj("section", section, "key", key,
                        "value", line.substring(eq + 1).trim()));
            }
        } catch (Exception e) {
            throw new ApiException("INTERNAL", "读取 " + file + " 失败：" + e);
        }
        return Json.obj("file", file.getPath(), "count", Integer.valueOf(items.size()), "items", items);
    }

    // ------------------------------------------------------------ 服务器

    /** Bukkit 插件清单（经反射，服务器不带 Bukkit 时返回 EMPTY） */
    private static Object plugins(MinecraftServer server) {
        List<Object> items = new ArrayList<Object>();
        try {
            // 实现类不是 public，必须按接口反射，否则 invoke 会抛 IllegalAccessException
            Class<?> bukkit = Class.forName("org.bukkit.Bukkit");
            Object manager = bukkit.getMethod("getPluginManager").invoke(null);
            Class<?> managerClazz = Class.forName("org.bukkit.plugin.PluginManager");
            Object[] plugins = (Object[]) managerClazz.getMethod("getPlugins").invoke(manager);
            Class<?> pluginClazz = Class.forName("org.bukkit.plugin.Plugin");
            Method getName = pluginClazz.getMethod("getName");
            Method getVersion = pluginClazz.getMethod("getVersion");
            Method isEnabled = pluginClazz.getMethod("isEnabled");
            for (int i = 0; i < plugins.length; i++) {
                Object plugin = plugins[i];
                items.add(Json.obj(
                        "name", String.valueOf(getName.invoke(plugin)),
                        "version", String.valueOf(getVersion.invoke(plugin)),
                        "enabled", isEnabled.invoke(plugin)));
            }
        } catch (Throwable t) {
            return Json.obj("plugins", null, "count", Integer.valueOf(0),
                    "note", "当前服务端不带 Bukkit：" + t.getClass().getSimpleName());
        }
        return Json.obj("count", Integer.valueOf(items.size()), "items", items);
    }

    /** 以控制台身份执行一条命令，返回结果码与输出行 */
    private static Object command(MinecraftServer server, Map<String, Object> args) {
        String line = Json.str(args, "command", Json.str(args, "text", null));
        if (line == null || line.trim().isEmpty()) throw new ApiException("BAD_ARGS", "缺少 command");
        if (line.startsWith("/")) line = line.substring(1);
        final StringBuilder captured = new StringBuilder();
        net.minecraft.command.ICommandSender sender = server;
        net.minecraft.command.ICommandSender capture = new net.minecraft.command.ICommandSender() {
            @Override
            public void addChatMessage(net.minecraft.util.IChatComponent component) {
                captured.append(component.getUnformattedText()).append('\n');
            }

            @Override
            public boolean canCommandSenderUseCommand(int level, String command) {
                return true;
            }

            @Override
            public net.minecraft.util.ChunkCoordinates getPlayerCoordinates() {
                return new net.minecraft.util.ChunkCoordinates(0, 0, 0);
            }

            @Override
            public String getCommandSenderName() {
                return "HorizonDebug";
            }

            @Override
            public net.minecraft.util.IChatComponent func_145748_c_() {
                return new net.minecraft.util.ChatComponentText("HorizonDebug");
            }

            @Override
            public net.minecraft.world.World getEntityWorld() {
                return MinecraftServer.getServer().worldServerForDimension(0);
            }
        };
        int code = server.getCommandManager().executeCommand(capture, line);
        List<Object> lines = new ArrayList<Object>();
        String[] parts = captured.toString().split("\n");
        for (int i = 0; i < parts.length; i++) {
            String one = parts[i].trim();
            if (!one.isEmpty()) lines.add(one);
        }
        return Json.obj("command", "/" + line, "result", Integer.valueOf(code), "lines", lines);
    }

    /** 一次显式 GC 与内存快照 */
    private static Object gc() {
        Runtime runtime = Runtime.getRuntime();
        long beforeUsed = runtime.totalMemory() - runtime.freeMemory();
        long t0 = System.currentTimeMillis();
        System.gc();
        long ms = System.currentTimeMillis() - t0;
        long used = runtime.totalMemory() - runtime.freeMemory();
        return Json.obj(
                "beforeUsedMb", Long.valueOf(beforeUsed / 1048576L),
                "usedMb", Long.valueOf(used / 1048576L),
                "totalMb", Long.valueOf(runtime.totalMemory() / 1048576L),
                "maxMb", Long.valueOf(runtime.maxMemory() / 1048576L),
                "freedMb", Long.valueOf((beforeUsed - used) / 1048576L),
                "ms", Long.valueOf(ms));
    }

    // ------------------------------------------------------------ 字典

    /** 按关键字查物品注册名（{@code item.find} 的别名，放在 system 下便于分组） */
    private static Object itemLookup(Map<String, Object> args) {
        String kw = Json.str(args, "q", "");
        String lower = kw == null ? "" : kw.toLowerCase(java.util.Locale.ROOT);
        List<Object> items = new ArrayList<Object>();
        for (Object key : Item.itemRegistry.getKeys()) {
            String k = String.valueOf(key);
            if (!lower.isEmpty() && !k.toLowerCase(java.util.Locale.ROOT).contains(lower)) continue;
            Object item = Item.itemRegistry.getObject(k);
            if (item instanceof Item) {
                items.add(Json.obj("key", k, "id", Integer.valueOf(Item.getIdFromItem((Item) item)),
                        "name", ((Item) item).getUnlocalizedName()));
            }
            if (items.size() >= 60) break;
        }
        return Json.obj("query", lower, "count", Integer.valueOf(items.size()), "items", items);
    }

    /** 按关键字查方块注册名 */
    private static Object blockLookup(Map<String, Object> args) {
        String kw = Json.str(args, "q", "");
        String lower = kw == null ? "" : kw.toLowerCase(java.util.Locale.ROOT);
        List<Object> items = new ArrayList<Object>();
        for (Object key : Block.blockRegistry.getKeys()) {
            String k = String.valueOf(key);
            if (!lower.isEmpty() && !k.toLowerCase(java.util.Locale.ROOT).contains(lower)) continue;
            Object block = Block.blockRegistry.getObject(k);
            if (block instanceof Block) {
                items.add(Json.obj("key", k, "id", Integer.valueOf(Block.getIdFromBlock((Block) block)),
                        "name", ((Block) block).getUnlocalizedName()));
            }
            if (items.size() >= 60) break;
        }
        return Json.obj("query", lower, "count", Integer.valueOf(items.size()), "items", items);
    }

    /** 按关键字查实体注册名 */
    private static Object entityLookup(Map<String, Object> args) {
        String kw = Json.str(args, "q", "");
        String lower = kw == null ? "" : kw.toLowerCase(java.util.Locale.ROOT);
        List<Object> items = new ArrayList<Object>();
        List<String> keys = new ArrayList<String>();
        for (Object key : net.minecraft.entity.EntityList.stringToClassMapping.keySet()) {
            keys.add(String.valueOf(key));
        }
        Collections.sort(keys);
        for (String key : keys) {
            if (!lower.isEmpty() && !key.toLowerCase(java.util.Locale.ROOT).contains(lower)) continue;
            Object clazz = net.minecraft.entity.EntityList.stringToClassMapping.get(key);
            items.add(Json.obj("key", key, "class", clazz == null ? null : ((Class<?>) clazz).getName()));
            if (items.size() >= 60) break;
        }
        return Json.obj("query", lower, "count", Integer.valueOf(items.size()), "items", items);
    }
}
