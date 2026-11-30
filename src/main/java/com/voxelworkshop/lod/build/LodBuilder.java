package com.voxelworkshop.lod.build;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.voxelworkshop.lod.VlodFile;
import com.voxelworkshop.lod.VoxelLod;

/**
 * Фоновая сборка файлов LOD из регионов мира прямо во время игры.
 *
 * <p>Поток-демон низкого приоритета раз в минуту обходит папку регионов
 * текущего измерения и собирает те {@code .vlod}, которых нет или которые
 * устарели относительно исходного {@code .mca}. Так мод работает в любом
 * лаунчере и подхватывает места, которые игра досохранила уже после старта.</p>
 *
 * <p>Порядок обхода — от ближайших к игроку регионов: позицию пишет главный
 * поток через {@link #setPlayer(double, double)}, а несколько точек (игроки
 * на сервере) — через {@link #setPoints(double[])}. Свежесть проверяется по
 * заголовку готового файла ({@code sourceLen} и {@code sourceMtimeNs} в
 * миллисекундах); отпечаток генератора не сравнивается.</p>
 */
public final class LodBuilder {

    /** Куда сообщать о собранных регионах (вызывается из потока сборки). */
    public interface Listener {
        /**
         * Регион собран и записан.
         *
         * @param rx координата региона по X
         * @param rz координата региона по Z
         */
        void built(int rx, int rz);
    }

    /** Пауза между регионами: не грузим диск в упор. */
    private static final long BETWEEN_REGIONS_MS = 100L;
    /** Пауза после полного прохода: 60 с. */
    private static final long AFTER_PASS_MS = 60000L;
    /** Пауза, пока нет папки регионов (мир ещё не создан). */
    private static final long NO_DIR_MS = 5000L;
    /** Сторона региона в блоках. */
    private static final int REGION_BLOCKS = 512;
    /** Наносекунд в миллисекунде: лаунчер пишет время правки в наносекундах. */
    private static final long NS_PER_MS = 1000000L;

    /** Папка мира (та, где лежат {@code region} и {@code DIM*} ). */
    private final File worldDir;
    /** Номер измерения. */
    private final int dim;
    /** Измерение с потолком (Нижний мир): столбцы читаются иначе. */
    private final boolean ceiling;
    /** Папка готовых файлов LOD этого измерения. */
    private final File outDir;
    /**
     * Снимок цветов и флагов блоков модов, снятый в главном потоке
     * ({@link LodColors#snapshotModColors()}); {@code null} — данных нет.
     */
    private final int[] modSnapshot;
    /** Получатель сообщений о сборке; может быть {@code null}. */
    private final Listener listener;

    /** Позиция игрока для порядка обхода: пишет главный поток. */
    private volatile double playerX;
    private volatile double playerZ;
    /**
     * Точки для порядка обхода парами подряд: {@code x0, z0, x1, z1, ...}.
     * {@code null} — точек нет, порядок считается по {@link #playerX} и
     * {@link #playerZ}.
     */
    private volatile double[] points;

    /** Флаг работы: сбрасывается в {@link #stop()}. */
    private volatile boolean running;
    /** Поток сборки; {@code null}, пока не запущен или после остановки. */
    private Thread thread;
    /**
     * Регионы, сборка которых упала: ключ → {@code {mtime, len}} файла
     * {@code .mca} на момент попытки. Такой регион пропускается, пока файл
     * не изменится. Трогает только поток сборки — карта не синхронизируется.
     */
    private final Map<Long, long[]> failed = new HashMap<Long, long[]>();

    /**
     * @param worldDir     папка мира ({@code saves/<имя>})
     * @param dim          номер измерения
     * @param ceiling      измерение с потолком (Нижний мир)
     * @param outDir       папка готовых файлов LOD этого измерения
     * @param modSnapshot  снимок блоков модов из
     *                     {@link LodColors#snapshotModColors()}, снятый в
     *                     главном потоке (может быть {@code null})
     * @param listener     получатель сообщений о сборке или {@code null}
     */
    public LodBuilder(File worldDir, int dim, boolean ceiling, File outDir,
            int[] modSnapshot, Listener listener) {
        this.worldDir = worldDir;
        this.dim = dim;
        this.ceiling = ceiling;
        this.outDir = outDir;
        this.modSnapshot = modSnapshot;
        this.listener = listener;
    }

    /**
     * Запускает поток сборки. Повторный вызов ничего не делает.
     */
    public void start() {
        synchronized (this) {
            if (this.thread != null) {
                return;
            }
            this.running = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            }, "Voxel LOD builder");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            this.thread = t;
            t.start();
        }
    }

    /**
     * Просит поток завершиться: флаг плюс {@code interrupt}. Поток выходит
     * между регионами (сам регион дочитывается до конца), после чего ждём
     * его завершения не дольше двух секунд.
     */
    public void stop() {
        Thread t;
        synchronized (this) {
            this.running = false;
            t = this.thread;
            this.thread = null;
        }
        if (t == null || t == Thread.currentThread()) {
            // Из самого потока сборки join'а не делаем — иначе зависнем.
            return;
        }
        t.interrupt();
        try {
            t.join(2000L);
        } catch (InterruptedException e) {
            // Ждать больше некому — возвращаем флаг прерывания наружу.
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Позиция игрока для порядка обхода. Вызывать из главного потока.
     *
     * @param x мировая координата X
     * @param z мировая координата Z
     */
    public void setPlayer(double x, double z) {
        this.playerX = x;
        this.playerZ = z;
        // Одна точка — это тот же путь, что и у списка точек.
        setPoints(new double[] { x, z });
    }

    /**
     * Точки, от которых считается порядок обхода регионов (например, игроки
     * на сервере). Массив — пары координат подряд: {@code x0, z0, x1, z1, ...}.
     * Регионы собираются от ближайшего к любой из точек.
     *
     * <p>Вызывать из главного потока. Массив копируется, поэтому дальше его
     * можно менять свободно.</p>
     *
     * @param xz пары {@code x, z}; {@code null} или меньше двух чисел —
     *           точек нет, порядок считается по позиции из
     *           {@link #setPlayer(double, double)}
     */
    public void setPoints(double[] xz) {
        if (xz == null || xz.length < 2) {
            this.points = null;
            return;
        }
        this.points = xz.clone();
    }

    // ------------------------------------------------------------------
    // Поток сборки
    // ------------------------------------------------------------------

    /** Главный цикл: проход по регионам, пауза, снова проход. */
    private void loop() {
        logInfo("Voxel LOD: сборка рельефа в игре — " + this.worldDir.getName()
                + ", DIM" + this.dim);
        // Таблица цветов держит кэши по id блоков — она не потоко-безопасна,
        // поэтому у потока сборки свой экземпляр. Блоки модов берутся только
        // из снимка, снятого главным потоком: Block.* здесь не трогаем.
        LodColors colors = new LodColors(this.modSnapshot);
        File mcaDir = regionDir();
        while (alive()) {
            if (!mcaDir.isDirectory()) {
                // Папки ещё нет (мир только создаётся) — ждём и пробуем снова.
                pause(NO_DIR_MS);
                continue;
            }
            List<Item> items = collect(mcaDir);
            Collections.sort(items, BY_DIST);
            Set<Long> warned = new HashSet<Long>();
            long startedAt = System.currentTimeMillis();
            int built = 0;
            for (int i = 0; i < items.size() && alive(); i++) {
                Item item = items.get(i);
                Long k = Long.valueOf(key(item.rx, item.rz));
                // Снимок до сборки: по нему же решаем, не падал ли регион
                // уже на этой версии файла.
                long mtime = item.file.lastModified();
                long len = item.file.length();
                long[] wasFailed = this.failed.get(k);
                if (wasFailed != null) {
                    if (wasFailed[0] == mtime && wasFailed[1] == len) {
                        // Этот файл уже валил сборку (например, OutOfMemoryError)
                        // — не трогаем его до следующего изменения.
                        continue;
                    }
                    // Файл изменился (игра досохранила регион) — пробуем снова.
                    this.failed.remove(k);
                }
                try {
                    if (buildOne(item, colors)) {
                        built++;
                    }
                } catch (Throwable t) {
                    // Ошибка одного региона не должна останавливать проход;
                    // про неё пишем один раз за проход, а сам регион
                    // запоминаем, чтобы не повторять попытку впустую.
                    this.failed.put(k, new long[] { mtime, len });
                    if (warned.add(k)) {
                        logWarn("Voxel LOD: регион " + item.rx + "," + item.rz
                                + " не собран: " + t);
                    }
                }
                pause(BETWEEN_REGIONS_MS);
            }
            if (built > 0 && alive()) {
                long spent = System.currentTimeMillis() - startedAt;
                logInfo("Voxel LOD: собрано регионов " + built + " за "
                        + String.format(Locale.ROOT, "%.1f",
                                Double.valueOf(spent / 1000.0D)) + " с");
            }
            // Пауза до следующего прохода: за это время игра может досохранить
            // регионы, и они подхватятся на следующем круге.
            pause(AFTER_PASS_MS);
        }
        this.running = false;
    }

    /** Папка исходных регионов: {@code region} или {@code DIM<id>/region}. */
    private File regionDir() {
        if (this.dim == 0) {
            return new File(this.worldDir, "region");
        }
        return new File(this.worldDir, "DIM" + this.dim + "/region");
    }

    /** Собирает список регионов папки с расстоянием до ближайшей точки. */
    private List<Item> collect(File mcaDir) {
        List<Item> items = new ArrayList<Item>();
        File[] files = mcaDir.listFiles();
        if (files == null) {
            return items;
        }
        double[] pts = this.points;
        double px = this.playerX;
        double pz = this.playerZ;
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (!f.isFile()) {
                continue;
            }
            int[] rc = RegionReader.coords(f.getName());
            if (rc == null) {
                continue;
            }
            items.add(new Item(f, rc[0], rc[1],
                    distanceToRegion(rc[0], rc[1], pts, px, pz)));
        }
        return items;
    }

    /**
     * Расстояние от региона до ближайшей из точек: перебираем все пары
     * {@code x, z}. Регионов сотни, точек обычно единицы — перебор дешевле,
     * чем любая хитрая структура.
     */
    private static double distanceToRegion(int rx, int rz, double[] points,
            double px, double pz) {
        if (points == null || points.length < 2) {
            // Точек нет — как раньше: расстояние до позиции игрока.
            return distanceSq(rx, rz, px, pz);
        }
        double best = Double.MAX_VALUE;
        for (int i = 0; i + 1 < points.length; i += 2) {
            double d = distanceSq(rx, rz, points[i], points[i + 1]);
            if (d < best) {
                best = d;
            }
        }
        return best;
    }

    /**
     * Собирает один регион, если готовый файл отсутствует или устарел.
     *
     * @return {@code true}, если файл LOD был записан
     */
    private boolean buildOne(Item item, LodColors colors) throws IOException {
        File mca = item.file;
        // Снимок до чтения: если игра допишет регион во время сборки, на
        // следующем проходе mtime/len не совпадут и регион пересоберётся.
        long mtime = mca.lastModified();
        long len = mca.length();
        File target = VlodFile.regionFile(this.outDir, item.rx, item.rz);
        if (isFresh(target, mtime, len)) {
            return false;
        }
        RegionTile tile = RegionTile.read(mca, item.rx, item.rz, this.ceiling);
        byte[] data = VlodWriter.encode(tile, colors, mtime * NS_PER_MS, len,
                VlodWriter.GEN_HASH);
        if (!this.outDir.isDirectory() && !this.outDir.mkdirs()
                && !this.outDir.isDirectory()) {
            throw new IOException("не удалось создать папку " + this.outDir);
        }
        VlodWriter.write(target, data);
        Listener l = this.listener;
        if (l != null) {
            l.built(item.rx, item.rz);
        }
        return true;
    }

    /**
     * Свежий ли готовый файл: заголовок читается, размер и время правки
     * исходного {@code .mca} совпадают. Отпечаток генератора не сверяем.
     */
    private static boolean isFresh(File target, long mtime, long len) {
        if (mtime <= 0L || !target.isFile()) {
            return false;
        }
        try {
            VlodFile.Header header = VlodFile.readHeader(target);
            // Сравниваем в миллисекундах: лаунчер пишет наносекунды, мы тоже.
            return header.sourceLen == len
                    && header.sourceMtimeNs / NS_PER_MS == mtime;
        } catch (Throwable t) {
            // Битого или недописанного файла для нас нет — пересоберём.
            return false;
        }
    }

    /** Квадрат расстояния от точки до ближайшей точки квадрата региона. */
    private static double distanceSq(int rx, int rz, double px, double pz) {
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

    /** Ключ карты для пары координат региона. */
    private static long key(int rx, int rz) {
        return ((long) rx << 32) | (rz & 0xFFFFFFFFL);
    }

    /** Работаем ли ещё: флаг не сброшен и поток не прерван. */
    private boolean alive() {
        return this.running && !Thread.currentThread().isInterrupted();
    }

    /** Пауза, прерываемая {@link #stop()}. */
    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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

    /** Регион в очереди обхода: файл, координаты и расстояние до ближайшей точки. */
    private static final class Item {
        final File file;
        final int rx;
        final int rz;
        final double dist;

        Item(File file, int rx, int rz, double dist) {
            this.file = file;
            this.rx = rx;
            this.rz = rz;
            this.dist = dist;
        }
    }

    /** Сортировка обхода: сначала ближние к игроку. */
    private static final Comparator<Item> BY_DIST = new Comparator<Item>() {
        @Override
        public int compare(Item a, Item b) {
            return Double.compare(a.dist, b.dist);
        }
    };
}
