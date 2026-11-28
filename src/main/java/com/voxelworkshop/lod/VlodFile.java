package com.voxelworkshop.lod;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Чтение файла LOD одного региона {@code r.<rx>.<rz>.vlod} (версия 2).
 *
 * <p>Раскладка описана в {@code lod/src/lodfile.rs} — это источник истины,
 * менять её здесь нельзя. Используется только стандартная библиотека Java:
 * {@link ByteBuffer} с little-endian и {@link Inflater} для zlib.</p>
 */
public final class VlodFile {

    /** Размер заголовка версии 2 в байтах. */
    public static final int HEADER_LEN = 4304;
    /** Число уровней детализации. */
    public static final int LEVELS = 5;
    /** Байт на ячейку. */
    public static final int CELL_LEN = 8;
    /** Поддерживаемая версия формата. */
    public static final int VERSION = 2;
    /** Предел длины сжатого уровня: защита от мусора в заголовке. */
    public static final int MAX_LEVEL_BYTES = 16 * 1024 * 1024;
    /** Сторона самого подробного уровня (уровень 0). */
    public static final int MAX_SIDE = 512;

    /** Флаг ячейки «здесь есть данные». */
    public static final int FLAG_DATA = 1;
    /** Флаг ячейки «вода». */
    public static final int FLAG_WATER = 2;
    /*
     * Остальные биты флагов из lod/src/lodfile.rs (4 — листва/трава, 8 — лёд и
     * снег, 16 — лава, 32 — прозрачное) клиенту пока не нужны: он рисует всё
     * одним проходом и различает только воду. Когда понадобятся — заводить
     * константы здесь, значения брать из lod/src/lodfile.rs.
     */

    /** Смещение таблицы уровней в заголовке. */
    private static final int TABLE_AT = 4264;

    private VlodFile() {
    }

    /** Заголовок файла LOD: всё, что нужно, чтобы прочитать один уровень. */
    public static final class Header {
        /** Координата региона по X. */
        public final int rx;
        /** Координата региона по Z. */
        public final int rz;
        /** 16 × u64: бит {@code (cz & 31) * 32 + (cx & 31)} — чанк есть. */
        public final long[] present = new long[16];
        /*
         * Поля ниже разбираются ради проверки формата, но мод их пока не
         * читает: они описывают раскладку заголовка в lod/src/lodfile.rs и
         * нужны, чтобы сверять свежесть .vlod с исходным .mca.
         */
        /** Время правки исходного {@code .mca} в наносекундах UNIX. */
        public long sourceMtimeNs;
        /** Размер исходного {@code .mca} в байтах. */
        public long sourceLen;
        /** Отпечаток генератора на момент сборки. */
        public long genHash;
        /** Смещения сжатых уровней от начала файла. */
        public final int[] levelOffset = new int[LEVELS];
        /** Длины сжатых уровней в байтах. */
        public final int[] levelLen = new int[LEVELS];

        Header(int rx, int rz) {
            this.rx = rx;
            this.rz = rz;
        }
    }

    /** Сторона уровня в ячейках; 0 — уровень вне диапазона. */
    public static int levelSize(int level) {
        if (level < 0 || level >= LEVELS) {
            return 0;
        }
        return MAX_SIDE >> level;
    }

    /** Число ячеек уровня. */
    public static int levelCells(int level) {
        int side = levelSize(level);
        return side * side;
    }

    /** Распакованный размер уровня в байтах: {@code side² × 8}. */
    public static int levelRawLen(int level) {
        return levelCells(level) * CELL_LEN;
    }

    /** Путь к файлу региона: {@code lodDir/r.<rx>.<rz>.vlod}. */
    public static File regionFile(File lodDir, int rx, int rz) {
        return new File(lodDir, "r." + rx + "." + rz + ".vlod");
    }

    /**
     * Читает {@code dst.length} байт файла, начиная со смещения {@code offset}.
     * Открывает и закрывает файл сам; ошибка закрытия только для чтения
     * игнорируется, а короткое чтение приходит сюда как {@link IOException}.
     */
    private static void readAt(File f, long offset, byte[] dst) throws IOException {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            if (offset > 0L) {
                raf.seek(offset);
            }
            raf.readFully(dst);
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                    // закрытие только для чтения — ошибку игнорируем
                }
            }
        }
    }

    /**
     * Читает первые {@value #HEADER_LEN} байт файла и проверяет их.
     *
     * @param f файл {@code .vlod}
     * @return разобранный заголовок
     * @throws IOException файл короче заголовка, битая магия/версия/таблица
     */
    public static Header readHeader(File f) throws IOException {
        long fileLen = f.length();
        if (fileLen < HEADER_LEN) {
            throw new IOException("файл LOD " + f.getName() + " короче заголовка: "
                    + fileLen + " < " + HEADER_LEN + " байт");
        }
        byte[] buf = new byte[HEADER_LEN];
        readAt(f, 0L, buf);

        if (buf[0] != 'V' || buf[1] != 'L' || buf[2] != 'O' || buf[3] != 'D') {
            throw new IOException("файл " + f.getName() + " не является файлом Voxel LOD"
                    + " (нет магии VLOD)");
        }
        ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        int version = bb.getShort(4) & 0xFFFF;
        if (version != VERSION) {
            throw new IOException("файл " + f.getName() + ": версия формата " + version
                    + " не поддерживается (ожидается " + VERSION + ")");
        }
        int levels = buf[6] & 0xFF;
        if (levels != LEVELS) {
            throw new IOException("файл " + f.getName() + ": уровней " + levels
                    + ", а ожидается " + LEVELS);
        }

        Header h = new Header(bb.getInt(8), bb.getInt(12));
        for (int i = 0; i < h.present.length; i++) {
            h.present[i] = bb.getLong(16 + i * 8);
        }
        h.sourceMtimeNs = bb.getLong(4240);
        h.sourceLen = bb.getLong(4248);
        h.genHash = bb.getLong(4256);
        for (int level = 0; level < LEVELS; level++) {
            int at = TABLE_AT + level * 8;
            int offset = bb.getInt(at);
            int len = bb.getInt(at + 4);
            if (offset < HEADER_LEN) {
                throw new IOException("файл " + f.getName() + ": уровень " + level
                        + " начинается внутри заголовка (offset=" + offset + ")");
            }
            if (len <= 0 || len > MAX_LEVEL_BYTES) {
                throw new IOException("файл " + f.getName() + ": у уровня " + level
                        + " неправдоподобная длина " + len + " байт");
            }
            if ((long) offset + (long) len > fileLen) {
                throw new IOException("файл " + f.getName() + ": уровень " + level
                        + " выходит за конец файла (" + offset + "+" + len + " > " + fileLen + ")");
            }
            h.levelOffset[level] = offset;
            h.levelLen[level] = len;
        }
        return h;
    }

    /**
     * Читает и распаковывает один уровень.
     *
     * @param f     файл {@code .vlod}
     * @param h     заголовок этого файла
     * @param level номер уровня (0 — 512×512, 4 — 32×32)
     * @return ровно {@code side·side·8} байт распакованных ячеек
     * @throws IOException битый zlib-поток, неверный размер или поток не закончен
     */
    public static byte[] readLevel(File f, Header h, int level) throws IOException {
        if (level < 0 || level >= LEVELS) {
            throw new IOException("уровень " + level + " вне диапазона 0.." + (LEVELS - 1));
        }
        int expected = levelRawLen(level);
        int offset = h.levelOffset[level];
        int len = h.levelLen[level];
        byte[] comp = new byte[len];
        readAt(f, offset, comp);

        byte[] out = new byte[expected];
        Inflater inf = new Inflater();
        try {
            inf.setInput(comp, 0, comp.length);
            int written = 0;
            while (written < expected) {
                int n = inf.inflate(out, written, expected - written);
                if (n == 0) {
                    if (inf.finished()) {
                        break;
                    }
                    if (inf.needsInput() || inf.needsDictionary()) {
                        throw new IOException("файл " + f.getName() + ": поток уровня " + level
                                + " оборван на " + written + " из " + expected + " байт");
                    }
                    throw new IOException("файл " + f.getName() + ": не удалось распаковать уровень "
                            + level + " на " + written + " из " + expected + " байт");
                }
                written += n;
            }
            if (written != expected) {
                throw new IOException("файл " + f.getName() + ": уровень " + level
                        + " распаковался в " + written + " байт вместо " + expected);
            }
            if (!inf.finished()) {
                throw new IOException("файл " + f.getName() + ": zlib-поток уровня " + level
                        + " не закончен (данных больше " + expected + " байт)");
            }
        } catch (DataFormatException e) {
            throw new IOException("файл " + f.getName() + ": битый zlib-поток уровня "
                    + level + " (" + e.getMessage() + ")", e);
        } finally {
            inf.end();
        }
        return out;
    }

    /** Смещение ячейки в массиве уровня. */
    private static int at(byte[] data, int i) {
        if (i < 0) {
            throw new IndexOutOfBoundsException("ячейка " + i + " вне массива из "
                    + (data.length / CELL_LEN) + " ячеек");
        }
        int b = i * CELL_LEN;
        if (b + CELL_LEN > data.length) {
            throw new IndexOutOfBoundsException("ячейка " + i + " вне массива из "
                    + (data.length / CELL_LEN) + " ячеек");
        }
        return b;
    }

    /** Высота верхнего блока ячейки (0..255). */
    public static int height(byte[] data, int i) {
        return data[at(data, i)] & 0xFF;
    }

    /** Цвет ячейки как {@code 0xRRGGBB}. */
    public static int color(byte[] data, int i) {
        int b = at(data, i);
        return ((data[b + 1] & 0xFF) << 16) | ((data[b + 2] & 0xFF) << 8) | (data[b + 3] & 0xFF);
    }

    /** Глубина воды в ячейке (0 — воды нет). */
    public static int waterDepth(byte[] data, int i) {
        return data[at(data, i) + 4] & 0xFF;
    }

    /** Битовая маска {@code FLAG_*} ячейки. */
    public static int flags(byte[] data, int i) {
        return data[at(data, i) + 5] & 0xFF;
    }

    /** Числовой id блока верхнего слоя (u16 LE); 0 — данных нет. */
    public static int block(byte[] data, int i) {
        int b = at(data, i) + 6;
        return (data[b] & 0xFF) | ((data[b + 1] & 0xFF) << 8);
    }

    /** Есть ли в ячейке данные ({@code FLAG_DATA}). */
    public static boolean hasData(byte[] data, int i) {
        return (flags(data, i) & FLAG_DATA) != 0;
    }
}
