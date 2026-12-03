package dev.dsmnh.horizon.debug.api;

import dev.dsmnh.horizon.debug.HorizonDebug;
import dev.dsmnh.horizon.debug.bot.FakePlayerActions;
import dev.dsmnh.horizon.debug.bot.FakePlayerFactory;
import dev.dsmnh.horizon.debug.metrics.TickStats;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 服务端 JSONL 调试 API：{@code dumps/horizondebug/api.jsonl} 进、{@code api-out.jsonl} 出。
 *
 * <p>请求一行一个 JSON 对象：{@code {"id":"1","op":"bot.spawn","args":{"name":"01"}}}；
 * 响应也是单行 JSON，{@code id} 原样回显，便于脚本按 id 配对。空行与 {@code #} 开头的行忽略。
 *
 * <p>执行必须在服务端主线程（1.7.10 没有线程队列 API），因此这里的监听线程只负责读文件入队，
 * 真正的执行由 {@code FakePlayerTick} 在 tick 末尾调用 {@link #drain(MinecraftServer)} 完成。
 */
public final class ApiServer {

    private static final String IN_FILE = "api.jsonl";
    private static final String OUT_FILE = "api-out.jsonl";
    private static final long POLL_MS = 500L;

    private static final ConcurrentLinkedQueue<String> QUEUE = new ConcurrentLinkedQueue<String>();

    private static volatile boolean running;
    private static Thread watcher;
    private static File dir;

    private ApiServer() {
    }

    /** 启动监听；{@code [debug] jsonApi=false} 时不启动 */
    public static synchronized void start(File serverDir) {
        if (running || serverDir == null) return;
        if (!HorizonDebug.jsonApi) return;
        dir = serverDir;
        running = true;
        watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                watchLoop();
            }
        }, "HorizonDebug-api");
        watcher.setDaemon(true);
        watcher.start();
        HorizonDebug.info("[HorizonDebug] JSONL 调试 API 已启动：" + new File(dir, IN_FILE).getPath());
    }

    public static synchronized void stop() {
        running = false;
        watcher = null;
        QUEUE.clear();
    }

    /** 在服务端主线程执行排队的请求 */
    public static void drain(MinecraftServer server) {
        if (!running || QUEUE.isEmpty()) return;
        String line;
        while ((line = QUEUE.poll()) != null) {
            handleLine(server, line);
        }
    }

    private static void watchLoop() {
        File in = new File(dir, IN_FILE);
        File out = new File(dir, OUT_FILE);
        while (running) {
            try {
                harvest(in);
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                HorizonDebug.debug("[HorizonDebug] API 监听异常: " + t);
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
    }

    /** 读走完整行，未写完的尾部留回文件 */
    private static void harvest(File in) throws Exception {
        if (!in.isFile() || in.length() == 0) return;
        String content = read(in);
        int cut = content.lastIndexOf('\n');
        if (cut < 0) return;
        String complete = content.substring(0, cut + 1);
        String rest = content.substring(cut + 1);
        write(in, rest);
        for (String raw : complete.split("\n")) {
            String line = raw.replace("\uFEFF", "").trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            QUEUE.add(line);
        }
    }

    // ------------------------------------------------------------ 执行

    private static void handleLine(MinecraftServer server, String line) {
        long t0 = System.currentTimeMillis();
        Object parsed = Json.tryParse(line);
        Map<String, Object> req = Json.asMap(parsed);
        if (req == null) {
            reply(Json.obj("id", "", "ok", Boolean.FALSE, "ms", Long.valueOf(0),
                    "error", Json.obj("code", "BAD_JSON", "message", "请求不是合法的 JSON 对象",
                            "raw", abbreviate(line))));
            return;
        }
        String id = Json.str(req, "id", "");
        String op = Json.str(req, "op", "");
        String side = Json.str(req, "side", "server");
        Map<String, Object> args = Json.asMap(req.get("args"));
        if (args == null) args = Json.obj();

        try {
            if ("client".equalsIgnoreCase(side)) {
                throw new ApiException("UNKNOWN_OP", "side=client 由客户端通道处理，服务端 API 不接");
            }
            Object result = dispatch(server, op, args);
            reply(Json.obj("id", id, "ok", Boolean.TRUE,
                    "ms", Long.valueOf(System.currentTimeMillis() - t0), "result", result));
        } catch (ApiException e) {
            reply(Json.obj("id", id, "ok", Boolean.FALSE,
                    "ms", Long.valueOf(System.currentTimeMillis() - t0),
                    "error", Json.obj("code", e.code(), "message", e.getMessage())));
        } catch (Throwable t) {
            reply(Json.obj("id", id, "ok", Boolean.FALSE,
                    "ms", Long.valueOf(System.currentTimeMillis() - t0),
                    "error", Json.obj("code", "INTERNAL", "message", describe(t))));
        }
    }

    private static Object dispatch(MinecraftServer server, String op, Map<String, Object> args) {
        if (op == null || op.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 op 字段");
        if ("ping".equals(op)) {
            return Json.obj("pong", Boolean.TRUE, "side", "server");
        }
        if ("server.status".equals(op)) {
            return Json.obj("bots", Integer.valueOf(FakePlayerFactory.count()),
                    "max", Integer.valueOf(HorizonDebug.botMax),
                    "botEnabled", Boolean.valueOf(HorizonDebug.botEnabled));
        }
        if ("server.tps".equals(op) || "tps".equals(op)) {
            return tpsResult();
        }
        if ("server.dims".equals(op) || "dims".equals(op)) {
            return dimsResult();
        }
        if ("server.players".equals(op) || "players".equals(op) || "list".equals(op)) {
            return playersResult(server);
        }
        if (op.startsWith("bot.")) {
            return botOp(server, op.substring(4), args);
        }
        if (op.startsWith("world.")) {
            return WorldOps.handle(server, op.substring(6), args);
        }
        if ("item.find".equals(op)) {
            return itemFind(args);
        }
        if (op.startsWith("mod.") || op.startsWith("system.")) {
            String action = op.startsWith("mod.") ? op.substring(4) : op.substring(7);
            return SystemOps.handle(server, action, args);
        }
        // server.* 既承载原有观测 op，也承载 SystemOps 的插件 / 控制台 / 字典查询，
        // 因此先按已知 op 名精确匹配，未命中的再交给 SystemOps。
        if (op.startsWith("server.")) {
            String action = op.substring(7);
            if ("plugins".equals(action) || "bukkit".equals(action) || "cmd".equals(action)
                    || "command".equals(action) || "gc".equals(action) || "mods".equals(action)) {
                return SystemOps.handle(server, action, args);
            }
        }
        if (op.startsWith("pds.")) {
            return PdsOps.handle(server, op.substring(4), args);
        }
        throw new ApiException("UNKNOWN_OP", "未知 op：" + op);
    }

    /** 临时探针：按关键字查物品注册名与数字 ID */
    private static Object itemFind(Map<String, Object> args) {
        String kw = String.valueOf(args.get("q") == null ? "" : args.get("q")).toLowerCase(java.util.Locale.ROOT);
        List<Object> hits = new ArrayList<Object>();
        for (Object key : net.minecraft.item.Item.itemRegistry.getKeys()) {
            String k = String.valueOf(key);
            if (kw.isEmpty() || k.toLowerCase(java.util.Locale.ROOT).contains(kw)) {
                Object item = net.minecraft.item.Item.itemRegistry.getObject(k);
                if (item instanceof net.minecraft.item.Item) {
                    hits.add(Json.obj(
                            "key", k,
                            "id", Integer.valueOf(net.minecraft.item.Item.getIdFromItem((net.minecraft.item.Item) item)),
                            "name", ((net.minecraft.item.Item) item).getUnlocalizedName()));
                }
                if (hits.size() >= 60) break;
            }
        }
        return Json.obj("query", kw, "count", Integer.valueOf(hits.size()), "items", hits);
    }

    // ------------------------------------------------------------ 观测类 op

    /** 与服务端 {@code /horizondebug tps} 同一份数据：最近 5 秒窗口的总体与分维度 TPS */
    private static Object tpsResult() {
        TickStats.Snapshot snap = TickStats.get().snapshot();
        List<Object> worlds = new ArrayList<Object>();
        for (TickStats.WorldSnap w : snap.worlds) {
            worlds.add(Json.obj(
                    "dim", Integer.valueOf(w.dim),
                    "name", w.name,
                    "rawName", w.rawName,
                    "provider", w.provider,
                    "personal", Boolean.valueOf(w.personal),
                    "loaded", Boolean.valueOf(w.loaded),
                    "players", Integer.valueOf(w.players),
                    "entities", Integer.valueOf(w.entities),
                    "chunks", Integer.valueOf(w.chunks),
                    "tps", Double.valueOf(w.tps),
                    "mspt", Double.valueOf(w.mspt),
                    "max", Double.valueOf(w.max),
                    "ticks", Integer.valueOf(w.ticks)));
        }
        return Json.obj(
                "at", Long.valueOf(snap.at),
                "tps", Double.valueOf(snap.srvTps),
                "mspt", Double.valueOf(snap.srvMspt),
                "max", Double.valueOf(snap.srvMax),
                "ticks", Integer.valueOf(snap.srvTicks),
                "players", Integer.valueOf(snap.players),
                "worlds", worlds);
    }

    /** 维度清单（显示名、provider、是否家园维度、是否已加载） */
    private static Object dimsResult() {
        TickStats.Snapshot snap = TickStats.get().snapshot();
        List<Object> worlds = new ArrayList<Object>();
        for (TickStats.WorldSnap w : snap.worlds) {
            worlds.add(Json.obj(
                    "dim", Integer.valueOf(w.dim),
                    "name", w.name,
                    "rawName", w.rawName,
                    "provider", w.provider,
                    "personal", Boolean.valueOf(w.personal),
                    "loaded", Boolean.valueOf(w.loaded)));
        }
        return Json.obj("at", Long.valueOf(snap.at), "count", Integer.valueOf(worlds.size()), "worlds", worlds);
    }

    /** 在线玩家：真实玩家与假玩家分开列，便于核对注入结果 */
    @SuppressWarnings("unchecked")
    private static Object playersResult(MinecraftServer server) {
        List<Object> real = new ArrayList<Object>();
        List<Object> bots = new ArrayList<Object>();
        List<EntityPlayerMP> all = server.getConfigurationManager().playerEntityList;
        for (EntityPlayerMP p : all) {
            boolean bot = FakePlayerFactory.exists(p.getCommandSenderName());
            Map<String, Object> one = Json.obj(
                    "name", p.getCommandSenderName(),
                    "dim", Integer.valueOf(p.dimension),
                    "x", Double.valueOf(round(p.posX)),
                    "y", Double.valueOf(round(p.posY)),
                    "z", Double.valueOf(round(p.posZ)),
                    "hp", Double.valueOf(round(p.getHealth())),
                    "ping", Integer.valueOf(p.ping));
            (bot ? bots : real).add(one);
        }
        return Json.obj(
                "total", Integer.valueOf(all.size()),
                "real", real,
                "bots", bots,
                "botEnabled", Boolean.valueOf(HorizonDebug.botEnabled));
    }

    private static double round(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }

    private static Object botOp(MinecraftServer server, String action, Map<String, Object> args) {
        if (!HorizonDebug.botEnabled) throw new ApiException("BAD_ARGS", "假玩家未启用（config [bot] enabled）");
        // list 不需要 name：先处理，避免调用方为了查列表编一个名字
        if ("list".equals(action)) {
            List<Object> items = new ArrayList<Object>();
            for (String line : FakePlayerFactory.list()) items.add(line);
            return Json.obj("count", Integer.valueOf(FakePlayerFactory.count()), "items", items);
        }
        // spawnmany 同样不需要 name：一次拉起 N 个 Bot_<prefix><i>
        if ("spawnmany".equals(action) || "spawn-all".equals(action)) {
            String base = Json.str(args, "prefix", "bot");
            Integer c = Json.integer(args, "count");
            int count = c == null ? 5 : c.intValue();
            if (count <= 0) throw new ApiException("BAD_ARGS", "count 必须大于 0");
            if (FakePlayerFactory.count() + count > HorizonDebug.botMax) {
                throw new ApiException("LIMIT", "已在线 " + FakePlayerFactory.count() + "，上限 " + HorizonDebug.botMax);
            }
            List<Object> spawned = new ArrayList<Object>();
            for (int i = 1; i <= count; i++) {
                String one = withPrefix(base + i);
                String r = FakePlayerFactory.spawn(server, one,
                        Json.integer(args, "dim"), Json.num(args, "x"), Json.num(args, "y"), Json.num(args, "z"));
                spawned.add(Json.obj("name", one, "ok", Boolean.valueOf(r.startsWith("ok")),
                        "detail", r.length() > 4 ? r.substring(4) : r));
            }
            return Json.obj("count", Integer.valueOf(spawned.size()), "items", spawned);
        }
        String name = Json.str(args, "name", null);
        if (name == null || name.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 name");
        // despawn all 用原始值判断：加前缀后 "all" 会被改写成 "Bot_all"
        if ("despawn".equals(action) && "all".equalsIgnoreCase(name)) {
            List<String> names = FakePlayerFactory.names();
            for (String one : names) FakePlayerFactory.despawn(server, one);
            return Json.obj("despawned", Integer.valueOf(names.size()));
        }
        name = withPrefix(name);

        if ("spawn".equals(action)) {
            if (FakePlayerFactory.count() >= HorizonDebug.botMax) {
                throw new ApiException("LIMIT", "已达上限 " + HorizonDebug.botMax);
            }
            String r = FakePlayerFactory.spawn(server, name,
                    Json.integer(args, "dim"), Json.num(args, "x"), Json.num(args, "y"), Json.num(args, "z"));
            return fromResult(r);
        }
        if ("despawn".equals(action)) {
            return fromResult(FakePlayerFactory.despawn(server, name));
        }
        if ("list".equals(action)) {
            List<Object> items = new ArrayList<Object>();
            for (String line : FakePlayerFactory.list()) items.add(line);
            return Json.obj("count", Integer.valueOf(FakePlayerFactory.count()), "items", items);
        }
        if ("chat".equals(action)) {
            Integer limit = Json.integer(args, "limit");
            List<String> lines = FakePlayerFactory.takeChat(limit == null ? 40 : limit.intValue(),
                    Json.bool(args, "clear", false));
            return Json.obj("count", Integer.valueOf(lines.size()), "lines", lines);
        }
        if ("mortal".equals(action)) {
            // 临时关掉无敌，用于验证爆炸伤害与击退；不影响其余假玩家
            Boolean on = args.containsKey("on") ? Boolean.valueOf(Json.bool(args, "on", true)) : null;
            return Json.obj("detail", FakePlayerFactory.setInvulnerable(name,
                    on == null ? null : Boolean.valueOf(!on.booleanValue())));
        }
        if ("chatclear".equals(action)) {
            FakePlayerFactory.takeChat(0, true);
            return Json.obj("cleared", Boolean.TRUE);
        }
        if ("say".equals(action)) {
            String text = Json.str(args, "text", null);
            if (text == null || text.isEmpty()) throw new ApiException("BAD_ARGS", "缺少 text");
            String r = FakePlayerFactory.say(name, text);
            // 聊天走独立线程（Crucible 禁止主线程触发异步聊天事件），这里只确认已投递
            if (r.startsWith("queued")) {
                return Json.obj("detail", r.length() > 7 ? r.substring(7) : "", "async", Boolean.TRUE);
            }
            return fromResult(r);
        }
        // 其余动作用统一入口：state/inv/hand/move/stop/tp/jump/sneak/sprint/look/dig/place/use/attack/give/cmd
        List<String> argv = new ArrayList<String>();
        argv.add(name);
        if ("tp".equals(action)) {
            addNum(argv, args, "x");
            addNum(argv, args, "y");
            addNum(argv, args, "z");
            addNum(argv, args, "dim");
        } else if ("move".equals(action)) {
            addNum(argv, args, "forward");
            addNum(argv, args, "strafe");
            addNum(argv, args, "ticks");
        } else if ("look".equals(action)) {
            addNum(argv, args, "yaw");
            addNum(argv, args, "pitch");
        } else if ("dig".equals(action) || "place".equals(action) || "use".equals(action)) {
            addNum(argv, args, "x");
            addNum(argv, args, "y");
            addNum(argv, args, "z");
            if ("dig".equals(action)) {
                if (Json.bool(args, "force", false)) argv.add("on");
            } else {
                addNum(argv, args, "face");
            }
        } else if ("attack".equals(action)) {
            String target = Json.str(args, "target", "nearest");
            argv.add(target);
        } else if ("give".equals(action)) {
            String item = Json.str(args, "item", null);
            if (item == null) throw new ApiException("BAD_ARGS", "缺少 item");
            argv.add(item);
            addNum(argv, args, "count");
            addNum(argv, args, "meta");
        } else if ("gear".equals(action)) {
            addNum(argv, args, "slot");
            String item = Json.str(args, "item", null);
            if (item == null) throw new ApiException("BAD_ARGS", "缺少 item");
            argv.add(item);
            addNum(argv, args, "count");
            addNum(argv, args, "meta");
        } else if ("extprop".equals(action)) {
            addStr(argv, args, "prop");
            addStr(argv, args, "path");
            addStr(argv, args, "value");
        } else if ("data".equals(action)) {
            String only = Json.str(args, "prop", null);
            if (only != null) argv.add(only);
            else if (Json.bool(args, "full", false)) argv.add("full");
        } else if ("nbt".equals(action)) {
            addStr(argv, args, "path");
        } else if ("attr".equals(action)) {
            // 不给属性名时列全部，与 bot.attr name=1 attr='*' 等价
            String attribute = Json.str(args, "attr", "*");
            argv.add(attribute == null || attribute.isEmpty() ? "*" : attribute);
            addStr(argv, args, "value");
        } else if ("effect".equals(action)) {
            // 子命令缺省为 list，这样只写 bot.effect 就能看当前药水；
            // id/秒/等级按位置传入，缺项用 - 占位，否则后面的值会前移
            argv.add(Json.str(args, "sub", "list"));
            String potion = Json.str(args, "id", Json.str(args, "potion", null));
            argv.add(potion == null || potion.isEmpty() ? "-" : potion);
            argv.add(slot(args, "seconds"));
            argv.add(slot(args, "amplifier"));
        } else if ("drop".equals(action)) {
            addStr(argv, args, "mode");
        } else if ("pickup".equals(action)) {
            addNum(argv, args, "radius");
        } else if ("achieve".equals(action)) {
            // 统计 id 可能是数字 id，也可能是成就名，按字符串传，缺项用 - 占位
            String stat = Json.str(args, "id", Json.str(args, "stat", null));
            argv.add(stat == null || stat.isEmpty() ? "-" : stat);
            argv.add(slot(args, "amount"));
        } else if ("heal".equals(action)) {
            // 六个槽位按顺序传入，缺哪个用 - 占位，否则后面的值会前移
            argv.add(slot(args, "hp"));
            argv.add(slot(args, "food"));
            argv.add(slot(args, "level"));
            argv.add(slot(args, "mode"));
            argv.add(slot(args, "fly"));
            argv.add(slot(args, "fire"));
        } else if ("damage".equals(action)) {
            argv.add(slot(args, "amount"));
            argcType(argv, args);
        } else if ("sneak".equals(action) || "sprint".equals(action)) {
            if (args.containsKey("on")) argv.add(Json.bool(args, "on", true) ? "on" : "off");
        } else if ("cmd".equals(action)) {
            String command = Json.str(args, "command", null);
            if (command == null) throw new ApiException("BAD_ARGS", "缺少 command");
            for (String part : command.split(" ")) argv.add(part);
        }
        String result = FakePlayerActions.handle(action, argv.toArray(new String[argv.size()]));
        if ("cmd".equals(action) && result.startsWith("ok")) return cmdResult(result);
        return fromResult(result);
    }

    /** {@code bot cmd} 的回显是多行文本：首行作 detail，其余行拆成 lines 方便脚本逐行断言 */
    private static Object cmdResult(String raw) {
        String[] parts = raw.split("\n", -1);
        List<Object> lines = new ArrayList<Object>();
        for (int i = 1; i < parts.length; i++) {
            String one = parts[i].trim();
            if (!one.isEmpty()) lines.add(one);
        }
        return Json.obj("detail", parts[0].length() > 4 ? parts[0].substring(4) : "", "lines", lines);
    }

    /** 取一个槽位的文本值，缺省时返回占位符 {@code -}，用于位置固定的参数表 */
    private static String slot(Map<String, Object> args, String key) {
        Double num = Json.num(args, key);
        if (num != null) {
            double v = num.doubleValue();
            return v == Math.rint(v) && !Double.isInfinite(v) ? String.valueOf((long) v) : String.valueOf(v);
        }
        String text = Json.str(args, key, null);
        return text == null || text.isEmpty() ? "-" : text;
    }

    private static void argcType(List<String> argv, Map<String, Object> args) {
        String type = Json.str(args, "type", null);
        if (type != null && !type.isEmpty()) argv.add(type);
    }

    /** 追加一个字符串参数：缺省或空串时不占位，避免后续参数错位 */
    private static void addStr(List<String> argv, Map<String, Object> args, String key) {
        String v = Json.str(args, key, null);
        if (v == null || v.isEmpty()) return;
        argv.add(v);
    }

    private static void addNum(List<String> argv, Map<String, Object> args, String key) {
        Double v = Json.num(args, key);
        if (v == null) return;
        if (v == Math.rint(v) && !Double.isInfinite(v)) {
            argv.add(String.valueOf(v.longValue()));
        } else {
            argv.add(String.valueOf(v));
        }
    }

    /** 把 {@code ok: ...} 转成 {@code {"ok":true,"detail":"..."}}，其余抛对应错误码 */
    private static Object fromResult(String r) {
        if (r == null) throw new ApiException("INTERNAL", "空结果");
        if (r.startsWith("ok")) {
            return Json.obj("detail", r.length() > 4 ? r.substring(4) : "");
        }
        if (r.startsWith("not-found")) throw new ApiException("NOT_FOUND", r);
        if (r.startsWith("bad-") || r.startsWith("usage") || r.startsWith("empty-")
                || r.startsWith("unknown-action") || r.startsWith("exists")) {
            throw new ApiException("BAD_ARGS", r);
        }
        if (r.startsWith("not-on-ground")) throw new ApiException("BAD_ARGS", r);
        if (r.startsWith("queued")) throw new ApiException("INTERNAL", "不应出现：投递类结果需单独处理");
        throw new ApiException("INTERNAL", r);
    }

    private static String withPrefix(String raw) {
        String prefix = HorizonDebug.botPrefix == null ? "" : HorizonDebug.botPrefix;
        if (prefix.isEmpty() || raw.startsWith(prefix)) return raw;
        return prefix + raw;
    }

    private static void reply(Map<String, Object> obj) {
        if (dir == null) return;
        append(new File(dir, OUT_FILE), Json.write(obj));
    }

    private static synchronized void append(File f, String line) {
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8);
            try {
                w.write(line);
                w.write("\n");
            } finally {
                w.close();
            }
        } catch (Exception e) {
            HorizonDebug.debug("[HorizonDebug] API 输出写入失败: " + e);
        }
    }

    private static String read(File f) throws Exception {
        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
        try {
            char[] buf = new char[4096];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        } finally {
            r.close();
        }
        return sb.toString();
    }

    private static void write(File f, String text) throws Exception {
        Writer w = new OutputStreamWriter(new FileOutputStream(f, false), StandardCharsets.UTF_8);
        try {
            w.write(text);
        } finally {
            w.close();
        }
    }

    private static String abbreviate(String s) {
        return s.length() <= 120 ? s : s.substring(0, 120) + "...";
    }

    private static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder(t.getClass().getSimpleName());
        if (t.getMessage() != null) sb.append(": ").append(t.getMessage());
        StackTraceElement[] st = t.getStackTrace();
        if (st.length > 0) sb.append(" @ ").append(st[0]);
        return sb.toString();
    }
}
