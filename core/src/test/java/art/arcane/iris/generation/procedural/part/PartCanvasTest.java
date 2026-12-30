/*
 * Iris is a World Generator for Minecraft Servers
 * Copyright (c) 2026 Arcane Arts (Volmit Software)
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package art.arcane.iris.generation.procedural.part;

import art.arcane.iris.pack.PackLimits;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public class PartCanvasTest {
    private final PartCanvas canvas = new PartCanvas();

    @Test
    public void placingAJoinedHandGrowsBothMapsAndPreservesExistingBlocks() {
        place(0);
        double[] origin = {0, 0, 0};
        canvas.join(0L, origin);
        var cells = canvas.cells();
        var joins = canvas.joined();
        var existing = canvas.get(0L);

        HandCells hand = new HandCells(new PartFill(canvas, PartMode.FILL, 1, 1, PartPattern.RANDOM, 1, 0, 42, true));
        for (int x = 0; x <= 64; x++) {
            hand.put(x, 0, 0, 1, 0, 0.5, PartCanvas.Axis.X, new double[]{x, 0.25, 0});
        }
        hand.place();

        assertEquals(65, cells.size());
        assertEquals(65, joins.size());
        assertSame(existing, cells.get(0L));
        assertSame(origin, joins.get(0L));
        for (int x = 1; x <= 64; x++) {
            long key = PartCanvas.key(x, 0, 0);
            assertEquals(new PartCanvas.Cell(1, 0.5F, PartCanvas.Axis.X, 0), cells.get(key));
            assertArrayEquals(new double[]{x, 0.25, 0}, joins.get(key), 0);
        }
    }

    @Test
    public void holdsItsMostBlocksAndRefusesOneMore() {
        for (int block = 0; block < PackLimits.MAX_PROCEDURAL_BLOCKS; block++) {
            place(block);
        }
        assertThrows(IllegalArgumentException.class, () -> place(PackLimits.MAX_PROCEDURAL_BLOCKS));
    }

    @Test
    public void sharesItsSamplesBetweenAllParts() {
        canvas.sample(PackLimits.MAX_PROCEDURAL_SAMPLES - 1);
        canvas.sample(1);
        assertThrows(IllegalArgumentException.class, () -> canvas.sample(1));
    }

    private void place(int block) {
        canvas.place(block & 1023, 0, block >> 10, PartMode.ADD, new PartCanvas.Cell(0, 0F, PartCanvas.Axis.NONE, 0));
    }
}
