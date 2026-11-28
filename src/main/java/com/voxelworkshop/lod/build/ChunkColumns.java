package com.voxelworkshop.lod.build;

import java.io.IOException;

/**
 * Разбор одного чанка (несжатого NBT из .mca) в 256 столбцов.
 *
 * <p>Порт {@code decode_with} из {@code lod/src/chunk.rs}, поведение повторено
 * один в один:</p>
 * <ul>
 *   <li>корень → {@code Level}; нет {@code Level}/{@code xPos}/{@code zPos} —
 *       ошибка;</li>
 *   <li>секции из {@code Sections} (список compound'ов), поле {@code Y} в 0..15,
 *       {@code Blocks} ровно 4096 байт, {@code Data} ровно 2048,
 *       необязательное {@code Add} ровно 2048 — иначе секция пропускается;</li>
 *   <li>id = {@code Blocks} | ({@code Add} << 8), meta — младший/старший ниббл
 *       {@code Data} (чётный индекс — младший);</li>
 *   <li>{@code Biomes} 256 байт, иначе биом 0;</li>
 *   <li>поиск первого видимого блока сверху, {@link #TRANSPARENT_IDS}
 *       прозрачные, вода 8/9 и глубина воды, лёд 79;</li>
 *   <li>{@code ceiling} — Нижний мир: поиск начинается с y=127 и сначала
 *       пропускаются сплошные видимые блоки вниз от самого верха.</li>
 * </ul>
 *
 * <p>Высотная карта: в 1.7.10 {@code HeightMap} — байтовый массив из 256
 * значений (первый воздух над столбцом). Значение берётся беззнаково и
 * ограничивается 255, как {@code .min(255)} в Rust; если карты нет или она
 * другого типа (например, IntArray) — поиск идёт с 255.</p>
 *
 * <p><b>Память.</b> Раньше результат был массивом из 256 объектов
 * {@code Column} (на регион — до 524 288 объектов). Теперь это пять массивов
 * по 256 элементов: одна аллокация на чанк вместо 256 объектов и массива
 * ссылок.</p>
 *
 * <p><b>Безопасность.</b> NBT разбирает свой {@link NbtReader}, а не
 * {@code CompressedStreamTools} 1.7.10: там {@code NBTTagByteArray} считает
 * размер как {@code 8 * len} в {@code int}, переполняется, и до проверки
 * размера выделяется {@code new byte[len]} до 2 ГБ. Здесь каждая длина
 * проверяется до выделения памяти.</p>
 */
public final class ChunkColumns {

    /** Блоков в секции (16*16*16). */
    public static final int SECTION_BLOCKS = 4096;
    /** Нибблов в секции (4096/2). */
    public static final int SECTION_NIBBLES = 2048;
    /** Длина Biomes и HeightMap. */
    public static final int BIOMES_LEN = 256;
    /** Секций по высоте. */
    public static final int SECTIONS = 16;
    /** Столбцов в чанке. */
    public static final int COLUMNS = 256;

    /** Прозрачные блоки — как {@code TRANSPARENT} в lod/src/chunk.rs. */
    public static final int[] TRANSPARENT_IDS = {
        31, 32, 37, 38, 39, 40, 50, 51, 55, 59, 63, 65, 66, 68, 69, 75, 76, 77,
        83, 104, 105, 106, 141, 142, 143, 175
    };

    /** Вода (стоячая). */
    public static final int WATER = 8;
    /** Вода (текущая) — вместе с 8 составляет {@code WATER=[8,9]} в Rust. */
    public static final int WATER_FLOWING = 9;
    /** Лёд: тоже считается водой при подсчёте глубины. */
    public static final int ICE = 79;

    /** Таблица прозрачности по id блока (быстрее, чем перебор массива). */
    private static final boolean[] TRANSPARENT = new boolean[4096];

    static {
        for (int i = 0; i < TRANSPARENT_IDS.length; i++) {
            TRANSPARENT[TRANSPARENT_IDS[i]] = true;
        }
    }

    /** Координата чанка по X (мировая, из Level). */
    public final int x;
    /** Координата чанка по Z (мировая, из Level). */
    public final int z;

    /** y самого верхнего видимого блока, индекс {@code lz * 16 + lx}. */
    public final short[] height;
    /** id блока с учётом Add (0..4095). */
    public final short[] block;
    /** damage/meta блока (0..15). */
    public final byte[] meta;
    /** Биом столбца (0..255 беззнаково), 0 — если в чанке нет Biomes. */
    public final byte[] biome;
    /** Глубина воды 1..255 беззнаково; 0 — если воды нет. */
    public final byte[] water;

    /** Пустой чанк: все столбцы — нули, как {@code Column::default()} в Rust. */
    public ChunkColumns(int x, int z) {
        this.x = x;
        this.z = z;
        this.height = new short[COLUMNS];
        this.block = new short[COLUMNS];
        this.meta = new byte[COLUMNS];
        this.biome = new byte[COLUMNS];
        this.water = new byte[COLUMNS];
    }

    /** Высота столбца по индексу {@code lz * 16 + lx} (0, если данных нет). */
    public int heightAt(int index) {
        if (index < 0 || index >= COLUMNS) {
            return 0;
        }
        return height[index] & 0xFFFF;
    }

    /** id блока столбца по индексу (0 — воздуха/нет данных). */
    public int blockAt(int index) {
        if (index < 0 || index >= COLUMNS) {
            return 0;
        }
        return block[index] & 0xFFFF;
    }

    /** meta блока столбца по индексу (0..15). */
    public int metaAt(int index) {
        if (index < 0 || index >= COLUMNS) {
            return 0;
        }
        return meta[index] & 0xFF;
    }

    /** Биом столбца по индексу (0..255 беззнаково). */
    public int biomeAt(int index) {
        if (index < 0 || index >= COLUMNS) {
            return 0;
        }
        return biome[index] & 0xFF;
    }

    /** Глубина воды по индексу (0..255 беззнаково). */
    public int waterAt(int index) {
        if (index < 0 || index >= COLUMNS) {
            return 0;
        }
        return water[index] & 0xFF;
    }

    /** true, если id блока прозрачный (как {@code TRANSPARENT.contains}). */
    public static boolean isTransparent(int id) {
        return id >= 0 && id < TRANSPARENT.length && TRANSPARENT[id];
    }

    /** true, если id — вода (8 или 9). */
    public static boolean isWater(int id) {
        return id == WATER || id == WATER_FLOWING;
    }

    /** Верхний мир: поиск сверху без потолка, длина — весь массив. */
    public static ChunkColumns decode(byte[] nbt) throws IOException {
        return decode(nbt, nbt == null ? 0 : nbt.length, false);
    }

    /**
     * Разбирает несжатый NBT чанка; длина — весь массив.
     *
     * @param nbt     байты NBT (после распаковки региона)
     * @param ceiling измерение с потолком (Нижний мир)
     * @throws IOException если NBT не читается или в нём нет нужных полей
     */
    public static ChunkColumns decode(byte[] nbt, boolean ceiling) throws IOException {
        return decode(nbt, nbt == null ? 0 : nbt.length, ceiling);
    }

    /**
     * Разбирает NBT чанка из {@code data[0, len)} — без копирования буфера.
     * Так {@link RegionReader} отдаёт распакованный чанк прямо из своего
     * переиспользуемого буфера: лишней копии на чанк больше нет.
     *
     * @param data    буфер с NBT (после распаковки региона)
     * @param len     длина полезных данных в {@code data}
     * @param ceiling измерение с потолком (Нижний мир)
     * @throws IOException если NBT не читается или в нём нет нужных полей
     */
    public static ChunkColumns decode(byte[] data, int len, boolean ceiling) throws IOException {
        if (data == null || len <= 0) {
            throw new IOException("пустые данные чанка");
        }
        if (len > data.length) {
            throw new IOException("длина данных чанка больше буфера: " + len
                    + " при длине " + data.length);
        }

        NbtReader.Compound root = NbtReader.parse(data, 0, len);
        NbtReader.Compound level = NbtReader.compound(root, "Level");
        if (level == null) {
            throw new IOException("в NBT чанка нет поля Level");
        }
        Integer posX = NbtReader.getInt(level, "xPos");
        Integer posZ = NbtReader.getInt(level, "zPos");
        if (posX == null || posZ == null) {
            throw new IOException("в Level нет полей xPos/zPos");
        }

        final int chunkX = posX.intValue();
        final int chunkZ = posZ.intValue();

        // Секции: blocks/add/data по индексу y (null — секции нет).
        byte[][] secBlocks = new byte[SECTIONS][];
        byte[][] secAdd = new byte[SECTIONS][];
        byte[][] secData = new byte[SECTIONS][];
        NbtReader.NbtList sections = NbtReader.getList(level, "Sections");
        int sectionCount = sections == null ? 0 : sections.size();
        for (int i = 0; i < sectionCount; i++) {
            // Мусор в секции — просто пропускаем её, как в Rust.
            readSection(sections.compoundAt(i), secBlocks, secAdd, secData);
        }

        byte[] biomes = readByteArray(level, "Biomes", BIOMES_LEN);
        byte[] heightmap = readByteArray(level, "HeightMap", BIOMES_LEN);

        ChunkColumns chunk = new ChunkColumns(chunkX, chunkZ);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int idx = lz * 16 + lx;
                chunk.biome[idx] = biomes != null ? biomes[idx] : 0;

                int top;
                if (ceiling) {
                    top = 127;
                } else if (heightmap != null) {
                    top = Math.min(heightmap[idx] & 0xFF, 255);
                } else {
                    top = 255;
                }

                // Сначала только высота: id и meta дочитываются отдельно, чтобы
                // не заводить int[3] на каждый из 256 столбцов.
                int y = firstVisible(secBlocks, secAdd, lx, lz, top, ceiling);
                if (y < 0) {
                    continue;
                }
                int id = blockIdAt(secBlocks, secAdd, lx, lz, y);
                chunk.height[idx] = (short) y;
                chunk.block[idx] = (short) id;
                chunk.meta[idx] = (byte) blockMetaAt(secData, lx, lz, y);

                if (isWater(id)) {
                    int depth = 1;
                    int below = y;
                    while (below > 0) {
                        below--;
                        int b = blockIdAt(secBlocks, secAdd, lx, lz, below);
                        if (isWater(b) || b == ICE) {
                            if (depth < 255) {
                                // saturating_add(1) для u8
                                depth++;
                            }
                        } else {
                            break;
                        }
                    }
                    chunk.water[idx] = (byte) depth;
                }
            }
        }

        return chunk;
    }

    /**
     * Читает байтовый массив ровно нужной длины; {@code null}, если поля нет,
     * длина другая или тег другого типа. {@code null} — это «данных нет»,
     * как {@code .filter(|b| b.len() == BIOMES_LEN)} в Rust.
     */
    private static byte[] readByteArray(NbtReader.Compound tag, String key, int expected) {
        byte[] value = NbtReader.getByteArray(tag, key);
        if (value != null && value.length == expected) {
            return value;
        }
        return null;
    }

    /** Разбирает одну секцию в общие массивы; негодная секция пропускается. */
    private static void readSection(NbtReader.Compound sec, byte[][] blocks, byte[][] add,
                                    byte[][] data) {
        if (sec == null) {
            return;
        }

        Byte sectionY = NbtReader.getByte(sec, "Y");
        if (sectionY == null) {
            return;
        }
        int y = sectionY.intValue();
        if (y < 0 || y > 15) {
            return;
        }

        byte[] secBlocks = NbtReader.getByteArray(sec, "Blocks");
        if (secBlocks == null || secBlocks.length != SECTION_BLOCKS) {
            return;
        }

        byte[] secData = NbtReader.getByteArray(sec, "Data");
        if (secData == null || secData.length != SECTION_NIBBLES) {
            return;
        }

        // Add нет — секция валидна; Add есть, но не байтовый массив или не того
        // размера — секция считается битой и пропускается (как в Rust).
        byte[] secAdd = NbtReader.getByteArray(sec, "Add");
        if (secAdd != null && secAdd.length != SECTION_NIBBLES) {
            return;
        }

        blocks[y] = secBlocks;
        add[y] = secAdd;
        data[y] = secData;
    }

    /** id блока с учётом Add (0 — воздуха/нет секции). */
    private static int blockIdAt(byte[][] blocks, byte[][] add, int x, int z, int y) {
        int sy = y >> 4;
        byte[] secBlocks = blocks[sy];
        if (secBlocks == null) {
            return 0;
        }
        int i = (y & 15) * 256 + z * 16 + x;
        int id = secBlocks[i] & 0xFF;

        byte[] secAdd = add[sy];
        if (secAdd != null) {
            int nibble = secAdd[i >> 1] & 0xFF;
            int high = (i & 1) == 0 ? (nibble & 0x0F) : (nibble >> 4);
            id |= high << 8;
        }
        return id;
    }

    /** meta блока из Data (чётный индекс — младший ниббл). */
    private static int blockMetaAt(byte[][] data, int x, int z, int y) {
        byte[] secData = data[y >> 4];
        if (secData == null) {
            return 0;
        }
        int i = (y & 15) * 256 + z * 16 + x;
        int nibble = secData[i >> 1] & 0xFF;
        return (i & 1) == 0 ? (nibble & 0x0F) : (nibble >> 4);
    }

    /**
     * Первый видимый блок при поиске сверху — порт {@code first_visible}.
     *
     * <p>Возвращается только y: id и meta дочитываются отдельно, поэтому на
     * столбец не создаётся ни массива, ни объекта.</p>
     *
     * @return y видимого блока или -1, если видимого блока нет
     */
    private static int firstVisible(byte[][] blocks, byte[][] add,
                                    int x, int z, int top, boolean ceiling) {
        int y = top;
        if (ceiling) {
            // Пропускаем сплошные видимые блоки вниз от самого верха.
            while (y > 0) {
                int block = blockIdAt(blocks, add, x, z, y);
                if (block == 0 || isTransparent(block)) {
                    break;
                }
                y--;
            }
        }
        while (true) {
            int block = blockIdAt(blocks, add, x, z, y);
            if (block != 0 && !isTransparent(block)) {
                return y;
            }
            if (y == 0) {
                return -1;
            }
            y--;
        }
    }
}
