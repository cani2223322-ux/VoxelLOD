package com.voxelworkshop.lod.net;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import com.voxelworkshop.lod.VlodFile;
import com.voxelworkshop.lod.VoxelLod;
import com.voxelworkshop.lod.build.VlodWriter;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.FMLEventChannel;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Клиентский приём дальнего рельефа от сервера с модом.
 *
 * <p>Сервер (см. {@link ServerSync}) присылает HELLO, клиент запрашивает
 * нужные регионы пакетами REQUEST, сервер отвечает PART или STATUS. Принятые
 * файлы складываются в кэш {@code voxel-lod-servers/<ключ сервера>/DIM<id>},
 * рядом с папкой {@code .minecraft}.</p>
 *
 * <p>Устройство повторяет серверную раздачу: события сети приходят в потоке
 * Netty, там данные только копируются в очередь; разбор идёт в клиентском
 * тике (главный поток); запись файлов — в одном фоновом потоке, результат
 * возвращается через очередь и разбирается в тике.</p>
 *
 * <p>Синтаксис — Java 1.6: без лямбд, ромбовых скобок и try-with-resources.</p>
 */
@SideOnly(Side.CLIENT)
public final class ClientSync {

    /** Как часто можно повторять запрос уже полученного (не изменившегося) региона. */
    static final long REFRESH_MS = 120000L;
    /** Пауза перед повтором региона, которого на сервере нет (MISSING/REFUSED). */
    static final long MISSING_RETRY_MS = 30000L;
    /** Сколько регионов одновременно может быть в полёте. */
    static final int MAX_INFLIGHT = 48;
    /** Регион без ответа дольше этого срока считается потерянным. */
    static final long INFLIGHT_TIMEOUT_MS = 60000L;
    /** Сколько сборок файлов можно вести одновременно. */
    static final int MAX_ASSEMBLIES = 8;
    /** Предел суммарной памяти под сборки файлов. */
    static final long MAX_ASSEMBLY_BYTES = 32L * 1024L * 1024L;
    /** Предел очереди входящих пакетов из сетевого потока. */
    static final int MAX_INCOMING = 4096;
    /** Сколько пакетов разбирать за один тик. */
    static final int DRAIN_LIMIT = 512;
    /** Сколько результатов записи разбирать за один тик. */
    static final int WRITE_LIMIT = 64;
    /** Сколько сообщений об ошибках писать за одно подключение. */
    static final int MAX_PROBLEM_LOGS = 20;
    /** Предел длины ключа сервера в имени папки. */
    static final int MAX_SERVER_KEY = 64;
    /** Значение ключа, если имя сервера неизвестно. */
    static final String UNKNOWN_SERVER = "unknown";

    /** Единственный экземпляр: состояние приёма живёт всё время работы клиента. */
    public static final ClientSync INSTANCE = new ClientSync();

    /** Получатель уведомлений о готовых регионах (главный поток). */
    public interface Listener {

        /** Новый файл региона записан в кэш. */
        void regionReady(int dim, int rx, int rz);
    }

    /** Сервер прислал HELLO с нашей версией протокола (только главный поток). */
    private boolean active;
    /** Радиус раздачи с сервера в чанках. */
    private int serverRadiusChunks;
    /** Слушатель готовых регионов; может быть {@code null}. */
    private Listener listener;

    /** Просьба о сбросе из сетевого потока (выход с сервера). */
    private volatile boolean resetRequested;
    /** Поколение подключения: результаты записей старых поколений игнорируются. */
    private int generation;

    /** Входящие пакеты из потока Netty (уже скопированные байты). */
    private final ConcurrentLinkedQueue<byte[]> incoming = new ConcurrentLinkedQueue<byte[]>();
    /** Результаты фоновых записей файлов. */
    private final ConcurrentLinkedQueue<WriteResult> results =
            new ConcurrentLinkedQueue<WriteResult>();

    /** Регионы в полёте: ключ → время последнего ответа, мс. Только главный поток. */
    private final Map<Key, Long> inflight = new HashMap<Key, Long>();
    /** Когда можно запросить регион снова: ключ → время, мс. Только главный поток. */
    private final Map<Key, Long> retryAt = new HashMap<Key, Long>();
    /** Незаконченные сборки файлов: ключ → буфер. Только главный поток. */
    private final Map<Key, Assembly> assemblies = new HashMap<Key, Assembly>();
    /** Занято памяти под сборки, байт. Только главный поток. */
    private int assemblyBytes;

    /** Фоновый поток записи файлов; {@code null}, пока не зарегистрировались. */
    private ExecutorService io;
    /** Зарегистрированы ли обработчики. */
    private boolean registered;
    /** Остаток сообщений об ошибках за подключение. */
    private final AtomicInteger problemBudget = new AtomicInteger(MAX_PROBLEM_LOGS);

    /** Создаётся только сам собой. */
    private ClientSync() {
    }

    // ------------------------------------------------------------------
    // Публичный API
    // ------------------------------------------------------------------

    /** Регистрирует обработчики: пакеты — на канале мода, остальное — шина FML. */
    public void register() {
        if (this.registered) {
            return;
        }
        this.registered = true;
        FMLEventChannel channel = LodNetwork.channel();
        if (channel != null) {
            channel.register(this);
        }
        FMLCommonHandler.instance().bus().register(this);
        ensureIo();
    }

    /** Сервер поддерживает наш протокол в текущем подключении. */
    public boolean active() {
        return this.active;
    }

    /** Радиус раздачи, объявленный сервером в HELLO (в чанках). */
    public int serverRadiusChunks() {
        return this.serverRadiusChunks;
    }

    /** Задаёт получателя уведомлений о готовых регионах; {@code null} — не нужно. */
    public void setListener(Listener l) {
        this.listener = l;
    }

    /**
     * Папка кэша сервера для измерения {@code dim}.
     *
     * @return {@code voxel-lod-servers/<ключ сервера>/DIM<dim>} или {@code null},
     *         если сервер ещё не подтвердил протокол
     */
    public File cacheDir(int dim) {
        if (!this.active) {
            return null;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.mcDataDir == null) {
            return null;
        }
        File root = new File(mc.mcDataDir, "voxel-lod-servers");
        File server = new File(root, serverKey(mc));
        return new File(server, "DIM" + dim);
    }

    /**
     * Сообщает, какие регионы нужны клиенту сейчас; пары {@code rx, rz} идут
     * ближними первыми. Вызывать раз в секунду в главном потоке.
     *
     * @param dim номер измерения
     * @param rxz пары координат регионов {@code {rx0, rz0, rx1, rz1, ...}}
     */
    public void want(int dim, int[] rxz) {
        if (!this.active || rxz == null || rxz.length < 2) {
            return;
        }
        long now = System.currentTimeMillis();
        File dir = cacheDir(dim);
        List<LodProtocol.Want> batch = new ArrayList<LodProtocol.Want>(LodProtocol.MAX_REQUEST);
        for (int i = 0; i + 1 < rxz.length; i += 2) {
            if (this.inflight.size() >= MAX_INFLIGHT) {
                break;
            }
            Key key = new Key(dim, rxz[i], rxz[i + 1]);
            if (this.inflight.containsKey(key)) {
                continue;
            }
            Long retry = this.retryAt.get(key);
            if (retry != null && now < retry.longValue()) {
                continue;
            }
            long mtime = 0L;
            long len = 0L;
            long[] meta = headerMeta(dir, key.rx, key.rz);
            if (meta != null) {
                mtime = meta[0];
                len = meta[1];
            }
            batch.add(new LodProtocol.Want(key.rx, key.rz, mtime, len));
            this.inflight.put(key, Long.valueOf(now));
            if (batch.size() >= LodProtocol.MAX_REQUEST) {
                sendBatch(dim, batch, now);
                batch = new ArrayList<LodProtocol.Want>(LodProtocol.MAX_REQUEST);
            }
        }
        if (!batch.isEmpty()) {
            sendBatch(dim, batch, now);
        }
    }

    /** Забывает всё состояние приёма: соединение сменилось. Только главный поток. */
    public void reset() {
        this.active = false;
        this.serverRadiusChunks = 0;
        this.generation++;
        this.inflight.clear();
        this.retryAt.clear();
        this.assemblies.clear();
        this.assemblyBytes = 0;
        // Очередь incoming и results не чистим: в ней могут лежать пакеты нового
        // подключения (HELLO), а старые результаты отсеивает generation.
        this.problemBudget.set(MAX_PROBLEM_LOGS);
    }

    // ------------------------------------------------------------------
    // События
    // ------------------------------------------------------------------

    /**
     * Приём пакета из сети. Поток Netty: буфер живёт только до конца события,
     * поэтому здесь он копируется в массив и ставится в очередь, а разбор
     * делает клиентский тик.
     */
    @SubscribeEvent
    public void onClientPacket(FMLNetworkEvent.ClientCustomPacketEvent e) {
        try {
            if (e == null || e.packet == null) {
                return;
            }
            ByteBuf payload = e.packet.payload();
            if (payload == null) {
                return;
            }
            int len = payload.readableBytes();
            if (len < 1 || len > LodProtocol.PART_BYTES + 64) {
                return;
            }
            if (this.incoming.size() >= MAX_INCOMING) {
                // Очередь переполнена — пакет отбрасываем молча.
                return;
            }
            byte[] bytes = new byte[len];
            payload.getBytes(payload.readerIndex(), bytes);
            this.incoming.add(bytes);
        } catch (Throwable t) {
            // Мусор в пакете не должен ронять сетевой поток.
            logProblem("Voxel LOD: клиентский пакет не принят: " + String.valueOf(t));
        }
    }

    /** Выход с сервера (поток Netty): сброс сделает клиентский тик. */
    @SubscribeEvent
    public void onDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent e) {
        try {
            this.resetRequested = true;
        } catch (Throwable t) {
            // Сюда попасть нельзя, но поток Netty не должен падать.
            logProblem("Voxel LOD: сброс не запрошен: " + String.valueOf(t));
        }
    }

    /** Клиентский тик: сброс, разбор пакетов, результаты записей, тайм-ауты. */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END) {
            return;
        }
        try {
            if (this.resetRequested) {
                this.resetRequested = false;
                reset();
            }
            drainPackets();
            drainWrites();
            checkTimeouts();
        } catch (Throwable t) {
            // Ошибка тика не должна валить клиент.
            logProblem("Voxel LOD: ошибка клиентского приёма рельефа: " + String.valueOf(t));
        }
    }

    // ------------------------------------------------------------------
    // Разбор пакетов
    // ------------------------------------------------------------------

    /** Разбирает до {@link #DRAIN_LIMIT} пакетов из очереди сетевого потока. */
    private void drainPackets() {
        int n = 0;
        while (n < DRAIN_LIMIT) {
            byte[] bytes = this.incoming.poll();
            if (bytes == null) {
                return;
            }
            n++;
            ByteBuf buf = Unpooled.wrappedBuffer(bytes);
            int id = LodProtocol.packetId(buf);
            if (id == LodProtocol.HELLO) {
                handleHello(LodProtocol.decodeHello(buf));
            } else if (id == LodProtocol.PART) {
                handlePart(LodProtocol.decodePart(buf));
            } else if (id == LodProtocol.STATUS) {
                handleStatus(LodProtocol.decodeStatus(buf));
            }
        }
    }

    /** HELLO: включаем приём, если версия протокола совпала. */
    private void handleHello(LodProtocol.Hello hello) {
        if (hello == null) {
            return;
        }
        this.serverRadiusChunks = hello.maxRadiusChunks;
        boolean supported = hello.proto == LodProtocol.PROTO;
        if (supported == this.active) {
            return;
        }
        this.active = supported;
        // Новое подключение (или отказ) — начинаем с чистого состояния.
        this.inflight.clear();
        this.retryAt.clear();
        this.assemblies.clear();
        this.assemblyBytes = 0;
        this.problemBudget.set(MAX_PROBLEM_LOGS);
        if (supported) {
            logInfo("Voxel LOD: сервер раздаёт рельеф (радиус "
                    + hello.maxRadiusChunks + " чанков)");
        } else {
            logInfo("Voxel LOD: сервер с другой версией протокола ("
                    + hello.proto + " вместо " + LodProtocol.PROTO + ")");
        }
    }

    /** STATUS: регион больше не в полёте, строку запроса откладываем. */
    private void handleStatus(LodProtocol.Status status) {
        if (status == null) {
            return;
        }
        Key key = new Key(status.dim, status.rx, status.rz);
        long now = System.currentTimeMillis();
        this.inflight.remove(key);
        Assembly a = this.assemblies.remove(key);
        if (a != null) {
            this.assemblyBytes -= a.buf.length;
        }
        if (status.code == LodProtocol.NOT_MODIFIED) {
            this.retryAt.put(key, Long.valueOf(now + REFRESH_MS));
        } else if (status.code == LodProtocol.MISSING || status.code == LodProtocol.REFUSED) {
            this.retryAt.put(key, Long.valueOf(now + MISSING_RETRY_MS));
        } else {
            this.retryAt.put(key, Long.valueOf(now + REFRESH_MS));
        }
    }

    /** PART: складывает кусок в сборку; последний кусок уходит на запись. */
    private void handlePart(LodProtocol.Part part) {
        if (part == null || !this.active) {
            return;
        }
        Key key = new Key(part.dim, part.rx, part.rz);
        if (!this.inflight.containsKey(key)) {
            // Регион не запрашивали (или запрос уже истёк) — кусок не наш.
            return;
        }
        // Кусок пришёл — продлеваем ожидание: длинная загрузка на медленном
        // канале не должна обрываться тайм-аутом.
        this.inflight.put(key, Long.valueOf(System.currentTimeMillis()));
        Assembly asm = this.assemblies.get(key);
        if (part.offset == 0) {
            if (asm == null && this.assemblies.size() >= MAX_ASSEMBLIES) {
                // Слишком много параллельных сборок — кусок просто теряем.
                return;
            }
            int oldLen = asm == null ? 0 : asm.buf.length;
            long total = (long) this.assemblyBytes - (long) oldLen + (long) part.totalLen;
            if (total > MAX_ASSEMBLY_BYTES) {
                return;
            }
            Assembly fresh = new Assembly(part.totalLen);
            this.assemblies.put(key, fresh);
            this.assemblyBytes += part.totalLen - oldLen;
            asm = fresh;
        } else if (asm == null || asm.totalLen != part.totalLen || part.offset != asm.received) {
            // Сборка разъехалась — бросаем её и повторим регион позже.
            abortAssembly(key);
            return;
        }

        System.arraycopy(part.data, 0, asm.buf, part.offset, part.data.length);
        asm.received += part.data.length;
        if (asm.received >= asm.totalLen) {
            this.assemblies.remove(key);
            this.assemblyBytes -= asm.buf.length;
            enqueueWrite(part.dim, part.rx, part.rz, asm.buf);
        }
    }

    /** Бросает незаконченную сборку и откладывает повтор региона. */
    private void abortAssembly(Key key) {
        Assembly a = this.assemblies.remove(key);
        if (a != null) {
            this.assemblyBytes -= a.buf.length;
        }
        this.inflight.remove(key);
        this.retryAt.put(key, Long.valueOf(System.currentTimeMillis() + MISSING_RETRY_MS));
    }

    // ------------------------------------------------------------------
    // Отправка запросов
    // ------------------------------------------------------------------

    /** Отправляет пачку запросов; при сбое регионы снова станут доступны позже. */
    private void sendBatch(int dim, List<LodProtocol.Want> batch, long now) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        LodProtocol.Want[] wants = batch.toArray(new LodProtocol.Want[batch.size()]);
        try {
            LodNetwork.sendToServer(LodProtocol.encodeRequest(dim, wants));
        } catch (Throwable t) {
            for (int i = 0; i < wants.length; i++) {
                Key key = new Key(dim, wants[i].rx, wants[i].rz);
                this.inflight.remove(key);
                this.retryAt.put(key, Long.valueOf(now + MISSING_RETRY_MS));
            }
            logProblem("Voxel LOD: запрос регионов не отправлен: " + String.valueOf(t));
        }
    }

    /** Метаданные кэш-файла {@code {mtime, len}} или {@code null}, если файла нет. */
    private static long[] headerMeta(File dir, int rx, int rz) {
        if (dir == null) {
            return null;
        }
        File f = VlodFile.regionFile(dir, rx, rz);
        try {
            if (!f.isFile()) {
                return null;
            }
            VlodFile.Header h = VlodFile.readHeader(f);
            return new long[] { h.sourceMtimeNs, h.sourceLen };
        } catch (IOException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Запись файлов
    // ------------------------------------------------------------------

    /** Ставит готовые байты региона в фоновую запись (папку считаем здесь). */
    private void enqueueWrite(int dim, int rx, int rz, byte[] data) {
        File dir = cacheDir(dim);
        ExecutorService ioService = ensureIo();
        Key key = new Key(dim, rx, rz);
        try {
            ioService.submit(new WriteTask(this.generation, dim, rx, rz, data, dir));
        } catch (RejectedExecutionException e) {
            this.inflight.remove(key);
            this.retryAt.put(key, Long.valueOf(System.currentTimeMillis() + MISSING_RETRY_MS));
            logProblem("Voxel LOD: запись региона не запущена: " + String.valueOf(e));
        } catch (RuntimeException e) {
            this.inflight.remove(key);
            this.retryAt.put(key, Long.valueOf(System.currentTimeMillis() + MISSING_RETRY_MS));
            logProblem("Voxel LOD: запись региона не запущена: " + String.valueOf(e));
        }
    }

    /** Лениво создаёт единственный фоновый поток записи. */
    private ExecutorService ensureIo() {
        ExecutorService service = this.io;
        if (service == null) {
            service = Executors.newSingleThreadExecutor(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "Voxel LOD client cache");
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY);
                    return t;
                }
            });
            this.io = service;
        }
        return service;
    }

    /** Разбирает результаты фоновых записей (главный поток). */
    private void drainWrites() {
        int n = 0;
        while (n < WRITE_LIMIT) {
            WriteResult r = this.results.poll();
            if (r == null) {
                return;
            }
            n++;
            if (r.generation != this.generation) {
                // Запись из прошлого подключения — забываем.
                continue;
            }
            Key key = new Key(r.dim, r.rx, r.rz);
            long now = System.currentTimeMillis();
            if (!r.ok) {
                this.inflight.remove(key);
                this.retryAt.put(key, Long.valueOf(now + MISSING_RETRY_MS));
                if (r.problem != null) {
                    logProblem(r.problem);
                }
                continue;
            }
            this.inflight.remove(key);
            this.retryAt.put(key, Long.valueOf(now + REFRESH_MS));
            Listener l = this.listener;
            if (l != null && this.active) {
                try {
                    l.regionReady(r.dim, r.rx, r.rz);
                } catch (Throwable t) {
                    logProblem("Voxel LOD: слушатель готового региона упал: "
                            + String.valueOf(t));
                }
            }
        }
    }

    /** Снимает регионы, висящие в полёте слишком долго. */
    private void checkTimeouts() {
        if (this.inflight.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<Key, Long>> it = this.inflight.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Long> entry = it.next();
            Long sentAt = entry.getValue();
            if (sentAt == null || now - sentAt.longValue() <= INFLIGHT_TIMEOUT_MS) {
                continue;
            }
            Key key = entry.getKey();
            it.remove();
            Assembly a = this.assemblies.remove(key);
            if (a != null) {
                this.assemblyBytes -= a.buf.length;
            }
            this.retryAt.put(key, Long.valueOf(now + MISSING_RETRY_MS));
        }
    }

    // ------------------------------------------------------------------
    // Ключ сервера
    // ------------------------------------------------------------------

    /** Имя текущего сервера, приведённое к безопасному виду для папки. */
    private static String serverKey(Minecraft mc) {
        ServerData data;
        try {
            data = mc.func_147104_D();
        } catch (Throwable t) {
            data = null;
        }
        String raw = data == null ? null : data.serverIP;
        if (raw == null) {
            return UNKNOWN_SERVER;
        }
        StringBuilder out = new StringBuilder(MAX_SERVER_KEY);
        boolean onlyDots = true;
        for (int i = 0; i < raw.length() && out.length() < MAX_SERVER_KEY; i++) {
            char c = raw.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + 32);
            }
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-') {
                out.append(c);
                if (c != '.') {
                    onlyDots = false;
                }
            } else {
                out.append('_');
                onlyDots = false;
            }
        }
        if (out.length() == 0 || onlyDots) {
            // Пустое имя или одни точки (".." и подобное) не годятся для папки.
            return UNKNOWN_SERVER;
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // Вспомогательные классы
    // ------------------------------------------------------------------

    /** Ключ региона: измерение и координаты. */
    private static final class Key {
        final int dim;
        final int rx;
        final int rz;

        Key(int dim, int rx, int rz) {
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
        }

        @Override
        public int hashCode() {
            int h = this.dim;
            h = 31 * h + this.rx;
            h = 31 * h + this.rz;
            return h;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Key)) {
                return false;
            }
            Key k = (Key) o;
            return this.dim == k.dim && this.rx == k.rx && this.rz == k.rz;
        }
    }

    /** Незаконченная сборка файла региона. */
    private static final class Assembly {
        final byte[] buf;
        final int totalLen;
        int received;

        Assembly(int totalLen) {
            this.totalLen = totalLen;
            this.buf = new byte[totalLen];
        }
    }

    /** Результат фоновой записи файла. */
    private static final class WriteResult {
        final int generation;
        final int dim;
        final int rx;
        final int rz;
        final boolean ok;
        /** Текст предупреждения; {@code null}, если всё хорошо. */
        final String problem;

        WriteResult(int generation, int dim, int rx, int rz, boolean ok, String problem) {
            this.generation = generation;
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
            this.ok = ok;
            this.problem = problem;
        }
    }

    /**
     * Задача фонового потока: проверить собранный файл и атомарно записать его
     * в кэш. Битый файл не сохраняется.
     */
    private static final class WriteTask implements Runnable {
        private final int generation;
        private final int dim;
        private final int rx;
        private final int rz;
        private final byte[] data;
        /** Папка кэша, посчитанная в главном потоке. */
        private final File dir;

        WriteTask(int generation, int dim, int rx, int rz, byte[] data, File dir) {
            this.generation = generation;
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
            this.data = data;
            this.dir = dir;
        }

        @Override
        public void run() {
            boolean ok = false;
            String problem = null;
            File tmp = null;
            try {
                File target = this.dir;
                if (target == null) {
                    throw new IOException("не известна папка кэша сервера");
                }
                if (!target.isDirectory() && !target.mkdirs() && !target.isDirectory()) {
                    throw new IOException("не удалось создать папку " + target);
                }
                tmp = new File(target, "r." + this.rx + "." + this.rz + ".vlod.part");
                writeFile(tmp, this.data);

                VlodFile.Header h = VlodFile.readHeader(tmp);
                if (h.rx != this.rx || h.rz != this.rz) {
                    throw new IOException("файл региона " + h.rx + "," + h.rz
                            + " вместо " + this.rx + "," + this.rz);
                }
                VlodWriter.write(VlodFile.regionFile(target, this.rx, this.rz), this.data);
                ok = true;
            } catch (Throwable t) {
                problem = "Voxel LOD: регион " + this.rx + "," + this.rz
                        + " не сохранён в кэш: " + String.valueOf(t);
            } finally {
                if (tmp != null && tmp.exists() && !tmp.delete()) {
                    // Обрывок не удалился — его перезапишет следующая запись.
                    tmp = null;
                }
            }
            ClientSync.INSTANCE.results.add(
                    new WriteResult(this.generation, this.dim, this.rx, this.rz, ok, problem));
        }

        /** Пишет байты во временный файл целиком. */
        private static void writeFile(File tmp, byte[] bytes) throws IOException {
            if (bytes == null || bytes.length == 0) {
                throw new IOException("нечего записывать в " + tmp);
            }
            FileOutputStream out = null;
            boolean written = false;
            try {
                out = new FileOutputStream(tmp);
                out.write(bytes);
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
        }
    }

    // ------------------------------------------------------------------
    // Логи
    // ------------------------------------------------------------------

    private static void logInfo(String message) {
        if (VoxelLod.log() != null) {
            VoxelLod.log().info(message);
        }
    }

    /** Пишет про ошибку, но не больше {@link #MAX_PROBLEM_LOGS} раз за подключение. */
    private static void logProblem(String message) {
        if (message == null) {
            return;
        }
        if (INSTANCE.problemBudget.getAndDecrement() > 0) {
            if (VoxelLod.log() != null) {
                VoxelLod.log().warn(message);
            }
        }
    }
}
