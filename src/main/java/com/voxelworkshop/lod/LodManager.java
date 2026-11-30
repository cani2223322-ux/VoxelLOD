package com.voxelworkshop.lod;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.client.Minecraft;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import com.voxelworkshop.lod.build.LodBuilder;
import com.voxelworkshop.lod.build.LodColors;
import com.voxelworkshop.lod.net.ClientSync;

/**
 * Менеджер далёких регионов: решает, что нужно показать, грузит файлы в фоне
 * и собирает display list'ы в главном потоке.
 *
 * <p>Отдельный регион — 512×512 блоков. Карта регионов, счётчики и список
 * мёртвых display list'ов трогаются только из главного потока; фоновый поток
 * лишь пишет {@link LodRegion#ready} / {@link LodRegion#failed}.</p>
 */
public final class LodManager {

    /** Единственный экземпляр на клиент. */
    public static final LodManager INSTANCE = new LodManager();

    /** Сторона региона в блоках. */
    private static final int REGION_BLOCKS = 512;
    /** Максимум задач в очереди загрузки. */
    private static final int MAX_QUEUE = 64;
    /** Сколько миллисекунд не перепроверять отсутствующий файл. */
    private static final long MISSING_RETRY_MS = 30000L;

    private final ExecutorService executor;
    /** Только главный поток. */
    private final Map<Long, LodRegion> regions = new HashMap<Long, LodRegion>();
    /** Только главный поток: до какого времени файл считается отсутствующим. */
    private final Map<Long, Long> missingUntil = new HashMap<Long, Long>();
    private final AtomicInteger pending = new AtomicInteger();
    /** Display list'ы, которые надо удалить в ближайшем кадре. */
    private final List<Integer> deadLists = new ArrayList<Integer>();
    /** Что рисуем сейчас; пересобирается в конце uploadPending. Главный поток. */
    private final ArrayList<LodRegion> visibleList = new ArrayList<LodRegion>();
    /**
     * Ключи регионов, которые собрал фоновый сборщик. Пишет поток сборки,
     * разбирает главный поток в начале {@link #tick(Minecraft)}.
     */
    private final ConcurrentLinkedQueue<Long> builtQueue =
            new ConcurrentLinkedQueue<Long>();

    /** Текущая папка LOD; {@code null} — регионы сброшены. */
    private File currentDir;
    /**
     * Фоновый сборщик LOD этого измерения; {@code null} — выключен.
     * {@code volatile}: его читают слушатели из потока сборки.
     */
    private volatile LodBuilder builder;

    private LodManager() {
        ThreadFactory factory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "VoxelLOD loader");
                t.setDaemon(true);
                return t;
            }
        };
        this.executor = Executors.newSingleThreadExecutor(factory);
    }

    /** Ключ карты для пары координат региона. */
    public static long key(int rx, int rz) {
        return ((long) rx << 32) | (rz & 0xFFFFFFFFL);
    }

    /**
     * Регион собран фоновым сборщиком. Вызывается из потока сборки, поэтому
     * только складывает ключ в очередь — остальное сделает {@link #tick(Minecraft)}.
     *
     * @param rx координата региона по X
     * @param rz координата региона по Z
     */
    public void regionBuilt(int rx, int rz) {
        this.builtQueue.offer(Long.valueOf(key(rx, rz)));
    }

    /**
     * Регион пришёл с сервера и записан в кэш. Вызывать только из главного потока.
     *
     * @param dim измерение, к которому относится регион
     */
    public void serverRegionReady(int dim, int rx, int rz) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null) {
            return;
        }
        if (mc.theWorld.provider.dimensionId != dim) {
            // Другое измерение: его файлы нам сейчас не нужны.
            return;
        }
        // Файл только что обновился — перезаказать его с диска.
        this.regionBuilt(rx, rz);
    }

    /**
     * Разбирает результаты фоновой сборки. Только главный поток: регион,
     * который уже показан, будет перезаказан с диска на ближайшем
     * {@link #request}.
     */
    private void drainBuilt() {
        Long k;
        while ((k = this.builtQueue.poll()) != null) {
            // Файл только что появился (или обновился) — пробуем снова.
            missingUntil.remove(k);
            LodRegion region = regions.get(k);
            if (region != null) {
                // Неверный уровень заставит request() заново прочитать файл.
                region.wantLevel = -1;
            }
        }
    }

    /**
     * Заводит фоновый сборщик для папки {@code dir}, если это включено в
     * настройках. Сборщик пишет файлы в ту же папку, что читает менеджер.
     */
    private void startBuilder(Minecraft mc, File world, File dir, LodConfig config) {
        if (config == null || !config.enabled || !config.buildInGame) {
            return;
        }
        dir.mkdirs();
        // Слушатель ссылается на сборщик, который создаётся в этом же
        // выражении: без holder'а компилятор не даст «b might not have been
        // initialized». holder[0] заполняется до start(), поэтому к моменту
        // первого вызова built() сравнение уже осмысленно.
        final LodBuilder[] holder = new LodBuilder[1];
        // Цвета блоков модов снимаем здесь, в главном потоке: Block/MapColor
        // модов не потокобезопасны, а сборщик работает в фоне.
        final int[] modSnapshot = LodColors.snapshotModColors();
        LodBuilder b = new LodBuilder(world, mc.theWorld.provider.dimensionId,
                mc.theWorld.provider.hasNoSky, dir, modSnapshot,
                new LodBuilder.Listener() {
                    @Override
                    public void built(int rx, int rz) {
                        // Слушатель зовут из потока сборки: если сборщик уже
                        // сменили или остановили, его результаты не нужны.
                        if (LodManager.this.builder != holder[0]) {
                            return;
                        }
                        LodManager.this.regionBuilt(rx, rz);
                    }
                });
        holder[0] = b;
        this.builder = b;
        b.start();
    }

    /** Останавливает фоновый сборщик (между регионами). Главный поток. */
    private void stopBuilder() {
        LodBuilder b = this.builder;
        this.builder = null;
        if (b != null) {
            b.stop();
        }
    }

    /** Расстояние от точки до ближайшей точки квадрата региона. */
    private static double distanceToRegion(int rx, int rz, double px, double pz) {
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
        return Math.sqrt(dx * dx + dz * dz);
    }

    /**
     * «Дыра» в мировых блоках {@code [minX, maxX) × [minZ, maxZ)}: участок,
     * который рисует обычный мир и который из LOD надо вырезать.
     */
    private static final class Hole {
        final int minX;
        final int minZ;
        final int maxX;
        final int maxZ;
        final long key;

        Hole(int minX, int minZ, int maxX, int maxZ, long key) {
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxZ = maxZ;
            this.key = key;
        }

        /** Пересекается ли дыра с квадратом региона. */
        boolean intersectsRegion(int rx, int rz) {
            int x0 = rx * REGION_BLOCKS;
            int z0 = rz * REGION_BLOCKS;
            return x0 < this.maxX && x0 + REGION_BLOCKS > this.minX
                    && z0 < this.maxZ && z0 + REGION_BLOCKS > this.minZ;
        }
    }

    /** Ненулевой ключ дыры: 0 зарезервирован за «дыры нет». */
    private static long holeKey(int pcx, int pcz, int inner) {
        long k = ((long) pcx * 73856093L) ^ ((long) pcz * 19349663L) ^ ((long) inner * 83492791L);
        return k == 0L ? 1L : k;
    }

    /** Заказ: регион, нужный ему уровень и расстояние до игрока. */
    private static final class Needed {
        final int rx;
        final int rz;
        final int level;
        final double dist;

        Needed(int rx, int rz, int level, double dist) {
            this.rx = rx;
            this.rz = rz;
            this.level = level;
            this.dist = dist;
        }
    }

    /** Сортировка заказов: сначала ближние. */
    private static final Comparator<Needed> BY_DIST = new Comparator<Needed>() {
        @Override
        public int compare(Needed a, Needed b) {
            return Double.compare(a.dist, b.dist);
        }
    };

    /**
     * Главный вход: раз в кадр определяет нужные регионы и ставит загрузку.
     * Вызывать только из главного потока.
     */
    public void tick(Minecraft mc) {
        // Результаты фоновой сборки разбираем в начале тика: регионы, которые
        // игра досохранила (или которые собрал мод), перезакажутся с диска.
        drainBuilt();
        if (mc == null || mc.theWorld == null || mc.thePlayer == null) {
            clear();
            return;
        }
        LodConfig config = VoxelLod.config();
        int dim = mc.theWorld.provider.dimensionId;
        // СЕРВЕРНЫЙ режим: одиночной игры нет, рельеф приходит с сервера.
        boolean serverMode = mc.getIntegratedServer() == null;
        File world = null;
        File dir;
        int radiusChunks;
        if (!serverMode) {
            // ЛОКАЛЬНЫЙ режим: папка мира и фоновый сборщик — как раньше.
            world = new File(mc.mcDataDir,
                    "saves/" + mc.getIntegratedServer().getFolderName());
            dir = new File(world, "voxel-lod/DIM" + dim);
            radiusChunks = config == null ? 0 : config.radiusChunks;
        } else {
            if (config == null || !config.enabled || !config.fromServer
                    || !ClientSync.INSTANCE.active()) {
                // Сервер без мода (или приём с сервера выключен) — нечего грузить.
                clear();
                return;
            }
            dir = ClientSync.INSTANCE.cacheDir(dim);
            if (dir == null) {
                clear();
                return;
            }
            // Дальше того, что раздаёт сервер, не просим.
            int serverRadius = ClientSync.INSTANCE.serverRadiusChunks();
            radiusChunks = serverRadius > 0
                    ? Math.min(config.radiusChunks, serverRadius) : config.radiusChunks;
        }
        if (!dir.equals(this.currentDir)) {
            // clear() останавливает сборщик прошлой папки и обнуляет currentDir.
            clear();
            this.currentDir = dir;
            if (!serverMode) {
                // Фоновый сборщик бывает только у локального мира.
                startBuilder(mc, world, dir, config);
            }
        }
        if (!serverMode) {
            // Порядок проверок локального режима прежний: папка, затем настройки.
            if (!dir.isDirectory()) {
                return;
            }
            if (config == null || !config.enabled) {
                clear();
                return;
            }
        }
        double px = mc.thePlayer.posX;
        double pz = mc.thePlayer.posZ;
        if (this.builder != null) {
            // От ближайших к игроку регионов собирается первым.
            this.builder.setPlayer(px, pz);
        }
        double radius = (double) radiusChunks * 16.0D;
        int minRx = (int) Math.floor((px - radius) / REGION_BLOCKS);
        int maxRx = (int) Math.floor((px + radius) / REGION_BLOCKS);
        int minRz = (int) Math.floor((pz - radius) / REGION_BLOCKS);
        int maxRz = (int) Math.floor((pz + radius) / REGION_BLOCKS);

        int renderDistance = mc.gameSettings.renderDistanceChunks;
        int inner = Math.max(renderDistance - 1, 1);
        int pcx = (int) Math.floor(px) >> 4;
        int pcz = (int) Math.floor(pz) >> 4;
        // Дыра вокруг игрока: там, где рисует обычный мир, LOD не нужен вовсе.
        Hole hole = new Hole((pcx - inner) * 16, (pcz - inner) * 16,
                (pcx + inner + 1) * 16, (pcz + inner + 1) * 16,
                holeKey(pcx, pcz, inner));

        List<Needed> needed = new ArrayList<Needed>();
        Set<Long> wanted = new HashSet<Long>();
        for (int rx = minRx; rx <= maxRx; rx++) {
            for (int rz = minRz; rz <= maxRz; rz++) {
                double d = distanceToRegion(rx, rz, px, pz);
                if (d > radius) {
                    continue;
                }
                int level = d < 1024.0D ? 2 : (d < 2048.0D ? 3 : 4);
                needed.add(new Needed(rx, rz, level, d));
                wanted.add(Long.valueOf(key(rx, rz)));
            }
        }
        Collections.sort(needed, BY_DIST);

        if (serverMode) {
            // Запрос к серверу — до проверки папки: кэша может ещё не быть,
            // а запросить регионы уже надо.
            int[] rxz = new int[needed.size() * 2];
            for (int i = 0; i < needed.size(); i++) {
                Needed n = needed.get(i);
                rxz[i * 2] = n.rx;
                rxz[i * 2 + 1] = n.rz;
            }
            ClientSync.INSTANCE.want(dim, rxz);
            if (!dir.isDirectory()) {
                // Файлов ещё нет — загрузка пойдёт, когда они появятся.
                return;
            }
        }

        long now = System.currentTimeMillis();
        for (int i = 0; i < needed.size(); i++) {
            if (!request(needed.get(i), dir, now, hole)) {
                break;
            }
        }
        for (Iterator<Map.Entry<Long, LodRegion>> it = regions.entrySet().iterator();
                it.hasNext();) {
            Map.Entry<Long, LodRegion> e = it.next();
            // Регионы, которых нет в нужных, помечаем на удаление; нужные
            // могли быть помечены раньше (например, при смене папки) — снимаем.
            e.getValue().remove = !wanted.contains(e.getKey());
        }
    }

    /**
     * Ставит загрузку или перестройку одного региона, если она ещё нужна.
     *
     * <p>Заказ (уровень + ключ дыры) пишется в {@link LodRegion#wantLevel} /
     * {@link LodRegion#wantHole} и сверяется по ним же. Старый display list
     * живёт до заливки нового — поэтому смена уровня не мигает.</p>
     *
     * @return {@code false}, если очередь загрузки полна — обход прекращаем
     */
    private boolean request(Needed n, File dir, long now, Hole hole) {
        Long k = Long.valueOf(key(n.rx, n.rz));
        boolean inHole = hole.intersectsRegion(n.rx, n.rz);
        long wantHole = inHole ? hole.key : 0L;
        LodRegion region = regions.get(k);
        if (region != null) {
            if (region.failed) {
                return true;
            }
            if (region.wantLevel == n.level && region.wantHole == wantHole) {
                return true;
            }
        }
        Long until = missingUntil.get(k);
        if (until != null && until.longValue() > now) {
            return true;
        }
        File file = VlodFile.regionFile(dir, n.rx, n.rz);
        if (!file.isFile()) {
            missingUntil.put(k, Long.valueOf(now + MISSING_RETRY_MS));
            return true;
        }
        missingUntil.remove(k);
        if (pending.get() >= MAX_QUEUE) {
            return false;
        }
        if (region == null) {
            region = new LodRegion(n.rx, n.rz, n.level);
            region.wantHole = wantHole;
            regions.put(k, region);
        } else {
            // Старый display list не трогаем: uploadPending удалит его перед
            // заливкой нового.
            region.wantLevel = n.level;
            region.wantHole = wantHole;
            region.failed = false;
        }
        region.gen++;
        submit(file, region, n.level, region.gen, wantHole, inHole ? hole : null);
        return true;
    }

    /**
     * Фоновая задача: заголовок + уровень + меш (с вырезанной дырой).
     *
     * @param myGen номер задачи; если регион уже получил новую задачу, выходим
     */
    private void submit(final File file, final LodRegion region, final int level,
            final int myGen, final long meshHole, final Hole hole) {
        final int holeMinX = hole == null ? 0 : hole.minX;
        final int holeMinZ = hole == null ? 0 : hole.minZ;
        final int holeMaxX = hole == null ? 0 : hole.maxX;
        final int holeMaxZ = hole == null ? 0 : hole.maxZ;
        pending.incrementAndGet();
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        // Задачу отменили или заменили — файл даже не читаем.
                        if (region.remove || region.gen != myGen) {
                            return;
                        }
                        VlodFile.Header header = VlodFile.readHeader(file);
                        byte[] data = VlodFile.readLevel(file, header, level);
                        LodMesh mesh = LodMesh.build(data, level,
                                region.rx * REGION_BLOCKS, region.rz * REGION_BLOCKS,
                                holeMinX, holeMinZ, holeMaxX, holeMaxZ);
                        int verts = mesh.quads * LodMesh.VERTS_PER_QUAD;
                        if (verts > mesh.color.length) {
                            verts = mesh.color.length;
                        }
                        if (verts > mesh.pos.length / 3) {
                            verts = mesh.pos.length / 3;
                        }
                        FloatBuffer pos = BufferUtils.createFloatBuffer(verts * 3);
                        pos.put(mesh.pos, 0, verts * 3);
                        pos.flip();
                        ByteBuffer color = BufferUtils.createByteBuffer(verts * 3);
                        for (int v = 0; v < verts; v++) {
                            int rgb = mesh.color[v];
                            color.put((byte) ((rgb >> 16) & 0xFF));
                            color.put((byte) ((rgb >> 8) & 0xFF));
                            color.put((byte) (rgb & 0xFF));
                        }
                        color.flip();
                        // Результат и признак ошибки — только для своей задачи.
                        if (region.gen != myGen) {
                            return;
                        }
                        region.ready = new LodRegion.Ready(pos, color, verts, meshHole,
                                level);
                    } catch (Throwable t) {
                        if (region.gen == myGen && !region.failed) {
                            region.failed = true;
                            VoxelLod.log().warn("Voxel LOD: регион " + region.rx + ","
                                    + region.rz + " (уровень " + level
                                    + ") не загружен: " + t);
                        }
                    } finally {
                        pending.decrementAndGet();
                    }
                }
            });
        } catch (Throwable t) {
            pending.decrementAndGet();
            if (region.gen == myGen) {
                region.failed = true;
            }
        }
    }

    /**
     * Собирает готовые меши в display list'ы. Только главный поток.
     *
     * @param maxPerFrame максимум новых display list'ов за кадр
     */
    public void uploadPending(int maxPerFrame) {
        for (int i = 0; i < deadLists.size(); i++) {
            GL11.glDeleteLists(deadLists.get(i).intValue(), 1);
        }
        deadLists.clear();
        int uploaded = 0;
        for (Iterator<Map.Entry<Long, LodRegion>> it = regions.entrySet().iterator();
                it.hasNext();) {
            LodRegion region = it.next().getValue();
            if (region.remove) {
                if (region.displayList != 0) {
                    GL11.glDeleteLists(region.displayList, 1);
                    region.displayList = 0;
                }
                it.remove();
                continue;
            }
            LodRegion.Ready ready = region.ready;
            if (ready == null || uploaded >= maxPerFrame) {
                continue;
            }
            if (region.displayList != 0) {
                GL11.glDeleteLists(region.displayList, 1);
                region.displayList = 0;
            }
            int id = GL11.glGenLists(1);
            GL11.glNewList(id, GL11.GL_COMPILE);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
            GL11.glVertexPointer(3, 0, ready.pos);
            GL11.glColorPointer(3, true, 0, ready.color);
            GL11.glDrawArrays(GL11.GL_QUADS, 0, ready.verts);
            GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEndList();
            region.displayList = id;
            region.ready = null;
            region.shownHoleKey = ready.holeKey;
            region.shownLevel = ready.level;
            uploaded++;
        }
        // Кэш видимых регионов — один раз за кадр, без аллокаций в visible().
        visibleList.clear();
        for (Iterator<LodRegion> it = regions.values().iterator(); it.hasNext();) {
            LodRegion region = it.next();
            if (region.displayList != 0 && !region.remove) {
                visibleList.add(region);
            }
        }
    }

    /** Помечает все регионы на удаление и забывает папку. Главный поток. */
    public void clear() {
        // Сборщик останавливаем первым: он не должен писать в забытую папку.
        // currentDir = null ниже: следующий tick снова запустит сборщик.
        stopBuilder();
        // Регионы убираем сразу: иначе request() в этом же tick() найдёт старый
        // регион и не перезагрузит файл. gen++ гасит результаты фоновых задач.
        for (Iterator<LodRegion> it = regions.values().iterator(); it.hasNext();) {
            LodRegion region = it.next();
            region.remove = true;
            region.gen++;
            if (region.displayList != 0) {
                deadLists.add(Integer.valueOf(region.displayList));
                region.displayList = 0;
            }
        }
        regions.clear();
        this.currentDir = null;
        missingUntil.clear();
        // Списки ещё живы (их удалит uploadPending), но рисовать уже нечего.
        visibleList.clear();
    }

    /**
     * Регионы, которые можно рисовать прямо сейчас. Только главный поток:
     * список — кэш, пересобираемый в конце {@link #uploadPending(int)}.
     */
    public List<LodRegion> visible() {
        return visibleList;
    }
}
