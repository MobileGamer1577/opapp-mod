// ═══════════════════════════════════════════════════════════════
//  CategoryResolver.java – welche Kategorie ist gerade geöffnet?
//
//  ✅ HIER ÄNDERN: DONE_TOLERANCE (Toleranz bei "erledigt")
//  ❌ NICHT ÄNDERN: Reihenfolge in resolve() (Klick → Hover → eindeutig)
//                   und die Prüfung fits() – sie verhindert, dass eine
//                   falsch erkannte Kategorie in der Datenbank landet
//
//  PROBLEM: Der Fenstertitel der Aufgaben-Seiten besteht nur aus Glyphen
//  und ist für ALLE Kategorien gleich. Die Kategorie steckt nur im
//  Übersichts-Eintrag, den der Spieler angeklickt hat ("Miner").
//
//  LÖSUNG IN DREI STUFEN (die erste, die zur Seite PASST, gewinnt):
//    1. Klick-Hinweis  – exakter Slot aus dem Spiel (HandledScreenMixin)
//    2. Hover-Hinweis  – welcher Übersichts-Eintrag zuletzt unter der Maus
//                        lag, bevor die Aufgaben-Seite erschien (Reserve,
//                        falls der Mixin nicht greift)
//    3. Eindeutig aus der Übersicht – nur EINE Kategorie passt zu Anzahl,
//                        erledigten Aufgaben und Icon der Seite
//
//  PRÜFUNG (fits): Die Übersicht kennt je Kategorie "N von M abgeschlossen".
//  Ein Hinweis wird nur akzeptiert, wenn
//    - die bisher gesehenen Aufgaben dieser Kategorie + die der neuen Seite
//      zusammen höchstens M ergeben UND
//    - die erledigten Aufgaben der Seite höchstens N (+ Toleranz) sind.
//  Beispiel: Eine Seite mit 28 Aufgaben passt NIE zu "Erfahrungssammler"
//  (4 Aufgaben) – ein Fehltreffer fliegt sofort auf.
//
//  Reine Logik ohne Minecraft-Klassen.
//
//  ÄNDERUNGEN (Fix 1.0.2):
//    - NEU: Datei.
// ═══════════════════════════════════════════════════════════════

package de.opapp.scan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class CategoryResolver {

    /** Seit dem letzten Blick in die Übersicht können Aufgaben fertig geworden sein. */
    private static final long DONE_TOLERANCE = 3;

    /**
     * @param category Name der Kategorie oder null (nicht ermittelt)
     * @param reason   kurze Begründung für /opapp debug
     */
    public record Decision(String category, String reason) {
        public boolean resolved() {
            return category != null;
        }
    }

    /** Kategorien aus der Übersicht (Schlüssel = Name klein). */
    private final Map<String, MenuScanner.OverviewEntry> overview = new LinkedHashMap<>();

    /** Bereits gesehene Aufgaben je Kategorie (Schlüssel = Name klein). */
    private final Map<String, Set<String>> known = new HashMap<>();

    private String clickHint;
    private long clickTick;
    private String hoverHint;

    // ── Eingaben ─────────────────────────────────────────────

    /** Übernimmt die Kategorien einer Übersichts-Seite (mehrere Seiten ergänzen sich). */
    public void updateOverview(List<MenuScanner.OverviewEntry> entries) {
        for (MenuScanner.OverviewEntry e : entries) overview.put(key(e.name()), e);
    }

    /** Exakter Klick auf einen Übersichts-Eintrag. */
    public void setClickHint(String name, long tick) {
        clickHint = name;
        clickTick = tick;
    }

    /** Eintrag, über dem die Maus zuletzt lag. */
    public void setHoverHint(String name) {
        hoverHint = name;
    }

    public void clearHints() {
        clickHint = null;
        hoverHint = null;
    }

    public String clickHint() {
        return clickHint;
    }

    public String hoverHint() {
        return hoverHint;
    }

    public int overviewSize() {
        return overview.size();
    }

    // ── Entscheidung ─────────────────────────────────────────

    /**
     * Ermittelt die Kategorie zu einer frisch geöffneten Aufgaben-Seite.
     *
     * @param page        die Aufgaben der Seite (Kategorie darin egal)
     * @param nowTick     aktueller Tick
     * @param maxHintAge  so alt (in Ticks) darf ein Klick-Hinweis höchstens sein
     */
    public Decision resolve(List<TaskEntry> page, long nowTick, long maxHintAge) {
        Set<String> names = new HashSet<>();
        Set<String> icons = new HashSet<>();
        long done = 0;
        for (TaskEntry t : page) {
            names.add(key(t.name()));
            if (t.icon() != null) icons.add(t.icon());
            if (t.done()) done++;
        }
        if (page.isEmpty()) return new Decision(null, "Seite noch leer");

        List<String> notes = new ArrayList<>();

        // 1) Klick (exakt)
        if (clickHint != null) {
            if (nowTick - clickTick <= maxHintAge) {
                Decision d = tryHint(clickHint, "Klick", names, done, notes);
                if (d != null) return d;
            } else {
                notes.add("Klick \"" + clickHint + "\" zu alt");
            }
        }

        // 2) Hover (Reserve)
        if (hoverHint != null) {
            Decision d = tryHint(hoverHint, "Hover", names, done, notes);
            if (d != null) return d;
        }

        // 3) Eindeutig aus der Übersicht
        List<MenuScanner.OverviewEntry> candidates = new ArrayList<>();
        for (MenuScanner.OverviewEntry o : overview.values()) {
            if (fits(o, names, done)) candidates.add(o);
        }
        if (candidates.size() > 1) {
            List<MenuScanner.OverviewEntry> byIcon = new ArrayList<>();
            for (MenuScanner.OverviewEntry o : candidates) {
                if (o.icon() != null && icons.contains(o.icon())) byIcon.add(o);
            }
            if (!byIcon.isEmpty()) candidates = byIcon;
        }
        if (candidates.size() == 1) {
            notes.add("eindeutig aus der Übersicht");
            return new Decision(candidates.get(0).name(), String.join("; ", notes));
        }
        notes.add(candidates.isEmpty()
                ? "keine Kategorie der Übersicht passt (" + overview.size() + " bekannt)"
                : "nicht eindeutig (" + candidates.size() + " Kandidaten)");
        return new Decision(null, String.join("; ", notes));
    }

    /** Merkt sich die Aufgaben der akzeptierten Seite und verbraucht die Hinweise. */
    public void accept(String category, List<TaskEntry> page) {
        Set<String> set = known.computeIfAbsent(key(category), k -> new HashSet<>());
        for (TaskEntry t : page) set.add(key(t.name()));
        clearHints();
    }

    // ── Hilfen ───────────────────────────────────────────────

    private Decision tryHint(String name, String source, Set<String> names, long done, List<String> notes) {
        MenuScanner.OverviewEntry o = overview.get(key(name));
        if (o == null) {
            // Übersicht dieser Kategorie nie gesehen → nicht prüfbar, dem Hinweis vertrauen.
            return new Decision(name, source + " \"" + name + "\" (Übersicht unbekannt, nicht prüfbar)");
        }
        if (fits(o, names, done)) {
            return new Decision(o.name(), source + " \"" + o.name() + "\" bestätigt ("
                    + o.total() + " Aufgaben, " + o.done() + " erledigt)");
        }
        notes.add(source + " \"" + name + "\" passt nicht (Seite: " + names.size()
                + " Aufgaben, " + done + " erledigt; Übersicht: " + o.total() + " / " + o.done() + ")");
        return null;
    }

    /** Passt die Seite zu dieser Kategorie der Übersicht? */
    private boolean fits(MenuScanner.OverviewEntry o, Set<String> names, long done) {
        Set<String> union = new HashSet<>(known.getOrDefault(key(o.name()), Set.of()));
        union.addAll(names);
        return union.size() <= o.total() && done <= o.done() + DONE_TOLERANCE;
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
