package art.arcane.iris.generation.hydrology.grid;

import art.arcane.iris.generation.runtime.PreviewWork;

public interface HydrologyTerrainSource {
    default PreviewWork previewWork() {
        return null;
    }

    void sample(int[] xs, int[] zs, HydrologySampleBuffer out, boolean baseOnly);

    default CavePassages passages() {
        return CavePassages.NONE;
    }

    default ClosedGround closed() {
        return ClosedGround.NONE;
    }
}
