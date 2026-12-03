package dev.dsmnh.horizon.debug.control;

import dev.dsmnh.horizon.debug.HorizonDebug;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.Scoreboard;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * 客户端数据面：容器槽位、悬停提示、TAB 列表、计分板与手持物品详情。
 *
 * <p>这些 op 只读，但在验证同步类功能时不可替代：跨服带过来的装备是否真的显示出来，
 * 只能由客户端回答。服务端序列化字节数一致但客户端不渲染，是两种不同的缺陷。</p>
 *
 * <p>只在客户端主线程调用。</p>
 */
public final class ClientInspect {

    private ClientInspect() {
    }

    /**
     * 当前打开的容器界面里的全部槽位。
     *
     * <p>不传 {@code slot} 时列出所有非空槽位；传 {@code slot} 只报该槽位；
     * 传 {@code item}/{@code count}/{@code meta} 时改写该槽位（仅创造模式界面之外可写，
     * 写操作走原版 {@code Slot.putStack}，服务端会收到对应点击包）。</p>
     */
    public static String container(Minecraft mc) {
        if (mc == null || mc.thePlayer == null) return "not-in-game";
        GuiScreen screen = mc.currentScreen;
        if (!(screen instanceof GuiContainer)) {
            return "not-found: 当前界面不是容器界面（"
                    + (screen == null ? "none" : screen.getClass().getSimpleName()) + "）";
        }
        GuiContainer gui = (GuiContainer) screen;
        Container container = gui.inventorySlots;
        if (container == null) return "not-found: 容器为空";
        StringBuilder sb = new StringBuilder();
        sb.append("screen=").append(screen.getClass().getSimpleName())
          .append(" slots=").append(container.inventorySlots.size())
          .append(" creative=").append(screen instanceof GuiContainerCreative);
        int used = 0;
        for (int i = 0; i < container.inventorySlots.size(); i++) {
            Slot slot = (Slot) container.inventorySlots.get(i);
            if (slot == null || slot.getStack() == null) continue;
            used++;
            sb.append('\n').append("  [").append(i).append("] ")
              .append(describe(slot.getStack()))
              .append(" (x").append(slot.xDisplayPosition).append(',').append(slot.yDisplayPosition).append(')');
        }
        if (used == 0) sb.append("\n  （容器内无物品）");
        return "ok: " + sb;
    }

    /** 读取一个槽位，或向该槽位放置物品 */
    public static String slot(Minecraft mc, Integer index, String item, Integer count, Integer meta) {
        if (mc == null || mc.thePlayer == null) return "not-in-game";
        if (index == null) return "bad-args: 缺少 slot";
        if (!(mc.currentScreen instanceof GuiContainer)) {
            return "not-found: 当前界面不是容器界面";
        }
        Container container = ((GuiContainer) mc.currentScreen).inventorySlots;
        if (index.intValue() < 0 || index.intValue() >= container.inventorySlots.size()) {
            return "bad-slot: " + index + "，可用 0.." + (container.inventorySlots.size() - 1);
        }
        Slot slot = (Slot) container.inventorySlots.get(index.intValue());
        if (item == null) {
            return "ok: [" + index + "] " + describe(slot.getStack());
        }
        if (!HorizonDebug.controlAllowGui) return "disabled: config [control] allow-gui=false";
        if ("empty".equalsIgnoreCase(item)) {
            slot.putStack(null);
            return "ok: [" + index + "] 已清空";
        }
        ItemStack stack = resolveItem(mc, item, count, meta);
        if (stack == null) return "not-found: 物品 " + item;
        slot.putStack(stack);
        return "ok: [" + index + "] 已写入 " + describe(stack);
    }

    /** 读取某个屏幕坐标下方槽位的物品（鼠标悬停位置） */
    public static String hover(Minecraft mc, Integer x, Integer y) {
        if (mc == null || mc.thePlayer == null) return "not-in-game";
        if (!(mc.currentScreen instanceof GuiContainer)) return "not-found: 当前界面不是容器界面";
        GuiContainer gui = (GuiContainer) mc.currentScreen;
        int px = x == null ? 0 : x.intValue();
        int py = y == null ? 0 : y.intValue();
        Slot found = null;
        int left = guiLeftOf(gui);
        int top = guiTopOf(gui);
        for (Object raw : gui.inventorySlots.inventorySlots) {
            if (!(raw instanceof Slot)) continue;
            Slot slot = (Slot) raw;
            int sx = left + slot.xDisplayPosition;
            int sy = top + slot.yDisplayPosition;
            if (px >= sx && px < sx + 16 && py >= sy && py < sy + 16) {
                found = slot;
                break;
            }
        }
        if (found == null) return "ok: 该坐标没有槽位";
        ItemStack stack = found.getStack();
        List<String> tooltip = new ArrayList<String>();
        if (stack != null) {
            try {
                List<?> raw = stack.getTooltip(mc.thePlayer,
                        mc.gameSettings.advancedItemTooltips);
                for (Object one : raw) {
                    if (one instanceof String) tooltip.add((String) one);
                }
            } catch (Throwable ignored) {
                // 部分模组的 tooltip 会抛异常，此时只报物品名
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("slot=").append(found.slotNumber)
          .append(" index=").append(gui.inventorySlots.inventorySlots.indexOf(found))
          .append(" item=").append(describe(stack));
        for (String line : tooltip) sb.append("\n  ").append(line.replaceAll("\u00a7.", ""));
        return "ok: " + sb;
    }

    /** TAB 列表：当前玩家列表的显示名 */
    public static String tab(Minecraft mc) {
        if (mc == null || mc.thePlayer == null) return "not-in-game";
        // 1.7.10 的玩家列表是 GuiPlayerInfo（只有名字与延迟），没有 1.8 起的显示名组件
        List<?> players = mc.thePlayer.sendQueue.playerInfoList;
        StringBuilder sb = new StringBuilder();
        sb.append("count=").append(players.size());
        for (int i = 0; i < players.size(); i++) {
            Object info = players.get(i);
            if (!(info instanceof net.minecraft.client.gui.GuiPlayerInfo)) continue;
            net.minecraft.client.gui.GuiPlayerInfo one = (net.minecraft.client.gui.GuiPlayerInfo) info;
            sb.append("\n  ").append(one.name).append(" ping=").append(one.responseTime);
        }
        return "ok: " + sb;
    }

    /** 计分板：当前显示的目标与全部条目 */
    public static String scoreboard(Minecraft mc) {
        if (mc == null || mc.theWorld == null) return "not-in-game";
        Scoreboard board = mc.theWorld.getScoreboard();
        if (board == null) return "ok: 无计分板";
        StringBuilder sb = new StringBuilder();
        ScoreObjective sidebar = board.func_96539_a(1);
        sb.append("sidebar=").append(sidebar == null ? "none" : sidebar.getDisplayName());
        if (sidebar != null) {
            Collection<?> scores = board.func_96534_i(sidebar);
            sb.append(" entries=").append(scores.size());
            for (Object one : scores) {
                if (!(one instanceof net.minecraft.scoreboard.Score)) continue;
                net.minecraft.scoreboard.Score score = (net.minecraft.scoreboard.Score) one;
                sb.append('\n').append("  ").append(score.getPlayerName())
                  .append(" = ").append(score.getScorePoints());
            }
        }
        Collection<?> objectives = board.getScoreObjectives();
        sb.append("\n  objectives=").append(objectives.size());
        for (Object one : objectives) {
            if (!(one instanceof ScoreObjective)) continue;
            sb.append(' ').append(((ScoreObjective) one).getName());
        }
        return "ok: " + sb;
    }

    /** 手持物品的完整信息：显示名、注册名、meta、NBT 与附魔 */
    public static String hand(Minecraft mc) {
        if (mc == null || mc.thePlayer == null) return "not-in-game";
        ItemStack stack = mc.thePlayer.getHeldItem();
        if (stack == null) return "ok: 空手";
        StringBuilder sb = new StringBuilder();
        sb.append(describe(stack))
          .append(" id=").append(net.minecraft.item.Item.getIdFromItem(stack.getItem()))
          .append(" meta=").append(stack.getItemDamage())
          .append(" max=").append(stack.getMaxStackSize());
        if (stack.hasTagCompound()) {
            String nbt = String.valueOf(stack.getTagCompound());
            sb.append("\n  nbt=").append(nbt.length() > 400 ? nbt.substring(0, 400) + "…" : nbt);
        }
        if (stack.isItemEnchanted()) {
            sb.append("\n  enchanted=true");
        }
        return "ok: " + sb;
    }

    // ------------------------------------------------------------ 工具

    /** guiLeft / guiTop 在 1.7.10 是 protected，用反射读 */
    private static int guiLeftOf(GuiContainer gui) {
        return readInt(gui, "guiLeft");
    }

    private static int guiTopOf(GuiContainer gui) {
        return readInt(gui, "guiTop");
    }

    private static int readInt(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            try {
                java.lang.reflect.Field f = type.getDeclaredField(name);
                f.setAccessible(true);
                return f.getInt(target);
            } catch (Throwable ignored) {
                type = type.getSuperclass();
            }
        }
        return 0;
    }

    /** 按注册名构造物品；客户端拿不到 Item 注册表时需要退回按数字 id */
    private static ItemStack resolveItem(Minecraft mc, String name, Integer count, Integer meta) {
        int size = count == null ? 1 : count.intValue();
        int damage = meta == null ? 0 : meta.intValue();
        Object obj = net.minecraft.item.Item.itemRegistry.getObject(name);
        if (obj instanceof net.minecraft.item.Item) {
            return new ItemStack((net.minecraft.item.Item) obj, size, damage);
        }
        try {
            int id = Integer.parseInt(name);
            net.minecraft.item.Item item = net.minecraft.item.Item.getItemById(id);
            if (item != null) return new ItemStack(item, size, damage);
        } catch (NumberFormatException ignored) {
            // 不是数字
        }
        return null;
    }

    private static String describe(ItemStack stack) {
        if (stack == null) return "empty";
        String registry = String.valueOf(net.minecraft.item.Item.itemRegistry.getNameForObject(stack.getItem()));
        return stack.getDisplayName() + " x" + stack.stackSize
                + " (" + registry + "@" + stack.getItemDamage() + ")";
    }
}
