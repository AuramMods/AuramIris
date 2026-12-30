package art.arcane.iris.auram.structure;

import art.arcane.iris.auram.engine.CampPlanner;
import art.arcane.iris.auram.engine.RelicPlanner;
import art.arcane.iris.auram.generator.IrisChunkGenerator;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.function.IntBinaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureType;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.RegistryObject;

/** Native structure starts for the two Iris relic layouts. Forge owns placement and locate. */
public final class IrisRelic extends Structure {
    private static final Codec<RelicPlanner.Kind> KIND = Codec.STRING.comapFlatMap(name -> switch (name) {
        case "old_burrow" -> DataResult.success(RelicPlanner.Kind.OLD_BURROW);
        case "plains_stone_circle" -> DataResult.success(RelicPlanner.Kind.PLAINS_STONE_CIRCLE);
        default -> DataResult.error(() -> "Unknown Iris relic kind: " + name);
    }, kind -> kind.name().toLowerCase(Locale.ROOT));

    public static final Codec<IrisRelic> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            settingsCodec(instance), KIND.fieldOf("kind").forGetter(IrisRelic::kind)
    ).apply(instance, IrisRelic::new));

    private static final DeferredRegister<StructureType<?>> TYPES =
            DeferredRegister.create(Registries.STRUCTURE_TYPE, "irisworldgen");
    private static final DeferredRegister<StructurePieceType> PIECES =
            DeferredRegister.create(Registries.STRUCTURE_PIECE, "irisworldgen");

    public static final RegistryObject<StructureType<IrisRelic>> TYPE =
            TYPES.register("relic", () -> () -> CODEC);
    public static final RegistryObject<StructurePieceType> PIECE =
            PIECES.register("relic", () -> RelicPiece::new);

    private final RelicPlanner.Kind kind;

    private IrisRelic(StructureSettings settings, RelicPlanner.Kind kind) {
        super(settings);
        this.kind = kind;
    }

    public static void register(IEventBus bus) {
        TYPES.register(bus);
        PIECES.register(bus);
    }

    public RelicPlanner.Kind kind() {
        return kind;
    }

    @Override
    public StructureType<?> type() {
        return TYPE.get();
    }

    @Override
    protected Optional<GenerationStub> findGenerationPoint(GenerationContext context) {
        if (!(context.chunkGenerator() instanceof IrisChunkGenerator generator)
                || generator.irisHabitatVersion() != 2 || generator.dimensionLabel() == null) {
            return Optional.empty();
        }

        ChunkPos start = context.chunkPos();
        int x = start.getMiddleBlockX();
        int z = start.getMiddleBlockZ();
        int y = generator.applyAsInt(x, z);
        var source = generator.getBiomeSource();
        var sampler = context.randomState().sampler();
        var valid = context.validBiome();
        CampPlanner.Habitat habitat = (bx, groundY, bz) -> valid.test(source.getNoiseBiome(
                QuartPos.fromBlock(bx), QuartPos.fromBlock(groundY), QuartPos.fromBlock(bz), sampler));
        if (!habitat.allows(x, y, z)) return Optional.empty();

        long salt = switch (kind) {
            case OLD_BURROW -> 7311L;
            case PLAINS_STONE_CIRCLE -> 7301L;
        };
        long layoutSeed = context.random().nextLong() ^ salt;
        return generator.planRelic(kind, x, z, layoutSeed, habitat)
                .filter(plan -> fitsHabitat(plan, habitat, generator))
                .map(plan -> new GenerationStub(new BlockPos(x, y, z),
                        builder -> RelicPiece.addPieces(builder, kind, start, plan)));
    }

    // Include overhangs and explicit clears. Each column uses its natural surface, even for buried cells.
    static boolean fitsHabitat(CampPlanner.Plan plan, CampPlanner.Habitat habitat, IntBinaryOperator groundY) {
        var checked = new LongOpenHashSet(plan.ground().size());
        for (var ground : plan.ground()) {
            if (!habitat.allows(ground.x(), ground.naturalY(), ground.z())) return false;
            checked.add(ChunkPos.asLong(ground.x(), ground.z()));
        }
        for (var piece : plan.pieces()) {
            for (var cell : piece.cells()) {
                int x = cell.x();
                int z = cell.z();
                if (checked.add(ChunkPos.asLong(x, z)) && !habitat.allows(x, groundY.applyAsInt(x, z), z)) {
                    return false;
                }
            }
        }
        return true;
    }
}
