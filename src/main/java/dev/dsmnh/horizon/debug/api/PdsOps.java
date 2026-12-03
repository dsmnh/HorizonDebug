package dev.dsmnh.horizon.debug.api;

import net.minecraft.server.MinecraftServer;


import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PlayerDataSQL 观测 op：{@code pds.*}。
 *
 * <p>跨服同步的验证长期依赖「写库、换服、进游戏看」这套人工流程。这里把服务端
 * 能看到的部分全部暴露出来：数据库里有几行、每行的模块清单、每个模块的字节数、
 * 本服启用了哪些模块、某个在线玩家的模块数据即时序列化结果。</p>
 *
 * <p>全部通过反射调用，本模组不在编译期依赖 PlayerDataSQL。</p>
 *
 * <p>所有方法都必须在服务端主线程执行。</p>
 */
final class PdsOps {

    private PdsOps() {
    }

    static Object handle(MinecraftServer server, String action, Map<String, Object> args) {
        Object plugin = plugin();
        if (plugin == null) throw new ApiException("NO_MOD", "未安装 PlayerDataSQL");
        if ("models".equals(action)) return models(plugin);
        if ("dump".equals(action)) return dump(plugin, args);
        if ("live".equals(action)) return live(plugin, server, args);
        if ("save".equals(action)) return save(plugin, server, args);
        if ("load".equals(action)) return load(plugin, server, args);
        if ("rows".equals(action)) return rows(plugin);
        throw new ApiException("UNKNOWN_OP", "未知 pds op：" + action);
    }

    /**
     * 取 PlayerDataSQL 插件实例，插件未加载时返回 null。
     *
     * <p>插件类由 Bukkit 的插件类加载器加载，Forge 模组的类加载器看不到它，
     * 因此不能 {@code Class.forName}，只能经 {@code PluginManager} 按名字取实例。
     * 后续所有反射都以该实例的类加载器为准。</p>
     */
    private static Object plugin() {
        try {
            Class<?> bukkit = Class.forName("org.bukkit.Bukkit");
            Object manager = bukkit.getMethod("getPluginManager").invoke(null);
            Class<?> managerClazz = Class.forName("org.bukkit.plugin.PluginManager");
            Object value = managerClazz.getMethod("getPlugin", String.class)
                    .invoke(manager, "PlayerDataSQL");
            if (value != null) return value;
            // 名字被改过时退回按类名扫描一遍
            Object[] all = (Object[]) managerClazz.getMethod("getPlugins").invoke(manager);
            for (int i = 0; i < all.length; i++) {
                if (all[i].getClass().getName().startsWith("cc.bukkitPlugin.pds.")) return all[i];
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 以插件实例的类加载器查找类，找不到时退回本模组的类加载器 */
    private static Class<?> pluginClass(Object plugin, String name) throws ClassNotFoundException {
        ClassLoader loader = plugin.getClass().getClassLoader();
        if (loader != null) {
            try {
                return Class.forName(name, true, loader);
            } catch (ClassNotFoundException ignored) {
                // 退回默认加载器
            }
        }
        return Class.forName(name);
    }

    /** 本服启用中的数据模块清单 */
    private static Object models(Object plugin) {
        try {
            Class<?> api = pluginClass(plugin, "cc.bukkitPlugin.pds.api.PDSAPI");
            Method getEnable = api.getMethod("getEnableModel");
            Object[] models = (Object[]) getEnable.invoke(null);
            List<Object> items = new ArrayList<Object>();
            for (int i = 0; i < models.length; i++) {
                items.add(Json.obj(
                        "id", call(models[i], "getModelId"),
                        "desc", call(models[i], "getDesc"),
                        "class", models[i].getClass().getName()));
            }
            return Json.obj("enabled", Integer.valueOf(items.size()), "items", items);
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "读取模块清单失败：" + t);
        }
    }

    /**
     * 读取一个玩家在数据库里的数据，展开成模块清单。
     *
     * <p>参数 {@code player} 必填（在线玩家名或 UUID），{@code detail=true} 时额外返回
     * 每个模块前 200 字节的十六进制，用于确认数据确实存在而不是空壳。</p>
     */
    private static Object dump(Object plugin, Map<String, Object> args) {
        String player = Json.str(args, "player", Json.str(args, "name", null));
        if (player == null || player.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 player");
        boolean detail = Json.bool(args, "detail", false);
        try {
            Object user = loadUser(plugin, player);
            if (user == null) throw new ApiException("NOT_FOUND", "数据库中没有 " + player);
            Map<String, byte[]> map = dataMap(user);
            List<Object> items = new ArrayList<Object>();
            int total = 0;
            for (Map.Entry<String, byte[]> e : map.entrySet()) {
                byte[] value = e.getValue() == null ? new byte[0] : e.getValue();
                total += value.length;
                Map<String, Object> row = Json.obj("module", e.getKey(),
                        "bytes", Integer.valueOf(value.length));
                if (detail && value.length > 0) row.put("hex", hex(value, 200));
                items.add(row);
            }
            Object owner = call(user, "getOwner");
            return Json.obj(
                    "player", player,
                    "uuid", owner == null ? null : String.valueOf(owner),
                    "locked", locked(user),
                    "modules", Integer.valueOf(items.size()),
                    "totalBytes", Integer.valueOf(total),
                    "items", items);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "读取玩家数据失败：" + t);
        }
    }

    /**
     * 在线玩家的模块数据即时序列化结果。
     *
     * <p>与 {@link #dump} 的区别是不读数据库，而是让每个模块现场执行
     * {@code getData(player, loaded)}，因此能确认「当前这一刻玩家身上的数据会存成什么」。</p>
     */
    private static Object live(Object plugin, MinecraftServer server, Map<String, Object> args) {
        String player = Json.str(args, "player", Json.str(args, "name", null));
        if (player == null || player.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 player");
        net.minecraft.entity.player.EntityPlayerMP target = findOnline(server, player);
        if (target == null) throw new ApiException("PLAYER_NOT_ONLINE", player);
        try {
            Class<?> api = pluginClass(plugin, "cc.bukkitPlugin.pds.api.PDSAPI");
            Object[] models = (Object[]) api.getMethod("getEnableModel").invoke(null);
            Class<?> cplayerClazz = pluginClass(plugin, "cc.bukkitPlugin.pds.util.CPlayer");
            Object cplayer = createCPlayer(cplayerClazz, engine(target));
            List<Object> items = new ArrayList<Object>();
            int total = 0;
            for (int i = 0; i < models.length; i++) {
                Object model = models[i];
                byte[] data;
                try {
                    Method getData = model.getClass().getMethod("getData",
                            pluginClass(plugin, "cc.bukkitPlugin.pds.util.CPlayer"), Map.class);
                    Object value = getData.invoke(model, cplayer, new LinkedHashMap<String, byte[]>());
                    data = (byte[]) value;
                } catch (Throwable t) {
                    items.add(Json.obj("module", call(model, "getModelId"),
                            "error", String.valueOf(t.getCause() == null ? t : t.getCause())));
                    continue;
                }
                int size = data == null ? 0 : data.length;
                total += size;
                items.add(Json.obj("module", call(model, "getModelId"), "bytes", Integer.valueOf(size)));
            }
            return Json.obj("player", player, "modules", Integer.valueOf(items.size()),
                    "totalBytes", Integer.valueOf(total), "items", items);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "序列化在线玩家数据失败：" + t);
        }
    }

    /** 让 PlayerDataSQL 立即为该玩家存一次库 */
    private static Object save(Object plugin, MinecraftServer server, Map<String, Object> args) {
        String player = Json.str(args, "player", Json.str(args, "name", null));
        if (player == null || player.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 player");
        net.minecraft.entity.player.EntityPlayerMP target = findOnline(server, player);
        if (target == null) throw new ApiException("PLAYER_NOT_ONLINE", player);
        try {
            Object manager = plugin.getClass().getMethod("getUserManager").invoke(plugin);
            Class<?> cplayerClazz = pluginClass(plugin, "cc.bukkitPlugin.pds.util.CPlayer");
            Object cplayer = createCPlayer(cplayerClazz, engine(target));
            Method saveUser = manager.getClass().getMethod("saveUser", cplayerClazz, boolean.class);
            Object result = saveUser.invoke(manager, cplayer, Boolean.TRUE);
            return Json.obj("player", player, "saved", result);
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "存库失败：" + t);
        }
    }

    /** 让 PlayerDataSQL 从数据库重新载入该玩家 */
    private static Object load(Object plugin, MinecraftServer server, Map<String, Object> args) {
        String player = Json.str(args, "player", Json.str(args, "name", null));
        if (player == null || player.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 player");
        net.minecraft.entity.player.EntityPlayerMP target = findOnline(server, player);
        if (target == null) throw new ApiException("PLAYER_NOT_ONLINE", player);
        try {
            Object manager = plugin.getClass().getMethod("getUserManager").invoke(plugin);
            Class<?> cplayerClazz = pluginClass(plugin, "cc.bukkitPlugin.pds.util.CPlayer");
            Object cplayer = createCPlayer(cplayerClazz, engine(target));
            Method loadUser = manager.getClass().getMethod("loadUser", cplayerClazz);
            Object user = loadUser.invoke(manager, cplayer);
            if (user == null) throw new ApiException("NOT_FOUND", "数据库中没有 " + player);
            Method restore = manager.getClass().getMethod("restoreUser", cplayerClazz, user.getClass());
            restore.invoke(manager, cplayer, user);
            return Json.obj("player", player, "loaded", Boolean.TRUE);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            throw new ApiException("INTERNAL", "回读失败：" + t);
        }
    }

    /**
     * 数据库中全部行：名字、是否锁定、数据字节数与模块清单。
     *
     * <p>{@code IStorage.getall()} 会把在线玩家的实时数据也序列化进来（内部走
     * {@code getUserData}），用它读表会顺带触发所有模块的存盘逻辑，不适合只读场景。
     * 这里改为直接查库拿原始行，再自行解压。</p>
     */
    private static Object rows(Object plugin) {
        try {
            Object storage = plugin.getClass().getMethod("getStorage").invoke(plugin);
            Class<?> mysqlClazz = pluginClass(plugin, "cc.bukkitPlugin.pds.storage.MySQL");
            if (!mysqlClazz.isInstance(storage)) {
                return rowsFromGetall(storage);
            }
            // MySQL 实现持有连接，按字段取出来直接执行查询
            Field connField = findFieldOfType(storage.getClass(), "java.sql.Connection");
            if (connField == null) return rowsFromGetall(storage);
            connField.setAccessible(true);
            java.sql.Connection conn = (java.sql.Connection) connField.get(storage);
            if (conn == null) throw new ApiException("NOT_READY", "数据库连接尚未建立");
            // mTableName 是 protected 字段（无 getter），按字段读，取不到时用默认表名
            String table = "PlayerDataSQL";
            Field tableField = findFieldOfType(storage.getClass(), "java.lang.String");
            if (tableField != null && "mTableName".equals(tableField.getName())) {
                tableField.setAccessible(true);
                Object value = tableField.get(storage);
                if (value != null && !String.valueOf(value).isEmpty()) table = String.valueOf(value);
            }
            java.sql.Statement st = conn.createStatement();
            List<Object> items = new ArrayList<Object>();
            try {
                java.sql.ResultSet rs = st.executeQuery(
                        "SELECT name, locked, data FROM " + table);
                while (rs.next()) {
                    String name = rs.getString(1);
                    boolean locked = rs.getBoolean(2);
                    byte[] raw = rs.getBytes(3);
                    Map<String, byte[]> map = decodeUser(plugin, raw);
                    int total = 0;
                    for (byte[] v : map.values()) total += v == null ? 0 : v.length;
                    Map<String, Object> one = Json.obj(
                            "player", name,
                            "locked", Boolean.valueOf(locked),
                            "modules", Integer.valueOf(map.size()),
                            "totalBytes", Integer.valueOf(total),
                            "rawBytes", Integer.valueOf(raw == null ? 0 : raw.length));
                    List<Object> mods = new ArrayList<Object>();
                    for (Map.Entry<String, byte[]> e : map.entrySet()) {
                        mods.add(Json.obj("module", e.getKey(),
                                "bytes", Integer.valueOf(e.getValue() == null ? 0 : e.getValue().length)));
                    }
                    one.put("items", mods);
                    items.add(one);
                }
                rs.close();
            } finally {
                st.close();
            }
            return Json.obj("count", Integer.valueOf(items.size()), "items", items);
        } catch (ApiException e) {
            throw e;
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null
                    ? t.getCause() : t;
            throw new ApiException("INTERNAL", "读取数据库行失败：" + cause);
        }
    }

    /** 非 MySQL 实现（或取不到连接）时退回官方入口 */
    @SuppressWarnings("unchecked")
    private static Object rowsFromGetall(Object storage) throws Exception {
        java.util.ArrayList<Object> all = (java.util.ArrayList<Object>)
                storage.getClass().getMethod("getall").invoke(storage);
        List<Object> items = new ArrayList<Object>();
        for (int i = 0; i < all.size(); i++) {
            Object user = all.get(i);
            Map<String, byte[]> map = dataMap(user);
            int total = 0;
            for (byte[] v : map.values()) total += v == null ? 0 : v.length;
            items.add(Json.obj(
                    "player", String.valueOf(call(user, "getOwner")),
                    "locked", locked(user),
                    "modules", Integer.valueOf(map.size()),
                    "totalBytes", Integer.valueOf(total)));
        }
        return Json.obj("count", Integer.valueOf(items.size()), "items", items);
    }

    /** 用 User 的 setData 解压单行原始数据，返回模块表 */
    @SuppressWarnings("unchecked")
    private static Map<String, byte[]> decodeUser(Object plugin, byte[] raw) {
        Map<String, byte[]> result = new LinkedHashMap<String, byte[]>();
        if (raw == null || raw.length == 0) return result;
        try {
            Class<?> userClazz = pluginClass(plugin, "cc.bukkitPlugin.pds.user.User");
            Object probe = userClazz.getConstructor(String.class).newInstance("__pds_probe__");
            userClazz.getMethod("setData", byte[].class).invoke(probe, (Object) raw);
            Object map = userClazz.getMethod("getDataMap", boolean.class).invoke(probe, Boolean.FALSE);
            if (map instanceof Map) result.putAll((Map<String, byte[]>) map);
        } catch (Throwable ignored) {
            // 解不开就按空处理，rawBytes 已经能说明该行非空
        }
        return result;
    }

    private static Field findFieldOfType(Class<?> type, String className) {
        Class<?> cur = type;
        while (cur != null && cur != Object.class) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                if (fields[i].getType().getName().equals(className)) return fields[i];
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    // ------------------------------------------------------------ 反射工具

    /**
     * 取用户对象的模块数据表。
     *
     * <p>{@code User.setData} 在 {@code Storage.get} 里已经调用过，模块表就是解压结果，
     * 因此这里直接读字段，不再重新解压一遍。</p>
     */
    @SuppressWarnings("unchecked")
    private static Map<String, byte[]> dataMap(Object user) {
        Map<String, byte[]> result = new LinkedHashMap<String, byte[]>();
        if (user == null) return result;
        try {
            Method getMap = user.getClass().getMethod("getDataMap", boolean.class);
            Object map = getMap.invoke(user, Boolean.FALSE);
            if (map instanceof Map) result.putAll((Map<String, byte[]>) map);
        } catch (Throwable ignored) {
            // 取不到就返回空，调用方按 0 个模块处理
        }
        return result;
    }

    /** {@code User.mLocked} 是公开字段而非方法 */
    private static Object locked(Object user) {
        if (user == null) return null;
        try {
            Field f = user.getClass().getField("mLocked");
            return f.get(user);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object loadUser(Object plugin, String player) throws Exception {
        Object storage = plugin.getClass().getMethod("getStorage").invoke(plugin);
        Class<?> cplayerClazz = pluginClass(plugin, "cc.bukkitPlugin.pds.util.CPlayer");
        Object cplayer = createCPlayer(cplayerClazz, player);
        Method get = storage.getClass().getMethod("get", cplayerClazz);
        return get.invoke(storage, cplayer);
    }

    /** CPlayer 的构造器在不同版本下接受名字或 UUID，按可用性依次尝试 */
    private static Object createCPlayer(Class<?> clazz, String name) throws Exception {
        try {
            return clazz.getConstructor(String.class).newInstance(name);
        } catch (NoSuchMethodException ignored) {
            // 试 UUID 版本
        }
        java.util.UUID uuid;
        try {
            uuid = java.util.UUID.fromString(name);
        } catch (IllegalArgumentException e) {
            uuid = java.util.UUID.nameUUIDFromBytes(
                    ("OfflinePlayer:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return clazz.getConstructor(java.util.UUID.class, String.class).newInstance(uuid, name);
    }

    /** 取假玩家/真玩家的名字，供 CPlayer 构造使用 */
    private static String engine(net.minecraft.entity.player.EntityPlayerMP player) {
        return player.getCommandSenderName();
    }

    /**
     * 按名字找在线玩家。
     *
     * <p>先精确匹配；找不到时再按「后缀匹配」找一次 —— 假玩家的真实名字带前缀
     * （默认 {@code Bot_}），调试时习惯只写短名，精确匹配会误报离线。</p>
     */
    private static net.minecraft.entity.player.EntityPlayerMP findOnline(MinecraftServer server, String name) {
        List<?> list = server.getConfigurationManager().playerEntityList;
        net.minecraft.entity.player.EntityPlayerMP suffix = null;
        for (int i = 0; i < list.size(); i++) {
            Object one = list.get(i);
            if (!(one instanceof net.minecraft.entity.player.EntityPlayerMP)) continue;
            net.minecraft.entity.player.EntityPlayerMP p = (net.minecraft.entity.player.EntityPlayerMP) one;
            String actual = p.getCommandSenderName();
            if (actual.equalsIgnoreCase(name)) return p;
            if (suffix == null && actual.toLowerCase(Locale.ROOT).endsWith(name.toLowerCase(Locale.ROOT))) {
                suffix = p;
            }
        }
        return suffix;
    }

    private static Object call(Object target, String method) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(method);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String hex(byte[] data, int limit) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(data.length, limit);
        for (int i = 0; i < n; i++) {
            sb.append(String.format(Locale.ROOT, "%02x", Byte.valueOf(data[i])));
        }
        if (data.length > limit) sb.append("…(").append(data.length).append(" 字节)");
        return sb.toString();
    }
}