package org.ingot.companion;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.CRC32C;

/**
 * Ingot's live chunk format, shared by the Paper plugin and the Fabric mod so both write
 * exactly what Ingot's map reads: one file per chunk at
 * {@code .ingot/live/<namespace>/<dimension>/<rx>.<rz>/<cx>.<cz>.bin} in the server folder.
 *
 * <p>Per column it stores the blocks from the surface down to the first opaque one, as runs
 * of equal blocks; Ingot colors them with its own rules, so live and saved chunks match.
 * Format (big endian): "IGC" + version byte, palette (u16 count, UTF strings), then 256
 * columns (index z * 16 + x): u16 run count, runs of (u16 palette index, i16 top y,
 * u16 length) from the top down.
 */
public final class LiveChunk {
    /** Blocks walked down per column at most (deep oceans are one long water run). */
    private static final int MAX_DEPTH = 384;
    private static final int MAX_UNSIGNED_SHORT = 0xFFFF;

    private LiveChunk() {}

    /** A block in the chunk at local x/z (0-15) and world y. */
    public interface Blocks<T> {
        T at(int x, int y, int z);
    }

    /** Local x/z (0-15) to the highest non-air block's y. */
    public interface Surface {
        int topY(int x, int z);
    }

    /**
     * @param id namespaced block id, e.g. "minecraft:grass_block"
     * @param nether read below the bedrock roof, like Ingot's renderer does
     */
    public static <T> byte[] encode(
            Blocks<T> blocks,
            Surface surface,
            Function<T, String> id,
            Predicate<T> air,
            Predicate<T> opaque,
            boolean nether,
            int minY,
            int maxY) throws IOException {
        Map<String, Integer> palette = new HashMap<>();
        List<String> names = new ArrayList<>();
        List<int[]> columns = new ArrayList<>(256);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int top = nether ? Math.min(127, maxY) : Math.min(surface.topY(x, z), maxY);
                List<Integer> runs = new ArrayList<>();
                boolean belowRoof = !nether;
                int lastIndex = -1;
                int walked = 0;
                for (int y = top; y >= minY && walked < MAX_DEPTH; y--, walked++) {
                    T block = blocks.at(x, y, z);
                    if (!belowRoof) {
                        if (air.test(block)) belowRoof = true;
                        continue;
                    }
                    int index = palette.computeIfAbsent(id.apply(block), name -> {
                        if (names.size() >= MAX_UNSIGNED_SHORT) {
                            throw new IllegalArgumentException("Palette exceeds IGC u16 limit");
                        }
                        names.add(name);
                        return names.size() - 1;
                    });
                    if (index == lastIndex) {
                        int length = runs.get(runs.size() - 1) + 1;
                        if (length > MAX_UNSIGNED_SHORT) {
                            throw new IllegalArgumentException("Run length exceeds IGC u16 limit: " + length);
                        }
                        runs.set(runs.size() - 1, length);
                    } else {
                        if (y < Short.MIN_VALUE || y > Short.MAX_VALUE) {
                            throw new IllegalArgumentException("Block y exceeds IGC i16 range: " + y);
                        }
                        runs.add(index);
                        runs.add(y);
                        runs.add(1);
                        lastIndex = index;
                    }
                    if (opaque.test(block)) break;
                }
                int runCount = runs.size() / 3;
                if (runCount > MAX_UNSIGNED_SHORT) {
                    throw new IllegalArgumentException("Column run count exceeds IGC u16 limit: " + runCount);
                }
                columns.add(runs.stream().mapToInt(Integer::intValue).toArray());
            }
        }

        ByteArrayOutputStream bytes = new ByteArrayOutputStream(4096);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeBytes("IGC");
            out.writeByte(1);
            out.writeShort(names.size());
            for (String name : names) out.writeUTF(name);
            for (int[] runs : columns) {
                out.writeShort(runs.length / 3);
                for (int value : runs) out.writeShort(value);
            }
        }
        return bytes.toByteArray();
    }

    /** Chunk x/z packed into one key. */
    public static long key(int chunkX, int chunkZ) {
        return (chunkX & 0xFFFFFFFFL) | ((chunkZ & 0xFFFFFFFFL) << 32);
    }

    /**
     * Per-dimension bounded bookkeeping that keeps the server's work and memory down. Ingot
     * re-renders a map region whenever one of its chunk files changes, so writes are worth avoiding:
     * <ul>
     *   <li>most block changes (mining, redstone, chests) don't change the surface, and
     *       an identical file isn't written again</li>
     *   <li>a chunk that keeps changing (flowing water, farms) is written at most every
     *       {@link #MIN_INTERVAL_MS}; the map only looks every few seconds anyway</li>
     * </ul>
     * Thread-safe: captures and writes may happen on different threads.
     */
    public static final class Tracker {
        public static final long MIN_INTERVAL_MS = 2000;
        public static final int DEFAULT_MAX_CHUNKS = 16_384;

        private record ChunkState(long lastWriteMs, long hash) {}

        private final Map<Long, ChunkState> entries;

        public Tracker() {
            this(DEFAULT_MAX_CHUNKS);
        }

        public Tracker(int maxChunks) {
            if (maxChunks <= 0) {
                throw new IllegalArgumentException("maxChunks must be positive");
            }
            this.entries = new LinkedHashMap<>(Math.min(256, maxChunks), 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, ChunkState> eldest) {
                    return size() > maxChunks;
                }
            };
        }

        /** Written recently; capturing again should wait (the chunk stays queued). */
        public synchronized boolean coolingDown(long key, long now) {
            ChunkState entry = entries.get(key);
            return entry != null && now - entry.lastWriteMs() < MIN_INTERVAL_MS;
        }

        /** Captured at least once since tracked (it can't change while unloaded). */
        public synchronized boolean captured(long key) {
            return entries.containsKey(key);
        }

        /** Records a capture; false when the data matches the last write, so skip writing. */
        public synchronized boolean changed(long key, byte[] data, long now) {
            CRC32C crc = new CRC32C();
            crc.update(data);
            long hash = ((long) data.length << 32) ^ crc.getValue();
            ChunkState previous = entries.put(key, new ChunkState(now, hash));
            return previous == null || previous.hash() != hash;
        }
    }

    /** Where live chunks go: the server folder, which is the server's working directory. */
    public static Path liveDir() {
        return Path.of(System.getProperty("user.dir"), ".ingot", "live");
    }

    private static String[] parseDimensionKey(String dimension) {
        if (dimension == null) {
            throw new IllegalArgumentException("Dimension key must not be null");
        }
        String[] parts = dimension.split(":", -1);
        if (parts.length != 2 || !isSafeSegment(parts[0]) || !isSafeSegment(parts[1])) {
            throw new IllegalArgumentException("Invalid dimension key: " + dimension);
        }
        return parts;
    }

    private static boolean isSafeSegment(String segment) {
        return !segment.isEmpty()
                && !segment.equals(".")
                && !segment.equals("..")
                && segment.indexOf('/') < 0
                && segment.indexOf('\\') < 0
                && segment.indexOf('\0') < 0;
    }

    /** Writes a chunk's file via a unique temp file and atomic move with fallback. */
    public static void write(Path liveDir, String dimension, int chunkX, int chunkZ, byte[] data) throws IOException {
        String[] key = parseDimensionKey(dimension);
        Path dir = liveDir.resolve(key[0]).resolve(key[1]).resolve((chunkX >> 5) + "." + (chunkZ >> 5));
        Files.createDirectories(dir);
        Path file = dir.resolve(chunkX + "." + chunkZ + ".bin");
        Path tmp = Files.createTempFile(dir, chunkX + "." + chunkZ + ".", ".tmp");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
