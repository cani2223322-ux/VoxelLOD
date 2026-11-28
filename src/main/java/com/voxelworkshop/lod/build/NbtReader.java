package com.voxelworkshop.lod.build;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Маленький разборщик NBT (big-endian) над {@code byte[]} — без классов
 * Minecraft и без ванильного {@code CompressedStreamTools}.
 *
 * <p>Зачем свой: в байткоде 1.7.10 {@code NBTTagByteArray} считает размер как
 * {@code 8 * len} в {@code int} (imul → i2l), из-за чего проверка
 * {@code NBTSizeTracker} переполняется, и до неё успевает выполниться
 * {@code new byte[len]} на длину до 2 ГБ. Подделанный регион роняет игру по
 * памяти. То же с {@code NBTTagIntArray} и списками. Здесь все длины
 * проверяются ДО выделения памяти и считаются в {@code long}.</p>
 *
 * <p>Жёсткие ограничения (любое нарушение — {@link IOException}):</p>
 * <ul>
 *   <li>каждая длина (массив, строка, список) неотрицательна и
 *       {@code len * minElementSize <= остаток байт} (в {@code long});</li>
 *   <li>глубина вложенности не больше {@link #MAX_DEPTH};</li>
 *   <li>общее число узлов не больше {@link #MAX_NODES};</li>
 *   <li>список с типом элемента {@code End} и {@code count > 0} — ошибка;</li>
 *   <li>корень — обязательно {@code Compound}; неизвестный тег — ошибка.</li>
 * </ul>
 *
 * <p>Результат — лёгкое дерево без лишних обёрток:</p>
 * <ul>
 *   <li>{@link Compound} — {@code HashMap<String, Object>};</li>
 *   <li>{@link NbtList} — {@code ArrayList<Object>} плюс тип элемента;</li>
 *   <li>{@code byte[]}, {@code int[]}, {@code Byte}, {@code Short},
 *       {@code Integer}, {@code Long}, {@code Float}, {@code Double},
 *       {@code String}.</li>
 * </ul>
 *
 * <p>Ориентир по бюджетам — {@code lod/src/nbt.rs}; реализация проще: дерево
 * строится сразу, без ссылок в исходный буфер (буфер можно освобождать).</p>
 *
 * <p>Синтаксис — Java 1.6: без лямбд, ромбовых скобок и try-with-resources.</p>
 */
public final class NbtReader {

    /** Тег «конец» (0). */
    public static final int TAG_END = 0;
    /** Тег {@code Byte} (1). */
    public static final int TAG_BYTE = 1;
    /** Тег {@code Short} (2). */
    public static final int TAG_SHORT = 2;
    /** Тег {@code Int} (3). */
    public static final int TAG_INT = 3;
    /** Тег {@code Long} (4). */
    public static final int TAG_LONG = 4;
    /** Тег {@code Float} (5). */
    public static final int TAG_FLOAT = 5;
    /** Тег {@code Double} (6). */
    public static final int TAG_DOUBLE = 6;
    /** Тег {@code ByteArray} (7). */
    public static final int TAG_BYTE_ARRAY = 7;
    /** Тег {@code String} (8). */
    public static final int TAG_STRING = 8;
    /** Тег {@code List} (9). */
    public static final int TAG_LIST = 9;
    /** Тег {@code Compound} (10). */
    public static final int TAG_COMPOUND = 10;
    /** Тег {@code IntArray} (11). */
    public static final int TAG_INT_ARRAY = 11;

    /** Предел вложенности: чанк 1.7.10 укладывается в 5–6 уровней с запасом. */
    public static final int MAX_DEPTH = 32;
    /** Предел числа узлов на один NBT: защита от «много тегов из пары байт». */
    public static final int MAX_NODES = 200000;
    /** Сколько элементов списка бросаем в {@code ArrayList} сразу (дальше растёт сам). */
    private static final int LIST_CAPACITY_HINT = 4096;

    private NbtReader() {
    }

    // ------------------------------------------------------------------
    // Лёгкое дерево
    // ------------------------------------------------------------------

    /**
     * Compound: поля по имени. Порядок полей не сохраняется — он никому не
     * нужен, а {@code HashMap} дешевле списка пар.
     */
    public static final class Compound extends HashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        /** Поле по имени или {@code null}, если его нет. */
        public Object field(String key) {
            return key == null ? null : get(key);
        }

        /** Вложенный compound по имени или {@code null}. */
        public Compound compoundField(String key) {
            Object v = field(key);
            return v instanceof Compound ? (Compound) v : null;
        }
    }

    /** List: элементы по порядку плюс тип элемента из файла. */
    public static final class NbtList extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        /** Тип элемента списка (может быть {@code TAG_END} у пустого списка). */
        private final int elemType;

        NbtList(int elemType, int capacity) {
            super(capacity);
            this.elemType = elemType;
        }

        /** Тип элемента списка — как записан в NBT. */
        public int elemType() {
            return elemType;
        }

        /** Элемент-список или {@code null}, если элемент другого типа. */
        public NbtList listAt(int index) {
            if (index < 0 || index >= size()) {
                return null;
            }
            Object v = get(index);
            return v instanceof NbtList ? (NbtList) v : null;
        }

        /** Элемент-compound или {@code null}, если элемент другого типа. */
        public Compound compoundAt(int index) {
            if (index < 0 || index >= size()) {
                return null;
            }
            Object v = get(index);
            return v instanceof Compound ? (Compound) v : null;
        }
    }

    // ------------------------------------------------------------------
    // Разбор
    // ------------------------------------------------------------------

    /**
     * Разбирает NBT целиком.
     *
     * @param data байты NBT
     * @return корневой compound
     * @throws IOException данные битые или нарушают ограничения
     */
    public static Compound parse(byte[] data) throws IOException {
        if (data == null) {
            throw new IOException("нет данных NBT");
        }
        return parse(data, 0, data.length);
    }

    /**
     * Разбирает NBT в границах {@code [offset, end)} — без копирования буфера.
     *
     * @param data   байты (например, распакованный чанк из {@code .mca})
     * @param offset начало полезных данных
     * @param end    конец полезных данных (не включая)
     * @return корневой compound
     * @throws IOException данные битые или нарушают ограничения
     */
    public static Compound parse(byte[] data, int offset, int end) throws IOException {
        if (data == null) {
            throw new IOException("нет данных NBT");
        }
        if (offset < 0 || end < offset || end > data.length) {
            throw new IOException("неверные границы данных NBT: " + offset + ".." + end
                    + " при длине " + data.length);
        }
        return new Parser(data, offset, end).readRoot();
    }

    /**
     * Минимальный размер элемента списка в байтах — как {@code min_element_size}
     * в Rust. По нему проверяется, что {@code count} элементов вообще влезает
     * в оставшиеся байты, ещё до выделения памяти.
     *
     * @return размер в байтах или -1 для недопустимого типа
     */
    public static int minElementSize(int type) {
        switch (type) {
            case TAG_BYTE:
                return 1;
            case TAG_SHORT:
                return 2;
            case TAG_INT:
                return 4;
            case TAG_LONG:
                return 8;
            case TAG_FLOAT:
                return 4;
            case TAG_DOUBLE:
                return 8;
            case TAG_BYTE_ARRAY:
                return 4;
            case TAG_STRING:
                return 2;
            case TAG_LIST:
                return 5;
            case TAG_COMPOUND:
                return 1;
            case TAG_INT_ARRAY:
                return 4;
            default:
                return -1;
        }
    }

    // ------------------------------------------------------------------
    // Хелперы доступа (что нужно ChunkColumns и не только)
    // ------------------------------------------------------------------

    /** Поле compound'а по имени или {@code null}. */
    public static Object get(Object tag, String key) {
        if (!(tag instanceof Compound) || key == null) {
            return null;
        }
        return ((Compound) tag).get(key);
    }

    /** Есть ли поле с таким именем. */
    public static boolean has(Object tag, String key) {
        return get(tag, key) != null;
    }

    /** Вложенный compound по имени или {@code null} (в том числе если тип другой). */
    public static Compound compound(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof Compound ? (Compound) v : null;
    }

    /** Список по имени или {@code null} (в том числе если тип другой). */
    public static NbtList getList(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof NbtList ? (NbtList) v : null;
    }

    /** {@code ByteArray} по имени или {@code null} (в том числе если тип другой). */
    public static byte[] getByteArray(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof byte[] ? (byte[]) v : null;
    }

    /** {@code IntArray} по имени или {@code null} (в том числе если тип другой). */
    public static int[] getIntArray(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof int[] ? (int[]) v : null;
    }

    /** Строка по имени или {@code null}. */
    public static String getString(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof String ? (String) v : null;
    }

    /** {@code Byte} по имени или {@code null} (другие числовые типы не подходят). */
    public static Byte getByte(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof Byte ? (Byte) v : null;
    }

    /** {@code Short} по имени или {@code null}. */
    public static Short getShort(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof Short ? (Short) v : null;
    }

    /** {@code Integer} по имени или {@code null}. */
    public static Integer getInt(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof Integer ? (Integer) v : null;
    }

    /** {@code Long} по имени или {@code null}. */
    public static Long getLong(Object tag, String key) {
        Object v = get(tag, key);
        return v instanceof Long ? (Long) v : null;
    }

    /** {@code Integer} по имени или {@code def}, если поля нет/тип другой. */
    public static int getIntOrDefault(Object tag, String key, int def) {
        Integer v = getInt(tag, key);
        return v == null ? def : v.intValue();
    }

    // ------------------------------------------------------------------
    // Сам разбор: курсор по байтам
    // ------------------------------------------------------------------

    /** Курсор по {@code data[offset, end)} плюс бюджеты глубины и узлов. */
    private static final class Parser {

        private final byte[] data;
        private final int end;
        private int pos;
        /** Сколько узлов уже создано (защита от «дерева из воздуха»). */
        private int nodes;

        Parser(byte[] data, int offset, int end) {
            this.data = data;
            this.pos = offset;
            this.end = end;
        }

        /** Читает {@code tag_type + name + payload}; корень обязан быть Compound. */
        Compound readRoot() throws IOException {
            int type = u8();
            if (type != TAG_COMPOUND) {
                throw new IOException("корень NBT должен быть Compound, получен тег " + type);
            }
            // Имя корня не нужно, но прочитать и проверить его длину надо.
            readString();
            Object root = readPayload(TAG_COMPOUND, 0);
            return (Compound) root;
        }

        /**
         * Один тег по типу. Здесь же считаются узлы и проверяется глубина —
         * до любого выделения памяти.
         */
        private Object readPayload(int type, int depth) throws IOException {
            if (depth > MAX_DEPTH) {
                throw new IOException("вложенность NBT больше " + MAX_DEPTH);
            }
            if (nodes >= MAX_NODES) {
                throw new IOException("слишком много тегов NBT: больше " + MAX_NODES);
            }
            nodes++;

            switch (type) {
                case TAG_BYTE:
                    return Byte.valueOf((byte) u8());
                case TAG_SHORT:
                    return Short.valueOf((short) u16());
                case TAG_INT:
                    return Integer.valueOf(i32());
                case TAG_LONG:
                    return Long.valueOf(i64());
                case TAG_FLOAT:
                    return Float.valueOf(Float.intBitsToFloat(i32()));
                case TAG_DOUBLE:
                    return Double.valueOf(Double.longBitsToDouble(i64()));
                case TAG_BYTE_ARRAY:
                    return readByteArray();
                case TAG_STRING:
                    return readString();
                case TAG_LIST:
                    return readList(depth);
                case TAG_COMPOUND:
                    return readCompound(depth);
                case TAG_INT_ARRAY:
                    return readIntArray();
                default:
                    throw new IOException("неизвестный тег NBT: " + type);
            }
        }

        /** Compound: пары {@code тип + имя + payload} до {@code TAG_END}. */
        private Compound readCompound(int depth) throws IOException {
            Compound out = new Compound();
            while (true) {
                int type = u8();
                if (type == TAG_END) {
                    return out;
                }
                if (type < TAG_BYTE || type > TAG_INT_ARRAY) {
                    throw new IOException("неизвестный тег NBT: " + type);
                }
                String name = readString();
                out.put(name, readPayload(type, depth + 1));
            }
        }

        /**
         * List: тип элемента, длина, элементы. Все проверки — до выделения:
         * длина неотрицательна, {@code len * minElementSize} влезает в остаток,
         * {@code len} не больше остатка бюджета узлов.
         */
        private NbtList readList(int depth) throws IOException {
            int elemType = u8();
            if (elemType > TAG_INT_ARRAY) {
                throw new IOException("неизвестный тип элемента List: " + elemType);
            }
            int len = i32();
            if (len < 0) {
                throw new IOException("отрицательная длина List: " + len);
            }
            if (len == 0) {
                // Пустой список с любым (валидным) типом элемента — норма.
                return new NbtList(elemType, 0);
            }
            if (elemType == TAG_END) {
                throw new IOException("List с типом элемента End и длиной " + len);
            }
            int minSize = minElementSize(elemType);
            if (minSize <= 0) {
                throw new IOException("неизвестный тип элемента List: " + elemType);
            }
            long need = (long) len * (long) minSize;
            if (need > remaining()) {
                throw new IOException("List длиной " + len + " не помещается в "
                        + remaining() + " байт");
            }
            if (len > MAX_NODES - nodes) {
                throw new IOException("слишком много тегов NBT: список из " + len);
            }
            int hint = len < LIST_CAPACITY_HINT ? len : LIST_CAPACITY_HINT;
            NbtList out = new NbtList(elemType, hint);
            for (int i = 0; i < len; i++) {
                out.add(readPayload(elemType, depth + 1));
            }
            return out;
        }

        /** ByteArray: длина (int, неотрицательная, влезает) и копия байт. */
        private byte[] readByteArray() throws IOException {
            int len = i32();
            if (len < 0) {
                throw new IOException("отрицательная длина ByteArray: " + len);
            }
            if ((long) len > remaining()) {
                throw new IOException("ByteArray длиной " + len + " не помещается в "
                        + remaining() + " байт");
            }
            byte[] out = new byte[len];
            System.arraycopy(data, pos, out, 0, len);
            pos += len;
            return out;
        }

        /** IntArray: длина (int, неотрицательная, {@code len*4} влезает) и значения. */
        private int[] readIntArray() throws IOException {
            int len = i32();
            if (len < 0) {
                throw new IOException("отрицательная длина IntArray: " + len);
            }
            if ((long) len * 4L > remaining()) {
                throw new IOException("IntArray длиной " + len + " не помещается в "
                        + remaining() + " байт");
            }
            int[] out = new int[len];
            for (int i = 0; i < len; i++) {
                out[i] = i32();
            }
            return out;
        }

        /** Строка: u16 длина + UTF-8 (битые байты заменяются, как в Rust). */
        private String readString() throws IOException {
            int len = u16();
            if ((long) len > remaining()) {
                throw new IOException("строка NBT длиной " + len + " не помещается в "
                        + remaining() + " байт");
            }
            String value;
            try {
                value = new String(data, pos, len, "UTF-8");
            } catch (UnsupportedEncodingException noUtf8) {
                throw new IOException("нет кодировки UTF-8: " + noUtf8);
            }
            pos += len;
            return value;
        }

        /** Сколько байт осталось до конца данных. */
        private long remaining() {
            return (long) end - (long) pos;
        }

        /** Требует, чтобы до конца данных оставалось не меньше {@code n} байт. */
        private void need(long n) throws IOException {
            if (n < 0L || n > remaining()) {
                throw new IOException("недостаточно данных NBT: нужно " + n
                        + ", осталось " + remaining());
            }
        }

        private int u8() throws IOException {
            need(1L);
            return data[pos++] & 0xFF;
        }

        private int u16() throws IOException {
            need(2L);
            int value = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
            pos += 2;
            return value;
        }

        private int i32() throws IOException {
            need(4L);
            int value = ((data[pos] & 0xFF) << 24)
                    | ((data[pos + 1] & 0xFF) << 16)
                    | ((data[pos + 2] & 0xFF) << 8)
                    | (data[pos + 3] & 0xFF);
            pos += 4;
            return value;
        }

        private long i64() throws IOException {
            need(8L);
            long value = 0L;
            for (int i = 0; i < 8; i++) {
                value = (value << 8) | (long) (data[pos + i] & 0xFF);
            }
            pos += 8;
            return value;
        }
    }
}
