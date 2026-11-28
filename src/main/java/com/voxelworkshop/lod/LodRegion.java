package com.voxelworkshop.lod;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

/**
 * Один регион LOD 512×512 блоков: состояние загрузки и готовый display list.
 *
 * <p>Объект живёт в карте {@link LodManager} и меняется из двух потоков:
 * фоновый поток пишет {@link #ready} / {@link #failed} и читает {@link #gen},
 * {@link #remove}; остальные поля трогает только главный поток. Всё, что
 * пересекает границу потоков, объявлено {@code volatile}.</p>
 */
public final class LodRegion {

    /**
     * Результат фоновой задачи одним объектом: direct-буферы, готовые к заливке
     * в display list, и параметры, с которыми меш собран.
     */
    public static final class Ready {
        /** Позиции вершин, по 3 float. */
        public final FloatBuffer pos;
        /** Цвета вершин, по 3 беззнаковых байта r,g,b. */
        public final ByteBuffer color;
        /** Число вершин. */
        public final int verts;
        /** Ключ дыры, с которой собран меш; 0 — без дыры. */
        public final long holeKey;
        /** Уровень детализации меша. */
        public final int level;

        public Ready(FloatBuffer pos, ByteBuffer color, int verts, long holeKey, int level) {
            this.pos = pos;
            this.color = color;
            this.verts = verts;
            this.holeKey = holeKey;
            this.level = level;
        }
    }

    /** Координата региона по X (512 блоков на регион). */
    public final int rx;
    /** Координата региона по Z (512 блоков на регион). */
    public final int rz;

    /** Заказанный уровень детализации (2..4). Главный поток. */
    public int wantLevel;
    /** Заказанная дыра; 0 — без дыры. Главный поток. */
    public long wantHole;

    /** Номер последней поставленной задачи; фоновый поток сверяет свой. */
    public volatile int gen;

    /** Готовый меш, ожидающий заливки в display list; затем обнуляется. */
    public volatile Ready ready;

    /** Дыра, с которой собран текущий display list. Главный поток. */
    public long shownHoleKey;
    /** Уровень, с которым собран текущий display list. Главный поток. */
    public int shownLevel;

    /** Имя display list OpenGL; 0 — ещё не собран. */
    public int displayList;

    /** Фоновая загрузка уже падала: больше не пробуем. */
    public volatile boolean failed;

    /** Регион больше не нужен: удалить display list и забыть. */
    public volatile boolean remove;

    public LodRegion(int rx, int rz, int level) {
        this.rx = rx;
        this.rz = rz;
        this.wantLevel = level;
    }

    @Override
    public String toString() {
        return "LodRegion[" + rx + "," + rz + " want=" + wantLevel
                + " shlvl=" + shownLevel + " dl=" + displayList
                + (remove ? " removed" : "") + "]";
    }
}
