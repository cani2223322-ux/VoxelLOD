package com.voxelworkshop.lod;

/**
 * Меш одного уровня LOD, собранный в фоновом потоке.
 *
 * <p>Здесь только массивы вершин — ни одного вызова OpenGL. На каждый квадрат
 * приходится 4 вершины, координаты — в блоках относительно угла региона,
 * обход вершин против часовой стрелки при взгляде снаружи.</p>
 */
public final class LodMesh {

    /** Вершин на квадрат. */
    public static final int VERTS_PER_QUAD = 4;

    /** Насколько «юбка» уходит вниз, если соседа нет или в нём нет данных. */
    private static final int SKIRT_DEPTH = 8;
    /** Затемнение верхней грани, если северный сосед выше. */
    private static final float SHADE_UP = 0.85f;
    /** Подсветка верхней грани, если северный сосед ниже. */
    private static final float SHADE_DOWN = 1.08f;
    /** Затемнение боковых «юбок». */
    private static final float SHADE_SIDE = 0.75f;
    /** Минимальный множитель затемнения воды. */
    private static final float WATER_MIN = 0.5f;
    /** Затемнение воды на каждый блок глубины. */
    private static final float WATER_STEP = 0.03f;

    private static final int[] OFFSET_X = {-1, 1, 0, 0};
    private static final int[] OFFSET_Z = {0, 0, -1, 1};

    /** Координаты вершин: {@code x, y, z} в блоках от угла региона. */
    public final float[] pos;
    /** Цвет вершин в формате {@code 0xRRGGBB}. */
    public final int[] color;
    /** Число квадратов в меше. */
    public final int quads;

    private LodMesh(float[] pos, int[] color, int quads) {
        this.pos = pos;
        this.color = color;
        this.quads = quads;
    }

    /** Пустой меш: данных нет или уровень вне диапазона. */
    private static LodMesh empty() {
        return new LodMesh(new float[0], new int[0], 0);
    }

    /** Меш без вырезания: вся площадь уровня. */
    public static LodMesh build(byte[] level, int levelIndex) {
        return build(level, levelIndex, 0, 0, 0, 0, 0, 0);
    }

    /**
     * Строит меш уровня {@code levelIndex} по распакованным данным уровня,
     * вырезая прямоугольную «дыру» в мировых блоках {@code [holeMin, holeMax)}.
     *
     * <p>Ячейка, целиком попавшая в дыру, не рисуется вовсе; сосед, попавший
     * в дыру, считается «без данных» — поэтому у края дыры появляется юбка
     * вниз. Если {@code holeMin >= holeMax} по любой оси, дыры нет.</p>
     *
     * <p>Два прохода: первый считает квадраты, второй заполняет массивы ровно
     * нужного размера.</p>
     */
    public static LodMesh build(byte[] level, int levelIndex, int originX, int originZ,
            int holeMinX, int holeMinZ, int holeMaxX, int holeMaxZ) {
        int side = VlodFile.levelSize(levelIndex);
        if (level == null || side <= 0 || level.length < side * side * VlodFile.CELL_LEN) {
            return empty();
        }
        int size = 1 << levelIndex;
        Hole hole = Hole.of(holeMinX, holeMinZ, holeMaxX, holeMaxZ,
                originX, originZ, size, side);
        int quads = countQuads(level, side, hole);
        float[] pos = new float[quads * VERTS_PER_QUAD * 3];
        int[] color = new int[quads * VERTS_PER_QUAD];
        fill(level, side, size, pos, color, hole);
        return new LodMesh(pos, color, quads);
    }

    /** Дыра в координатах ячеек уровня: {@code [minX, maxX) × [minZ, maxZ)}. */
    private static final class Hole {

        final int minX;
        final int minZ;
        final int maxX;
        final int maxZ;

        private Hole(int minX, int minZ, int maxX, int maxZ) {
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxZ = maxZ;
        }

        /** Переводит мировые блоки в ячейки уровня; {@code null} — дыры нет. */
        static Hole of(int holeMinX, int holeMinZ, int holeMaxX, int holeMaxZ,
                int originX, int originZ, int size, int side) {
            if (holeMinX >= holeMaxX || holeMinZ >= holeMaxZ) {
                return null;
            }
            int x0 = clamp(ceilDiv(holeMinX - originX, size), 0, side);
            int z0 = clamp(ceilDiv(holeMinZ - originZ, size), 0, side);
            int x1 = clamp(floorDiv(holeMaxX - originX, size), 0, side);
            int z1 = clamp(floorDiv(holeMaxZ - originZ, size), 0, side);
            if (x0 >= x1 || z0 >= z1) {
                return null;
            }
            return new Hole(x0, z0, x1, z1);
        }

        /** Ячейка целиком внутри дыры. */
        boolean contains(int x, int z) {
            return x >= this.minX && x < this.maxX && z >= this.minZ && z < this.maxZ;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) {
            return lo;
        }
        return v > hi ? hi : v;
    }

    private static int floorDiv(int a, int b) {
        int q = a / b;
        if (a % b != 0 && (a < 0) != (b < 0)) {
            q--;
        }
        return q;
    }

    private static int ceilDiv(int a, int b) {
        return -floorDiv(-a, b);
    }

    /** Первый проход: верхняя грань каждой ячейки плюс «юбки». */
    private static int countQuads(byte[] level, int side, Hole hole) {
        int quads = 0;
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int i = z * side + x;
                if (!VlodFile.hasData(level, i)) {
                    continue;
                }
                if (hole != null && hole.contains(x, z)) {
                    continue;
                }
                quads++;
                int h = VlodFile.height(level, i);
                for (int d = 0; d < 4; d++) {
                    if (neighbourHeight(level, side, x + OFFSET_X[d], z + OFFSET_Z[d], h, hole) < h) {
                        quads++;
                    }
                }
            }
        }
        return quads;
    }

    /**
     * Высота соседа; вне уровня, без данных или в дыре — на {@code SKIRT_DEPTH}
     * ниже нашей.
     */
    private static int neighbourHeight(byte[] level, int side, int nx, int nz, int h, Hole hole) {
        if (nx < 0 || nz < 0 || nx >= side || nz >= side) {
            return h - SKIRT_DEPTH;
        }
        if (hole != null && hole.contains(nx, nz)) {
            return h - SKIRT_DEPTH;
        }
        int i = nz * side + nx;
        if (!VlodFile.hasData(level, i)) {
            return h - SKIRT_DEPTH;
        }
        return VlodFile.height(level, i);
    }

    /** Второй проход: заполняет массивы вершин и цветов. */
    private static void fill(byte[] level, int side, int size, float[] pos, int[] color, Hole hole) {
        int q = 0;
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                int i = z * side + x;
                if (!VlodFile.hasData(level, i)) {
                    continue;
                }
                if (hole != null && hole.contains(x, z)) {
                    continue;
                }
                int h = VlodFile.height(level, i);
                float x0 = x * size;
                float x1 = x0 + size;
                float z0 = z * size;
                float z1 = z0 + size;
                float yTop = h + 1;
                emit(pos, color, q, topColor(level, side, x, z, i),
                        x0, yTop, z0, x0, yTop, z1, x1, yTop, z1, x1, yTop, z0);
                q++;
                int sideRgb = scale(VlodFile.color(level, i), SHADE_SIDE);
                for (int d = 0; d < 4; d++) {
                    int nh = neighbourHeight(level, side, x + OFFSET_X[d], z + OFFSET_Z[d], h, hole);
                    if (nh >= h) {
                        continue;
                    }
                    float yBot = nh + 1;
                    if (d == 0) {
                        emit(pos, color, q, sideRgb,
                                x0, yBot, z0, x0, yBot, z1, x0, yTop, z1, x0, yTop, z0);
                    } else if (d == 1) {
                        emit(pos, color, q, sideRgb,
                                x1, yBot, z1, x1, yBot, z0, x1, yTop, z0, x1, yTop, z1);
                    } else if (d == 2) {
                        emit(pos, color, q, sideRgb,
                                x1, yBot, z0, x0, yBot, z0, x0, yTop, z0, x1, yTop, z0);
                    } else {
                        emit(pos, color, q, sideRgb,
                                x0, yBot, z1, x1, yBot, z1, x1, yTop, z1, x0, yTop, z1);
                    }
                    q++;
                }
            }
        }
    }

    /** Цвет верхней грани: цвет ячейки с учётом северного соседа и глубины воды. */
    private static int topColor(byte[] level, int side, int x, int z, int i) {
        int h = VlodFile.height(level, i);
        float k = 1.0f;
        if (z > 0) {
            int ni = (z - 1) * side + x;
            if (VlodFile.hasData(level, ni)) {
                int nh = VlodFile.height(level, ni);
                if (nh > h) {
                    k *= SHADE_UP;
                } else if (nh < h) {
                    k *= SHADE_DOWN;
                }
            }
        }
        if ((VlodFile.flags(level, i) & VlodFile.FLAG_WATER) != 0) {
            float w = 1.0f - WATER_STEP * VlodFile.waterDepth(level, i);
            if (w < WATER_MIN) {
                w = WATER_MIN;
            }
            k *= w;
        }
        return scale(VlodFile.color(level, i), k);
    }

    /** Умножает цвет на коэффициент с насыщением каждого канала в 0..255. */
    private static int scale(int rgb, float k) {
        int r = clamp255((int) (((rgb >> 16) & 0xFF) * k + 0.5f));
        int g = clamp255((int) (((rgb >> 8) & 0xFF) * k + 0.5f));
        int b = clamp255((int) ((rgb & 0xFF) * k + 0.5f));
        return (r << 16) | (g << 8) | b;
    }

    private static int clamp255(int v) {
        if (v < 0) {
            return 0;
        }
        if (v > 255) {
            return 255;
        }
        return v;
    }

    /** Записывает квадрат: 4 вершины и один цвет на вершину. */
    private static void emit(float[] pos, int[] color, int q, int rgb,
            float ax, float ay, float az,
            float bx, float by, float bz,
            float cx, float cy, float cz,
            float dx, float dy, float dz) {
        int p = q * VERTS_PER_QUAD * 3;
        pos[p] = ax;
        pos[p + 1] = ay;
        pos[p + 2] = az;
        pos[p + 3] = bx;
        pos[p + 4] = by;
        pos[p + 5] = bz;
        pos[p + 6] = cx;
        pos[p + 7] = cy;
        pos[p + 8] = cz;
        pos[p + 9] = dx;
        pos[p + 10] = dy;
        pos[p + 11] = dz;
        int c = q * VERTS_PER_QUAD;
        color[c] = rgb;
        color[c + 1] = rgb;
        color[c + 2] = rgb;
        color[c + 3] = rgb;
    }
}
