package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.TextNormalizer;
import dev.mcmcp.debug.SymbolResolver;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

import java.util.List;

public final class GuiInspector {
    private final MainThreadDispatcher dispatcher;
    private volatile SymbolResolver symbolResolver;

    public GuiInspector(MainThreadDispatcher dispatcher) {
        this(dispatcher, null);
    }

    public GuiInspector(MainThreadDispatcher dispatcher, SymbolResolver symbolResolver) {
        this.dispatcher = dispatcher;
        this.symbolResolver = symbolResolver;
    }

    public void setSymbolResolver(SymbolResolver symbolResolver) {
        this.symbolResolver = symbolResolver;
    }

    public JsonObject inspectGui(JsonObject args) {
        boolean includeEmptySlots = JsonUtil.getBool(args, "includeEmptySlots", false);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("windowWidth", mc.getWindow().getGuiScaledWidth());
            res.addProperty("windowHeight", mc.getWindow().getGuiScaledHeight());
            res.addProperty("guiScale", mc.getWindow().getGuiScale());

            if (screen == null) {
                res.addProperty("hasScreen", false);
                return res;
            }

            String screenRaw = screen.getClass().getName();
            String screenReadable = resolveClass(screenRaw);
            String titleRaw = screen.getTitle() != null ? screen.getTitle().getString() : "";
            String titleClean = TextNormalizer.stripFormatting(titleRaw);
            String titleNorm = TextNormalizer.normalize(titleRaw);

            res.addProperty("hasScreen", true);
            res.addProperty("class", screenRaw);
            res.addProperty("screen_class", screenReadable);
            res.addProperty("screen_class_raw", screenRaw);
            res.addProperty("simpleName", screen.getClass().getSimpleName());
            res.addProperty("title", titleClean);
            res.addProperty("title_raw", titleRaw);
            res.addProperty("title_normalized", titleNorm);
            res.addProperty("width", screen.width);
            res.addProperty("height", screen.height);

            JsonArray widgets = new JsonArray();
            List<? extends GuiEventListener> children = screen.children();
            for (int i = 0; i < children.size(); i++) {
                GuiEventListener child = children.get(i);
                String childRaw = child.getClass().getName();
                JsonObject w = new JsonObject();
                w.addProperty("index", i);
                w.addProperty("class", childRaw);
                w.addProperty("class_name", resolveClass(childRaw));
                w.addProperty("class_raw", childRaw);
                w.addProperty("simpleName", child.getClass().getSimpleName());
                w.addProperty("focused", child.isFocused());

                if (child instanceof AbstractWidget aw) {
                    String msgRaw = aw.getMessage() != null ? aw.getMessage().getString() : "";
                    w.addProperty("isWidget", true);
                    w.addProperty("message", TextNormalizer.stripFormatting(msgRaw));
                    w.addProperty("message_raw", msgRaw);
                    w.addProperty("message_normalized", TextNormalizer.normalize(msgRaw));
                    w.addProperty("x", aw.getX());
                    w.addProperty("y", aw.getY());
                    w.addProperty("width", aw.getWidth());
                    w.addProperty("height", aw.getHeight());
                    w.addProperty("active", aw.active);
                    w.addProperty("visible", aw.visible);
                    if (aw instanceof EditBox eb) {
                        w.addProperty("editBoxValue", eb.getValue());
                    }
                } else {
                    w.addProperty("isWidget", false);
                }
                widgets.add(w);
            }
            res.add("widgets", widgets);

            if (screen instanceof AbstractContainerScreen<?> containerScreen) {
                AbstractContainerMenu menu = containerScreen.getMenu();
                String menuRaw = menu.getClass().getName();
                int totalSlots = menu.slots.size();
                int nonPlayerSlots = Math.max(0, totalSlots - 36);
                int cols = 9;
                int rows = (nonPlayerSlots > 0 && nonPlayerSlots % 9 == 0) ? (nonPlayerSlots / 9) : Math.max(1, (totalSlots + 8) / 9);

                JsonObject container = new JsonObject();
                container.addProperty("containerId", menu.containerId);
                container.addProperty("container_id", menu.containerId);
                container.addProperty("menuClass", menuRaw);
                container.addProperty("menu_class", resolveClass(menuRaw));
                container.addProperty("menu_class_raw", menuRaw);
                container.addProperty("title_raw", titleRaw);
                container.addProperty("title_normalized", titleNorm);
                container.addProperty("rows", rows);
                container.addProperty("cols", cols);
                container.addProperty("slotCount", totalSlots);
                container.add("carried", WorldScanner.serializeItemStack(menu.getCarried()));

                JsonArray slotsArr = new JsonArray();
                for (int i = 0; i < menu.slots.size(); i++) {
                    Slot slot = menu.slots.get(i);
                    if (!includeEmptySlots && !slot.hasItem()) continue;
                    ItemStack stack = slot.getItem();
                    JsonObject so = new JsonObject();
                    so.addProperty("index", i);
                    so.addProperty("slot", i);
                    so.addProperty("containerSlot", slot.getContainerSlot());
                    so.addProperty("x", slot.x);
                    so.addProperty("y", slot.y);
                    so.addProperty("active", slot.isActive());
                    so.add("item", WorldScanner.serializeItemStack(stack));

                    if (!stack.isEmpty()) {
                        String itemId = String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()));
                        String nameRaw = stack.getHoverName() != null ? stack.getHoverName().getString() : "";
                        so.addProperty("item_id", itemId);
                        so.addProperty("count", stack.getCount());
                        so.addProperty("name_raw", nameRaw);
                        so.addProperty("name_normalized", TextNormalizer.normalize(nameRaw));
                        ItemLore lore = stack.get(DataComponents.LORE);
                        if (lore != null && !lore.lines().isEmpty()) {
                            JsonArray loreRaw = new JsonArray();
                            JsonArray loreNorm = new JsonArray();
                            for (Component line : lore.lines()) {
                                String lr = line != null ? line.getString() : "";
                                loreRaw.add(lr);
                                loreNorm.add(TextNormalizer.normalize(lr));
                            }
                            so.add("lore_raw", loreRaw);
                            so.add("lore_normalized", loreNorm);
                        }
                    } else {
                        so.addProperty("item_id", "minecraft:air");
                        so.addProperty("count", 0);
                    }
                    slotsArr.add(so);
                }
                container.add("slots", slotsArr);
                res.add("container", container);
            }

            return res;
        });
    }

    private String resolveClass(String rawClass) {
        if (rawClass == null || rawClass.isEmpty()) return "";
        SymbolResolver sr = this.symbolResolver;
        return sr != null ? sr.formatClassName(rawClass) : rawClass;
    }
}
