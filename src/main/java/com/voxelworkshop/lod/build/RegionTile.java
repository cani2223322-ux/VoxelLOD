package com.voxelworkshop.lod.build;

import java.io.File;
import java.io.IOException;

/**
 * Готовая плитка одного региона: 512×512 столбцов и маска присутствия чанков.
 * Порт {@code RegionTile} из {@code lod/src/world.rs}.
 *
 * <p>Столбцы хранятся не объектами, а пятью плоскими массивами на
 * {@code 512*512} элементов ({@code short} на высоту и id, {@code byte} на
 * meta/биом/воду): на плитку это ~1.8 МиБ и пять аллокаций вместо 262 144
 * объектов. Незаполненные ячейки — нули, что совпадает с «пустым столбцом»
 * прежней реализации.</p>
 *
 * <p>Индекс ячейки — {@code i = lz * 512 + lx}; те же индексы принимают
 * аксессоры {@link #height(int)}, {@link #block(int)}, {@link #meta(int)},
 * {@link #biome(int)}, {@link #waterDepth(int)}.</p>
 */
public final class RegionTile {

    /** Столбцов по стороне плитки: 32 чанка по 16 столбцов. */
    public static final int TILE = 512;
    /** Чанков по стороне региона. */
    public static final int CHUNKS_PER_SIDE = 32;
    /** Блоков по стороне региона. */
    public static final int REGION_BLOCKS = TILE;
    /** Столбцов в плитке (512×512). */
    public static final int CELLS = TILE * TILE;

    /** Координата региона по X. */
    public final int rx;
    /** Координата региона по Z. */
    public final int rz;
    /** Бит на чанк, индекс {@code (cz & 31) * 32 + (cx & 31)}. */
    public final long[] present;
    /** Метки времени чанков, индекс тот же, что и в маске. */
    public final int[] timestamps;

    /** Высота верхнего видимого блока по столбцу (0 — данных нет). */
    public final short[] height;
    /** id блока по столбцу (0 — данных нет). */
    public final short[] block;
    /** meta блока по столбцу (0..15). */
    public final byte[] meta;
    /** Биом столбца (0..255 беззнаково). */
    public final byte[] biome;
    /** Глубина воды по столбцу (0..255 беззнаково). */
    public final byte[] water;

    /**
     * Итоги чтения региона (может быть {@code null}, если плитку собрали
     * вручную). Поле для логов сборщика.
     */
    public RegionReader.Stats stats;

    public RegionTile(int rx, int rz) {
        this.rx = rx;
        this.rz = rz;
        this.present = new long[16];
        this.timestamps = new int[CHUNKS_PER_SIDE * CHUNKS_PER_SIDE];
        this.height = new short[CELLS];
        this.block = new short[CELLS];
        this.meta = new byte[CELLS];
        this.biome = new byte[CELLS];
        this.water = new byte[CELLS];
    }

    /** Есть ли чанк в этой плитке (локальные координаты чанка 0..31). */
    public boolean hasChunk(int localCx, int localCz) {
        if (localCx < 0 || localCz < 0
                || localCx >= CHUNKS_PER_SIDE || localCz >= CHUNKS_PER_SIDE) {
            return false;
        }
        int index = localCz * CHUNKS_PER_SIDE + localCx;
        return ((present[index >> 6] >>> (index & 63)) & 1L) == 1L;
    }

    /** Метка времени чанка (0, если чанка нет). */
    public int timestamp(int localCx, int localCz) {
        if (localCx < 0 || localCz < 0
                || localCx >= CHUNKS_PER_SIDE || localCz >= CHUNKS_PER_SIDE) {
            return 0;
        }
        return timestamps[localCz * CHUNKS_PER_SIDE + localCx];
    }

    // ------------------------------------------------------------------
    // Аксессоры по индексу i = lz * 512 + lx
    // ------------------------------------------------------------------

    /** Высота столбца по индексу (0 — данных нет). */
    public int height(int i) {
        if (i < 0 || i >= CELLS) {
            return 0;
        }
        return height[i] & 0xFFFF;
    }

    /** id блока столбца по индексу (0 — воздуха/нет данных). */
    public int block(int i) {
        if (i < 0 || i >= CELLS) {
            return 0;
        }
        return block[i] & 0xFFFF;
    }

    /** meta блока столбца по индексу (0..15). */
    public int meta(int i) {
        if (i < 0 || i >= CELLS) {
            return 0;
        }
        return meta[i] & 0x0F;
    }

    /** Биом столбца по индексу (0..255 беззнаково). */
    public int biome(int i) {
        if (i < 0 || i >= CELLS) {
            return 0;
        }
        return biome[i] & 0xFF;
    }

    /** Глубина воды по индексу (0..255 беззнаково). */
    public int waterDepth(int i) {
        if (i < 0 || i >= CELLS) {
            return 0;
        }
        return water[i] & 0xFF;
    }

    /**
     * Копирует столбцы чанка в плитку. Координаты чанка проверяются на
     * принадлежность региону — как в {@code read_tile} из world.rs.
     *
     * @return {@code true}, если чанк принадлежит плитке и скопирован;
     *         {@code false} — чанк из другого региона (считать битым)
     */
    public boolean putChunk(ChunkColumns chunk, int timestamp) {
        if (chunk == null) {
            return false;
        }
        if ((chunk.x >> 5) != rx || (chunk.z >> 5) != rz) {
            return false;
        }

        int cx = chunk.x & 31;
        int cz = chunk.z & 31;
        int index = cz * CHUNKS_PER_SIDE + cx;
        present[index >> 6] |= 1L << (index & 63);
        timestamps[index] = timestamp;

        int baseX = cx * 16;
        int baseZ = cz * 16;
        for (int z = 0; z < 16; z++) {
            int row = (baseZ + z) * TILE + baseX;
            int srcRow = z * 16;
            for (int x = 0; x < 16; x++) {
                int src = srcRow + x;
                int dst = row + x;
                height[dst] = (short) chunk.heightAt(src);
                block[dst] = (short) chunk.blockAt(src);
                meta[dst] = (byte) chunk.metaAt(src);
                biome[dst] = (byte) chunk.biomeAt(src);
                water[dst] = (byte) chunk.waterAt(src);
            }
        }
        return true;
    }

    /**
     * Читает один регион в плитку. Ошибка разбора чанка (NBT или координаты
     * не из этого региона) — {@code broken}, чанк пропускается, исключения нет.
     *
     * @param mca     файл {@code r.<rx>.<rz>.mca}
     * @param rx      координата региона по X
     * @param rz      координата региона по Z
     * @param ceiling измерение с потолком (Нижний мир)
     * @throws IOException ошибка уровня файла (см. {@link RegionReader#read})
     */
    public static RegionTile read(File mca, int rx, int rz, final boolean ceiling)
            throws IOException {
        final RegionTile tile = new RegionTile(rx, rz);
        final int[] failed = new int[1];

        RegionReader.Stats regionStats = RegionReader.read(mca,
                new RegionReader.ChunkVisitor() {
                    public void chunk(int index, int timestamp, byte[] data, int len) {
                        ChunkColumns chunk;
                        try {
                            // Буфер чтения переиспользуется, копию не делаем:
                            // разбор идёт прямо из data[0, len).
                            chunk = ChunkColumns.decode(data, len, ceiling);
                        } catch (IOException bad) {
                            failed[0]++;
                            return;
                        } catch (RuntimeException bad) {
                            failed[0]++;
                            return;
                        }
                        if (!tile.putChunk(chunk, timestamp)) {
                            failed[0]++;
                        }
                    }
                });

        // Регион уже посчитал чанк успешным — переносим неудачные разборы в broken.
        regionStats.chunks -= failed[0];
        if (regionStats.chunks < 0) {
            regionStats.chunks = 0;
        }
        regionStats.broken += failed[0];
        tile.stats = regionStats;
        return tile;
    }
}
