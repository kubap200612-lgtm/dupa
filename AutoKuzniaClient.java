package pl.creators.autokuznia;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.util.List;
import java.util.Locale;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AutoKuźnia – CreatorS.
 * Wciska SPACJĘ (zatrzymuje wskaźnik) dokładnie wtedy, gdy wskaźnik będzie na środku paska,
 * z poprawką na ping.
 */
public class AutoKuzniaClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("AutoKuznia");
    public static final KuzniaTracker TRACKER = new KuzniaTracker();

    private static final float TICK_MS = 50f;

    private static KeyBinding toggleKey;
    private static KeyBinding hudKey;

    private boolean releasePending = false;
    private long cooldownUntilNs = 0L;
    private int hits = 0;

    @Override
    public void onInitializeClient() {
        KuzniaConfig.load();

        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autokuznia.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, "category.autokuznia"));
        hudKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autokuznia.hud", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_UNKNOWN, "category.autokuznia"));

        ClientTickEvents.START_CLIENT_TICK.register(this::onTickStart);
        ClientPlayConnectionEvents.JOIN.register((h, s, mc) -> TRACKER.reset());
        ClientPlayConnectionEvents.DISCONNECT.register((h, mc) -> TRACKER.reset());

        HudRenderCallback.EVENT.register((ctx, tickCounter) -> {
            MinecraftClient mc = MinecraftClient.getInstance();
            TRACKER.update(mc); // co klatkę – najdokładniejszy pomiar czasu ruchu wskaźnika
            if (KuzniaConfig.showHud && mc.player != null) {
                int y = 4;
                for (String line : hudLines(mc)) {
                    ctx.drawTextWithShadow(mc.textRenderer, line, 4, y, 0xFFFFFF);
                    y += 10;
                }
            }
        });

        registerCommands();
        LOGGER.info("[AutoKuznia] Załadowano (CreatorS)");
    }

    // -------------------------------------------------------------------------------------

    private void onTickStart(MinecraftClient mc) {
        // puszczenie spacji po 1 ticku
        if (releasePending) {
            mc.options.jumpKey.setPressed(isJumpPhysicallyDown(mc));
            releasePending = false;
        }

        while (toggleKey.wasPressed()) {
            KuzniaConfig.enabled = !KuzniaConfig.enabled;
            KuzniaConfig.save();
            msg(mc, KuzniaConfig.enabled ? "§aAutoKuźnia WŁĄCZONA" : "§cAutoKuźnia WYŁĄCZONA");
        }
        while (hudKey.wasPressed()) {
            KuzniaConfig.showHud = !KuzniaConfig.showHud;
            KuzniaConfig.save();
        }

        if (!KuzniaConfig.enabled || mc.player == null || mc.currentScreen != null) return;

        TRACKER.update(mc);
        if (KuzniaConfig.requireKeyword && !TRACKER.isKuzniaVisible()) return;
        if (!TRACKER.hasPointer() || !TRACKER.velValid()) return;

        long now = System.nanoTime();
        if (now < cooldownUntilNs) return;
        float sinceChange = (now - TRACKER.lastChangeNs()) / 1_000_000f;
        if (sinceChange > 200f) return; // wskaźnik stoi – nic nie robimy

        float lead = leadMs(mc);
        float ePrev = Math.abs(TRACKER.predict(now, lead - TICK_MS));
        float eNow = Math.abs(TRACKER.predict(now, lead));
        float eNext = Math.abs(TRACKER.predict(now, lead + TICK_MS));
        // maks. błąd: tolerancja albo pół kroku wskaźnika na tick (szybki wskaźnik)
        float maxErr = Math.max(KuzniaConfig.tolerancePx, Math.abs(TRACKER.vel()) * TICK_MS / 2f + 0.5f);

        // klikamy w ticku, w którym wskaźnik (po stronie serwera) będzie najbliżej środka
        if (eNow <= eNext && eNow <= ePrev && eNow <= maxErr) {
            mc.options.jumpKey.setPressed(true);
            releasePending = true;
            cooldownUntilNs = now + 400_000_000L;
            hits++;
            LOGGER.info("[AutoKuznia] SPACJA: przewidywany błąd {} px, v={} px/ms, wyprzedzenie {} ms",
                    String.format(Locale.ROOT, "%.2f", eNow), String.format(Locale.ROOT, "%.3f", TRACKER.vel()), (int) lead);
        }
    }

    private static float leadMs(MinecraftClient mc) {
        return (KuzniaConfig.autoPing ? ping(mc) : 0) + KuzniaConfig.extraLeadMs;
    }

    private static int ping(MinecraftClient mc) {
        if (mc.getNetworkHandler() == null || mc.player == null) return 0;
        PlayerListEntry e = mc.getNetworkHandler().getPlayerListEntry(mc.player.getUuid());
        return e == null ? 0 : Math.max(0, e.getLatency());
    }

    private static boolean isJumpPhysicallyDown(MinecraftClient mc) {
        InputUtil.Key key = KeyBindingHelper.getBoundKeyOf(mc.options.jumpKey);
        if (key.getCategory() != InputUtil.Type.KEYSYM || key.getCode() < 0) return false;
        return InputUtil.isKeyPressed(mc.getWindow().getHandle(), key.getCode());
    }

    private List<String> hudLines(MinecraftClient mc) {
        String state = KuzniaConfig.enabled ? "§aON" : "§cOFF";
        String kw = TRACKER.isKuzniaVisible() ? "§atak" : "§7nie";
        String ptr = TRACKER.hasPointer()
                ? String.format(Locale.ROOT, "§f%.1f px, v=%.3f%s", TRACKER.lastErr(), TRACKER.vel(), TRACKER.velValid() ? "" : " §7(stoi)")
                : "§7brak";
        return List.of(
                "§6AutoKuźnia " + state + " §7| kuźnia: " + kw + " §7| kliknięć: §f" + hits,
                "§7wskaźnik: " + ptr,
                "§7ping: §f" + ping(mc) + " ms §7+ " + KuzniaConfig.extraLeadMs + " ms");
    }

    private static void msg(MinecraftClient mc, String s) {
        if (mc.inGameHud != null) mc.inGameHud.getChatHud().addMessage(Text.literal("§6[AutoKuźnia] §r" + s));
    }

    // -------------------------------------------------------------------------------------

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> dispatcher.register(
                ClientCommandManager.literal("kuznia")
                        .executes(c -> { status(c.getSource().getClient()); return 1; })
                        .then(ClientCommandManager.literal("on").executes(c -> {
                            KuzniaConfig.enabled = true; KuzniaConfig.save();
                            msg(c.getSource().getClient(), "§aWłączona"); return 1; }))
                        .then(ClientCommandManager.literal("off").executes(c -> {
                            KuzniaConfig.enabled = false; KuzniaConfig.save();
                            msg(c.getSource().getClient(), "§cWyłączona"); return 1; }))
                        .then(ClientCommandManager.literal("hud").executes(c -> {
                            KuzniaConfig.showHud = !KuzniaConfig.showHud; KuzniaConfig.save(); return 1; }))
                        .then(ClientCommandManager.literal("lead")
                                .then(ClientCommandManager.argument("ms", IntegerArgumentType.integer(-500, 1000)).executes(c -> {
                                    KuzniaConfig.extraLeadMs = IntegerArgumentType.getInteger(c, "ms"); KuzniaConfig.save();
                                    msg(c.getSource().getClient(), "Dodatkowe wyprzedzenie: §f" + KuzniaConfig.extraLeadMs + " ms"); return 1; })))
                        .then(ClientCommandManager.literal("tol")
                                .then(ClientCommandManager.argument("px", FloatArgumentType.floatArg(0f, 50f)).executes(c -> {
                                    KuzniaConfig.tolerancePx = FloatArgumentType.getFloat(c, "px"); KuzniaConfig.save();
                                    msg(c.getSource().getClient(), "Tolerancja: §f" + KuzniaConfig.tolerancePx + " px"); return 1; })))
                        .then(ClientCommandManager.literal("offset")
                                .then(ClientCommandManager.argument("px", FloatArgumentType.floatArg(-100f, 100f)).executes(c -> {
                                    KuzniaConfig.targetOffsetPx = FloatArgumentType.getFloat(c, "px"); KuzniaConfig.save();
                                    msg(c.getSource().getClient(), "Przesunięcie celu: §f" + KuzniaConfig.targetOffsetPx + " px"); return 1; })))
                        .then(ClientCommandManager.literal("ping")
                                .then(ClientCommandManager.argument("auto", BoolArgumentType.bool()).executes(c -> {
                                    KuzniaConfig.autoPing = BoolArgumentType.getBool(c, "auto"); KuzniaConfig.save();
                                    msg(c.getSource().getClient(), "Auto ping: §f" + KuzniaConfig.autoPing); return 1; })))
                        .then(ClientCommandManager.literal("keyword")
                                .then(ClientCommandManager.argument("wymagaj", BoolArgumentType.bool()).executes(c -> {
                                    KuzniaConfig.requireKeyword = BoolArgumentType.getBool(c, "wymagaj"); KuzniaConfig.save();
                                    msg(c.getSource().getClient(), "Wymagaj napisu KUŹNIA: §f" + KuzniaConfig.requireKeyword); return 1; })))
                        .then(ClientCommandManager.literal("debug").executes(c -> {
                            MinecraftClient mc = c.getSource().getClient();
                            for (String line : TRACKER.debugDump(mc)) LOGGER.info("[AutoKuznia/debug] {}", line);
                            msg(mc, "Zrzut tekstów HUD zapisany w logs/latest.log (szukaj: AutoKuznia/debug)");
                            return 1; }))
        ));
    }

    private void status(MinecraftClient mc) {
        msg(mc, (KuzniaConfig.enabled ? "§aON" : "§cOFF") + " §7| lead +" + KuzniaConfig.extraLeadMs
                + " ms | tol " + KuzniaConfig.tolerancePx + " px | offset " + KuzniaConfig.targetOffsetPx
                + " px | ping auto: " + KuzniaConfig.autoPing);
        msg(mc, "§7Komendy: /kuznia on|off|hud|debug|lead <ms>|tol <px>|offset <px>|ping <true/false>|keyword <true/false>");
    }
}
