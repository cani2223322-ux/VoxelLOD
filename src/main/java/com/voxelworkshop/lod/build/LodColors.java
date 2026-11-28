package com.voxelworkshop.lod.build;

import net.minecraft.block.Block;
import net.minecraft.block.material.MapColor;

/**
 * Цвета и флаги блоков — порт {@code lod/src/color.rs} (плюс то немногое, что
 * нужно от {@code lod/src/registry.rs}).
 *
 * <p>Цвета возвращаются готовым {@code int} в виде {@code 0xRRGGBB}, а не
 * массивом из трёх байт: так их проще класть в пиксели и сравнивать.</p>
 *
 * <p>Откуда берётся цвет блока:</p>
 * <ul>
 *   <li>ваниль (id &lt; 176) — таблица {@link #baseColor(int, int)} как в Rust,
 *       плюс тонировка травы/листвы/воды по биому;</li>
 *   <li>блоки модов (id &ge; 176) — имя из реестра блоков игры
 *       ({@code Block.blockRegistry.getNameForObject}); подсказка по имени
 *       ({@link #nameColor(String)}), иначе цвет карты из самой игры
 *       ({@code getMapColor(0).colorValue}), иначе стабильный цвет из хеша
 *       имени, иначе цвет из хеша id — ровно как в Rust.</li>
 * </ul>
 *
 * <p>Вызовы {@code Block}/{@code MapColor} кода модов не потокобезопасны,
 * поэтому их делает ТОЛЬКО {@link #snapshotModColors()} — его обязан звать
 * главный поток. В фоновом потоке сборки {@code Block.*} не трогается вовсе:
 * цвета и флаги блоков модов берутся из готового снимка, который передаётся в
 * {@link #LodColors(int[])}.</p>
 *
 * <p>Все обращения к {@code Block}/{@code MapColor} обёрнуты в
 * {@code catch (Throwable)}: чужой блок мода может бросить что угодно,
 * а обход мира из-за этого падать не должен.</p>
 */
public final class LodColors {

    /** Цвет «нет данных» — он же цвет пустых ячеек (как {@code BACKGROUND} в Rust). */
    public static final int BACKGROUND = 0x18181C; // 24, 24, 28

    /** Бит «есть данные» — как {@code FLAG_DATA}. */
    public static final int FLAG_DATA = 1;
    /** Бит «вода» — как {@code FLAG_WATER}. */
    public static final int FLAG_WATER = 2;
    /** Бит «листва/трава» — как {@code FLAG_FOLIAGE}. */
    public static final int FLAG_FOLIAGE = 4;
    /** Бит «лёд/снег» — как {@code FLAG_ICE}. */
    public static final int FLAG_ICE = 8;
    /** Бит «лава» — как {@code FLAG_LAVA}. */
    public static final int FLAG_LAVA = 16;
    /** Бит «прозрачное (стекло)» — как {@code FLAG_TRANSPARENT}. */
    public static final int FLAG_TRANSPARENT = 32;

    /** С этого id начинаются блоки модов (в 1.7.10 ваниль занимает 0..175). */
    public static final int MOD_ID_START = 176;
    /** Больше числовых id блоков в 1.7.10 не бывает (как {@code ID_LIMIT}). */
    public static final int ID_LIMIT = 4096;

    /** Бит «тонировать цветом биома» в кэше цвета блока мода (бит 24). */
    private static final int TINTED_BIT = 0x1000000;
    /** Маска «цвет + признак тонировки» (биты 0..24) в снимке и кэше. */
    private static final int COLOR_MASK = 0x1FFFFFF;
    /** Бит 31 снимка: «блок с таким id есть». */
    private static final int SNAPSHOT_EXISTS = 0x80000000;
    /** Сдвиг флагов блока (биты 25..30) в снимке. */
    private static final int SNAPSHOT_FLAGS_SHIFT = 25;
    /** Маска флагов блока в снимке (6 бит). */
    private static final int SNAPSHOT_FLAGS_MASK = 0x3F;

    // --- таблицы цветов (порт массивов из color.rs) ---

    /** DYE — 16 цветов шерсти/стекла/глины. */
    private static final int[] DYE = {
        pack(233, 236, 236), // 0 white
        pack(233, 125, 62),  // 1 orange
        pack(190, 68, 179),  // 2 magenta
        pack(98, 141, 216),  // 3 light blue
        pack(231, 196, 84),  // 4 yellow
        pack(95, 173, 78),   // 5 lime
        pack(235, 142, 178), // 6 pink
        pack(60, 63, 64),    // 7 gray
        pack(148, 153, 150), // 8 light gray
        pack(47, 135, 140),  // 9 cyan
        pack(124, 63, 174),  // 10 purple
        pack(55, 69, 168),   // 11 blue
        pack(100, 75, 43),   // 12 brown
        pack(60, 83, 27),    // 13 green
        pack(155, 42, 35),   // 14 red
        pack(23, 22, 22),    // 15 black
    };

    /** Подсказки по имени блока мода — те же подстроки, что в {@code name_color}. */
    private static final String[] W_ORE = { "ore" };
    private static final String[] W_LEAVES = { "leaves", "leaf" };
    private static final String[] W_LOG = { "log", "wood", "trunk" };
    private static final String[] W_PLANK = { "plank" };
    private static final String[] W_PLANT = {
        "sapling", "flower", "grass", "plant", "crop", "bush"
    };
    private static final String[] W_SAND = { "sand" };
    private static final String[] W_DIRT = { "dirt", "soil", "mud" };
    private static final String[] W_SNOW = { "snow", "ice" };
    private static final String[] W_LAVA = { "lava" };
    private static final String[] W_FLUID = {
        "water", "fluid", "oil", "fuel", "acid", "juice"
    };
    private static final String[] W_GLASS = { "glass", "pane", "window" };
    private static final String[] W_STONE = {
        "stone", "cobble", "brick", "rock", "slab", "stair", "wall", "marble",
        "basalt", "granite"
    };
    private static final String[] W_METAL = {
        "metal", "steel", "iron", "copper", "tin", "bronze", "silver", "gold",
        "block_of", "storage", "ingot"
    };
    private static final String[] W_MACHINE = {
        "machine", "generator", "furnace", "cable", "pipe", "conduit", "wire"
    };
    private static final String[] W_RUBBER = { "rubber" };
    /** Слова, из-за которых блок мода красится цветом биома. */
    private static final String[] W_TINTED = { "leaves", "leaf", "grass" };
    /** Слова класса «листва» для флагов — чуть шире, чем у цвета. */
    private static final String[] W_FOLIAGE = {
        "leaves", "leaf", "grass", "plant", "sapling", "flower", "crop", "bush"
    };

    // --- снимок блоков модов + кэши по id (экземпляр — один поток) ---

    /**
     * Снимок цветов и флагов блоков модов, снятый в главном потоке
     * ({@link #snapshotModColors()}); {@code null} — данных о модах нет.
     * Только читается, поэтому общий для любого числа экземпляров.
     */
    private final int[] modSnapshot;
    /** Цвет блока мода: 0 — не считано, иначе {@code TINTED_BIT | 0xRRGGBB}. */
    private final int[] colorCache = new int[ID_LIMIT];
    /** Флаги блока мода: 0 — не считано, иначе {@code flags + 1}. */
    private final int[] flagCache = new int[ID_LIMIT];

    /** Пустой конструктор: о блоках модов ничего не известно (только хеш id). */
    public LodColors() {
        this(null);
    }

    /**
     * @param modSnapshot снимок из {@link #snapshotModColors()}, снятый в
     *                    главном потоке, или {@code null}
     */
    public LodColors(int[] modSnapshot) {
        this.modSnapshot = modSnapshot;
    }

    // ------------------------------------------------------------------
    // Публичный API для сборщика
    // ------------------------------------------------------------------

    /**
     * Цвет столбца {@code 0xRRGGBB} — порт {@code column_color}.
     *
     * @param block              id блока столбца (0 — пусто)
     * @param meta               meta блока (0..15)
     * @param biome              биом столбца (0..255)
     * @param height             высота столбца
     * @param waterDepth         глубина воды столбца (0 — суша)
     * @param northHeightOrMinus1 высота северного соседа или -1, если его нет;
     *                            выше соседа — темнее, ниже — светлее
     */
    public int columnColor(int block, int meta, int biome, int height,
            int waterDepth, int northHeightOrMinus1) {
        if (block == 0) {
            return BACKGROUND;
        }

        int grass = grassTint(biome);
        int water = waterTint(biome);
        int c;

        if (block >= MOD_ID_START) {
            // Блок мода: цвет уже посчитан (с учётом тонировки по имени).
            int entry = modColorEntry(block, meta);
            c = entry & 0xFFFFFF;
            if ((entry & TINTED_BIT) != 0) {
                c = tint(c, grass);
            }
        } else {
            c = baseColor(block, meta);
        }

        // Трава/листва ванили тонируются цветом биома.
        if (block == 2 || block == 18 || block == 161 || block == 111) {
            c = tint(c, grass);
        }

        // Вода: свой цвет биома и затемнение по глубине (ранний выход).
        if (block == 8 || block == 9) {
            c = water;
            int depth = waterDepth < 1 ? 1 : waterDepth;
            if (depth > 1) {
                float factor = 1.0F;
                for (int i = 1; i < depth; i++) {
                    factor *= 0.96F;
                }
                if (factor < 0.45F) {
                    factor = 0.45F;
                }
                c = scale(c, factor);
            }
            return c;
        }

        // Затенение по северному соседу — как в Rust.
        if (northHeightOrMinus1 >= 0) {
            float factor = 1.0F;
            if (northHeightOrMinus1 > height) {
                factor = 0.92F;
            } else if (northHeightOrMinus1 < height) {
                factor = 1.08F;
            }
            if (factor != 1.0F) {
                c = scale(c, factor);
            }
        }
        return c;
    }

    /** Класс блока столбца — порт {@code block_flags} (без {@code FLAG_DATA}). */
    public int flags(int block) {
        return blockFlags(block);
    }

    /** Класс блока по id — порт {@code block_flags}. */
    public int blockFlags(int block) {
        switch (block) {
            case 8:
            case 9:
                return FLAG_WATER;
            case 10:
            case 11:
                return FLAG_LAVA;
            case 78:
            case 79:
            case 80:
            case 174:
                return FLAG_ICE;
            case 18:
            case 161:
            case 111:
                return FLAG_FOLIAGE;
            case 20:
            case 95:
            case 102:
            case 160:
                return FLAG_TRANSPARENT;
            default:
                break;
        }
        if (block >= MOD_ID_START) {
            return modFlags(block);
        }
        return 0;
    }

    /**
     * Класс блока мода по снимку (кэшируется по id).
     * 0 — блока нет в снимке или класс неизвестен.
     */
    public int modFlags(int id) {
        if (id < 0 || id >= ID_LIMIT) {
            // Вне таблицы: снимка нет ни в каком виде, вызовов Block — тоже.
            return 0;
        }
        int cached = flagCache[id];
        if (cached == 0) {
            int raw = snapshotAt(id);
            int flags = (raw & SNAPSHOT_EXISTS) != 0
                    ? ((raw >>> SNAPSHOT_FLAGS_SHIFT) & SNAPSHOT_FLAGS_MASK) : 0;
            cached = flags + 1;
            flagCache[id] = cached;
        }
        return cached - 1;
    }

    /**
     * Цвет блока мода без тонировки биомом (признак тонировки — бит 24).
     * Берётся ТОЛЬКО из снимка (кэш по id); если блока в снимке нет —
     * запасной цвет {@link #modColor(int)} из хеша id.
     *
     * @param id   id блока мода
     * @param meta meta (не используется: в снимке цвет карты снят с meta 0,
     *             как в Rust, где цвет считается один раз)
     */
    public int modColorEntry(int id, int meta) {
        if (id < 0 || id >= ID_LIMIT) {
            return modColor(id);
        }
        int cached = colorCache[id];
        if (cached == 0) {
            int raw = snapshotAt(id);
            if ((raw & SNAPSHOT_EXISTS) != 0) {
                cached = raw & COLOR_MASK;
            } else {
                // Блока в снимке нет (не зарегистрирован на момент снимка).
                cached = modColor(id);
            }
            if (cached == 0) {
                // теоретически не бывает, но 0 в кэше = «не считано»
                cached = 1;
            }
            colorCache[id] = cached;
        }
        return cached;
    }

    /** Значение снимка для id; 0 — данных нет. */
    private int snapshotAt(int id) {
        int[] snap = this.modSnapshot;
        if (snap == null || id < 0 || id >= snap.length) {
            return 0;
        }
        return snap[id];
    }

    // ------------------------------------------------------------------
    // Снимок блоков модов: снимается в ГЛАВНОМ потоке
    // ------------------------------------------------------------------

    /**
     * Снимает цвета и флаги блоков модов (id 176..4095) для фоновой сборки.
     *
     * <p>Вызывать ТОЛЬКО из главного потока: внутри зовутся {@code Block} и
     * {@code MapColor} чужих модов, а они не потокобезопасны. Готовый массив
     * потом только читается в фоне и передаётся в {@link #LodColors(int[])}.</p>
     *
     * <p>Упаковка значения: биты 0..23 — {@code 0xRRGGBB}, бит 24 — признак
     * тонировки биомом, биты 25..30 — флаги блока ({@link #nameFlags(String)}),
     * бит 31 — «блок с таким id есть». {@code 0} — блока нет.</p>
     *
     * @return массив длиной {@link #ID_LIMIT} (индекс — id блока)
     */
    public static int[] snapshotModColors() {
        int[] snap = new int[ID_LIMIT];
        for (int id = MOD_ID_START; id < ID_LIMIT; id++) {
            snap[id] = snapshotOne(id);
        }
        return snap;
    }

    /** Одно значение снимка; любая ошибка блока мода — «блока нет». */
    private static int snapshotOne(int id) {
        try {
            Block b = Block.getBlockById(id);
            if (b == null) {
                return 0;
            }
            Object nameObj = Block.blockRegistry.getNameForObject(b);
            String name = nameObj instanceof String ? (String) nameObj : null;
            if (name == null) {
                // Имени нет вовсе — запасной цвет из хеша id, как mod_color.
                return SNAPSHOT_EXISTS | (modColor(id) & COLOR_MASK);
            }
            if ("minecraft:air".equals(name)) {
                return 0;
            }
            int entry = -1;
            int hint = nameColor(name);
            if (hint >= 0) {
                entry = (hint & 0xFFFFFF)
                        | (biomeTintedName(name) ? TINTED_BIT : 0);
            } else {
                int map = 0;
                try {
                    MapColor mc = b.getMapColor(0);
                    if (mc != null) {
                        map = mc.colorValue & 0xFFFFFF;
                    }
                } catch (Throwable bad) {
                    // чужой блок может бросить в getMapColor
                    map = 0;
                }
                // Цвет карты игры, иначе стабильный цвет из хеша имени.
                entry = map != 0 ? map : nameHashColor(name);
            }
            int flags = nameFlags(name) & SNAPSHOT_FLAGS_MASK;
            return SNAPSHOT_EXISTS | (flags << SNAPSHOT_FLAGS_SHIFT)
                    | (entry & COLOR_MASK);
        } catch (Throwable bad) {
            // getBlockById / getNameForObject могли бросить — блока как бы нет.
            return 0;
        }
    }

    /** Псевдослучайный, но стабильный цвет по id блока — порт {@code mod_color}. */
    public static int modColor(int id) {
        return hashColor(id * 0x9E3779B1);
    }

    /** Цвет из FNV-1a хеша имени — порт {@code name_hash_color}. */
    public static int nameHashColor(String name) {
        return hashColor(nameHash(name));
    }

    /**
     * Цвет по имени блока мода ({@code modid:name}), без учёта регистра.
     *
     * @return {@code 0xRRGGBB} или -1, если подсказки нет
     */
    public static int nameColor(String name) {
        if (name == null) {
            return -1;
        }
        String id = shortLower(name);

        if (containsAny(id, W_ORE)) {
            return pack(125, 125, 130);
        }
        if (containsAny(id, W_LEAVES)) {
            return pack(60, 120, 30);
        }
        if (containsAny(id, W_LOG)) {
            return pack(100, 75, 45);
        }
        if (containsAny(id, W_PLANK)) {
            return pack(160, 130, 85);
        }
        if (containsAny(id, W_PLANT)) {
            return pack(80, 140, 50);
        }
        if (containsAny(id, W_SAND)) {
            return pack(215, 200, 150);
        }
        if (containsAny(id, W_DIRT)) {
            return pack(120, 85, 60);
        }
        if (containsAny(id, W_SNOW)) {
            return pack(235, 240, 250);
        }
        if (containsAny(id, W_LAVA)) {
            return pack(210, 90, 20);
        }
        if (containsAny(id, W_FLUID)) {
            return pack(40, 70, 160);
        }
        if (containsAny(id, W_GLASS)) {
            return pack(190, 215, 225);
        }
        if (containsAny(id, W_STONE)) {
            return pack(128, 128, 128);
        }
        if (containsAny(id, W_METAL)) {
            return pack(170, 170, 180);
        }
        if (containsAny(id, W_MACHINE)) {
            return pack(90, 90, 100);
        }
        if (containsAny(id, W_RUBBER)) {
            return pack(70, 95, 50);
        }
        return -1;
    }

    /** Класс блока мода по имени — порт {@code name_flags}. */
    public static int nameFlags(String name) {
        if (name == null) {
            return 0;
        }
        String id = shortLower(name);

        if (containsAny(id, W_LAVA)) {
            return FLAG_LAVA;
        }
        if (containsAny(id, W_FLUID)) {
            return FLAG_WATER;
        }
        if (containsAny(id, W_FOLIAGE)) {
            return FLAG_FOLIAGE;
        }
        if (containsAny(id, W_SNOW)) {
            return FLAG_ICE;
        }
        if (containsAny(id, W_GLASS)) {
            return FLAG_TRANSPARENT;
        }
        return 0;
    }

    /** Блоки с именем как у листвы/травы тонируются цветом биома. */
    public static boolean biomeTintedName(String name) {
        if (name == null) {
            return false;
        }
        return containsAny(shortLower(name), W_TINTED);
    }

    // ------------------------------------------------------------------
    // Ванильные цвета (порт base_color)
    // ------------------------------------------------------------------

    /** Цвет ванильного блока по id и meta — порт {@code base_color}. */
    public static int baseColor(int block, int meta) {
        if (block == 8 || block == 9) {
            return pack(64, 64, 255);
        }

        switch (block) {
            case 1:
                return pack(127, 127, 127);
            case 2:
                return pack(127, 178, 56);
            case 3:
                return pack(134, 96, 67);
            case 4:
                return pack(128, 128, 128);
            case 5:
                return wood(meta);
            case 7:
                return pack(50, 50, 50);
            case 10:
            case 11:
                return pack(207, 72, 8);
            case 12:
                return meta == 1 ? pack(190, 110, 70) : pack(219, 207, 163);
            case 13:
                return pack(127, 118, 112);
            case 14:
                return pack(150, 140, 90);
            case 15:
                return pack(185, 150, 140);
            case 16:
                return pack(90, 90, 90);
            case 17:
                return wood(meta);
            case 18:
            case 161:
                return pack(60, 120, 30);
            case 20:
                return pack(200, 220, 220);
            case 21:
                return pack(60, 80, 140);
            case 24:
                return pack(210, 200, 150);
            case 35:
                return dye(meta);
            case 43:
            case 44:
                return pack(128, 128, 128);
            case 45:
                return pack(150, 90, 80);
            case 48:
                return pack(100, 130, 90);
            case 49:
                return pack(30, 20, 40);
            case 56:
                return pack(120, 200, 190);
            case 73:
            case 74:
                return pack(150, 40, 40);
            case 78:
            case 80:
                return pack(240, 250, 250);
            case 79:
                return pack(140, 160, 240);
            case 81:
                return pack(60, 110, 40);
            case 82:
                return pack(170, 170, 180);
            case 86:
                return pack(200, 140, 40);
            case 87:
                return pack(100, 40, 40);
            case 88:
                return pack(80, 60, 50);
            case 89:
                return pack(220, 200, 120);
            case 91:
                return pack(200, 120, 30);
            case 95:
                return dye(meta);
            case 98:
                return pack(120, 120, 120);
            case 99:
                return pack(150, 120, 100);
            case 100:
                return pack(190, 40, 40);
            case 103:
                return pack(150, 160, 40);
            case 110:
                return pack(110, 100, 110);
            case 111:
                return pack(60, 120, 30);
            case 112:
                return pack(70, 40, 50);
            case 121:
                return pack(220, 220, 170);
            case 129:
                return pack(90, 150, 90);
            case 155:
                return pack(230, 230, 230);
            case 159:
            case 160:
                return dye(meta);
            case 162:
                return wood2(meta);
            case 170:
                return pack(200, 180, 80);
            case 171:
                return dye(meta);
            case 172:
                return pack(150, 100, 70);
            case 173:
                return pack(30, 30, 30);
            case 174:
                return pack(140, 160, 220);
            default:
                break;
        }
        if (block < MOD_ID_START) {
            return pack(127, 127, 127);
        }
        return modColor(block);
    }

    /** Дерево по meta (0..3) — порт {@code wood}. */
    private static int wood(int meta) {
        switch (meta & 3) {
            case 0:
                return pack(153, 132, 86); // oak
            case 1:
                return pack(104, 86, 60); // spruce
            case 2:
                return pack(200, 196, 170); // birch
            default:
                return pack(143, 106, 70); // jungle
        }
    }

    /** Дерево 2 (акация/тёмный дуб) по meta — порт {@code wood2}. */
    private static int wood2(int meta) {
        switch (meta & 3) {
            case 0:
                return pack(168, 126, 80); // acacia
            case 1:
                return pack(80, 60, 40); // dark oak
            default:
                return pack(143, 106, 70);
        }
    }

    /** Цвет из таблицы DYE по meta. */
    private static int dye(int meta) {
        return DYE[meta & 15];
    }

    // ------------------------------------------------------------------
    // Тонировка биомом
    // ------------------------------------------------------------------

    /** Цвет травы биома — порт первой половины {@code biome_tint}. */
    public static int grassTint(int biome) {
        int b = biome >= 128 ? biome - 128 : biome;
        switch (b) {
            case 1:
                return pack(145, 189, 89); // plains
            case 2:
                return pack(191, 183, 85); // desert
            case 3:
                return pack(140, 180, 70); // extreme hills
            case 4:
                return pack(121, 180, 76); // forest
            case 5:
                return pack(112, 168, 88); // taiga
            case 6:
                return pack(90, 110, 50); // swamp
            case 7:
                return pack(110, 160, 60); // river
            case 12:
                return pack(120, 160, 90); // ice plains
            case 14:
                return pack(110, 160, 60); // mushroom
            case 21:
                return pack(65, 160, 70); // jungle
            case 27:
                return pack(150, 180, 80); // birch forest
            case 29:
                return pack(110, 150, 70); // roofed forest
            case 30:
                return pack(105, 160, 85); // cold taiga
            case 32:
                return pack(110, 160, 80); // mega taiga
            case 35:
                return pack(170, 170, 80); // savanna
            case 37:
            case 38:
            case 39:
                return pack(170, 150, 90); // mesa
            default:
                return pack(110, 160, 60);
        }
    }

    /** Цвет воды биома — порт второй половины {@code biome_tint}. */
    public static int waterTint(int biome) {
        int b = biome >= 128 ? biome - 128 : biome;
        if (b == 6) {
            return pack(43, 73, 51); // swamp: тёмная вода
        }
        return pack(63, 118, 228);
    }

    /** Поштучное умножение цвета на тонировку — порт {@code tint}. */
    private static int tint(int base, int t) {
        int r = ((base >> 16) & 0xFF) * ((t >> 16) & 0xFF) / 255;
        int g = ((base >> 8) & 0xFF) * ((t >> 8) & 0xFF) / 255;
        int b = (base & 0xFF) * (t & 0xFF) / 255;
        return pack(r, g, b);
    }

    /** Умножает цвет на коэффициент с насыщением в 0..255 — порт {@code scale}. */
    private static int scale(int color, float factor) {
        int r = clamp8(Math.round(((color >> 16) & 0xFF) * factor));
        int g = clamp8(Math.round(((color >> 8) & 0xFF) * factor));
        int b = clamp8(Math.round((color & 0xFF) * factor));
        return pack(r, g, b);
    }

    // ------------------------------------------------------------------
    // Хеши и HSL
    // ------------------------------------------------------------------

    /** FNV-1a по UTF-8 байтам имени — порт {@code name_hash}. */
    private static int nameHash(String name) {
        int hash = 0x811C9DC5;
        byte[] bytes = utf8(name);
        for (int i = 0; i < bytes.length; i++) {
            hash ^= bytes[i] & 0xFF;
            hash *= 0x01000193;
        }
        return hash;
    }

    /** Стабильный цвет из хеша — порт {@code hash_color}. */
    private static int hashColor(int hash) {
        long h = hash & 0xFFFFFFFFL;
        float hue = (float) ((h >> 16) & 0xFF) / 255.0F * 360.0F;
        float sat = 0.14F + (float) ((h >> 8) & 0x0F) / 15.0F * 0.08F;
        float val = (90.0F + (float) (h & 0xFF) / 255.0F * 110.0F) / 255.0F;
        return hslToRgb(hue, sat, val);
    }

    /** HSL → RGB, как {@code hsl_to_rgb} в Rust. */
    private static int hslToRgb(float h, float s, float v) {
        float c = v * s;
        float hp = h / 60.0F;
        float x = c * (1.0F - Math.abs(hp % 2.0F - 1.0F));
        float r;
        float g;
        float b;
        if (hp < 1.0F) {
            r = c;
            g = x;
            b = 0.0F;
        } else if (hp < 2.0F) {
            r = x;
            g = c;
            b = 0.0F;
        } else if (hp < 3.0F) {
            r = 0.0F;
            g = c;
            b = x;
        } else if (hp < 4.0F) {
            r = 0.0F;
            g = x;
            b = c;
        } else if (hp < 5.0F) {
            r = x;
            g = 0.0F;
            b = c;
        } else {
            r = c;
            g = 0.0F;
            b = x;
        }
        float m = v - c;
        int ri = clamp8(Math.round((r + m) * 255.0F));
        int gi = clamp8(Math.round((g + m) * 255.0F));
        int bi = clamp8(Math.round((b + m) * 255.0F));
        return pack(ri, gi, bi);
    }

    // ------------------------------------------------------------------
    // Мелкие утилиты
    // ------------------------------------------------------------------

    /** Собирает {@code 0xRRGGBB}. */
    private static int pack(int r, int g, int b) {
        return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static int clamp8(int value) {
        if (value < 0) {
            return 0;
        }
        if (value > 255) {
            return 255;
        }
        return value;
    }

    /** Хвост имени после последнего ':' в нижнем регистре (как rsplit_once). */
    private static String shortLower(String name) {
        int colon = name.lastIndexOf(':');
        String tail = colon >= 0 ? name.substring(colon + 1) : name;
        return asciiLower(tail);
    }

    /** Понижение регистра только для ASCII — как {@code to_ascii_lowercase}. */
    private static String asciiLower(String s) {
        char[] chars = s.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char ch = chars[i];
            if (ch >= 'A' && ch <= 'Z') {
                chars[i] = (char) (ch + ('a' - 'A'));
            }
        }
        return new String(chars);
    }

    /** true, если в строке есть хоть одно из слов. */
    private static boolean containsAny(String haystack, String[] words) {
        for (int i = 0; i < words.length; i++) {
            if (haystack.indexOf(words[i]) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** Ручное кодирование в UTF-8: {@code getBytes("UTF-8")} бросает исключение. */
    private static byte[] utf8(String s) {
        byte[] buf = new byte[s.length() * 3 + 4];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            int cp = ch;
            if (Character.isHighSurrogate(ch) && i + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                cp = Character.toCodePoint(ch, s.charAt(i + 1));
                i++;
            }
            if (cp < 0x80) {
                buf[n++] = (byte) cp;
            } else if (cp < 0x800) {
                buf[n++] = (byte) (0xC0 | (cp >> 6));
                buf[n++] = (byte) (0x80 | (cp & 0x3F));
            } else if (cp < 0x10000) {
                buf[n++] = (byte) (0xE0 | (cp >> 12));
                buf[n++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                buf[n++] = (byte) (0x80 | (cp & 0x3F));
            } else {
                buf[n++] = (byte) (0xF0 | (cp >> 18));
                buf[n++] = (byte) (0x80 | ((cp >> 12) & 0x3F));
                buf[n++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
                buf[n++] = (byte) (0x80 | (cp & 0x3F));
            }
        }
        byte[] out = new byte[n];
        System.arraycopy(buf, 0, out, 0, n);
        return out;
    }
}
