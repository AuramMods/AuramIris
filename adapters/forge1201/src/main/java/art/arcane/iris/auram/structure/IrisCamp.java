package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.TerrainColumn;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import java.util.Optional;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureType;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;

/** Forge-owned start and registry for the Iris plains camp. */
public final class IrisCamp extends Structure {
    public static final com.mojang.serialization.Codec<IrisCamp> CODEC = Structure.simpleCodec(IrisCamp::new);

    private static final DeferredRegister<StructureType<?>> TYPES =
            DeferredRegister.create(Registries.STRUCTURE_TYPE, "irisworldgen");
    private static final DeferredRegister<StructurePieceType> PIECES =
            DeferredRegister.create(Registries.STRUCTURE_PIECE, "irisworldgen");

    public static final RegistryObject<StructureType<IrisCamp>> TYPE =
            TYPES.register("plains_camp", () -> () -> CODEC);
    public static final RegistryObject<StructurePieceType> PIECE =
            PIECES.register("plains_camp", () -> (context, tag) -> new CampPiece(context, tag));

    public IrisCamp(StructureSettings settings) {
        super(settings);
    }

    public static void register(IEventBus bus) {
        TYPES.register(bus);
        PIECES.register(bus);
    }

    @Override
    public StructureType<?> type() {
        return TYPE.get();
    }

    @Override
    protected Optional<GenerationStub> findGenerationPoint(GenerationContext context) {
        // This is intentionally the first branch. It prevents an unbound preset or an old
        // saved Iris version from reaching either a packed-column or biome-source query.
        if (!(context.chunkGenerator() instanceof IrisChunkGenerator generator)
                || !generator.irisHabitatsEnabled()
                || generator.dimensionLabel() == null) {
            return Optional.empty();
        }

        int x = context.chunkPos().getMiddleBlockX();
        int z = context.chunkPos().getMiddleBlockZ();
        BiomeSource source = generator.getBiomeSource();
        Predicate<Holder<Biome>> valid = context.validBiome();
        var sampler = context.randomState().sampler();

        long packed = generator.applyAsLong(x, z);
        int y = TerrainColumn.groundY(packed);
        if (!valid.test(surface(source, sampler, x, y, z))) {
            return Optional.empty();
        }

        CampPlanner.Habitat habitat = (sampleX, groundY, sampleZ) ->
                valid.test(surface(source, sampler, sampleX, groundY, sampleZ));
        long layoutSeed = context.random().nextLong() ^ 7301L;
        Optional<CampPlanner.Plan> planned = generator.planCamp(x, z, layoutSeed, habitat);
        if (planned.isEmpty()) {
            return Optional.empty();
        }

        // The planner has already rejected water and unsuitable edges. Recheck every terrain
        // write against the same live holder predicate at each natural edge surface so a camp cannot cross into a native biome.
        CampPlanner.Plan plan = planned.get();
        for (CampPlanner.Ground ground : plan.ground()) {
            if (!valid.test(surface(source, sampler, ground.x(), ground.naturalY(), ground.z()))) {
                return Optional.empty();
            }
        }

        return Optional.of(new GenerationStub(new net.minecraft.core.BlockPos(x, y, z),
                builder -> CampPiece.addPieces(builder, plan)));
    }

    private static Holder<Biome> surface(BiomeSource source, net.minecraft.world.level.biome.Climate.Sampler sampler,
                                         int x, int y, int z) {
        return source.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z), sampler);
    }
}
