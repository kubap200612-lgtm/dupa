package pl.creators.autokuznia;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.BakedGlyph;
import net.minecraft.client.font.EmptyBakedGlyph;
import net.minecraft.client.font.FontStorage;
import net.minecraft.client.font.TextHandler;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.hud.ClientBossBar;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import pl.creators.autokuznia.mixin.BossBarHudAccessor;
import pl.creators.autokuznia.mixin.InGameHudAccessor;
import pl.creators.autokuznia.mixin.TextRendererInvoker;

/**
 * Śledzi wskaźnik minigry "Kuźnia".
 *
 * Panel kuźni jest rysowany przez serwer jako tekst (bossbar / actionbar / title) z czcionki
 * z resource packa. Wskaźnik to jeden znak, którego pozycja X zmienia się, a reszta panelu
 * stoi w miejscu. Mod sam wykrywa, który znak się rusza, liczy jego pozycję względem środka
 * tekstu (środek paska = środkowy slot = cel) i jego prędkość.
 */
public final class KuzniaTracker {

    public record Glyph(int cp, Identifier font, float x, float adv) {
        String id() { return font + "#" + cp; }
        float center() { return x + Math.max(adv - 1f, 0f) / 2f; }
    }

    public record Layout(String key, String plain, List<Glyph> visible, List<Glyph> all, float width) {}

    // ---- stan ----
    private final Map<String, List<Glyph>> prevVisible = new HashMap<>();
    private final Map<Long, Boolean> visibilityCache = new HashMap<>();

    private String ptrSource = null;
    private String ptrId = null;
    private long ptrLastSeen = 0L;

    /** Błąd = pozycja wskaźnika - cel (px GUI). Ujemny = wskaźnik na lewo od środka. */
    private float lastErr = 0f;
    private long lastChangeNs = 0L;
    /** Prędkość w px GUI na ms. */
    private float vel = 0f;
    private boolean velValid = false;

    private boolean kuzniaVisible = false;

    public boolean isKuzniaVisible() { return kuzniaVisible; }
    public boolean hasPointer() { return ptrId != null; }
    public float lastErr() { return lastErr; }
    public float vel() { return vel; }
    public boolean velValid() { return velValid; }
    public long lastChangeNs() { return lastChangeNs; }

    public void reset() {
        prevVisible.clear();
        visibilityCache.clear();
        ptrSource = null;
        ptrId = null;
        velValid = false;
        lastChangeNs = 0L;
        kuzniaVisible = false;
    }

    // ---------------------------------------------------------------------------------
    // Zbieranie tekstów z HUD
    // ---------------------------------------------------------------------------------

    public static Map<String, Text> collectSources(MinecraftClient mc) {
        Map<String, Text> out = new LinkedHashMap<>();
        InGameHud hud = mc.inGameHud;
        if (hud == null) return out;
        Map<UUID, ClientBossBar> bars = ((BossBarHudAccessor) hud.getBossBarHud()).autokuznia$getBossBars();
        for (Map.Entry<UUID, ClientBossBar> e : bars.entrySet()) {
            out.put("boss:" + e.getKey(), e.getValue().getName());
        }
        InGameHudAccessor acc = (InGameHudAccessor) hud;
        if (acc.autokuznia$getOverlayRemaining() > 0 && acc.autokuznia$getOverlayMessage() != null) {
            out.put("actionbar", acc.autokuznia$getOverlayMessage());
        }
        if (acc.autokuznia$getTitleRemainTicks() > 0) {
            if (acc.autokuznia$getTitle() != null) out.put("title", acc.autokuznia$getTitle());
            if (acc.autokuznia$getSubtitle() != null) out.put("subtitle", acc.autokuznia$getSubtitle());
        }
        return out;
    }

    public Layout layout(MinecraftClient mc, String key, Text text) {
        TextRenderer tr = mc.textRenderer;
        TextHandler handler = tr.getTextHandler();
        List<Glyph> all = new ArrayList<>();
        List<Glyph> visible = new ArrayList<>();
        StringBuilder plain = new StringBuilder();
        float[] x = {0f};
        OrderedText ordered = text.asOrderedText();
        ordered.accept((index, style, cp) -> {
            float adv = handler.getWidth(OrderedText.styled(cp, style));
            Identifier font = style.getFont();
            Glyph g = new Glyph(cp, font, x[0], adv);
            all.add(g);
            if (adv > 0f && isVisible(tr, font, cp)) visible.add(g);
            plain.appendCodePoint(cp);
            x[0] += adv;
            return true;
        });
        return new Layout(key, plain.toString(), visible, all, x[0]);
    }

    private boolean isVisible(TextRenderer tr, Identifier font, int cp) {
        long k = ((long) font.hashCode() << 32) ^ (cp & 0xffffffffL);
        Boolean cached = visibilityCache.get(k);
        if (cached != null) return cached;
        boolean vis = true;
        try {
            FontStorage fs = ((TextRendererInvoker) tr).autokuznia$getFontStorage(font);
            BakedGlyph bg = fs.getBaked(cp);
            vis = !(bg instanceof EmptyBakedGlyph);
        } catch (Throwable ignored) {
            vis = !Character.isWhitespace(cp);
        }
        if (visibilityCache.size() > 8192) visibilityCache.clear();
        visibilityCache.put(k, vis);
        return vis;
    }

    static String normalize(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        n = n.replace('ł', 'l').replace('Ł', 'L');
        return n.toUpperCase(Locale.ROOT);
    }

    static boolean looksLikeKuznia(String plain) {
        String n = normalize(plain);
        return n.contains("KUZNIA") || n.contains("UDERZ W SRODEK") || n.contains("UDERZ W SRODKU");
    }

    // ---------------------------------------------------------------------------------
    // Główna aktualizacja – wołana co klatkę
    // ---------------------------------------------------------------------------------

    public void update(MinecraftClient mc) {
        if (mc.player == null || mc.textRenderer == null) { reset(); return; }
        long now = System.nanoTime();
        Map<String, Text> sources = collectSources(mc);

        boolean kw = false;
        boolean ptrMeasured = false;
        Map<String, List<Glyph>> nextPrev = new HashMap<>();

        for (Map.Entry<String, Text> e : sources.entrySet()) {
            Layout lay = layout(mc, e.getKey(), e.getValue());
            if (looksLikeKuznia(lay.plain())) kw = true;
            nextPrev.put(lay.key(), lay.visible());

            // 1) znany wskaźnik – mierzymy
            if (ptrId != null && lay.key().equals(ptrSource)) {
                Glyph g = findSingle(lay.visible(), ptrId);
                if (g != null) {
                    measure(g.center() - (lay.width() / 2f + KuzniaConfig.targetOffsetPx), now);
                    ptrLastSeen = now;
                    ptrMeasured = true;
                    continue;
                }
            }

            // 2) uczenie się – który znak jako jedyny zmienił pozycję?
            List<Glyph> prev = prevVisible.get(lay.key());
            if (prev != null && !ptrMeasured) {
                String moved = detectMovingGlyph(prev, lay.visible());
                boolean currentStale = ptrId == null || now - ptrLastSeen > 1_000_000_000L;
                if (moved != null && currentStale) {
                    ptrSource = lay.key();
                    ptrId = moved;
                    velValid = false;
                    lastChangeNs = 0L;
                    Glyph g = findSingle(lay.visible(), ptrId);
                    if (g != null) {
                        measure(g.center() - (lay.width() / 2f + KuzniaConfig.targetOffsetPx), now);
                        ptrLastSeen = now;
                        ptrMeasured = true;
                    }
                    AutoKuzniaClient.LOGGER.info("[AutoKuznia] Wykryto wskaźnik: {} w {}", ptrId, ptrSource);
                }
            }
        }

        prevVisible.clear();
        prevVisible.putAll(nextPrev);
        kuzniaVisible = kw;

        if (ptrId != null && !ptrMeasured && now - ptrLastSeen > 3_000_000_000L) {
            ptrId = null;
            ptrSource = null;
            velValid = false;
        }
    }

    private static Glyph findSingle(List<Glyph> glyphs, String id) {
        Glyph found = null;
        for (Glyph g : glyphs) {
            if (g.id().equals(id)) {
                if (found != null) return null; // więcej niż jeden – niejednoznaczne
                found = g;
            }
        }
        return found;
    }

    /** Zwraca id znaku, który jako jedyny się przesunął (reszta panelu stoi). */
    private static String detectMovingGlyph(List<Glyph> prev, List<Glyph> cur) {
        Map<String, List<Float>> a = group(prev);
        Map<String, List<Float>> b = group(cur);
        String moved = null;
        int stable = 0;
        for (Map.Entry<String, List<Float>> e : b.entrySet()) {
            List<Float> pa = a.get(e.getKey());
            if (pa == null) continue;
            List<Float> pb = e.getValue();
            if (pa.size() != pb.size()) continue;
            boolean same = true;
            for (int i = 0; i < pa.size(); i++) {
                if (Math.abs(pa.get(i) - pb.get(i)) > 0.25f) { same = false; break; }
            }
            if (same) { stable += pb.size(); continue; }
            if (pb.size() != 1) return null; // rusza się coś wielokrotnego – to raczej zmiana układu
            if (moved != null) return null;  // rusza się więcej niż jeden znak
            moved = e.getKey();
        }
        return (moved != null && stable >= 3) ? moved : null;
    }

    private static Map<String, List<Float>> group(List<Glyph> glyphs) {
        Map<String, List<Float>> m = new HashMap<>();
        for (Glyph g : glyphs) m.computeIfAbsent(g.id(), k -> new ArrayList<>()).add(g.x());
        return m;
    }

    private void measure(float err, long now) {
        if (lastChangeNs != 0L && Math.abs(err - lastErr) < 0.01f) return; // bez zmian
        if (lastChangeNs == 0L) {
            lastErr = err;
            lastChangeNs = now;
            velValid = false;
            return;
        }
        float dtMs = (now - lastChangeNs) / 1_000_000f;
        float vNew = dtMs > 0.5f ? (err - lastErr) / dtMs : 0f;
        if (dtMs > 200f || dtMs <= 0.5f) {
            velValid = false;
        } else if (velValid && Math.signum(vNew) == Math.signum(vel)) {
            vel = vel * 0.5f + vNew * 0.5f;
        } else {
            vel = vNew;
            velValid = true;
        }
        lastErr = err;
        lastChangeNs = now;
    }

    /** Przewidywany błąd (px) za {@code msAhead} ms od teraz. */
    public float predict(long nowNs, float msAhead) {
        float age = (nowNs - lastChangeNs) / 1_000_000f;
        return lastErr + vel * (age + msAhead);
    }

    // ---------------------------------------------------------------------------------
    // Debug
    // ---------------------------------------------------------------------------------

    public List<String> debugDump(MinecraftClient mc) {
        List<String> lines = new ArrayList<>();
        Map<String, Text> sources = collectSources(mc);
        lines.add("Źródła tekstu: " + sources.size() + " | wskaźnik: " + (ptrId == null ? "brak" : ptrId + " w " + ptrSource));
        for (Map.Entry<String, Text> e : sources.entrySet()) {
            Layout lay = layout(mc, e.getKey(), e.getValue());
            lines.add("== " + lay.key() + " (szer. " + String.format(Locale.ROOT, "%.1f", lay.width()) + ") \"" + lay.plain() + "\"");
            StringBuilder sb = new StringBuilder();
            for (Glyph g : lay.all()) {
                boolean vis = lay.visible().contains(g);
                sb.append(String.format(Locale.ROOT, "U+%04X[%s] x=%.1f a=%.1f%s; ",
                        g.cp(), g.font(), g.x(), g.adv(), vis ? "" : " (puste)"));
            }
            lines.add(sb.toString());
        }
        return lines;
    }
}
