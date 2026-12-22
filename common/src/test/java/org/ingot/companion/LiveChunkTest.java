package org.ingot.companion;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveChunkTest {
    @Test
    void encodesHeaderPaletteAndCoalescedRunsUntilOpaque() throws IOException {
        byte[] data = LiveChunk.encode(
                (x, y, z) -> {
                    if (y >= 63) return "minecraft:water";
                    return "minecraft:sand";
                },
                (x, z) -> 64,
                block -> block,
                block -> block.equals("minecraft:air"),
                block -> block.equals("minecraft:sand"),
                false,
                0,
                128);

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            assertEquals('I', in.readByte());
            assertEquals('G', in.readByte());
            assertEquals('C', in.readByte());
            assertEquals(1, in.readByte());

            int paletteSize = in.readUnsignedShort();
            assertEquals(2, paletteSize);
            assertEquals("minecraft:water", in.readUTF());
            assertEquals("minecraft:sand", in.readUTF());

            // Every column: water run (y=64, len=2), then opaque sand (y=62, len=1).
            for (int col = 0; col < 256; col++) {
                assertEquals(2, in.readUnsignedShort());
                assertEquals(0, in.readUnsignedShort());
                assertEquals(64, in.readShort());
                assertEquals(2, in.readUnsignedShort());
                assertEquals(1, in.readUnsignedShort());
                assertEquals(62, in.readShort());
                assertEquals(1, in.readUnsignedShort());
            }
            assertEquals(0, in.available());
        }
    }

    @Test
    void skipsNetherCeilingUntilFirstAirBlock() throws IOException {
        byte[] data = LiveChunk.encode(
                (x, y, z) -> {
                    if (y >= 125) return "minecraft:bedrock";
                    if (y >= 120) return "minecraft:air";
                    return "minecraft:netherrack";
                },
                (x, z) -> 127,
                block -> block,
                block -> block.equals("minecraft:air"),
                block -> block.equals("minecraft:netherrack"),
                true,
                0,
                127);

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            in.skipBytes(4);
            assertEquals(2, in.readUnsignedShort());
            assertEquals("minecraft:air", in.readUTF());
            assertEquals("minecraft:netherrack", in.readUTF());

            assertEquals(2, in.readUnsignedShort());
            assertEquals(0, in.readUnsignedShort());
            assertEquals(123, in.readShort());
            assertEquals(4, in.readUnsignedShort());
            assertEquals(1, in.readUnsignedShort());
            assertEquals(119, in.readShort());
            assertEquals(1, in.readUnsignedShort());
        }
    }

    @Test
    void trackerDedupesCooldownsAndEvictsOldestEntries() {
        LiveChunk.Tracker tracker = new LiveChunk.Tracker(2);
        long k1 = LiveChunk.key(-1, 2);
        long k2 = LiveChunk.key(0, 0);
        long k3 = LiveChunk.key(5, 5);
        byte[] a = new byte[] {1, 2, 3};
        byte[] b = new byte[] {1, 2, 4};

        assertFalse(tracker.captured(k1));
        assertTrue(tracker.changed(k1, a, 1_000));
        assertTrue(tracker.captured(k1));
        assertTrue(tracker.coolingDown(k1, 2_500));
        assertFalse(tracker.coolingDown(k1, 3_000));
        assertFalse(tracker.changed(k1, a, 3_500));
        assertTrue(tracker.changed(k1, b, 4_000));

        assertTrue(tracker.changed(k2, a, 4_100));
        assertTrue(tracker.changed(k3, a, 4_200));
        assertFalse(tracker.captured(k1));
        assertTrue(tracker.captured(k2));
        assertTrue(tracker.captured(k3));
    }

    @Test
    void writesAtomicallyAndRejectsInvalidDimensionKeys(@TempDir Path tempDir) throws IOException {
        byte[] first = new byte[] {1, 2, 3};
        byte[] second = new byte[] {4, 5, 6, 7};

        LiveChunk.write(tempDir, "minecraft:overworld", -33, 5, first);
        LiveChunk.write(tempDir, "minecraft:overworld", -33, 5, second);

        Path regionDir = tempDir.resolve("minecraft").resolve("overworld").resolve("-2.0");
        Path chunkFile = regionDir.resolve("-33.5.bin");
        assertArrayEquals(second, Files.readAllBytes(chunkFile));

        try (Stream<Path> files = Files.list(regionDir)) {
            assertEquals(List.of(chunkFile), files.toList());
        }

        assertThrows(IllegalArgumentException.class, () -> LiveChunk.write(tempDir, "overworld", 0, 0, first));
        assertThrows(IllegalArgumentException.class, () -> LiveChunk.write(tempDir, "minecraft:", 0, 0, first));
        assertThrows(IllegalArgumentException.class, () -> LiveChunk.write(tempDir, "minecraft:../escape", 0, 0, first));
        assertThrows(IllegalArgumentException.class, () -> LiveChunk.write(tempDir, "a:b:c", 0, 0, first));
    }

    @Test
    void packsNegativeChunkCoordinatesWithoutOverlap() {
        long negPos = LiveChunk.key(-1, 1);
        long posNeg = LiveChunk.key(1, -1);
        assertTrue(negPos != posNeg);
        assertEquals(-1, (int) negPos);
        assertEquals(1, (int) (negPos >>> 32));
        assertEquals(1, (int) posNeg);
        assertEquals(-1, (int) (posNeg >>> 32));
    }

    @Test
    void capsWalkDepthAndRejectsOutOfRangeY() throws IOException {
        byte[] deepWater = LiveChunk.encode(
                (x, y, z) -> "minecraft:water",
                (x, z) -> 100,
                block -> block,
                block -> false,
                block -> false,
                false,
                -500,
                100);

        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(deepWater))) {
            in.skipBytes(4);
            assertEquals(1, in.readUnsignedShort());
            assertEquals("minecraft:water", in.readUTF());
            assertEquals(1, in.readUnsignedShort());
            assertEquals(0, in.readUnsignedShort());
            assertEquals(100, in.readShort());
            assertEquals(384, in.readUnsignedShort());
        }

        assertThrows(
                IllegalArgumentException.class,
                () -> LiveChunk.encode(
                        (x, y, z) -> "minecraft:stone",
                        (x, z) -> 40_000,
                        block -> block,
                        block -> false,
                        block -> true,
                        false,
                        0,
                        40_000));
    }
}
