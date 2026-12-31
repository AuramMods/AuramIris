package art.arcane.iris.auram.generator;

import java.lang.reflect.RecordComponent;

/** Standalone contract test with the optional 2.17.5 jar on the classpath. No level or game bootstrap. */
public final class StreamsReflowingTest {
    public static void main(String[] args) throws ReflectiveOperationException {
        StreamsReflowing bridge = new StreamsReflowing();
        bridge.register();
        var currents = bridge.new Currents();
        currents.column(1, 2, 0, 0, 12, 13);
        currents.column(3, 1, 1, 0, 14, 13);
        currents.column(4, 1, 1, 0, -40000, 13);
        check(currents.layers().isEmpty(), "invalid columns must not publish a layer");

        currents.column(3, 11, 0, -1, -22, -19);
        currents.column(15, 0, 1, 0, 95, 95);
        var layers = currents.layers();
        check(layers.size() == 1, "one surface layer per chunk");
        Object layer = layers.get(0);
        Class<?> grid = layer.getClass().getEnclosingClass();
        RecordComponent[] fields = layer.getClass().getRecordComponents();
        byte[] directions = (byte[]) fields[0].getAccessor().invoke(layer);
        byte[] speeds = (byte[]) fields[1].getAccessor().invoke(layer);
        short[] bottom = (short[]) fields[2].getAccessor().invoke(layer);
        short[] top = (short[]) fields[3].getAccessor().invoke(layer);
        check(directions.length == 256 && speeds.length == 256 && bottom.length == 256 && top.length == 256, "column count");
        byte none = grid.getField("NONE").getByte(null);
        var encode = grid.getMethod("encode", double.class, double.class);
        int index = 11 * 16 + 3;
        check(directions[index] == (byte) encode.invoke(null, 0D, -1D), "north");
        check(directions[15] == (byte) encode.invoke(null, 1D, 0D), "east");
        check(bottom[index] == -22 && top[index] == -19, "negative world Y");
        check(bottom[15] == 95 && top[15] == 95, "one block deep");
        check(speeds[index] == (byte) grid.getMethod("packSpeed", double.class).invoke(null, 1D), "normal speed");
        for (int i = 0; i < directions.length; i++) {
            if (i != index && i != 15) check(directions[i] == none, "unexpected current at " + i);
        }
        check(bridge.new Currents().layers().isEmpty(), "no data shared between chunks");
        var deep = bridge.new Currents();
        deep.column(3, 11, 0, -1, 50, 62);
        var split = deep.layers();
        check(split.size() == 2, "reserved span");
        for (int y = 49; y <= 63; y++) {
            int hits = 0;
            for (Object part : split) {
                short low = ((short[]) fields[2].getAccessor().invoke(part))[index];
                short high = ((short[]) fields[3].getAccessor().invoke(part))[index];
                check(high - low != 12, "reserved vanilla span");
                if (y >= low && y <= high) hits++;
            }
            check(hits == (y >= 50 && y <= 62 ? 1 : 0), "wrong coverage at Y " + y);
        }
        System.out.println("PASS StreamsReflowing registration, direction, speed, depth and empty columns");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
