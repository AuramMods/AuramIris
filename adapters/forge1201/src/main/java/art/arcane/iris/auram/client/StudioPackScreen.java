package art.arcane.iris.auram.client;

import art.arcane.iris.auram.generator.IrisChunkGenerator;
import art.arcane.iris.auram.studio.StudioExports;
import art.arcane.iris.auram.studio.StudioExports.Export;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.navigation.CommonInputs;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraftforge.fml.loading.FMLPaths;

final class StudioPackScreen extends Screen {
    private final CreateWorldScreen parent;
    private final IrisChunkGenerator original;
    private final UUID owner;
    private StudioSelection choices;
    private int selectedRow;
    private boolean loading;
    private Component status = text("loading");
    private RevisionList list;
    private Button use;
    private Button copy;

    StudioPackScreen(CreateWorldScreen parent, IrisChunkGenerator original) {
        super(text("title"));
        this.parent = parent;
        this.original = original;
        owner = Minecraft.getInstance().getUser().getProfileId();
    }

    @Override
    protected void init() {
        list = addRenderableWidget(new RevisionList(minecraft, width, height));
        int span = Math.min(310, width - 12);
        int left = (width - span) / 2;
        int side = (span - 10) * 3 / 10;
        int bottom = height - 28;
        use = addRenderableWidget(Button.builder(text("useBundled"), button -> confirm())
                .bounds(left, bottom, span - 2 * side - 10, 20).build());
        copy = addRenderableWidget(Button.builder(text("copy"), button -> copySeed())
                .bounds(left + span - 2 * side - 5, bottom, side, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, button -> onClose())
                .bounds(left + span - side, bottom, side, 20).build());
        use.active = copy.active = false;
        if (choices != null) {
            list.populate();
        } else if (!loading) {
            discover();
        }
    }

    private void discover() {
        if (owner == null) {
            loaded(List.of(), text("noOwner"));
            return;
        }
        loading = true;
        CompletableFuture.supplyAsync(() -> {
            try {
                return StudioExports.list(FMLPaths.GAMEDIR.get().resolve("iris"), owner);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }, Util.ioPool()).whenCompleteAsync((verified, failure) -> {
            if (!owner.equals(minecraft.getUser().getProfileId())) {
                loaded(List.of(), text("changed"));
            } else if (failure != null) {
                LogUtils.getLogger().warn("Could not verify local Iris Studio exports", failure);
                loaded(List.of(), text("failed"));
            } else {
                loaded(verified, null);
            }
        }, screenExecutor); // Ignores completion after leaving this editor.
    }

    private void loaded(List<Export> verified, Component problem) {
        loading = false;
        choices = new StudioSelection(owner, verified);
        int current = choices.currentRow(original.auramPack().orElseThrow());
        if (problem != null) status = problem;
        else if (current < 0) status = text("missing");
        else status = verified.isEmpty() ? text("empty") : text("choose");
        selectedRow = Math.max(0, current);
        list.populate();
    }

    private void confirm() {
        var state = parent.getUiState();
        if (IrisPresetEditor.isAuram(parent) && state.getSettings().selectedDimensions().overworld() == original) {
            boolean applied = choices.confirm(selectedRow, minecraft.getUser().getProfileId(),
                    () -> replace(original.withBundledOverworld()),
                    (id, fingerprint) -> replace(original.withStudioExport(id, fingerprint)));
            if (applied) {
                onClose();
                return;
            }
        }
        use.active = copy.active = false;
        status = text("changed");
    }

    private void replace(IrisChunkGenerator selected) {
        parent.getUiState().updateDimensions((access, dims) -> dims.replaceOverworldGenerator(access, selected));
    }

    private void copySeed() {
        choices.at(selectedRow).ifPresent(export -> {
            minecraft.keyboardHandler.setClipboard(Long.toString(export.seed()));
            copy.setMessage(text("copied"));
        });
    }

    @Override
    public void onClose() {
        minecraft.setScreen(parent);
    }

    @Override
    public Component getNarrationMessage() {
        return CommonComponents.joinForNarration(title, status, text("seedHint"));
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        renderBackground(graphics);
        super.render(graphics, mouseX, mouseY, delta);
        graphics.drawCenteredString(font, title, width / 2, 8, 0xFFFFFF);
        graphics.drawCenteredString(font, status, width / 2, 22, 0xFFE090);
        graphics.drawCenteredString(font, text("seedHint"), width / 2, height - 43, 0xCCCCCC);
    }

    private static Component text(String key, Object... args) {
        return Component.translatable("irisworldgen.customize." + key, args);
    }

    private static String shortId(String value) {
        return value.substring(0, 12);
    }

    private final class RevisionList extends ObjectSelectionList<Row> {
        RevisionList(Minecraft client, int width, int height) {
            super(client, width, height, 36, height - 50, 32);
        }

        void populate() {
            addEntry(new Row(0, text("bundled"), text("default")));
            for (Export export : choices.exports()) {
                addEntry(new Row(getItemCount(), text("revision", shortId(export.revision()),
                        shortId(export.fingerprint())), text("seed", Long.toString(export.seed()))));
            }
            setSelected(getEntry(selectedRow));
            centerScrollOn(getEntry(selectedRow));
            if (StudioPackScreen.this.getFocused() == null) setInitialFocus(this);
        }

        @Override
        public void setSelected(Row row) {
            super.setSelected(row);
            if (row == null) return;
            selectedRow = row.index;
            var export = choices.at(selectedRow);
            use.active = true;
            use.setMessage(export.map(value -> text("use", shortId(value.revision())))
                    .orElseGet(() -> text("useBundled")));
            copy.active = export.isPresent();
            copy.setMessage(text("copy"));
        }

        @Override
        public int getRowWidth() {
            return Math.min(310, width - 32);
        }

        @Override
        protected int getScrollbarPosition() {
            return width / 2 + getRowWidth() / 2 + 4;
        }
    }

    private final class Row extends ObjectSelectionList.Entry<Row> {
        private final int index;
        private final Component label;
        private final Component detail;

        Row(int index, Component label, Component detail) {
            this.index = index;
            this.label = label;
            this.detail = detail;
        }

        @Override
        public Component getNarration() {
            return CommonComponents.joinForNarration(label, detail);
        }

        @Override
        public boolean mouseClicked(double x, double y, int button) {
            return button == 0; // The list focuses and selects the clicked row.
        }

        @Override
        public boolean keyPressed(int key, int scanCode, int modifiers) {
            if (!CommonInputs.selected(key)) return false;
            setInitialFocus(use);
            return true;
        }

        @Override
        public void render(GuiGraphics graphics, int index, int top, int left, int width, int height,
                           int mouseX, int mouseY, boolean hovered, float delta) {
            graphics.drawString(font, label, left + 5, top + 3, hovered ? 0xFFE090 : 0xFFFFFF);
            graphics.drawString(font, detail, left + 5, top + 16, 0xBBBBBB);
        }
    }
}
