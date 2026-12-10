// ═══════════════════════════════════════════════════════════════
//  ScreenWatcher.java – liest geöffnete OPSUCHT-Menüs passiv aus
//
//  ✅ HIER ÄNDERN: Zeitkonstanten unten (Prüf-Intervall, Wartezeiten)
//  ❌ NICHT ÄNDERN: Es wird NIE geklickt und kein Paket gesendet – die
//                   Mod liest nur, was der Server ohnehin schon geschickt
//                   hat (und beobachtet, worauf DU klickst). Kein Zugriff
//                   aus dem Render-Thread (nur Tick bzw. Klick-Event).
//
//  MENÜ-ABFOLGE (aus den Debug-Dateien):
//    /erfolge → Hub → "Aufgaben" → Kategorien-Übersicht → Kategorie
//    (Aufgaben-Seiten). ALLE Fenstertitel sind reine Glyphen, auch die
//    der Aufgaben-Seiten – die Kategorie steckt nur im Klick.
//
//  SITZUNG:
//    Start  - Spieler tippt einen Menü-Befehl (/erfolge, /a …) oder ein
//             Container-Fenster hat einen passenden Titel
//    Lauf   - solange ein Container-Fenster offen ist, wird alle paar
//             Ticks geprüft, ob sich der Inhalt geändert hat
//    Ende   - kein Container-Fenster mehr für SESSION_GRACE_TICKS Ticks
//             (= Menü geschlossen, E/Esc) → alle gesammelten Aufgaben
//             werden in EINEM asynchronen Request gesendet
//
//  KATEGORIE (Fix 1.0.2 – komplett neu):
//    Die Kategorie wird NUR beim Wechsel von einer anderen Seite auf eine
//    Aufgaben-Seite ermittelt (Übersicht/Hub → Aufgaben). Beim Umblättern
//    zwischen Aufgaben-Seiten bleibt sie unverändert. Ermittelt wird sie
//    vom CategoryResolver in drei Stufen (Klick, Hover, eindeutig) und
//    GEPRÜFT: Passt die Seite nicht zu den Zahlen der Übersicht ("Miner:
//    43 Aufgaben"), wird der Hinweis verworfen. Bleibt die Kategorie
//    unbekannt, wird die Seite NICHT gesammelt (lieber nichts als falsch).
//    - Klick:  HandledScreenMixin meldet den exakten Slot aus dem Spiel
//              (keine Koordinaten-Rechnerei, kein Polling).
//    - Hover:  Reserve – solange die Übersicht offen ist, wird jeden 2.
//              Tick gemerkt, über welchem Eintrag die Maus liegt.
//
//  SEITEN: Die Seitennummer innerhalb einer Kategorie wird am INHALT
//  erkannt (gleiche Aufgaben-Namen = gleiche Seite, neue Namen = nächste
//  Seite) – unabhängig davon, wie OPSUCHT das Blättern umsetzt. Sie dient
//  nur der Sortier-Nummer (Seite × 60 + Slot).
//
//  PERFORMANCE: Ohne Sitzung kostet ein Tick nur einen Vergleich. Mit
//  Sitzung wird nur alle INSPECT_EVERY_TICKS Ticks ein Menü mit höchstens
//  54 Slots gelesen – kein Rendering, keine Allokation pro Frame.
//
//  DEBUG: Die letzten MAX_DUMPS gelesenen Seiten werden als Text
//  vorgehalten und mit /opapp debug in config/opapp-debug.txt geschrieben
//  (inkl. Zustand und Begründung der Kategorie-Entscheidung). Mit
//  /opapp debug live wird die Datei bei jeder neuen Seite automatisch
//  (asynchron) aktualisiert – auch im offenen Menü.
//
//  ÄNDERUNGEN (Erfolge-Update):
//    - NEU: Datei.
//
//  ÄNDERUNGEN (Fix 1.0.1):
//    - Kategorie nicht mehr aus dem Titel (nur Glyphen); TextClean.
//
//  ÄNDERUNGEN (Fix 1.0.2):
//    - 🐛 Die Kategorie wurde über Mauskoordinaten und Polling von
//      glfwGetMouseButton (20×/s) bestimmt – kurze Klicks gingen
//      verloren, die Koordinaten-Rechnung traf oft den Nachbar-Slot
//      (z.B. "Erfahrungssammler" statt "Miner"). Jetzt: exakter Slot
//      vom Mixin + Hover-Reserve + Prüfung gegen die Übersicht.
//    - Kategorie wird nur noch beim Seitenartwechsel bestimmt, nicht bei
//      jedem Blättern. Seitennummer aus dem Inhalt statt aus Klicks.
//    - Debug zeigt Übersicht, Hinweise und Entscheidung.
// ═══════════════════════════════════════════════════════════════

package de.opapp.scan;

import de.opapp.OpappMod;
import de.opapp.config.OpappConfig;
import de.opapp.net.OpappApi;
import de.opapp.track.BlockCounter;
import de.opapp.track.ProgressStore;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

public final class ScreenWatcher {

    /** ✅ HIER ÄNDERN: alle wie viele Ticks (20 = 1 s) der Inhalt geprüft wird. */
    private static final int INSPECT_EVERY_TICKS = 4;

    /** Alle wie viele Ticks in der Übersicht die Hover-Reserve aktualisiert wird. */
    private static final int HOVER_EVERY_TICKS = 2;

    /** Ein Klick-Hinweis gilt so lange (20 s), danach wird er ignoriert. */
    private static final int HINT_MAX_AGE_TICKS = 400;

    /** Kein Container mehr so lange → Menü gilt als geschlossen (Klick in eine Kategorie
     *  ersetzt das Fenster kurz – 40 Ticks = 2 s Toleranz). */
    private static final int SESSION_GRACE_TICKS = 40;

    /** Befehl getippt, aber so lange kein Menü erschienen → Sitzung verwerfen (5 s). */
    private static final int SESSION_START_TIMEOUT_TICKS = 100;

    /** Auto-Start-Prüfung (Titel) nur alle X Ticks. */
    private static final int AUTOSTART_CHECK_TICKS = 10;

    /** Wie viele zuletzt gelesene Seiten das Debug-Protokoll behält. */
    private static final int MAX_DUMPS = 8;

    /** Brücke für den HandledScreenMixin (statisch, weil Mixins keine Instanz kennen). */
    private static volatile ScreenWatcher instance;

    /** Das Feld "hovered/focusedSlot" des HandledScreen (einmal gesucht, dann gemerkt). */
    private static Field focusedSlotField;
    private static boolean focusedSlotSearched;

    private final OpappConfig config;
    private final OpappApi api;
    private final ProgressStore store;
    private final CategoryResolver resolver = new CategoryResolver();

    private MenuScanner scanner;          // null = keine Sitzung
    private long tick;
    private long sessionStartTick;
    private long lastContainerTick;
    private boolean containerSeen;
    private int lastHash;

    // ─ Kategorie / Seite ─
    private MenuScanner.PageKind lastKind;   // letzte NICHT leere Seitenart
    private String category;                 // null = (noch) unbekannt
    private int page;                        // 0 = erste Seite
    private boolean warnedNoCategory;
    private int mixinClicks;                 // zeigt in /opapp debug, ob der Mixin greift
    private String lastDecision = "";

    /** Je Kategorie die Namensmengen der bisher gesehenen Seiten (→ Seitennummer). */
    private final Map<String, List<Set<String>>> pageSets = new HashMap<>();

    /** Während der Sitzung gesammelte Aufgaben (Schlüssel → Aufgabe). */
    private final Map<String, TaskEntry> pending = new LinkedHashMap<>();
    private String pendingMenu = "";

    private final Deque<String> dumps = new ArrayDeque<>();
    private String lastSummary = "";

    public ScreenWatcher(OpappApi api, ProgressStore store, OpappConfig config) {
        this.api = api;
        this.store = store;
        this.config = config;
    }

    public void register() {
        instance = this;
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientSendMessageEvents.COMMAND.register(this::onCommand);
    }

    // ═══════════════════════════════════════════════════════════
    //  Events
    // ═══════════════════════════════════════════════════════════

    /** Befehl ohne führenden "/" – z.B. "erfolge" oder "a". */
    private void onCommand(String command) {
        String root = command.trim().split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        MenuScanner found = MenuScannerRegistry.findByCommand(root);
        if (found != null) startSession(found);
    }

    private void onTick(MinecraftClient client) {
        tick++;

        Screen screen = client.currentScreen;
        GenericContainerScreen container = screen instanceof GenericContainerScreen g ? g : null;

        // ─ Keine Sitzung: höchstens gelegentlich den Titel prüfen ─
        if (scanner == null) {
            if (container != null && tick % AUTOSTART_CHECK_TICKS == 0) {
                MenuScanner found = MenuScannerRegistry
                        .findByTitle(TextClean.clean(container.getTitle().getString()));
                if (found != null) startSession(found);
            }
            return;
        }

        // ─ Sitzung läuft ─
        if (container != null) {
            containerSeen = true;
            lastContainerTick = tick;
            if (lastKind == MenuScanner.PageKind.OVERVIEW && tick % HOVER_EVERY_TICKS == 0) {
                trackHover(container);
            }
            if (tick % INSPECT_EVERY_TICKS == 0) inspect(container);
        } else if (containerSeen) {
            if (tick - lastContainerTick > SESSION_GRACE_TICKS) endSession();
        } else if (tick - sessionStartTick > SESSION_START_TIMEOUT_TICKS) {
            scanner = null; // Befehl hat kein Menü geöffnet
        }
    }

    /** Wird vom HandledScreenMixin bei JEDEM Klick auf einen Slot aufgerufen (Client-Thread). */
    public static void onSlotClicked(int slotId, ItemStack stack) {
        ScreenWatcher watcher = instance;
        if (watcher != null) watcher.handleClick(slotId, stack);
    }

    private void handleClick(int slotId, ItemStack stack) {
        if (scanner == null || stack == null || stack.isEmpty()) return;

        Screen screen = MinecraftClient.getInstance().currentScreen;
        if (!(screen instanceof GenericContainerScreen container)) return;

        // Nur Slots des Menüs, nicht die des Spieler-Inventars darunter.
        int menuSlots = container.getScreenHandler().getRows() * 9;
        if (slotId < 0 || slotId >= menuSlots) return;

        mixinClicks++;
        MenuScanner.ClickAction action = scanner.classifyClick(toSlotData(slotId, stack));
        if (action.kind() == MenuScanner.ClickKind.OPEN_CATEGORY) {
            resolver.setClickHint(action.category(), tick);
        }
    }

    /** Reserve: merkt sich, über welchem Übersichts-Eintrag die Maus zuletzt lag. */
    private void trackHover(GenericContainerScreen container) {
        Slot slot = readFocusedSlot(container);
        if (slot == null || !slot.hasStack()) return;

        int menuSlots = container.getScreenHandler().getRows() * 9;
        if (slot.id < 0 || slot.id >= menuSlots) return;

        MenuScanner.ClickAction action = scanner.classifyClick(toSlotData(slot.id, slot.getStack()));
        if (action.kind() == MenuScanner.ClickKind.OPEN_CATEGORY) {
            resolver.setHoverHint(action.category());
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Sitzung
    // ═══════════════════════════════════════════════════════════

    private void startSession(MenuScanner newScanner) {
        if (scanner != null && scanner != newScanner) flushPending(); // anderes Menü: altes erst senden
        scanner = newScanner;
        sessionStartTick = tick;
        containerSeen = false;
        lastHash = 0;
        resetNavigation();
    }

    private void endSession() {
        scanner = null;
        containerSeen = false;
        flushPending();
        resetNavigation();
    }

    private void resetNavigation() {
        lastKind = null;
        category = null;
        page = 0;
        warnedNoCategory = false;
        resolver.clearHints();
    }

    /**
     * Sendet alle gesammelten Aufgaben (asynchron) – beim Schließen des
     * Menüs und beim Ausloggen. Ist nichts gesammelt (z.B. nur die
     * Übersicht gesehen), passiert bewusst NICHTS: kein Request, keine
     * "0 Aufgaben"-Meldung.
     */
    public void flushPending() {
        if (pending.isEmpty()) return;
        List<TaskEntry> entries = new ArrayList<>(pending.values());
        String menu = pendingMenu;
        pending.clear();
        if (!api.isLinked()) return; // ohne Verknüpfung nichts senden
        api.syncAsync(menu, entries, true);
    }

    // ═══════════════════════════════════════════════════════════
    //  Auslesen
    // ═══════════════════════════════════════════════════════════

    private void inspect(GenericContainerScreen container) {
        String rawTitle = container.getTitle().getString();
        String title = TextClean.clean(rawTitle);
        List<MenuScanner.SlotData> slots = readSlots(container.getScreenHandler());

        // Unverändert seit dem letzten Mal? Dann nichts tun.
        int hash = Objects.hash(title, slots);
        if (hash == lastHash) return;
        lastHash = hash;

        MenuScanner.PageKind kind = scanner.classify(slots);
        List<TaskEntry> entries = null;
        String note;

        switch (kind) {
            case OVERVIEW -> {
                // Übersicht merken (Zahlen für die Prüfung) und Kategorie vergessen.
                resolver.updateOverview(scanner.scanOverview(slots));
                category = null;
                page = 0;
                note = "Kategorien-Übersicht (" + resolver.overviewSize()
                        + " Kategorien bekannt, wird nicht gesendet)";
            }
            case TASKS -> {
                // Aufgaben der Seite OHNE Kategorie lesen – dient der Prüfung.
                List<TaskEntry> probe = scanner.scanTasks("", 0, slots);

                // Kategorie nur bestimmen, wenn wir NICHT schon in einer Kategorie
                // blättern (lastKind == TASKS) bzw. wenn sie noch unbekannt ist.
                if (lastKind != MenuScanner.PageKind.TASKS || category == null) {
                    CategoryResolver.Decision decision =
                            resolver.resolve(probe, tick, HINT_MAX_AGE_TICKS);
                    category = decision.category();
                    lastDecision = decision.reason();
                }

                if (category == null) {
                    note = "Aufgaben-Seite, aber Kategorie unbekannt – NICHT gesammelt ("
                            + lastDecision + ")";
                    warnNoCategory();
                } else {
                    page = pageIndexFor(category, probe);
                    entries = scanner.scanTasks(category, page, slots);
                    collect(entries);
                    resolver.accept(category, probe);
                    note = "Kategorie \"" + category + "\", Seite " + (page + 1) + ": "
                            + entries.size() + " Aufgaben erkannt (" + lastDecision + ")";
                }
            }
            default -> note = "keine Aufgaben erkannt (leer oder Ladezustand)";
        }

        // Leere Zwischenzustände (Fenster öffnet, Items fehlen noch) dürfen den
        // Seitenart-Wechsel nicht verfälschen.
        if (kind != MenuScanner.PageKind.EMPTY) lastKind = kind;

        lastSummary = "Titel \"" + title + "\": " + note;
        addDump(buildDump(rawTitle, title, slots, kind, entries, note));
        if (config.debugLive) writeDebugFileAsync();
    }

    /**
     * Seitennummer innerhalb der Kategorie, erkannt am INHALT: teilt die Seite
     * Aufgaben-Namen mit einer bekannten Seite, ist es dieselbe; sonst ist es
     * die nächste neue Seite.
     */
    private int pageIndexFor(String cat, List<TaskEntry> probe) {
        Set<String> names = new HashSet<>();
        for (TaskEntry t : probe) names.add(t.name().toLowerCase(Locale.ROOT));

        List<Set<String>> sets = pageSets.computeIfAbsent(cat.toLowerCase(Locale.ROOT), k -> new ArrayList<>());
        for (int i = 0; i < sets.size(); i++) {
            if (!Collections.disjoint(sets.get(i), names)) {
                sets.get(i).addAll(names);
                return i;
            }
        }
        sets.add(new HashSet<>(names));
        return sets.size() - 1;
    }

    private void collect(List<TaskEntry> entries) {
        pendingMenu = scanner.menuId();
        for (TaskEntry entry : entries) {
            TaskEntry fixed = withKnownGoal(entry);
            pending.put(fixed.key(), fixed);
            store.applyScan(fixed, BlockCounter.resolveBlocks(fixed));
        }
    }

    private void warnNoCategory() {
        if (warnedNoCategory) return;
        warnedNoCategory = true;
        OpappMod.chat("Kategorie nicht sicher erkannt – diese Seite wird nicht gesendet. Öffne die "
                + "Kategorie bitte über /erfolge → Aufgaben → Kategorie anklicken.", Formatting.YELLOW);
    }

    /**
     * Erledigte Aufgaben liefern in der Lore manchmal nur "abgeschlossen"
     * ohne Zielwert (dann Ziel = 1). Ist das echte Ziel schon aus einem
     * früheren Scan bekannt, wird es wieder eingesetzt – sonst würde das
     * Ziel im Katalog fälschlich auf 1 gesetzt.
     */
    private TaskEntry withKnownGoal(TaskEntry entry) {
        if (!entry.done() || entry.goal() != 1) return entry;
        Long known = store.knownGoal(entry.key());
        return known != null && known > 1 ? entry.withGoal(known) : entry;
    }

    private static List<MenuScanner.SlotData> readSlots(GenericContainerScreenHandler handler) {
        int size = Math.min(handler.getRows() * 9, handler.slots.size());
        List<MenuScanner.SlotData> slots = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            ItemStack stack = handler.slots.get(i).getStack();
            if (stack.isEmpty()) continue;
            slots.add(toSlotData(i, stack));
        }
        return slots;
    }

    private static MenuScanner.SlotData toSlotData(int index, ItemStack stack) {
        return new MenuScanner.SlotData(
                index,
                TextClean.clean(stack.getName().getString()),
                readLore(stack),
                Registries.ITEM.getId(stack.getItem()).getPath());
    }

    private static List<String> readLore(ItemStack stack) {
        LoreComponent lore = stack.get(DataComponentTypes.LORE);
        if (lore == null) return List.of();
        List<String> lines = new ArrayList<>();
        for (Text line : lore.lines()) lines.add(TextClean.clean(line.getString()));
        return lines;
    }

    // ═══════════════════════════════════════════════════════════
    //  Hover-Reserve: Feld "focusedSlot" per Reflection lesen
    // ═══════════════════════════════════════════════════════════

    /**
     * Liest den Slot unter der Maus. Der Feldname hängt von der Umgebung ab
     * (Yarn "focusedSlot", Mojang "hoveredSlot", im fertigen Spiel
     * Intermediary "field_2787") – alle werden probiert, das Ergebnis wird
     * gemerkt. Schlägt alles fehl, ist die Reserve einfach inaktiv.
     */
    private static Slot readFocusedSlot(Object screen) {
        if (!focusedSlotSearched) {
            focusedSlotSearched = true;
            focusedSlotField = findFocusedSlotField(screen.getClass());
            if (focusedSlotField == null) {
                OpappMod.LOG.warn("Hover-Reserve inaktiv: Feld für den Slot unter der Maus nicht gefunden.");
            }
        }
        if (focusedSlotField == null) return null;
        try {
            Object value = focusedSlotField.get(screen);
            return value instanceof Slot slot ? slot : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static Field findFocusedSlotField(Class<?> start) {
        for (String name : new String[]{"focusedSlot", "hoveredSlot", "field_2787"}) {
            for (Class<?> c = start; c != null; c = c.getSuperclass()) {
                try {
                    Field f = c.getDeclaredField(name);
                    if (Slot.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        return f;
                    }
                } catch (Exception ignored) {
                    // nächste Klasse / nächster Name
                }
            }
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════
    //  Debug
    // ═══════════════════════════════════════════════════════════

    /** true, sobald mindestens eine Seite gelesen wurde. */
    public boolean hasDebugData() {
        return !dumps.isEmpty();
    }

    /** Kurzfassung der zuletzt gelesenen Seite. */
    public String lastSummary() {
        return lastSummary;
    }

    /** Ein Satz zum aktuellen Zustand (für den Chat). */
    public String stateSummary() {
        return "Sitzung: " + (scanner != null ? "aktiv" : "aus")
                + " · Kategorie: " + (category != null ? category + " (Seite " + (page + 1) + ")" : "unbekannt")
                + " · gesammelt: " + pending.size()
                + " · erkannt gesamt: " + store.size()
                + " · Übersicht: " + resolver.overviewSize() + " Kategorien"
                + " · Klick-Hinweis: " + orDash(resolver.clickHint())
                + " · Hover-Hinweis: " + orDash(resolver.hoverHint())
                + " · Mixin-Klicks: " + mixinClicks
                + " · Entscheidung: " + (lastDecision.isEmpty() ? "–" : lastDecision);
    }

    private static String orDash(String s) {
        return s == null ? "–" : s;
    }

    /** Vollständiger Debug-Text: Zustand + die letzten Seiten (älteste zuerst). */
    public String debugReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("OPAPP Debug – ")
                .append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")))
                .append(" – Mod ").append(OpappMod.VERSION).append('\n');
        sb.append("Verbunden: ").append(api.isLinked() ? "ja" : "nein").append('\n');
        sb.append(stateSummary()).append('\n');
        sb.append("Hover-Reserve: ").append(focusedSlotSearched
                ? (focusedSlotField != null ? "aktiv (Feld " + focusedSlotField.getName() + ")" : "inaktiv")
                : "noch nicht benutzt").append('\n');
        sb.append("Seiten im Protokoll: ").append(dumps.size()).append(" (max. ").append(MAX_DUMPS).append(")\n");
        for (String dump : dumps) {
            sb.append("\n════════════════════════════════════════\n").append(dump);
        }
        return sb.toString();
    }

    /** Schreibt config/opapp-debug.txt (blockierend, nur für /opapp debug). */
    public Path writeDebugFile() throws IOException {
        Path file = debugFile();
        Files.writeString(file, debugReport(), StandardCharsets.UTF_8);
        return file;
    }

    private void writeDebugFileAsync() {
        String report = debugReport();
        Path file = debugFile();
        CompletableFuture.runAsync(() -> {
            try {
                Files.writeString(file, report, StandardCharsets.UTF_8);
            } catch (IOException e) {
                OpappMod.LOG.warn("Live-Debug-Datei konnte nicht geschrieben werden: {}", e.toString());
            }
        });
    }

    private static Path debugFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("opapp-debug.txt");
    }

    private void addDump(String dump) {
        dumps.addLast(dump);
        while (dumps.size() > MAX_DUMPS) dumps.removeFirst();
    }

    private String buildDump(String rawTitle, String title, List<MenuScanner.SlotData> slots,
                             MenuScanner.PageKind kind, List<TaskEntry> entries, String note) {
        StringBuilder sb = new StringBuilder();
        sb.append("Zeit: ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))).append('\n');
        sb.append("Fenstertitel (bereinigt): \"").append(title).append("\"\n");
        sb.append("Fenstertitel (roh, Unicode): ").append(TextClean.codePoints(rawTitle)).append('\n');
        sb.append("Seitentyp: ").append(kind).append('\n');
        sb.append("Kategorie: ").append(category != null ? category : "(unbekannt)")
                .append(" · Seite ").append(page + 1).append('\n');
        sb.append("Ergebnis: ").append(note).append('\n');
        sb.append("Belegte Slots: ").append(slots.size()).append("\n\n");

        for (MenuScanner.SlotData slot : slots) {
            sb.append('[').append(slot.index()).append("] ").append(slot.name())
                    .append("  (Item: ").append(slot.item()).append(")\n");
            for (String line : slot.lore()) sb.append("      | ").append(line).append('\n');

            TaskEntry match = null;
            if (entries != null) {
                int order = MenuScanner.sortOrder(page, slot.index());
                for (TaskEntry e : entries) {
                    if (e.slot() == order && e.name().equalsIgnoreCase(slot.name().replaceAll("^[^\\p{L}\\p{N}]+", ""))) {
                        match = e;
                        break;
                    }
                }
            }
            if (match != null) {
                sb.append("      → Aufgabe: ").append(match.category()).append(" / ").append(match.name())
                        .append("  ").append(match.progress()).append('/').append(match.goal())
                        .append(match.done() ? "  (erledigt)" : "  (offen)")
                        .append("  Blöcke: ").append(BlockCounter.resolveBlocks(match)).append('\n');
            } else {
                sb.append("      → ignoriert\n");
            }
        }
        return sb.toString();
    }
}
