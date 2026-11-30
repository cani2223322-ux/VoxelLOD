package com.voxelworkshop.lod.net;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import com.voxelworkshop.lod.LodConfig;
import com.voxelworkshop.lod.VlodFile;
import com.voxelworkshop.lod.VoxelLod;
import com.voxelworkshop.lod.build.LodBuilder;
import com.voxelworkshop.lod.build.LodColors;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.FMLEventChannel;
import cpw.mods.fml.common.network.FMLNetworkEvent;

/**
 * Серверная раздача готовых файлов LOD игрокам с модом.
 *
 * <p>Работает только на выделенном сервере и только при
 * {@code serverEnabled}. Устройство:</p>
 * <ul>
 *   <li>на каждое измерение с игроками поднимается {@link LodBuilder}, который
 *       собирает {@code .vlod} в {@code voxel-lod/DIM<id>} папки мира;</li>
 *   <li>пакеты {@code REQUEST} приходят в сетевом потоке Netty — там они
 *       только складываются в очередь, а разбираются уже в серверном тике;</li>
 *   <li>чтение файлов идёт в отдельном фоновом потоке, отправка — в тике с
 *       лимитом байт в секунду на игрока.</li>
 * </ul>
 *
 * <p>Между тиками нигде не хранится {@link EntityPlayerMP}: у очередей ключ —
 * {@link UUID} игрока. Никаких клиентских классов и {@code net.minecraft.client.*}
 * этот класс не трогает, поэтому его можно грузить на выделенном сервере.</p>
 */
public final class ServerSync {

    /** Раз в сколько тиков обновляются сборщики и точки обхода. */
    private static final int TICK_PERIOD = 20;
    /** Предел входящей очереди запросов (защита от спама). */
    private static final int MAX_INCOMING = 256;
    /** Сколько регионов одному игроку можно держать в работе. */
    private static final int MAX_INFLIGHT = 64;
    /** Сторона региона в блоках. */
    private static final int REGION_BLOCKS = 512;
    /** Сколько сообщений об ошибках писать за один запуск сервера. */
    private static final int MAX_PROBLEM_LOGS = 40;
    /** Сколько запросов разбирать за один тик (защита от зависания тика). */
    private static final int DRAIN_LIMIT = 512;
    /** Внутренний код результата «данные прочитаны» (наружу как STATUS не уходит). */
    private static final int CODE_DATA = 4;

    /** Единственный экземпляр: состояние раздачи живёт вместе с сервером. */
    private static final ServerSync INSTANCE = new ServerSync();

    /** Настройки на момент запуска; {@code null}, пока не запущены. */
    private volatile LodConfig cfg;
    /** Работает ли раздача: {@code false} — все обработчики молча выходят. */
    private volatile boolean running;
    /** Фоновое чтение файлов; {@code null}, пока не запущены. */
    private ExecutorService io;

    /** Сборщики по номеру измерения; трогает только серверный поток. */
    private final Map<Integer, LodBuilder> builders = new HashMap<Integer, LodBuilder>();
    /** Состояние игроков по UUID; трогает только серверный поток. */
    private final Map<UUID, PlayerState> players = new HashMap<UUID, PlayerState>();
    /** Входящие запросы из сетевого потока. */
    private final ConcurrentLinkedQueue<QueuedRequest> incoming =
            new ConcurrentLinkedQueue<QueuedRequest>();
    /** Готовые результаты чтения из фонового потока. */
    private final ConcurrentLinkedQueue<ReadResult> results =
            new ConcurrentLinkedQueue<ReadResult>();
    /** Остаток «бюджета» сообщений об ошибках: считает и сетевой, и фоновый поток. */
    private static final AtomicInteger PROBLEM_BUDGET = new AtomicInteger(MAX_PROBLEM_LOGS);
    /** Счётчик тиков для периодических работ. */
    private int ticks;

    /** Утилитарный класс в том смысле, что создаётся только сам собой. */
    private ServerSync() {
    }

    /** Единственный экземпляр раздачи. */
    public static ServerSync instance() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------
    // Жизненный цикл
    // ------------------------------------------------------------------

    /**
     * Запускает раздачу. Вызывается из {@code FMLServerStartedEvent} только на
     * выделенном сервере. Повторный вызов ничего не делает.
     *
     * @param cfg настройки мода; при {@code serverEnabled == false} ничего не
     *            запускается
     */
    public synchronized void start(LodConfig cfg) {
        if (this.running) {
            return;
        }
        if (cfg == null || !cfg.serverEnabled) {
            return;
        }
        this.cfg = cfg;
        PROBLEM_BUDGET.set(MAX_PROBLEM_LOGS);
        this.ticks = 0;
        this.running = true;
        // Обработчики: тики и вход игроков — шина FML, пакеты — канал мода.
        FMLCommonHandler.instance().bus().register(this);
        FMLEventChannel channel = LodNetwork.channel();
        if (channel != null) {
            channel.register(this);
        } else {
            logWarn("Voxel LOD: сетевой канал не создан — раздача рельефа не заработает");
        }
        this.io = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "Voxel LOD server IO");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
        });
        logInfo("Voxel LOD: раздача рельефа включена (радиус "
                + cfg.serverMaxRadiusChunks + " чанков, лимит "
                + cfg.serverBytesPerSecond + " Б/с на игрока)");
    }

    /**
     * Останавливает раздачу и всё, что она запустила. Безопасно вызывать
     * даже если {@link #start(LodConfig)} не вызывался.
     */
    public synchronized void stop() {
        boolean wasRunning = this.running;
        this.running = false;
        this.cfg = null;
        for (LodBuilder builder : this.builders.values()) {
            stopBuilder(builder);
        }
        this.builders.clear();
        ExecutorService e = this.io;
        this.io = null;
        if (e != null) {
            e.shutdownNow();
        }
        this.incoming.clear();
        this.results.clear();
        this.players.clear();
        this.ticks = 0;
        if (wasRunning) {
            logInfo("Voxel LOD: раздача рельефа остановлена");
        }
    }

    /** Останавливает сборщик, не выпуская наружу возможные ошибки. */
    private static void stopBuilder(LodBuilder builder) {
        if (builder == null) {
            return;
        }
        try {
            builder.stop();
        } catch (Throwable t) {
            logWarn("Voxel LOD: сборщик не остановился: " + t);
        }
    }

    // ------------------------------------------------------------------
    // События
    // ------------------------------------------------------------------

    /** Вход игрока: сразу отправляем HELLO с лимитами. */
    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (!this.running) {
            return;
        }
        try {
            if (!(e.player instanceof EntityPlayerMP)) {
                return;
            }
            LodConfig c = this.cfg;
            if (c == null) {
                return;
            }
            EntityPlayerMP player = (EntityPlayerMP) e.player;
            LodNetwork.sendTo(LodProtocol.encodeHello(c.serverMaxRadiusChunks,
                    LodProtocol.MAX_FILE_BYTES), player);
        } catch (Throwable t) {
            logProblem("Voxel LOD: HELLO не отправлен: " + t);
        }
    }

    /** Выход игрока: забываем все его очереди и счётчики. */
    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent e) {
        if (!this.running) {
            return;
        }
        try {
            if (e.player == null) {
                return;
            }
            UUID id = e.player.getUniqueID();
            if (id != null) {
                this.players.remove(id);
            }
        } catch (Throwable t) {
            logProblem("Voxel LOD: состояние игрока не очищено: " + t);
        }
    }

    /**
     * Приём пакета из сети. Поток Netty: здесь только разбор заголовка и
     * складывание запроса в очередь — всё остальное делает серверный тик.
     */
    @SubscribeEvent
    public void onServerPacket(FMLNetworkEvent.ServerCustomPacketEvent e) {
        if (!this.running) {
            return;
        }
        try {
            int id = LodProtocol.packetId(e.packet.payload());
            if (id != LodProtocol.REQUEST) {
                return;
            }
            if (!(e.handler instanceof NetHandlerPlayServer)) {
                return;
            }
            EntityPlayerMP player = ((NetHandlerPlayServer) e.handler).playerEntity;
            if (player == null) {
                return;
            }
            LodProtocol.Request req = LodProtocol.decodeRequest(e.packet.payload());
            if (req == null) {
                return;
            }
            if (this.incoming.size() >= MAX_INCOMING) {
                // Очередь переполнена (например, спам) — пакет отбрасываем молча.
                return;
            }
            UUID id2 = player.getUniqueID();
            if (id2 == null) {
                return;
            }
            this.incoming.add(new QueuedRequest(id2, req));
        } catch (Throwable t) {
            // Мусор в пакете не должен ронять сетевой поток.
            logProblem("Voxel LOD: пакет не разобран: " + t);
        }
    }

    /** Серверный тик: разбор очередей, отправка, периодическое обновление сборщиков. */
    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent e) {
        if (e.phase != TickEvent.Phase.END || !this.running) {
            return;
        }
        try {
            drainIncoming();
            drainResults();
            sendAll();
            this.ticks++;
            if (this.ticks >= TICK_PERIOD) {
                this.ticks = 0;
                updateBuilders();
            }
        } catch (Throwable t) {
            // Ни одна ошибка тика не должна валить сервер.
            logProblem("Voxel LOD: ошибка серверного тика раздачи: " + t);
        }
    }

    // ------------------------------------------------------------------
    // Сборщики измерений
    // ------------------------------------------------------------------

    /**
     * Раз в секунду: поднимает сборщик для измерений, где есть игроки, и
     * обновляет точки обхода. Сборщики измерений без игроков продолжают
     * работать — файлы всё равно могут понадобиться.
     */
    private void updateBuilders() {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) {
            return;
        }
        WorldServer[] worlds = server.worldServers;
        if (worlds == null) {
            return;
        }
        File root = DimensionManager.getCurrentSaveRootDirectory();
        if (root == null) {
            return;
        }
        for (int i = 0; i < worlds.length; i++) {
            WorldServer world = worlds[i];
            if (world == null || world.provider == null) {
                continue;
            }
            List<?> playerList = world.playerEntities;
            if (playerList == null || playerList.isEmpty()) {
                continue;
            }
            int dim = world.provider.dimensionId;
            Integer key = Integer.valueOf(dim);
            LodBuilder builder = this.builders.get(key);
            if (builder == null) {
                File outDir = lodDir(root, dim);
                if (!outDir.isDirectory() && !outDir.mkdirs() && !outDir.isDirectory()) {
                    logProblem("Voxel LOD: не удалось создать папку " + outDir);
                    continue;
                }
                // Цвета блоков модов снимаем здесь, в главном потоке.
                builder = new LodBuilder(root, dim, world.provider.hasNoSky, outDir,
                        LodColors.snapshotModColors(), null);
                builder.start();
                this.builders.put(key, builder);
                logInfo("Voxel LOD: сборка рельефа для DIM" + dim + " запущена");
            }
            builder.setPoints(pointsOf(playerList));
        }
    }

    /** Папка готовых файлов LOD измерения: {@code voxel-lod/DIM<id>} в папке мира. */
    private static File lodDir(File worldRoot, int dim) {
        return new File(worldRoot, "voxel-lod/DIM" + dim);
    }

    /** Координаты игроков мира парами {@code x0, z0, x1, z1, ...}. */
    private static double[] pointsOf(List<?> playerList) {
        List<double[]> pts = new ArrayList<double[]>();
        for (int i = 0; i < playerList.size(); i++) {
            Object o = playerList.get(i);
            if (!(o instanceof EntityPlayerMP)) {
                continue;
            }
            EntityPlayerMP p = (EntityPlayerMP) o;
            pts.add(new double[] { p.posX, p.posZ });
        }
        double[] out = new double[pts.size() * 2];
        for (int i = 0; i < pts.size(); i++) {
            double[] pair = pts.get(i);
            out[i * 2] = pair[0];
            out[i * 2 + 1] = pair[1];
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Входящие запросы
    // ------------------------------------------------------------------

    /** Разбирает очередь запросов; вызывается в серверном тике. */
    private void drainIncoming() {
        for (int i = 0; i < DRAIN_LIMIT; i++) {
            QueuedRequest q = this.incoming.poll();
            if (q == null) {
                return;
            }
            try {
                handle(q);
            } catch (Throwable t) {
                logProblem("Voxel LOD: запрос не обработан: " + t);
            }
        }
    }

    /** Проверки и постановка задачи чтения по одному запросу. */
    private void handle(QueuedRequest q) {
        LodConfig c = this.cfg;
        if (c == null) {
            return;
        }
        File root = DimensionManager.getCurrentSaveRootDirectory();
        if (root == null) {
            // Мир ещё не создан или сервер останавливается — отвечать нечем.
            return;
        }
        EntityPlayerMP player = findPlayer(q.playerId);
        if (player == null) {
            // Игрок уже вышел — отвечать некому.
            return;
        }
        LodProtocol.Request req = q.req;
        File dir = lodDir(root, req.dim);
        int dim = req.dim;
        // Квадрат допустимого расстояния до региона, в блоках.
        double maxDist = (double) c.serverMaxRadiusChunks * 16.0D;
        double maxDistSq = maxDist * maxDist;

        for (int i = 0; i < req.wants.length; i++) {
            LodProtocol.Want w = req.wants[i];
            if (w == null) {
                continue;
            }
            if (dim != player.dimension
                    || distanceSqToRegion(w.rx, w.rz, player.posX, player.posZ) > maxDistSq) {
                sendStatus(dim, w.rx, w.rz, LodProtocol.REFUSED, player);
                continue;
            }
            PlayerState st = stateOf(q.playerId);
            if (st.inflight() >= MAX_INFLIGHT) {
                sendStatus(dim, w.rx, w.rz, LodProtocol.REFUSED, player);
                continue;
            }
            if (!submitRead(q.playerId, dir, dim, w)) {
                sendStatus(dim, w.rx, w.rz, LodProtocol.REFUSED, player);
                continue;
            }
            st.pendingReads++;
        }
    }

    /** Ставит чтение файла в фоновый поток; {@code false} — не удалось. */
    private boolean submitRead(final UUID playerId, final File dir, final int dim,
            final LodProtocol.Want w) {
        ExecutorService e = this.io;
        if (e == null) {
            return false;
        }
        try {
            e.execute(new Runnable() {
                @Override
                public void run() {
                    readRegion(playerId, dir, dim, w);
                }
            });
            return true;
        } catch (RejectedExecutionException bad) {
            // Сервер останавливается — молча отказываем.
            return false;
        } catch (Throwable t) {
            logProblem("Voxel LOD: чтение региона не запущено: " + t);
            return false;
        }
    }

    /**
     * Фоновое чтение одного региона. Сюда не приходит главный поток: ни
     * миров, ни игроков здесь не трогаем, только файлы.
     */
    private void readRegion(UUID playerId, File dir, int dim, LodProtocol.Want w) {
        try {
            int code = LodProtocol.MISSING;
            byte[] data = null;
            File f = dir == null ? null : VlodFile.regionFile(dir, w.rx, w.rz);
            if (f != null && f.isFile()) {
                VlodFile.Header header = null;
                try {
                    header = VlodFile.readHeader(f);
                } catch (Throwable bad) {
                    // Битого файла для нас нет.
                    header = null;
                }
                if (header != null) {
                    if (w.sourceMtimeNs != 0L && w.sourceLen != 0L
                            && header.sourceMtimeNs == w.sourceMtimeNs
                            && header.sourceLen == w.sourceLen) {
                        code = LodProtocol.NOT_MODIFIED;
                    } else {
                        long len = f.length();
                        if (len < 1L || len > LodProtocol.MAX_FILE_BYTES) {
                            code = LodProtocol.MISSING;
                        } else {
                            byte[] buf = readAll(f, (int) len);
                            if (buf == null) {
                                code = LodProtocol.MISSING;
                            } else {
                                code = CODE_DATA;
                                data = buf;
                            }
                        }
                    }
                }
            }
            this.results.add(new ReadResult(playerId, dim, w.rx, w.rz, code, data));
        } catch (Throwable t) {
            // Даже неожиданная ошибка должна вернуть хоть какой-то ответ.
            logProblem("Voxel LOD: регион " + w.rx + "," + w.rz + " не прочитан: " + t);
            this.results.add(new ReadResult(playerId, dim, w.rx, w.rz,
                    LodProtocol.MISSING, null));
        }
    }

    /** Читает файл целиком; {@code null} — не удалось (файл мог укоротиться). */
    private static byte[] readAll(File f, int len) {
        byte[] data = new byte[len];
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            raf.readFully(data);
            return data;
        } catch (IOException bad) {
            return null;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {
                    // закрытие только на чтение — ошибку игнорируем
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Результаты чтения и отправка
    // ------------------------------------------------------------------

    /** Разбирает готовые результаты: статусы отправляем, данные ставим в очередь. */
    private void drainResults() {
        for (int i = 0; i < DRAIN_LIMIT; i++) {
            ReadResult r = this.results.poll();
            if (r == null) {
                return;
            }
            PlayerState st = this.players.get(r.playerId);
            if (st == null) {
                // Игрок вышел, пока читался файл.
                continue;
            }
            if (st.pendingReads > 0) {
                st.pendingReads--;
            }
            EntityPlayerMP player = findPlayer(r.playerId);
            if (player == null) {
                continue;
            }
            if (r.code == CODE_DATA) {
                if (r.data != null) {
                    st.queue.add(new SendJob(r.dim, r.rx, r.rz, r.data));
                }
            } else {
                sendStatus(r.dim, r.rx, r.rz, r.code, player);
            }
        }
    }

    /** Отправляет накопленные данные всем игрокам с учётом лимита байт в секунду. */
    private void sendAll() {
        if (this.players.isEmpty()) {
            return;
        }
        List<UUID> ids = new ArrayList<UUID>(this.players.keySet());
        for (int i = 0; i < ids.size(); i++) {
            UUID id = ids.get(i);
            PlayerState st = this.players.get(id);
            if (st == null) {
                continue;
            }
            if (st.queue.isEmpty() && st.job == null) {
                // Отправлять нечего — бюджет копить не надо, но и мешать нечему.
                st.budget = 0;
                continue;
            }
            EntityPlayerMP player = findPlayer(id);
            if (player == null) {
                continue;
            }
            try {
                sendPlayer(player, st);
            } catch (Throwable t) {
                logProblem("Voxel LOD: отправка не удалась: " + t);
            }
        }
    }

    /** Отправка одному игроку: части файлов, пока хватает бюджета этого тика. */
    private void sendPlayer(EntityPlayerMP player, PlayerState st) {
        LodConfig c = this.cfg;
        if (c == null) {
            return;
        }
        int perTick = c.serverBytesPerSecond / TICK_PERIOD;
        if (perTick < 1) {
            perTick = 1;
        }
        // Копить можно не больше чем на секунду отправки.
        int cap = c.serverBytesPerSecond;
        if (cap < perTick) {
            cap = perTick;
        }
        st.budget += perTick;
        if (st.budget > cap) {
            st.budget = cap;
        }
        while (st.budget > 0) {
            SendJob job = st.job;
            if (job == null) {
                job = st.queue.poll();
                if (job == null) {
                    st.budget = 0;
                    return;
                }
                st.job = job;
            }
            int remain = job.data.length - job.offset;
            if (remain <= 0) {
                st.job = null;
                continue;
            }
            int len = remain;
            if (len > LodProtocol.PART_BYTES) {
                len = LodProtocol.PART_BYTES;
            }
            if (len > st.budget) {
                len = st.budget;
            }
            if (len <= 0) {
                break;
            }
            LodNetwork.sendTo(LodProtocol.encodePart(job.dim, job.rx, job.rz,
                    job.data.length, job.offset, job.data, job.offset, len), player);
            job.offset += len;
            st.budget -= len;
            if (job.offset >= job.data.length) {
                st.job = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // Вспомогательное
    // ------------------------------------------------------------------

    /** Отправляет короткий ответ STATUS; ошибки глушим. */
    private static void sendStatus(int dim, int rx, int rz, int code, EntityPlayerMP player) {
        try {
            LodNetwork.sendTo(LodProtocol.encodeStatus(dim, rx, rz, code), player);
        } catch (Throwable t) {
            logProblem("Voxel LOD: STATUS не отправлен: " + t);
        }
    }

    /** Ищет игрока по UUID среди подключённых; {@code null} — уже вышел. */
    private static EntityPlayerMP findPlayer(UUID id) {
        if (id == null) {
            return null;
        }
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            return null;
        }
        List<?> list = server.getConfigurationManager().playerEntityList;
        if (list == null) {
            return null;
        }
        for (int i = 0; i < list.size(); i++) {
            Object o = list.get(i);
            if (!(o instanceof EntityPlayerMP)) {
                continue;
            }
            EntityPlayerMP p = (EntityPlayerMP) o;
            if (id.equals(p.getUniqueID())) {
                return p;
            }
        }
        return null;
    }

    /** Состояние игрока для отправки; создаётся при первом обращении. */
    private PlayerState stateOf(UUID id) {
        PlayerState st = this.players.get(id);
        if (st == null) {
            st = new PlayerState();
            this.players.put(id, st);
        }
        return st;
    }

    /** Квадрат расстояния от точки до ближайшей точки квадрата региона. */
    private static double distanceSqToRegion(int rx, int rz, double px, double pz) {
        double minX = (double) rx * REGION_BLOCKS;
        double minZ = (double) rz * REGION_BLOCKS;
        double maxX = minX + REGION_BLOCKS;
        double maxZ = minZ + REGION_BLOCKS;
        double dx = 0.0D;
        if (px < minX) {
            dx = minX - px;
        } else if (px > maxX) {
            dx = px - maxX;
        }
        double dz = 0.0D;
        if (pz < minZ) {
            dz = minZ - pz;
        } else if (pz > maxZ) {
            dz = pz - maxZ;
        }
        return dx * dx + dz * dz;
    }

    private static void logInfo(String message) {
        if (VoxelLod.log() != null) {
            VoxelLod.log().info(message);
        }
    }

    private static void logWarn(String message) {
        if (VoxelLod.log() != null) {
            VoxelLod.log().warn(message);
        }
    }

    /** Пишет про ошибку, но не больше {@link #MAX_PROBLEM_LOGS} раз за запуск. */
    private static void logProblem(String message) {
        if (PROBLEM_BUDGET.getAndDecrement() > 0) {
            if (VoxelLod.log() != null) {
                VoxelLod.log().warn(message);
            }
        }
    }

    /** Запрос из сетевого потока: кто и что просит. */
    private static final class QueuedRequest {
        final UUID playerId;
        final LodProtocol.Request req;

        QueuedRequest(UUID playerId, LodProtocol.Request req) {
            this.playerId = playerId;
            this.req = req;
        }
    }

    /** Готовый результат чтения файла из фонового потока. */
    private static final class ReadResult {
        final UUID playerId;
        final int dim;
        final int rx;
        final int rz;
        /** Код STATUS или внутренний {@link #CODE_DATA}. */
        final int code;
        /** Содержимое файла; {@code null}, если данных нет. */
        final byte[] data;

        ReadResult(UUID playerId, int dim, int rx, int rz, int code, byte[] data) {
            this.playerId = playerId;
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
            this.code = code;
            this.data = data;
        }
    }

    /** Файл, который ждёт отправки игроку. */
    private static final class SendJob {
        final int dim;
        final int rx;
        final int rz;
        final byte[] data;
        /** Сколько байт уже отправлено. */
        int offset;

        SendJob(int dim, int rx, int rz, byte[] data) {
            this.dim = dim;
            this.rx = rx;
            this.rz = rz;
            this.data = data;
        }
    }

    /** Состояние игрока; трогает только серверный поток. */
    private static final class PlayerState {
        /** Файлы, ждущие отправки. */
        final ArrayDeque<SendJob> queue = new ArrayDeque<SendJob>();
        /** Файл, который отправляется прямо сейчас; {@code null} — нет такого. */
        SendJob job;
        /** Сколько задач чтения ещё не вернулись. */
        int pendingReads;
        /** Остаток бюджета отправки в байтах. */
        int budget;

        /** Сколько регионов «в работе»: ждут чтения и ждут отправки. */
        int inflight() {
            return pendingReads + queue.size() + (this.job != null ? 1 : 0);
        }
    }
}
