package dev.mcmcp;

import com.google.gson.JsonObject;
import dev.mcmcp.action.ActionRecorder;
import dev.mcmcp.core.QueryHelper;
import dev.mcmcp.core.TextNormalizer;
import dev.mcmcp.debug.EventMonitor;
import dev.mcmcp.debug.SymbolResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class UpgradeV171Test {

    @Test
    void symbolResolver_resolvesVerifiedMc12111ScreensAndMenus() {
        SymbolResolver resolver = new SymbolResolver();
        assertEquals("net.minecraft.client.gui.screens.inventory.ContainerScreen",
                resolver.toReadable("net.minecraft.class_476"));
        assertEquals("net.minecraft.client.gui.screens.inventory.AnvilScreen",
                resolver.toReadable("net.minecraft.class_471"));
        assertEquals("net.minecraft.client.gui.screens.DeathScreen",
                resolver.toReadable("net.minecraft.class_418"));
        assertEquals("net.minecraft.client.gui.screens.inventory.MerchantScreen",
                resolver.toReadable("net.minecraft.class_492"));
        assertEquals("net.minecraft.client.gui.screens.inventory.CraftingScreen",
                resolver.toReadable("net.minecraft.class_479"));
        assertEquals("net.minecraft.client.gui.screens.inventory.SignEditScreen",
                resolver.toReadable("net.minecraft.class_498"));
        assertEquals("net.minecraft.world.inventory.ChestMenu",
                resolver.toReadable("net.minecraft.class_1707"));
        assertEquals("net.minecraft.world.inventory.InventoryMenu",
                resolver.toReadable("net.minecraft.class_1723"));
        assertEquals("net.minecraft.class_476",
                resolver.toIntermediary("net.minecraft.client.gui.screens.inventory.ContainerScreen"));
    }

    @Test
    void textNormalizer_foldsCircledSubscriptAndCustomGlyphs(@TempDir Path tempDir) throws Exception {
        assertEquals("abc0123456789", TextNormalizer.normalize("ⓐⓑⓒ\u24EA①②③④⑤⑥⑦⑧⑨"));
        assertEquals("abc0123456789", TextNormalizer.normalize("ⒶⒷⒸ₀₁₂₃₄₅₆₇₈₉"));

        Path glyphFile = tempDir.resolve("mcmcp_glyphs.json");
        Files.writeString(glyphFile, "{\"\\uE001\":\"coin\",\"\\uE002\":\"gem\"}", StandardCharsets.UTF_8);
        try {
            assertEquals(2, TextNormalizer.loadCustomGlyphs(glyphFile));
            assertEquals("100 coin + 5 gem", TextNormalizer.normalize("§a100 \uE001 + 5 \uE002"));
        } finally {
            TextNormalizer.loadCustomGlyphs(null);
        }
    }

    @Test
    void queryHelper_roundTripsWatermarkCursor() {
        String back = QueryHelper.makeWatermarkCursor(3L, 'b', 1842L);
        assertEquals("e3:b:1842", back);
        QueryHelper.WatermarkCursor parsedBack = QueryHelper.parseWatermarkCursor(back);
        assertNotNull(parsedBack);
        assertEquals(3L, parsedBack.epoch());
        assertEquals('b', parsedBack.direction());
        assertEquals(1842L, parsedBack.id());

        String fwd = QueryHelper.makeWatermarkCursor(5L, 'a', 2041L);
        assertEquals("e5:a:2041", fwd);
        QueryHelper.WatermarkCursor parsedFwd = QueryHelper.parseWatermarkCursor(fwd);
        assertNotNull(parsedFwd);
        assertEquals(5L, parsedFwd.epoch());
        assertEquals('a', parsedFwd.direction());
        assertEquals(2041L, parsedFwd.id());

        assertNull(QueryHelper.parseWatermarkCursor("3-200"));
        assertNull(QueryHelper.parseWatermarkCursor("e3:x:10"));
    }

    @Test
    void actionRecorder_and_eventMonitor_exposeV171Metadata(@TempDir Path tempDir) {
        ActionRecorder recorder = new ActionRecorder(null, tempDir, 5);
        recorder.start("v171_test", true, "jsonl");
        JsonObject status = recorder.status();
        assertTrue(status.get("persist_to_file").getAsBoolean());
        assertEquals(-1, status.get("maxSteps").getAsInt());
        assertTrue(status.has("in_memory_steps"));
        assertTrue(status.has("memory_capped"));
        assertTrue(status.has("total_recorded"));
        recorder.stop(false);

        EventMonitor monitor = new EventMonitor(50);
        JsonObject emptyQuery = monitor.query(new JsonObject());
        assertTrue(emptyQuery.get("ok").getAsBoolean());
    }
}