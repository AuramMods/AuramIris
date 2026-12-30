package art.arcane.iris.auram.client;

import art.arcane.iris.auram.studio.StudioExports.Export;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Run directly on the adapter smoke classpath. No Minecraft client or game is needed. */
public final class StudioSelectionSmoke {
    private StudioSelectionSmoke() {}

    public static void main(String[] args) {
        UUID owner = new UUID(0, 1);
        UUID other = new UUID(0, 2);
        String revision = "a".repeat(64);
        List<Export> source = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            // Intentionally identical visible prefixes and applied revision.
            source.add(new Export(revision, "%064x".formatted(i), i == 1023 ? Long.MIN_VALUE : i));
        }
        Export last = source.get(1023);
        String key = "studio-v2-" + last.fingerprint();
        var choices = new StudioSelection(owner, source);
        source.clear();
        check(choices.currentRow("overworld") == 0 && choices.at(0).isEmpty(), "auto-selected a revision");
        check(choices.currentRow(key) == 1024, "failed to restore exact fingerprint");
        check(choices.currentRow("studio-v2-" + revision) == -1, "used revision instead of fingerprint");
        check(choices.currentRow("studio-v2-" + last.fingerprint().substring(0, 12)) == -1, "matched short ID");
        check(choices.at(1024).orElseThrow().seed() == Long.MIN_VALUE, "lost signed preview seed");

        check(!StudioSelection.needsReset(Optional.empty(), false), "changed pilot");
        check(!StudioSelection.needsReset(Optional.of("overworld"), false), "changed bundled");
        check(!StudioSelection.needsReset(Optional.of(key), true), "lost live selection");
        check(StudioSelection.needsReset(Optional.of(key), false), "decoded key authorized import");

        var applied = new ArrayList<String>();
        Runnable bundled = () -> applied.add("overworld");
        BiConsumer<UUID, String> studio = (id, hash) -> applied.add(id + "/" + hash);
        check(!choices.confirm(1024, other, bundled, studio), "changed owner authorized import");
        check(!choices.confirm(1024, null, bundled, studio), "missing owner authorized import");
        check(applied.isEmpty(), "owner mismatch replaced the world");
        check(choices.confirm(1024, owner, bundled, studio), "explicit choice rejected");
        check(applied.equals(List.of(owner + "/" + last.fingerprint())), "wrong owner or export");

        // Reopening, browsing a different row and leaving without confirmation must do nothing.
        var reopened = new StudioSelection(owner, choices.exports());
        check(reopened.at(1).isPresent() && applied.size() == 1, "browsing committed a change");
        var missing = new StudioSelection(owner, List.of());
        check(missing.currentRow(key) == -1 && applied.size() == 1, "missing export silently reset");
        check(missing.confirm(0, owner, bundled, studio), "explicit reset rejected");
        check(applied.equals(List.of(owner + "/" + last.fingerprint(), "overworld")), "reset imported an export");
        check(new StudioSelection(other, List.of()).currentRow("overworld") == 0, "cross-screen selection");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
