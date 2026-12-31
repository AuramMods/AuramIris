package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.engine.AuramEngine;
import com.mojang.logging.LogUtils;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;

/** Optional public flow-layer API. No worldgen features, block writes, client packets or saved state. */
final class StreamsReflowing {
    private static final String GRID = "dev.streamsreflowing.flow.StreamFlowGrid";

    static void setup(FMLCommonSetupEvent event) {
        ModList.get().getModContainerById("streamsreflowing").ifPresent(mod -> {
            // The layer fields have no stable names. Only use the validated four-array layout.
            if ("2.17.5".equals(mod.getModInfo().getVersion().toString())) {
                event.enqueueWork(() -> {
                    try {
                        new StreamsReflowing().register();
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                        LogUtils.getLogger().warn("Iris could not register its StreamsReflowing current layer", failure);
                    }
                });
            }
        });
    }

    private final Class<?> grid;
    private final Constructor<?> layer;
    private final Method encode;
    private final byte none;
    private final byte speed;

    StreamsReflowing() throws ReflectiveOperationException {
        grid = Class.forName(GRID);
        layer = Class.forName(GRID + "$Layer").getConstructor(byte[].class, byte[].class, short[].class, short[].class);
        encode = grid.getMethod("encode", double.class, double.class);
        none = grid.getField("NONE").getByte(null);
        speed = (byte) grid.getMethod("packSpeed", double.class).invoke(null, 1D);
    }

    void register() throws ReflectiveOperationException {
        Class<?> producer = Class.forName(GRID + "$LayerProducer");
        var callback = MethodHandles.lookup().findVirtual(StreamsReflowing.class, "layers",
                MethodType.methodType(List.class, ServerLevel.class, Object.class, int.class, int.class)).bindTo(this);
        grid.getMethod("registerLayerProducer", producer).invoke(null, MethodHandleProxies.asInterfaceInstance(producer, callback));
    }

    private List<?> layers(ServerLevel level, Object riverEngine, int chunkX, int chunkZ) throws ReflectiveOperationException {
        if (level.dimension() != Level.OVERWORLD || !(level.getChunkSource().getGenerator() instanceof IrisChunkGenerator iris)) {
            return List.of();
        }
        var currents = new Currents();
        iris.currents(chunkX, chunkZ, currents);
        return currents.layers();
    }

    final class Currents implements AuramEngine.CurrentSink {
        private Currents deepest;
        private byte[] directions;
        private byte[] speeds;
        private short[] bottom;
        private short[] top;

        @Override
        public void column(int lx, int lz, double dx, double dz, int bottomY, int topY) {
            if (bottomY > topY || bottomY < Short.MIN_VALUE || topY > Short.MAX_VALUE || (dx == 0 && dz == 0)) return;
            // 2.17.5 reserves an inclusive span of 13 for vanilla rivers and expands it down one.
            // Put the bottom block in a separate layer so neither layer can include the bed.
            if (topY - bottomY == 12) {
                if (deepest == null) deepest = new Currents();
                deepest.column(lx, lz, dx, dz, bottomY, bottomY);
                bottomY++;
            }
            if (directions == null) {
                directions = new byte[256];
                Arrays.fill(directions, none);
                speeds = new byte[256];
                bottom = new short[256];
                top = new short[256];
            }
            int i = lz * 16 + lx;
            try {
                directions[i] = (byte) encode.invoke(null, dx, dz);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot encode Iris current", failure);
            }
            speeds[i] = speed;
            bottom[i] = (short) bottomY;
            top[i] = (short) topY;
        }

        List<?> layers() throws ReflectiveOperationException {
            if (directions == null) return List.of();
            return deepest == null ? List.of(layer()) : List.of(layer(), deepest.layer());
        }

        private Object layer() throws ReflectiveOperationException {
            return layer.newInstance(directions, speeds, bottom, top);
        }
    }
}
