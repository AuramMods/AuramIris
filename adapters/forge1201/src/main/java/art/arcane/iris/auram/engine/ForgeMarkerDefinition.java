package art.arcane.iris.auram.engine;

import art.arcane.iris.pack.validation.CompatAction;
import art.arcane.iris.pack.validation.CompatFinding;
import art.arcane.iris.pack.validation.CompatRegistry;
import art.arcane.iris.pack.validation.CompatStatus;
import art.arcane.iris.pack.validation.ContentGate;
import art.arcane.iris.pack.validation.KeyStatus;
import art.arcane.iris.world.entity.IrisEntity;
import art.arcane.iris.world.loot.IrisLoot;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Locale;

/** The normal compatibility walk would otherwise discard the entire slot, including its rarity. */
final class ForgeMarkerDefinition extends IrisEntity {
    @Override
    public CompatStatus evaluateCompat(ContentGate gate) {
        var originals = new IdentityHashMap<IrisLoot, String>();
        var substitutions = new ArrayList<CompatFinding>();
        try {
            for (var slot : new IrisLoot[]{getHelmet(), getChestplate(), getLeggings(), getBoots(), getMainHand(), getOffHand()}) {
                if (slot == null || slot.getTypeKey() == null) continue;
                var key = ResourceLocation.tryParse(slot.getTypeKey().trim().toLowerCase(Locale.ROOT).replace(' ', '_'));
                if (key == null || gate.item(key.toString()) != KeyStatus.MISSING) continue;
                var replacement = ForgeIrisLoot.select(key, BuiltInRegistries.ITEM::containsKey);
                if (replacement == null || replacement.equals(key)
                        || gate.item(replacement.toString()) != KeyStatus.PRESENT) continue;
                originals.put(slot, slot.getTypeKey());
                slot.setType(replacement.toString());
                substitutions.add(new CompatFinding(CompatRegistry.ITEM, key.toString(), CompatAction.SUBSTITUTED,
                        "entity", getLoadKey(), "equipment " + replacement));
            }
            var result = super.evaluateCompat(gate);
            if (substitutions.isEmpty()) return result;
            gate.report().recordAll(substitutions);
            substitutions.addAll(result.reasons());
            return new CompatStatus(result.excluded(), substitutions);
        } finally {
            // Only validation sees the substitute. The live stack translator selects the actual item.
            originals.forEach(IrisLoot::setType);
        }
    }
}
