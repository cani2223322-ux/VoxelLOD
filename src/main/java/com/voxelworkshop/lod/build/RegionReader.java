package com.voxelworkshop.lod.build;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * Чтение файла региона {@code r.<X>.<Z>.mca} — порт {@code lod/src/region.rs}.
 *
 * <p>Повторены все проверки Rust-версии:</p>
 * <ul>
 *   <li>имя файла только каноническое ({@code r.1.0.mca}); {@code r.01.0.mca}
 *       регионом не считается;</li>
 *   <li>файл больше 128 МиБ не читаем вообще ({@link #MAX_REGION_FILE});</li>
 *   <li>заголовок 8 КиБ: 1024 записи по 4 байта (3 байта номера сектора +
 *       1 байт числа секторов), затем 1024 метки времени по 4 байта;</li>
 *   <li>занятые секторы: пересечение с уже занятыми или выход за файл —
 *       чанк битый;</li>
 *   <li>длина полезной нагрузки должна лежать в отведённых секторах и в
 *       файле;</li>
 *   <li>не больше 16 МиБ распаковки на чанк и 256 МиБ на регион
 *       ({@link #MAX_DECOMPRESSED}, {@link #REGION_BUDGET}).</li>
 * </ul>
 *
 * <p>Битые чанки не бросают исключений: они считаются в
 * {@link Stats#broken} и пропускаются. Исключение {@link IOException}
 * означает ошибку уровня файла (нет файла, неверное имя, слишком большой
 * файл, ошибка ввода-вывода).</p>
 *
 * <p><b>Память.</b> Файл больше не читается целиком: открывается
 * {@link RandomAccessFile}, читается заголовок 8 КиБ, а затем каждый занятый
 * чанк — точечно ({@code seek} на начало его сектора). На весь вызов
 * {@link #read} заводятся один {@link Inflater}, один растущий буфер под
 * сжатые байты и один растущий буфер распаковки (не больше
 * {@link #MAX_DECOMPRESSED}): мегабайты вместо прежних 128 МиБ и без лишних
 * копий данных чанка.</p>
 *
 * <p>Класс только читает, ничего не пишет и не кэширует между вызовами.</p>
 */
public final class RegionReader {

    /** Размер сектора .mca. */
    public static final int SECTOR_SIZE = 4096;
    /** Заголовок региона: таблица смещений + таблица меток времени. */
    public static final int HEADER_SIZE = 8192;
    /** Записей в таблице смещений. */
    public static final int HEADER_ENTRIES = 1024;
    /** Предел распаковки одного чанка: 16 МиБ. */
    public static final long MAX_DECOMPRESSED = 16L << 20;
    /** Бюджет распаковки на весь регион: 256 МиБ. */
    public static final long REGION_BUDGET = 256L << 20;
    /** Больше этого файл региона не читаем вовсе: 128 МиБ. */
    public static final long MAX_REGION_FILE = 128L << 20;

    /** Сжатие региона: gzip. */
    public static final int COMPRESSION_GZIP = 1;
    /** Сжатие региона: zlib. */
    public static final int COMPRESSION_ZLIB = 2;
    /** Сжатие региона: без сжатия (встречается редко, но Rust его понимает). */
    public static final int COMPRESSION_NONE = 3;

    private RegionReader() {
    }

    /** Получатель чанков: индекс в таблице (0..1023), метка времени, NBT. */
    public interface ChunkVisitor {
        /**
         * @param index     индекс записи в заголовке (0..1023)
         * @param timestamp метка времени чанка (как u32, может быть отрицательным
         *                  при приведении — биты сохраняются)
         * @param data      распакованный NBT чанка; действителен только на время
         *                  вызова — буфер переиспользуется для следующего чанка
         * @param len       длина данных в {@code data} (может быть меньше
         *                  {@code data.length})
         */
        void chunk(int index, int timestamp, byte[] data, int len);
    }

    /** Итоги чтения региона — как {@code RegionStats} в Rust. */
    public static final class Stats {
        /** Сколько чанков успешно распаковано. */
        public int chunks;
        /** Сколько записей признано битыми. */
        public int broken;
        /** Размер файла региона в байтах (фактически прочитанный). */
        public long bytes;

        @Override
        public String toString() {
            return "Stats{chunks=" + chunks + ", broken=" + broken + ", bytes=" + bytes + '}';
        }
    }

    /**
     * Координаты региона из канонического имени файла {@code r.X.Z.mca}.
     *
     * @return {@code {X, Z}} или {@code null}, если имя не каноническое
     */
    public static int[] coords(String fileName) {
        if (fileName == null) {
            return null;
        }
        if (!fileName.startsWith("r.") || !fileName.endsWith(".mca")) {
            return null;
        }
        int from = 2;
        int to = fileName.length() - 4;
        if (to <= from) {
            return null;
        }
        String core = fileName.substring(from, to);
        int dot = core.indexOf('.');
        if (dot < 0) {
            return null;
        }
        String xText = core.substring(0, dot);
        String zText = core.substring(dot + 1);
        if (xText.length() == 0 || zText.length() == 0) {
            return null;
        }

        int rx;
        int rz;
        try {
            rx = Integer.parseInt(xText);
            rz = Integer.parseInt(zText);
        } catch (NumberFormatException bad) {
            return null;
        }

        // Каноническая запись: без ведущих нулей, без явного '+', без "-0".
        String canonical = "r." + rx + "." + rz + ".mca";
        if (!canonical.equals(fileName)) {
            return null;
        }
        return new int[] { rx, rz };
    }

    /**
     * Читает регион и отдаёт распакованные чанки в {@code visitor}.
     *
     * @param mca     файл {@code r.X.Z.mca}
     * @param visitor получатель чанков (может быть {@code null})
     * @return итоги чтения
     * @throws IOException ошибка уровня файла (см. описание класса)
     */
    public static Stats read(File mca, ChunkVisitor visitor) throws IOException {
        if (mca == null) {
            throw new IOException("не передан файл региона");
        }
        String fileName = mca.getName();
        if (coords(fileName) == null) {
            throw new IOException("неверное имя файла региона: " + fileName);
        }

        long fileLen = mca.length();
        if (fileLen > MAX_REGION_FILE) {
            throw new IOException("файл региона слишком большой: " + mca.getPath()
                    + " (" + (fileLen >> 20) + " МиБ, предел " + (MAX_REGION_FILE >> 20)
                    + " МиБ)");
        }

        Stats stats = new Stats();
        RandomAccessFile raf = new RandomAccessFile(mca, "r");
        try {
            // Длина берётся у уже открытого файла: между проверкой и чтением
            // файл мог дорасти, и все границы считаются по одной величине.
            long fileLenActual = raf.length();
            stats.bytes = fileLenActual;
            if (fileLenActual < HEADER_SIZE) {
                // Пустой/обрезанный регион — не ошибка, просто нет чанков.
                return stats;
            }
            readChunks(raf, fileLenActual, visitor, stats);
            return stats;
        } finally {
            raf.close();
        }
    }

    /**
     * Читает заголовок региона и обходит записи таблицы смещений.
     * {@link Inflater} один на регион: {@code reset()} — перед каждым чанком,
     * {@code end()} — в {@code finally}.
     */
    private static void readChunks(RandomAccessFile raf, long fileLen, ChunkVisitor visitor,
                                   Stats stats) throws IOException {
        byte[] header = new byte[HEADER_SIZE];
        raf.seek(0L);
        raf.readFully(header);

        int sectorCount = (int) ((fileLen + SECTOR_SIZE - 1) / SECTOR_SIZE);
        boolean[] occupied = new boolean[sectorCount];
        occupied[0] = true;
        occupied[1] = true;

        Inflater inflater = new Inflater();
        try {
            readEntries(raf, fileLen, header, occupied, inflater, visitor, stats);
        } finally {
            inflater.end();
        }
    }

    /**
     * Обход 1024 записей заголовка. Буферы под сжатые байты и под распаковку
     * заводятся один раз на регион и переиспользуются между чанками.
     */
    private static void readEntries(RandomAccessFile raf, long fileLen, byte[] header,
                                    boolean[] occupied, Inflater inflater,
                                    ChunkVisitor visitor, Stats stats) throws IOException {
        byte[] chunkHeader = new byte[5];
        Buffer compressed = new Buffer(8192);
        Buffer out = new Buffer(8192);
        long budget = REGION_BUDGET;

        for (int index = 0; index < HEADER_ENTRIES; index++) {
            int entry = index * 4;
            int offset = ((header[entry] & 0xFF) << 16)
                    | ((header[entry + 1] & 0xFF) << 8)
                    | (header[entry + 2] & 0xFF);
            int sectors = header[entry + 3] & 0xFF;

            if (offset == 0) {
                continue;
            }

            long start = (long) offset * SECTOR_SIZE;
            if (offset < 2 || sectors == 0 || start + 5 > fileLen) {
                stats.broken++;
                continue;
            }

            long end = (long) offset + (long) sectors;
            if (end > occupied.length) {
                stats.broken++;
                continue;
            }

            boolean overlaps = false;
            for (int s = offset; s < (int) end; s++) {
                if (occupied[s]) {
                    overlaps = true;
                    break;
                }
            }
            if (overlaps) {
                stats.broken++;
                continue;
            }
            for (int s = offset; s < (int) end; s++) {
                occupied[s] = true;
            }

            // Заголовок чанка: 4 байта длины (тип сжатия + данные) и 1 байт типа.
            raf.seek(start);
            raf.readFully(chunkHeader, 0, 5);
            long len = readU32(chunkHeader, 0);
            if (len < 1 || len > (long) sectors * SECTOR_SIZE
                    || start + 4 + len > fileLen) {
                stats.broken++;
                continue;
            }

            if (budget == 0) {
                stats.broken++;
                continue;
            }
            long limit = Math.min(MAX_DECOMPRESSED, budget);

            int compression = chunkHeader[4] & 0xFF;
            int payloadLen = (int) (len - 1);
            if (payloadLen > 0) {
                compressed.ensure(payloadLen, Integer.MAX_VALUE);
                raf.seek(start + 5);
                raf.readFully(compressed.data, 0, payloadLen);
            }

            byte[] data;
            int dataLen;
            try {
                if (compression == COMPRESSION_NONE) {
                    if (payloadLen > limit) {
                        throw new IOException("распакованные данные больше лимита");
                    }
                    // Без сжатия копировать нечего: отдаём прочитанный буфер как есть.
                    data = compressed.data;
                    dataLen = payloadLen;
                } else if (compression == COMPRESSION_ZLIB) {
                    dataLen = inflate(inflater, compressed.data, payloadLen, out, limit);
                    data = out.data;
                } else if (compression == COMPRESSION_GZIP) {
                    dataLen = gunzip(compressed.data, payloadLen, out, limit);
                    data = out.data;
                } else {
                    throw new IOException("неизвестное сжатие региона: " + compression);
                }
            } catch (IOException bad) {
                // Битый/слишком большой чанк — считаем и идём дальше.
                stats.broken++;
                continue;
            }

            budget -= dataLen;
            int timestamp = (int) readU32(header, 4096 + index * 4);

            if (visitor != null) {
                visitor.chunk(index, timestamp, data, dataLen);
            }
            stats.chunks++;
        }
    }

    /** Читает big-endian u32 как long без знака. */
    private static long readU32(byte[] data, int off) {
        return ((long) (data[off] & 0xFF) << 24)
                | ((long) (data[off + 1] & 0xFF) << 16)
                | ((long) (data[off + 2] & 0xFF) << 8)
                | (long) (data[off + 3] & 0xFF);
    }

    /** Сколько байт просим у распаковщика за один шаг. */
    private static final int INFLATE_STEP = 65536;

    /**
     * zlib-распаковка в переиспользуемый буфер {@code out}.
     * {@code inflater} сбрасывается до и после (в {@code finally}) — так один
     * экземпляр обслуживает все чанки региона.
     *
     * @return длина распакованных данных в {@code out.data}
     * @throws IOException данные битые или результат больше {@code limit}
     */
    private static int inflate(Inflater inflater, byte[] in, int len, Buffer out, long limit)
            throws IOException {
        int maxOut = (int) Math.min(limit, MAX_DECOMPRESSED);
        inflater.reset();
        inflater.setInput(in, 0, len);
        int total = 0;
        try {
            while (!inflater.finished()) {
                int room = maxOut - total;
                if (room <= 0) {
                    // Лимит выбран, а поток ещё не кончился — данных больше лимита.
                    throw new IOException("распакованные данные больше лимита");
                }
                if (room > INFLATE_STEP) {
                    room = INFLATE_STEP;
                }
                out.ensure(total + room, maxOut);
                int n = inflater.inflate(out.data, total, room);
                if (n > 0) {
                    total += n;
                    continue;
                }
                if (inflater.needsDictionary()) {
                    throw new IOException("zlib требует словарь");
                }
                if (inflater.needsInput()) {
                    throw new IOException("сжатые данные чанка обрезаны");
                }
                throw new IOException("zlib не выдал данных");
            }
        } catch (DataFormatException bad) {
            throw new IOException("битые сжатые данные чанка: " + bad);
        } finally {
            inflater.reset();
        }
        return total;
    }

    /**
     * gzip-распаковка в тот же буфер. Сжатие встречается редко, поэтому
     * поверх {@link ByteArrayInputStream} допускается {@link GZIPInputStream};
     * выходной буфер всё равно общий и растущий.
     *
     * @return длина распакованных данных в {@code out.data}
     * @throws IOException данные битые или результат больше {@code limit}
     */
    private static int gunzip(byte[] in, int len, Buffer out, long limit) throws IOException {
        int maxOut = (int) Math.min(limit, MAX_DECOMPRESSED);
        GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(in, 0, len),
                INFLATE_STEP);
        try {
            int total = 0;
            while (true) {
                int room = maxOut - total;
                if (room <= 0) {
                    // Лимит выбран: если поток не закончился — данных больше лимита.
                    if (gz.read() < 0) {
                        break;
                    }
                    throw new IOException("распакованные данные больше лимита");
                }
                if (room > INFLATE_STEP) {
                    room = INFLATE_STEP;
                }
                out.ensure(total + room, maxOut);
                int n = gz.read(out.data, total, room);
                if (n < 0) {
                    break;
                }
                total += n;
            }
            return total;
        } finally {
            try {
                gz.close();
            } catch (IOException ignored) {
                // закрытие потока в памяти сбоить не должно
            }
        }
    }

    /**
     * Растущий байтовый буфер, переиспользуемый между чанками одного региона.
     * Растёт удвоением и никогда не превышает {@code cap}.
     */
    private static final class Buffer {
        byte[] data;

        Buffer(int initial) {
            this.data = new byte[initial > 0 ? initial : 8192];
        }

        /**
         * Гарантирует ёмкость не меньше {@code needed}, но не больше {@code cap}.
         * Содержимое сохраняется: буфер распаковки дописывается по частям.
         */
        void ensure(int needed, int cap) {
            if (needed <= this.data.length || cap <= this.data.length) {
                return;
            }
            int size = this.data.length;
            while (size < needed) {
                int grown = size << 1;
                if (grown <= size || grown > cap) {
                    // Дальше удваивать нельзя — берём ровно сколько нужно.
                    size = needed < cap ? needed : cap;
                    break;
                }
                size = grown;
            }
            byte[] bigger = new byte[size];
            System.arraycopy(this.data, 0, bigger, 0, this.data.length);
            this.data = bigger;
        }
    }
}
