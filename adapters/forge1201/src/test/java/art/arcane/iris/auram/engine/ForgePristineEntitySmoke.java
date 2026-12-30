package art.arcane.iris.auram.engine;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Run on the mapped Forge classpath. Vanilla spawners reproduce the load/default split without Veil. */
public final class ForgePristineEntitySmoke {
    private static final BlockPos POS = new BlockPos(-583, 44, -1058);

    private ForgePristineEntitySmoke() {}

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        var spawner = Blocks.SPAWNER.defaultBlockState();
        var promoted = load(spawner, stamp(spawner));
        var blank = promoted.getType().create(POS, spawner);
        require(blank != null && blank.saveWithoutMetadata().getShort("Delay") == 20
                && promoted.saveWithoutMetadata().getShort("Delay") == 0, "fixture must distinguish promotion");
        check(promoted, true, false);
        var changed = promoted.saveWithFullMetadata();
        changed.putShort("Delay", (short) 17);
        check(load(spawner, changed), false, false);

        var sign = Blocks.OAK_WALL_SIGN.defaultBlockState();
        check(load(sign, stamp(sign)), true, false);
        var chest = Blocks.CHEST.defaultBlockState();
        for (var side : ChestType.values()) {
            var state = chest.setValue(ChestBlock.TYPE, side);
            var carrier = load(state, stamp(state));
            check(carrier, true, false);
            check(load(state, carrier.saveWithFullMetadata()), true, false);
        }

        var contents = (ChestBlockEntity) load(chest, stamp(chest));
        contents.setItem(0, new ItemStack(Items.DIAMOND));
        check(contents, false, true);
        var loot = stamp(chest);
        loot.putString("LootTable", "minecraft:chests/simple_dungeon");
        check(load(chest, loot), false, true);
        var locked = stamp(chest);
        locked.putString("Lock", "owner");
        check(load(chest, locked), false, false);

        var foreign = load(chest, stamp(chest));
        foreign.getPersistentData().putString("other:field", "owner");
        check(foreign, false, false);
        for (String field : new String[]{"tooltipData", "ForgeCaps"}) {
            var edited = new ChestBlockEntity(POS, chest) {
                @Override
                protected void saveAdditional(CompoundTag tag) {
                    super.saveAdditional(tag);
                    var data = tag.getCompound(field);
                    data.putInt("other:edit", 1);
                    tag.put(field, data);
                }
            };
            edited.load(stamp(chest));
            check(edited, false, false);
        }

        var spent = load(chest, stamp(chest));
        spent.getPersistentData().getCompound("irisworldgen:generated").putBoolean("loot", true);
        check(spent, false, false);
        require(!ForgeGeneratedEntity.pendingOwner(spent, POS), "replayed spent chest");
        require(!ForgeGeneratedEntity.owns(promoted, POS.east()), "moved stamp");
        require(!ForgeGeneratedEntity.owns(new ChestBlockEntity(POS, chest), POS), "owned player replacement");
        System.out.println("PASS ForgePristineEntitySmoke");
    }

    private static CompoundTag stamp(BlockState state) {
        var tag = new CompoundTag();
        tag.putInt("x", POS.getX());
        tag.putInt("y", POS.getY());
        tag.putInt("z", POS.getZ());
        ForgeGeneratedEntity.stamp(tag, POS, state);
        return tag;
    }

    private static BlockEntity load(BlockState state, CompoundTag tag) {
        var entity = BlockEntity.loadStatic(POS, state, tag);
        require(entity != null && ForgeGeneratedEntity.owns(entity, POS), "missing stamp for " + state);
        return entity;
    }

    private static void check(BlockEntity entity, boolean pristine, boolean occupied) {
        var before = entity.saveWithoutMetadata();
        var target = new ForgeGeneratedEntity.Target(null, entity);
        require(target.pristine() == pristine && target.occupied() == occupied, "unexpected guard for " + before);
        require(before.equals(entity.saveWithoutMetadata()), "comparison changed live data");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
