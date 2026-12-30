package art.arcane.iris.auram.client;

import art.arcane.iris.auram.studio.StudioExports.Export;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Per-editor snapshot. Row zero is always the bundled pack, even if discovery failed. */
record StudioSelection(UUID owner, List<Export> exports) {
    private static final String PREFIX = "studio-v2-";

    StudioSelection {
        exports = List.copyOf(exports);
        if (owner == null && !exports.isEmpty()) throw new IllegalArgumentException("Missing export owner");
    }

    static boolean needsReset(Optional<String> pack, boolean requestedByOwner) {
        return !requestedByOwner && pack.filter(key -> key.startsWith(PREFIX)).isPresent();
    }

    // A missing previously selected export is different from an explicit choice of bundled.
    int currentRow(String pack) {
        if ("overworld".equals(pack)) return 0;
        for (int i = 0; i < exports.size(); i++) {
            if (pack.equals(PREFIX + exports.get(i).fingerprint())) return i + 1;
        }
        return -1;
    }

    Optional<Export> at(int row) {
        return row == 0 ? Optional.empty() : Optional.of(exports.get(row - 1));
    }

    boolean confirm(int row, UUID currentOwner, Runnable bundled, BiConsumer<UUID, String> studio) {
        if (row == 0) {
            bundled.run();
        } else {
            if (owner == null || !owner.equals(currentOwner)) return false;
            studio.accept(owner, at(row).orElseThrow().fingerprint());
        }
        return true;
    }
}
