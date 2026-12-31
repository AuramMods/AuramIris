package art.arcane.iris.auram.generator;

import art.arcane.iris.auram.command.StudioRetirement;
import art.arcane.iris.auram.engine.AuramEngine;
import art.arcane.iris.auram.engine.StudioPlatformLease;
import art.arcane.iris.auram.studio.StudioBiomeContract;
import art.arcane.iris.auram.studio.StudioExports;
import com.mojang.serialization.Codec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.LevelResource;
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
        modBus.addListener(StreamsReflowing::setup);

        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, AuramGenerators::prepareOverworld);
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, AuramGenerators::load);
        MinecraftForge.EVENT_BUS.addListener(AuramGenerators::stopped);
    }

    // Forge has applied the server's biome modifiers. The final native source is bound later at createState.
    private static void prepareOverworld(ServerAboutToStartEvent event) {
        var server = event.getServer();
        var registries = server.registryAccess();
        var overworld = registries.registryOrThrow(Registries.LEVEL_STEM).getOrThrow(LevelStem.OVERWORLD);
        if (overworld.generator() instanceof IrisChunkGenerator generator) {
            prepareIris(generator, server.getWorldPath(LevelResource.ROOT), server.getWorldData().worldGenOptions().seed(),
                    registries, server.getRunningThread());
        }
    }

    static void prepareIris(IrisChunkGenerator generator, Path world, long seed, RegistryAccess registries,
                            Thread serverThread) {
        // Both a pin's temporary projection lease and the later bundled Load binding need a fresh platform.
        StudioRetirement.awaitPrevious();
        generator.studioFingerprint().ifPresent(key -> {
            // Creation already published. A decoded pin never authorizes another import.
            var pack = requirePin(world.toAbsolutePath().normalize(), key, seed);
            validateStartup(pack, key, registries, serverThread);
        });
        generator.prepareOres(registries);
    }

    static void validateStartup(AuramEngine.Pack pack, String fingerprint, RegistryAccess access, Thread serverThread) {
        // Projection needs a content gate. Release it before the live engine takes ownership at Load.
        try (var lease = new StudioPlatformLease(pack.directory(), access, serverThread)) {
            StudioBiomeContract.validate(pack, fingerprint);
        } catch (IOException failure) {
            throw new UncheckedIOException("Incompatible Iris Studio snapshot " + fingerprint + ": "
                    + failure.getMessage(), failure);
        }
    }

    static AuramEngine.Pack requirePin(Path world, String fingerprint, long seed) {
        try {
            return StudioExports.require(world, fingerprint, seed);
        } catch (IOException failure) {
            throw new UncheckedIOException("Restore the exact Iris Studio snapshot " + fingerprint + " under "
                    + world.resolve("iris/generation/epochs").resolve(fingerprint).resolve("pack")
                    + " before reopening this world.", failure);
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
