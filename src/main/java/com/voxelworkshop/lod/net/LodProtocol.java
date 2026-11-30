package com.voxelworkshop.lod.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Двоичный протокол обмена файлами LOD между сервером и клиентом.
 *
 * <p>Класс содержит только константы, классы-данные и статические методы
 * кодирования/разбора. Первый байт каждого пакета — его идентификатор.
 * Разбор никогда не выпускает исключений: при любой ошибке возвращается null.</p>
 */
public final class LodProtocol {

    /** Имя сетевого канала. */
    public static final String CHANNEL = "VoxelLOD";
    /** Версия протокола, которую объявляет клиент. */
    public static final int PROTO = 1;
    /** Максимальный размер полезных данных в одном пакете PART. */
    public static final int PART_BYTES = 30000;
    /** Максимальный размер файла региона. */
    public static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    /** Максимальное число запросов в одном пакете REQUEST. */
    public static final int MAX_REQUEST = 32;

    /** Идентификаторы пакетов. */
    public static final int HELLO = 0;
    public static final int REQUEST = 1;
    public static final int PART = 2;
    public static final int STATUS = 3;

    /** Коды ответа STATUS. */
    public static final int NOT_MODIFIED = 0;
    public static final int MISSING = 1;
    public static final int REFUSED = 2;

    /** Утилитарный класс: экземпляры не нужны. */
    private LodProtocol() {
    }

    /** Приветствие клиента: версия протокола и лимиты. */
    public static final class Hello {

        public final int proto;
        public final int maxRadiusChunks;
        public final int maxFileBytes;

        public Hello(int proto, int maxRadiusChunks, int maxFileBytes) {
            this.proto = proto;
            this.maxRadiusChunks = maxRadiusChunks;
            this.maxFileBytes = maxFileBytes;
        }
    }

    /** Один запрошенный регион с известными клиенту метаданными файла. */
    public static final class Want {

        public final int rx;
        public final int rz;
        public final long sourceMtimeNs;
        public final long sourceLen;

        public Want(int rx, int rz, long sourceMtimeNs, long sourceLen) {
            this.rx = rx;
            this.rz = rz;
            this.sourceMtimeNs = sourceMtimeNs;
            this.sourceLen = sourceLen;
        }
    }

    /** Запрос набора регионов в измерении {@code dim}. */
    public static final class Request {

        public final int dim;
        public final Want[] wants;

        public Request(int dim, Want[] wants) {
            this.dim = dim;
            this.wants = wants;
        }
    }

    /** Кусок файла региона: {@code data} длиной не больше {@link #PART_BYTES}. */
    public static final class Part {

        public final int dim;
        public final int rx;
        public final int rz;
        public final int totalLen;
        public final int offset;
        public final byte[] data;

        public Part(int dim, int rx, int rz, int totalLen, int offset, byte[] data) {
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
            this.totalLen = totalLen;
            this.offset = offset;
            this.data = data;
        }
    }

    /** Короткий ответ на запрос региона без передачи данных. */
    public static final class Status {

        public final int dim;
        public final int rx;
        public final int rz;
        public final int code;

        public Status(int dim, int rx, int rz, int code) {
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
            this.code = code;
        }
    }

    /** Кодирует пакет HELLO: id, версия протокола, лимиты. */
    public static ByteBuf encodeHello(int maxRadiusChunks, int maxFileBytes) {
        ByteBuf buf = Unpooled.buffer(10);
        buf.writeByte(HELLO);
        buf.writeByte(PROTO);
        buf.writeInt(maxRadiusChunks);
        buf.writeInt(maxFileBytes);
        return buf;
    }

    /** Кодирует пакет REQUEST: id, измерение, количество и список запросов. */
    public static ByteBuf encodeRequest(int dim, Want[] wants) {
        int count = wants == null ? 0 : wants.length;
        if (count < 1 || count > MAX_REQUEST) {
            throw new IllegalArgumentException("invalid request count: " + count);
        }
        ByteBuf buf = Unpooled.buffer(1 + 4 + 2 + count * 24);
        buf.writeByte(REQUEST);
        buf.writeInt(dim);
        buf.writeShort(count);
        for (int i = 0; i < count; i++) {
            Want w = wants[i];
            if (w == null) {
                throw new IllegalArgumentException("null want at index " + i);
            }
            buf.writeInt(w.rx);
            buf.writeInt(w.rz);
            buf.writeLong(w.sourceMtimeNs);
            buf.writeLong(w.sourceLen);
        }
        return buf;
    }

    /** Кодирует пакет PART: id, координаты региона, размеры и {@code len} байт данных. */
    public static ByteBuf encodePart(int dim, int rx, int rz, int totalLen, int offset,
                                     byte[] src, int srcOff, int len) {
        if (src == null || srcOff < 0 || len < 0 || len > PART_BYTES || srcOff + len > src.length) {
            throw new IllegalArgumentException("invalid part range");
        }
        ByteBuf buf = Unpooled.buffer(1 + 24 + len);
        buf.writeByte(PART);
        buf.writeInt(dim);
        buf.writeInt(rx);
        buf.writeInt(rz);
        buf.writeInt(totalLen);
        buf.writeInt(offset);
        buf.writeInt(len);
        buf.writeBytes(src, srcOff, len);
        return buf;
    }

    /** Кодирует пакет STATUS: id, координаты региона и код ответа. */
    public static ByteBuf encodeStatus(int dim, int rx, int rz, int code) {
        ByteBuf buf = Unpooled.buffer(14);
        buf.writeByte(STATUS);
        buf.writeInt(dim);
        buf.writeInt(rx);
        buf.writeInt(rz);
        buf.writeByte(code);
        return buf;
    }

    /** Возвращает идентификатор пакета, не сдвигая readerIndex; -1 если буфер пуст. */
    public static int packetId(ByteBuf b) {
        if (b == null) {
            return -1;
        }
        try {
            if (b.readableBytes() < 1) {
                return -1;
            }
            return b.getUnsignedByte(b.readerIndex());
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Разбирает HELLO; при любой ошибке возвращает null. */
    public static Hello decodeHello(ByteBuf b) {
        if (b == null) {
            return null;
        }
        try {
            if (b.readableBytes() < 1) {
                return null;
            }
            if (b.readUnsignedByte() != HELLO) {
                return null;
            }
            if (b.readableBytes() < 1) {
                return null;
            }
            int proto = b.readUnsignedByte();
            if (b.readableBytes() < 4) {
                return null;
            }
            int maxRadius = b.readInt();
            if (b.readableBytes() < 4) {
                return null;
            }
            int maxFile = b.readInt();
            if (b.isReadable()) {
                return null;
            }
            return new Hello(proto, maxRadius, maxFile);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Разбирает REQUEST; при любой ошибке возвращает null. */
    public static Request decodeRequest(ByteBuf b) {
        if (b == null) {
            return null;
        }
        try {
            if (b.readableBytes() < 1) {
                return null;
            }
            if (b.readUnsignedByte() != REQUEST) {
                return null;
            }
            if (b.readableBytes() < 4) {
                return null;
            }
            int dim = b.readInt();
            if (b.readableBytes() < 2) {
                return null;
            }
            int count = b.readUnsignedShort();
            if (count < 1 || count > MAX_REQUEST) {
                return null;
            }
            Want[] wants = new Want[count];
            for (int i = 0; i < count; i++) {
                if (b.readableBytes() < 24) {
                    return null;
                }
                int rx = b.readInt();
                int rz = b.readInt();
                long mtime = b.readLong();
                long len = b.readLong();
                wants[i] = new Want(rx, rz, mtime, len);
            }
            if (b.isReadable()) {
                return null;
            }
            return new Request(dim, wants);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Разбирает PART (данные копируются в новый массив); при ошибке — null. */
    public static Part decodePart(ByteBuf b) {
        if (b == null) {
            return null;
        }
        try {
            if (b.readableBytes() < 1) {
                return null;
            }
            if (b.readUnsignedByte() != PART) {
                return null;
            }
            if (b.readableBytes() < 24) {
                return null;
            }
            int dim = b.readInt();
            int rx = b.readInt();
            int rz = b.readInt();
            int totalLen = b.readInt();
            int offset = b.readInt();
            int len = b.readInt();
            if (totalLen < 1 || totalLen > MAX_FILE_BYTES) {
                return null;
            }
            if (offset < 0 || len < 0 || len > PART_BYTES) {
                return null;
            }
            if ((long) offset + (long) len > (long) totalLen) {
                return null;
            }
            if (b.readableBytes() < len) {
                return null;
            }
            byte[] data = new byte[len];
            b.readBytes(data);
            if (b.isReadable()) {
                return null;
            }
            return new Part(dim, rx, rz, totalLen, offset, data);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Разбирает STATUS; при любой ошибке возвращает null. */
    public static Status decodeStatus(ByteBuf b) {
        if (b == null) {
            return null;
        }
        try {
            if (b.readableBytes() < 1) {
                return null;
            }
            if (b.readUnsignedByte() != STATUS) {
                return null;
            }
            if (b.readableBytes() < 12) {
                return null;
            }
            int dim = b.readInt();
            int rx = b.readInt();
            int rz = b.readInt();
            if (b.readableBytes() < 1) {
                return null;
            }
            int code = b.readUnsignedByte();
            if (b.isReadable()) {
                return null;
            }
            return new Status(dim, rx, rz, code);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
