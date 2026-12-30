package art.arcane.iris.auram.engine;

import art.arcane.volmlib.util.data.palette.Palette;
import art.arcane.volmlib.util.matter.IrisMatter;
import art.arcane.volmlib.util.matter.Sliced;
import art.arcane.volmlib.util.matter.slices.RawMatter;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Stored beside the marker. A surviving marker is still eligible for its repeat pool. */
@Sliced
public final class InitialMarkerMatter extends RawMatter<InitialMarkerMatter.Receipt> {
    enum Receipt { ATTEMPTED }

    static void register() {
        IrisMatter.registerSliceType("irisworldgen:initial_marker_v1", new InitialMarkerMatter());
    }

    public InitialMarkerMatter() {
        this(1, 1, 1);
    }

    public InitialMarkerMatter(int width, int height, int depth) {
        super(width, height, depth, Receipt.class);
    }

    @Override public Palette<Receipt> getGlobalPalette() { return null; }

    @Override public void writeNode(Receipt receipt, DataOutputStream output) throws IOException {
        output.writeByte(1);
    }

    @Override public Receipt readNode(DataInputStream input) throws IOException {
        if (input.readUnsignedByte() != 1) throw new IOException("Invalid Iris initial marker receipt");
        return Receipt.ATTEMPTED;
    }
}
