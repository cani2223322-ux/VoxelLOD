package com.voxelworkshop.lod.build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Построение и запись файла LOD одного региона {@code r.<rx>.<rz>.vlod}
 * (версия 2). Порт {@code lod/src/lodfile.rs}: {@code build}, {@code cell_of},
 * {@code merge_children}, {@code downsample}, {@code header_bytes},
 * {@code level_raw}, {@code compress_level}, {@code write}.
 *
 * <p>Раскладка — источник истины в {@code lod/src/lodfile.rs}, читатель —
 * {@link com.voxelworkshop.lod.VlodFile}. Всё little-endian, без выравнивания:
 * заголовок 4304 байта (таблица уровней — на смещении 4264), ячейка 8 байт
 * ({@code height, r, g, b, water_depth, flags, block_lo, block_hi}), каждый
 * уровень — свой zlib-поток, в файле они лежат от грубого к подробному.</p>
 *
 * <p>Синтаксис — Java 1.6: без лямбд, ромбовых скобок и try-with-resources.</p>
 */
public final class VlodWriter {

    /** Размер заголовка версии 2 в байтах. */
    public static final int HEADER_LEN = 4304;
    /** Число уровней детализации. */
    public static final int LEVELS = 5;
    /** Байт на ячейку на диске. */
    public static final int CELL_LEN = 8;
    /** Поддерживаемая версия формата. */
    public static final int VERSION = 2;
    /** Сторона самого подробного уровня (уровень 0). */
    public static final int MAX_SIDE = 512;
    /** Байт на запись таблицы уровней: {@code offset} u32 + {@code len} u32. */
    public static final int LEVEL_ENTRY_LEN = 8;
    /** Смещение таблицы уровней в файле (совпадает с {@code VlodFile}). */
    public static final int TABLE_AT = HEADER_LEN - LEVELS * LEVEL_ENTRY_LEN;
    /** Предел длины сжатого уровня: защита от мусора в заголовке. */
    public static final int MAX_LEVEL_BYTES = 16 * 1024 * 1024;

    /** Флаг ячейки «здесь есть данные». */
    public static final int FLAG_DATA = 1;
    /** Флаг ячейки «вода». */
    public static final int FLAG_WATER = 2;
    /** Флаг ячейки «листва/трава/растения». */
    public static final int FLAG_FOLIAGE = 4;
    /** Флаг ячейки «лёд/снег». */
    public static final int FLAG_ICE = 8;
    /** Флаг ячейки «лава». */
    public static final int FLAG_LAVA = 16;
    /** Флаг ячейки «прозрачное (стекло)». */
    public static final int FLAG_TRANSPARENT = 32;

    /** Магия файла. */
    private static final byte[] MAGIC = { (byte) 'V', (byte) 'L', (byte) 'O', (byte) 'D' };
    /** Начальное значение FNV-1a 64. */
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    /** Множитель FNV-1a 64. */
    private static final long FNV_PRIME = 0x100000001b3L;
    /** Строка-отпечаток таблицы цветов и правил блоков Java-сборщика. */
    private static final String GEN_SEED = "voxellod-java-colors-v1";
    /** Сколько раз пробуем переименовать временный файл в целевой. */
    private static final int RENAME_ATTEMPTS = 10;
    /** Пауза между попытками переименования, мс. */
    private static final long RENAME_PAUSE_MS = 50L;
    /** Биты класса блока, которые переживают слияние по большинству. */
    private static final int[] MERGE_BITS = {
        FLAG_WATER, FLAG_FOLIAGE, FLAG_ICE, FLAG_LAVA, FLAG_TRANSPARENT
    };

    /**
     * Отпечаток генератора мода: FNV-1a 64 по строке
     * {@value #GEN_SEED}. Готовые {@code .vlod} с другим отпечатком считаются
     * устаревшими и пересобираются. Совпадает по алгоритму с {@code fnv1a} в
     * {@code lod/src/lodfile.rs}.
     */
    public static final long GEN_HASH;

    static {
        byte[] seed = asciiBytes(GEN_SEED);
        GEN_HASH = fnv1a(FNV_OFFSET, seed, 0, seed.length);
    }

    private VlodWriter() {
    }

    // ------------------------------------------------------------------
    // Публичный API
    // ------------------------------------------------------------------

    /**
     * Собирает файл LOD целиком в памяти: заголовок с таблицей уровней плюс
     * пять сжатых уровней от грубого (32×32) к подробному (512×512).
     *
     * <p>Уровень 0 строится по столбцам плитки (только по присутствующим
     * чанкам), остальные получаются слиянием 2×2: высота — максимум, вода или
     * суша — по большинству детей, цвет и глубина воды — среднее.</p>
     *
     * @param tile            плитка региона 512×512 столбцов
     * @param colors          таблица цветов и классов блоков
     * @param sourceMtimeNs   время правки исходного {@code .mca} в нс UNIX
     * @param sourceLen       размер исходного {@code .mca} в байтах
     * @param genHash         отпечаток генератора (см. {@link #GEN_HASH})
     * @return байты файла {@code .vlod}
     */
    public static byte[] encode(RegionTile tile, LodColors colors, long sourceMtimeNs,
            long sourceLen, long genHash) {
        if (tile == null) {
            throw new IllegalArgumentException("плитка LOD не задана");
        }
        LodColors palette = colors == null ? new LodColors() : colors;

        byte[][] levels = buildLevels(tile, palette);

        // Уровни пишутся от грубого к подробному: мод читает заголовок и нужный
        // ему дальний уровень, не трогая остальные.
        byte[][] packed = new byte[LEVELS][];
        int[] offset = new int[LEVELS];
        int[] len = new int[LEVELS];
        int at = HEADER_LEN;
        for (int level = LEVELS - 1; level >= 0; level--) {
            packed[level] = compressLevel(levels[level], level);
            offset[level] = at;
            len[level] = packed[level].length;
            at += len[level];
        }

        byte[] header = headerBytes(tile, offset, len, sourceMtimeNs, sourceLen, genHash);
        ByteArrayOutputStream out = new ByteArrayOutputStream(at);
        out.write(header, 0, header.length);
        for (int level = LEVELS - 1; level >= 0; level--) {
            out.write(packed[level], 0, packed[level].length);
        }
        return out.toByteArray();
    }

    /**
     * Атомарно пишет готовые байты LOD в целевой файл.
     *
     * <p>Сначала пишется временный файл {@code <имя>.tmp} рядом с целевым
     * (обрывок прошлого запуска удаляется), затем он переименовывается. На
     * Windows {@link File#renameTo} не заменяет существующий файл и может
     * временно отвалиться, если файл в этот момент открыт на чтение модом,
     * поэтому цель сначала удаляется, а попытки повторяются.</p>
     *
     * @param target целевой файл {@code r.<rx>.<rz>.vlod}
     * @param data   байты из {@link #encode}
     * @throws IOException не удалось создать папку, записать или переименовать
     */
    public static void write(File target, byte[] data) throws IOException {
        if (target == null) {
            throw new IOException("не задан путь файла LOD");
        }
        if (data == null || data.length == 0) {
            throw new IOException("нечего записывать в " + target);
        }

        File dir = target.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("не удалось создать папку " + dir);
        }

        File tmp = new File(dir, target.getName() + ".tmp");
        // Обрывок прошлого запуска не должен мешать записи.
        if (tmp.exists() && !tmp.delete()) {
            throw new IOException("не удалось удалить старый " + tmp);
        }

        boolean written = false;
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(data);
            out.flush();
            written = true;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException closeError) {
                    written = false;
                }
            }
            if (!written) {
                tmp.delete();
            }
        }
        if (!written) {
            throw new IOException("не удалось записать " + tmp);
        }

        for (int attempt = 1; attempt <= RENAME_ATTEMPTS; attempt++) {
            // Цель может быть открыта на чтение модом: сначала сносим её, потом
            // пробуем переименовать временный файл (на Windows renameTo не
            // заменяет существующий файл).
            boolean occupied = target.exists() && !target.delete();
            if (!occupied && tmp.renameTo(target)) {
                return;
            }
            if (attempt < RENAME_ATTEMPTS) {
                pause(RENAME_PAUSE_MS);
            }
        }
        tmp.delete();
        throw new IOException("не удалось переименовать " + tmp + " в " + target
                + " за " + RENAME_ATTEMPTS + " попыток");
    }

    // ------------------------------------------------------------------
    // Построение уровней
    // ------------------------------------------------------------------

    /**
     * Строит все уровни: 512×512 по столбцам плитки, дальше — слияние 2×2.
     * Каждый уровень — распакованные ячейки по 8 байт, индекс {@code z·side+x}.
     */
    private static byte[][] buildLevels(RegionTile tile, LodColors colors) {
        byte[][] levels = new byte[LEVELS][];
        byte[] base = new byte[MAX_SIDE * MAX_SIDE * CELL_LEN];
        fillBase(tile, colors, base);
        levels[0] = base;
        for (int level = 1; level < LEVELS; level++) {
            int prevSide = MAX_SIDE >> (level - 1);
            levels[level] = downsample(levels[level - 1], prevSide);
        }
        return levels;
    }

    /**
     * Заполняет уровень 0: ячейка на столбец присутствующего чанка. Тень
     * рельефа берётся по северному соседу внутри плитки (как {@code map.rs}),
     * пустой столбец даёт пустую ячейку без {@code FLAG_DATA}.
     */
    private static void fillBase(RegionTile tile, LodColors colors, byte[] base) {
        for (int cz = 0; cz < RegionTile.CHUNKS_PER_SIDE; cz++) {
            for (int cx = 0; cx < RegionTile.CHUNKS_PER_SIDE; cx++) {
                if (!tile.hasChunk(cx, cz)) {
                    continue;
                }
                for (int z = 0; z < 16; z++) {
                    int lz = cz * 16 + z;
                    for (int x = 0; x < 16; x++) {
                        int lx = cx * 16 + x;
                        int index = lz * MAX_SIDE + lx;
                        int block = tile.block(index);
                        if (block == 0) {
                            // Пустая ячейка — все поля нули (Cell::default).
                            continue;
                        }
                        int height = tile.height(index);
                        int waterDepth = tile.waterDepth(index);
                        int north = northHeight(tile, lx, lz);
                        int color = colors.columnColor(block, tile.meta(index),
                                tile.biome(index), height, waterDepth, north);
                        int flags = FLAG_DATA | colors.flags(block);
                        putCell(base, index * CELL_LEN, height,
                                (color >> 16) & 0xFF, (color >> 8) & 0xFF, color & 0xFF,
                                waterDepth, flags, block);
                    }
                }
            }
        }
    }

    /**
     * Высота столбца на один блок севернее (в той же плитке) или -1, если
     * соседа нет или его чанк отсутствует — как в {@code map.rs}.
     */
    private static int northHeight(RegionTile tile, int lx, int lz) {
        if (lz <= 0) {
            return -1;
        }
        if (!tile.hasChunk(lx >> 4, (lz - 1) >> 4)) {
            return -1;
        }
        return tile.height((lz - 1) * MAX_SIDE + lx);
    }

    /** Уменьшает уровень вдвое: блок 2×2 → ячейка, с учётом класса блока. */
    private static byte[] downsample(byte[] src, int srcSide) {
        int side = srcSide / 2;
        byte[] out = new byte[side * side * CELL_LEN];
        int[] children = new int[4];
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int row0 = (z * 2) * srcSide * CELL_LEN;
                int row1 = (z * 2 + 1) * srcSide * CELL_LEN;
                int col0 = x * 2 * CELL_LEN;
                children[0] = row0 + col0;
                children[1] = row0 + col0 + CELL_LEN;
                children[2] = row1 + col0;
                children[3] = row1 + col0 + CELL_LEN;
                mergeChildren(src, children, out, (z * side + x) * CELL_LEN);
            }
        }
        return out;
    }

    /**
     * Слияние блока 2×2 в одну ячейку.
     *
     * <p>Сначала выбирается класс: дети с данными делятся на «воду» и «сушу»;
     * побеждает большинство, при равенстве — суша. Дальше считаются только
     * дети победившего класса: высота — максимум (горы не оседают), цвет и
     * {@code water_depth} — среднее, флаги — те, что есть у большинства,
     * {@code block} — первого.</p>
     */
    private static void mergeChildren(byte[] src, int[] children, byte[] dst, int out) {
        int live = 0;
        int water = 0;
        for (int i = 0; i < 4; i++) {
            int cellFlags = src[children[i] + 5] & 0xFF;
            if ((cellFlags & FLAG_DATA) != 0) {
                live++;
                if ((cellFlags & FLAG_WATER) != 0) {
                    water++;
                }
            }
        }
        if (live == 0) {
            clearCell(dst, out);
            return;
        }

        boolean wet = water * 2 > live;
        int n = 0;
        for (int i = 0; i < 4; i++) {
            int at = children[i];
            int cellFlags = src[at + 5] & 0xFF;
            if ((cellFlags & FLAG_DATA) != 0 && ((cellFlags & FLAG_WATER) != 0) == wet) {
                n++;
            }
        }
        if (n == 0) {
            clearCell(dst, out);
            return;
        }

        int height = 0;
        int red = 0;
        int green = 0;
        int blue = 0;
        int depth = 0;
        int seen = 0;
        int block = 0;
        boolean firstPicked = true;
        for (int i = 0; i < 4; i++) {
            int at = children[i];
            int cellFlags = src[at + 5] & 0xFF;
            if ((cellFlags & FLAG_DATA) == 0 || ((cellFlags & FLAG_WATER) != 0) != wet) {
                continue;
            }
            if (firstPicked) {
                block = (src[at + 6] & 0xFF) | ((src[at + 7] & 0xFF) << 8);
                firstPicked = false;
            }
            int childHeight = src[at] & 0xFF;
            if (childHeight > height) {
                height = childHeight;
            }
            red += src[at + 1] & 0xFF;
            green += src[at + 2] & 0xFF;
            blue += src[at + 3] & 0xFF;
            depth += src[at + 4] & 0xFF;
            seen |= cellFlags;
        }

        int flags = FLAG_DATA;
        for (int b = 0; b < MERGE_BITS.length; b++) {
            int bit = MERGE_BITS[b];
            if ((seen & bit) == 0) {
                continue;
            }
            int count = 0;
            for (int i = 0; i < 4; i++) {
                if ((src[children[i] + 5] & 0xFF & bit) != 0) {
                    count++;
                }
            }
            if (count * 2 > n) {
                flags |= bit;
            }
        }

        putCell(dst, out, height, avg(red, n), avg(green, n), avg(blue, n),
                avg(depth, n), flags, block);
    }

    /** Округлённое среднее как в Rust: {@code (sum + n/2) / n}, не больше 255. */
    private static int avg(int sum, int n) {
        int value = (sum + n / 2) / n;
        return value > 255 ? 255 : value;
    }

    // ------------------------------------------------------------------
    // Ячейки на диске
    // ------------------------------------------------------------------

    /** Ячейка на диске: {@code height, r, g, b, water_depth, flags, block_lo, block_hi}. */
    private static void putCell(byte[] dst, int at, int height, int red, int green, int blue,
            int depth, int flags, int block) {
        dst[at] = (byte) (height & 0xFF);
        dst[at + 1] = (byte) (red & 0xFF);
        dst[at + 2] = (byte) (green & 0xFF);
        dst[at + 3] = (byte) (blue & 0xFF);
        dst[at + 4] = (byte) (depth & 0xFF);
        dst[at + 5] = (byte) (flags & 0xFF);
        dst[at + 6] = (byte) (block & 0xFF);
        dst[at + 7] = (byte) ((block >> 8) & 0xFF);
    }

    /** Пустая ячейка: восемь нулей (без {@code FLAG_DATA}). */
    private static void clearCell(byte[] dst, int at) {
        for (int i = 0; i < CELL_LEN; i++) {
            dst[at + i] = 0;
        }
    }

    // ------------------------------------------------------------------
    // Заголовок и сжатие
    // ------------------------------------------------------------------

    /**
     * Заголовок ровно по {@code header_bytes} из Rust: магия, версия, число
     * уровней, резерв, {@code rx}, {@code rz}, {@code present} (16 × u64),
     * {@code timestamps} (1024 × u32), {@code source_mtime_ns},
     * {@code source_len}, {@code gen_hash}, таблица уровней.
     */
    private static byte[] headerBytes(RegionTile tile, int[] offset, int[] len,
            long sourceMtimeNs, long sourceLen, long genHash) {
        ByteBuffer bb = ByteBuffer.allocate(HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN);
        bb.put(MAGIC);
        bb.putShort((short) VERSION);
        bb.put((byte) LEVELS);
        bb.put((byte) 0); // резерв
        bb.putInt(tile.rx);
        bb.putInt(tile.rz);

        long[] present = tile.present;
        for (int i = 0; i < 16; i++) {
            bb.putLong(present != null && i < present.length ? present[i] : 0L);
        }
        int[] stamps = tile.timestamps;
        for (int i = 0; i < 1024; i++) {
            bb.putInt(stamps != null && i < stamps.length ? stamps[i] : 0);
        }
        bb.putLong(sourceMtimeNs);
        bb.putLong(sourceLen);
        bb.putLong(genHash);
        for (int level = 0; level < LEVELS; level++) {
            bb.putInt(offset[level]);
            bb.putInt(len[level]);
        }

        byte[] out = bb.array();
        if (out.length != HEADER_LEN) {
            // Раскладка заголовка разъехалась — дальше писать нельзя.
            throw new IllegalStateException("заголовок LOD " + out.length
                    + " байт вместо " + HEADER_LEN);
        }
        return out;
    }

    /** Сжимает один уровень отдельным zlib-потоком (уровень как в flate2). */
    private static byte[] compressLevel(byte[] raw, int level) {
        if (raw == null) {
            throw new IllegalStateException("уровень LOD " + level + " не построен");
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(64, raw.length / 4));
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false); // false — zlib
        try {
            DeflaterOutputStream out = new DeflaterOutputStream(buffer, deflater, 8192);
            try {
                out.write(raw);
                out.finish();
                out.flush();
            } finally {
                out.close();
            }
        } catch (IOException e) {
            // ByteArrayOutputStream не бросает — сюда попасть можно только чудом.
            throw new IllegalStateException("не удалось сжать уровень LOD " + level
                    + ": " + e.getMessage(), e);
        } finally {
            deflater.end();
        }

        byte[] packed = buffer.toByteArray();
        if (packed.length == 0 || packed.length > MAX_LEVEL_BYTES) {
            throw new IllegalStateException("уровень LOD " + level + " слишком велик: "
                    + packed.length + " байт");
        }
        return packed;
    }

    // ------------------------------------------------------------------
    // Мелочи
    // ------------------------------------------------------------------

    /** FNV-1a 64 по срезу байт — как {@code fnv1a} в {@code lod/src/lodfile.rs}. */
    private static long fnv1a(long hash, byte[] bytes, int off, int len) {
        long value = hash;
        for (int i = off; i < off + len; i++) {
            value ^= bytes[i] & 0xFFL;
            value *= FNV_PRIME;
        }
        return value;
    }

    /** Байты ASCII-строки (без {@code getBytes} и его исключений). */
    private static byte[] asciiBytes(String s) {
        byte[] out = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            out[i] = (byte) (s.charAt(i) & 0xFF);
        }
        return out;
    }

    /** Пауза между попытками переименования; прерывание только фиксируем. */
    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
