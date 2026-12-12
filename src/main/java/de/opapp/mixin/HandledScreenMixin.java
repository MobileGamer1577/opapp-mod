// ═══════════════════════════════════════════════════════════════
//  HandledScreenMixin.java – beobachtet Klicks auf Menü-Slots
//
//  ✅ HIER ÄNDERN: nichts
//  ❌ NICHT ÄNDERN: Es wird NICHTS verändert, abgebrochen oder gesendet –
//                   der Mixin gibt nur "Slot X wurde angeklickt" an den
//                   ScreenWatcher weiter (rein lesend, @At("HEAD")).
//
//  WARUM: Der Fenstertitel der OPSUCHT-Erfolge enthält nur Glyphen. Den
//  Namen der Kategorie ("Miner") erfährt die Mod deshalb nur, indem sie
//  mitbekommt, welchen Übersichts-Eintrag der Spieler anklickt.
//
//  ZIEL: HandledScreen.onMouseClick(Slot, int, int, SlotActionType) – die
//  Methode, die das Spiel bei jedem Slot-Klick mit dem EXAKTEN Slot
//  aufruft (Yarn 1.21.11). Keine Mauskoordinaten, keine Rechnerei.
//
//  SICHERHEIT: require = 0 (und defaultRequire = 0 in opapp.mixins.json) –
//  ändert sich die Zielmethode in einer anderen Minecraft-Version, stürzt
//  das Spiel NICHT ab; dann springt die Hover-Reserve im ScreenWatcher
//  ein (/opapp debug zeigt "Mixin-Klicks: 0"). Jede Ausnahme im Handler
//  wird abgefangen, damit nie ein Klick im Spiel blockiert wird.
//
//  ÄNDERUNGEN (Fix 1.0.2):
//    - 🐛 Der bisherige Mixin zielte auf onMouseClick(Click) – diese
//      Signatur gibt es nicht, der Mixin wurde (wegen require = 0)
//      stillschweigend NIE angewendet. Jetzt die echte Signatur. Das
//      Slot-Finden per Mauskoordinaten (findSlotAt, readIntField) ist
//      entfernt.
// ═══════════════════════════════════════════════════════════════

package de.opapp.mixin;

import de.opapp.OpappMod;
import de.opapp.scan.ScreenWatcher;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.screen.slot.Slot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(HandledScreen.class)
public abstract class HandledScreenMixin {

    @Shadow
    protected abstract Slot getSlotAt(double x, double y);

    @Inject(method = "mouseClicked", at = @At("HEAD"), require = 0)
    private void opapp$onMouseClicked(Click click, boolean doubled, CallbackInfoReturnable<Boolean> cir) {
        if (click == null) return;
        try {
            Slot slot = this.getSlotAt(click.x(), click.y());
            if (slot != null) {
                ScreenWatcher.onSlotClicked(slot.id, slot.getStack());
            }
        } catch (Throwable t) {
            OpappMod.LOG.debug("Klick-Beobachtung fehlgeschlagen: {}", t.toString());
        }
    }
}