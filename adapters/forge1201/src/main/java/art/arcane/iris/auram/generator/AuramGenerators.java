package art.arcane.iris.auram.generator;

import com.mojang.serialization.Codec;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;

public final class AuramGenerators {
    private AuramGenerators() {}

    public static void register(IEventBus modBus) {
        DeferredRegister<Codec<? extends ChunkGenerator>> generators =
                DeferredRegister.create(Registries.CHUNK_GENERATOR, "irisworldgen");
        generators.register("iris", () -> IrisChunkGenerator.IRIS_CODEC);
        generators.register(modBus);

        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, AuramGenerators::prepareOres);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, AuramGenerators::load);
        MinecraftForge.EVENT_BUS.addListener(AuramGenerators::stopped);
    }

    // Forge has applied the server's biome modifiers. The final native source is bound later at createState.
    private static void prepareOres(ServerAboutToStartEvent event) {
        var registries = event.getServer().registryAccess();
        var overworld = registries.registryOrThrow(Registries.LEVEL_STEM).getOrThrow(LevelStem.OVERWORLD);
        if (overworld.generator() instanceof IrisChunkGenerator generator) {
            generator.prepareOres(registries);
        }
    }

    // A preset may be decoded without ever being selected. Bind only the live Overworld,
    // before initial spawn or other load listeners can request structure heights.
    private static void load(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && level.dimension() == Level.OVERWORLD
                && level.getChunkSource().getGenerator() instanceof IrisChunkGenerator generator) {
            generator.bind(level);
        }
    }

    // ServerStoppingEvent is too early. Chunk work can still run while the server drains.
    private static void stopped(ServerStoppedEvent event) {
        ServerLevel level = event.getServer().overworld();
        if (level != null && level.getChunkSource().getGenerator() instanceof IrisChunkGenerator generator) {
            generator.close();
        }
    }
}
