package art.arcane.iris.auram.engine;

import art.arcane.iris.spi.IrisPlatforms;
import art.arcane.volmlib.nativelib.terrain.BlockStateKey;
import art.arcane.volmlib.nativelib.terrain.NativeBlockState;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.PointedDripstoneBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DripstoneThickness;
import net.minecraft.world.level.block.state.properties.Property;

import java.util.Map;

/** The serialized key is complete. A pack filter, however, constrains only properties it specified. */
final class ForgeBlock implements NativeBlockState {
    private final BlockState state;
    private final Map<Property<?>, Comparable<?>> specified;
    private final ResourceLocation id;
    private final String key;
    private final String materialKey;

    private ForgeBlock(ResourceLocation id, BlockStateParser.BlockResult result) {
        state = result.blockState();
        specified = Map.copyOf(result.properties());
        this.id = id;
        materialKey = id.toString();
        key = BlockStateParser.serialize(state);
    }

    static ForgeBlock parse(Registry<Block> registry, String key) {
        StringReader input = new StringReader(key);
        try {
            var result = BlockStateParser.parseForBlock(registry.asLookup(), input, false);
            return input.canRead() ? null : new ForgeBlock(registry.getKey(result.blockState().getBlock()), result);
        } catch (CommandSyntaxException invalid) {
            return null;
        }
    }

    @Override public String key() { return key; }
    @Override public String materialKey() { return materialKey; }
    @Override public String namespace() { return id.getNamespace(); }
    @Override public BlockState nativeHandle() { return state; }
    @Override public boolean isCustom() { return false; } // No deferred placement providers.
    @Override public boolean isAir() { return state.isAir(); }
    // Match the 1.20.1 motion predicate used by vanilla heightmaps, before a world exists.
    @SuppressWarnings("deprecation")
    @Override public boolean isSolid() { return state.blocksMotion(); }
    @Override public boolean isOccluding() { return state.isRedstoneConductor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO); }
    @Override public boolean isFluid() { return state.getBlock() instanceof LiquidBlock; }
    @Override public boolean isWater() { return state.is(Blocks.WATER); }
    @Override public boolean isWaterLogged() { return state.getOptionalValue(BlockStateProperties.WATERLOGGED).orElse(false); }
    // This is the intrinsic emission of the palette state, independent of a placed block's neighbors.
    @SuppressWarnings("deprecation")
    @Override public boolean isLit() { return state.getLightEmission() > 0; }
    @Override public boolean isLog() { return state.is(BlockTags.LOGS); }
    @Override public boolean isLeaves() { return state.is(BlockTags.LEAVES); }
    @Override public boolean isTreeBlock() { return isLog() || isLeaves(); }
    @Override public boolean isFoliage() { return state.getBlock() instanceof BushBlock; }
    @Override public boolean isFoliagePlantable() { return state.is(BlockTags.DIRT); }
    @Override public boolean isOre() { return id.getPath().endsWith("_ore"); }
    @Override public boolean hasTileEntity() { return state.hasBlockEntity(); }
    @Override public boolean isStorage() { return isStorageChest() || state.getBlock() instanceof AbstractFurnaceBlock; }

    @Override
    public boolean isDeepSlate() {
        return state.is(Blocks.DEEPSLATE) || id.getPath().startsWith("deepslate_")
                || id.getPath().startsWith("cracked_deepslate_");
    }

    @Override
    public boolean isVineBlock() {
        return state.is(Blocks.VINE) || state.is(Blocks.GLOW_LICHEN) || state.is(Blocks.SCULK_VEIN);
    }

    @Override
    public boolean isDecorant() {
        return isFoliage() || isVineBlock() || state.is(Blocks.CACTUS) || state.is(Blocks.SUGAR_CANE)
                || state.is(Blocks.TORCH) || state.is(Blocks.SOUL_TORCH) || state.is(BlockTags.BUTTONS);
    }

    @Override
    public boolean isStorageChest() {
        return isStorageChest(state);
    }

    static boolean isStorageChest(BlockState state) {
        return state.is(Blocks.CHEST) || state.is(Blocks.TRAPPED_CHEST) || state.is(Blocks.BARREL)
                || state.getBlock() instanceof ShulkerBoxBlock || state.is(Blocks.HOPPER)
                || state.is(Blocks.DROPPER) || state.is(Blocks.DISPENSER);
    }

    @Override
    public boolean isUpdatable() {
        return isStorage() || (state.getBlock() instanceof PointedDripstoneBlock
                && state.getValue(PointedDripstoneBlock.THICKNESS) == DripstoneThickness.TIP);
    }

    @Override
    public boolean canPlaceOnto(NativeBlockState ground) {
        if (ground == null || !(ground.nativeHandle() instanceof BlockState below)) {
            return false;
        }
        return isFoliage() ? ground.isFoliagePlantable()
                : below.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.UP);
    }

    @Override
    public boolean matches(NativeBlockState filter) {
        return filter instanceof ForgeBlock other && state.is(other.state.getBlock())
                && state.getValues().entrySet().containsAll(other.specified.entrySet());
    }

    @Override
    public NativeBlockState withProperty(String name, String value) {
        String updated = BlockStateKey.withProperty(key, name, value);
        return IrisPlatforms.get().registries().decodeBlockState(updated);
    }

    @Override public boolean equals(Object other) { return other instanceof ForgeBlock block && state == block.state; }
    @Override public int hashCode() { return state.hashCode(); }
}
