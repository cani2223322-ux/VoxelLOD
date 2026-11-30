package com.voxelworkshop.lod;

import java.io.File;

import net.minecraft.util.MathHelper;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import cpw.mods.fml.client.config.GuiConfigEntries;
import cpw.mods.fml.common.FMLCommonHandler;

/**
 * Настройки мода Voxel LOD из файла {@code config/voxellod.cfg}.
 *
 * <p>Значения читаются при запуске и перечитываются после экрана настроек
 * (см. {@link #reload()}). Сам объект {@link Configuration} держится в
 * статическом поле: он нужен экрану настроек ({@link LodConfigGui}) для
 * построения списка параметров.</p>
 */
public final class LodConfig {

    /** Значения по умолчанию. */
    private static final boolean DEF_ENABLED = true;
    private static final boolean DEF_BUILD_IN_GAME = true;
    private static final boolean DEF_FROM_SERVER = true;
    private static final int DEF_RADIUS_CHUNKS = 128;
    private static final int DEF_FOG_START_PERCENT = 75;
    /** Значения по умолчанию для раздачи рельефа с сервера. */
    private static final boolean DEF_SERVER_ENABLED = true;
    private static final int DEF_SERVER_MAX_RADIUS_CHUNKS = 128;
    private static final int DEF_SERVER_BYTES_PER_SECOND = 262144;
    /** Границы дальности прорисовки в чанках. */
    private static final int MIN_RADIUS_CHUNKS = 32;
    private static final int MAX_RADIUS_CHUNKS = 256;
    /** Границы начала тумана в процентах дальности. */
    private static final int MIN_FOG_START_PERCENT = 0;
    private static final int MAX_FOG_START_PERCENT = 100;
    /** Границы радиуса раздачи рельефа с сервера (в чанках). */
    private static final int MIN_SERVER_MAX_RADIUS_CHUNKS = 32;
    private static final int MAX_SERVER_MAX_RADIUS_CHUNKS = 256;
    /** Границы лимита отдачи на одного игрока (байт в секунду). */
    private static final int MIN_SERVER_BYTES_PER_SECOND = 16384;
    private static final int MAX_SERVER_BYTES_PER_SECOND = 4194304;

    /** Имена параметров в файле конфига. */
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BUILD_IN_GAME = "buildInGame";
    private static final String KEY_FROM_SERVER = "fromServer";
    private static final String KEY_RADIUS_CHUNKS = "radiusChunks";
    private static final String KEY_FOG_START_PERCENT = "fogStartPercent";
    /** Параметры серверной раздачи рельефа (категория {@code server}). */
    private static final String KEY_SERVER_ENABLED = "serverEnabled";
    private static final String KEY_SERVER_MAX_RADIUS_CHUNKS = "serverMaxRadiusChunks";
    private static final String KEY_SERVER_BYTES_PER_SECOND = "serverBytesPerSecond";
    /** Устаревший дробный параметр (0..1): переносится в проценты и удаляется. */
    private static final String KEY_FOG_START_FRACTION_OLD = "fogStartFraction";

    /** Отдельная категория настроек выделенного сервера. */
    private static final String CATEGORY_SERVER = "server";

    /** Ключи перевода (лежат в assets/voxellod/lang). */
    private static final String LANG_ENABLED = "voxellod.config.enabled";
    private static final String LANG_BUILD_IN_GAME = "voxellod.config.buildInGame";
    private static final String LANG_FROM_SERVER = "voxellod.config.fromServer";
    private static final String LANG_RADIUS_CHUNKS = "voxellod.config.radiusChunks";
    private static final String LANG_FOG_START_PERCENT = "voxellod.config.fogStartPercent";

    /** Конфиг Forge; {@code null}, пока не вызван {@link #load(File)}. */
    private static Configuration cfg;

    /** Включена ли далёкая прорисовка. */
    public final boolean enabled;
    /** Собирать ли файлы LOD в фоне прямо во время игры. */
    public final boolean buildInGame;
    /** Брать ли дальний рельеф с сервера (если там стоит этот мод). */
    public final boolean fromServer;
    /** Дальность прорисовки LOD в чанках (32..256). */
    public final int radiusChunks;
    /** Доля дальности, с которой начинается туман (0.0..1.0). */
    public final float fogStartFraction;
    /** Отдавать ли дальний рельеф клиентам с модом (только выделенный сервер). */
    public final boolean serverEnabled;
    /** Радиус раздачи рельефа с сервера в чанках (32..256). */
    public final int serverMaxRadiusChunks;
    /** Лимит отдачи на одного игрока в байтах в секунду (16384..4194304). */
    public final int serverBytesPerSecond;

    private LodConfig(boolean enabled, boolean buildInGame, boolean fromServer,
            int radiusChunks, float fogStartFraction, boolean serverEnabled,
            int serverMaxRadiusChunks, int serverBytesPerSecond) {
        this.enabled = enabled;
        this.buildInGame = buildInGame;
        this.fromServer = fromServer;
        this.radiusChunks = radiusChunks;
        this.fogStartFraction = fogStartFraction;
        this.serverEnabled = serverEnabled;
        this.serverMaxRadiusChunks = serverMaxRadiusChunks;
        this.serverBytesPerSecond = serverBytesPerSecond;
    }

    /**
     * Читает конфиг; сохраняет файл, если он изменился (или создан впервые).
     *
     * @param file файл {@code config/voxellod.cfg}
     * @return настройки (никогда не {@code null})
     */
    public static LodConfig load(File file) {
        Configuration config = new Configuration(file);
        // Configuration из Forge 1.7.10 не держит открытых потоков, поэтому
        // закрывать нечего: load()/save() сами работают с файлом.
        config.load();
        cfg = config;
        LodConfig result = readFromProperties();
        if (config.hasChanged()) {
            config.save();
        }
        return result;
    }

    /**
     * Перечитывает значения из уже загруженного {@link Configuration} — без
     * повторного чтения диска. Вызывается после закрытия экрана настроек.
     *
     * @return новые настройки (никогда не {@code null})
     */
    public static LodConfig reload() {
        if (cfg == null) {
            // Конфиг ещё не загружали (например, до preInit) — отдаём значения
            // по умолчанию, чтобы не падать.
            return new LodConfig(DEF_ENABLED, DEF_BUILD_IN_GAME, DEF_FROM_SERVER,
                    DEF_RADIUS_CHUNKS, DEF_FOG_START_PERCENT / 100.0F,
                    DEF_SERVER_ENABLED, DEF_SERVER_MAX_RADIUS_CHUNKS,
                    DEF_SERVER_BYTES_PER_SECOND);
        }
        LodConfig result = readFromProperties();
        if (cfg.hasChanged()) {
            cfg.save();
        }
        return result;
    }

    /**
     * Конфиг Forge для экрана настроек; {@code null}, пока не вызван
     * {@link #load(File)} (то есть до preInit или на сервере).
     */
    public static Configuration configuration() {
        return cfg;
    }

    /** Создаёт свойства (с ключами перевода и ползунками) и читает их. */
    private static LodConfig readFromProperties() {
        // Старый дробный параметр переносим в проценты до чтения нового.
        migrateLegacyFogStart();

        // Включение: обычный флажок.
        Property pEnabled = cfg.get(Configuration.CATEGORY_GENERAL, KEY_ENABLED,
                DEF_ENABLED, "Включить далёкую прорисовку рельефа по файлам LOD");
        pEnabled.setLanguageKey(LANG_ENABLED);

        // Сборка на месте: мод сам готовит файлы LOD из папки региона.
        Property pBuildInGame = cfg.get(Configuration.CATEGORY_GENERAL, KEY_BUILD_IN_GAME,
                DEF_BUILD_IN_GAME,
                "Собирать файлы LOD в фоне во время игры — в любом лаунчере");
        pBuildInGame.setLanguageKey(LANG_BUILD_IN_GAME);

        // Получать рельеф с сервера: работает только там, где мод стоит и на сервере.
        Property pFromServer = cfg.get(Configuration.CATEGORY_GENERAL, KEY_FROM_SERVER,
                DEF_FROM_SERVER,
                "Получать дальний рельеф с сервера, если этот мод стоит и на сервере");
        pFromServer.setLanguageKey(LANG_FROM_SERVER);

        // Дальность: ползунок от MIN до MAX чанков.
        Property pRadius = cfg.get(Configuration.CATEGORY_GENERAL, KEY_RADIUS_CHUNKS,
                DEF_RADIUS_CHUNKS, "Дальность прорисовки LOD в чанках",
                MIN_RADIUS_CHUNKS, MAX_RADIUS_CHUNKS);
        pRadius.setLanguageKey(LANG_RADIUS_CHUNKS);
        setSlider(pRadius);

        // Начало тумана: целые проценты 0..100. Дробный ползунок Forge 1.7.10
        // округлял значение до целого, поэтому доля 0..1 показывалась как 0/1.
        Property pFogStart = cfg.get(Configuration.CATEGORY_GENERAL, KEY_FOG_START_PERCENT,
                DEF_FOG_START_PERCENT,
                "С какой части дальности начинается туман, % (0 - сразу у игрока, 100 - у самого края)",
                MIN_FOG_START_PERCENT, MAX_FOG_START_PERCENT);
        pFogStart.setLanguageKey(LANG_FOG_START_PERCENT);
        setSlider(pFogStart);

        // --- Категория server: только для выделенного сервера ---
        cfg.addCustomCategoryComment(CATEGORY_SERVER,
                "Только для выделенного сервера: раздача дальнего рельефа игрокам с модом");

        Property pServerEnabled = cfg.get(CATEGORY_SERVER, KEY_SERVER_ENABLED,
                DEF_SERVER_ENABLED,
                "Отдавать ли игрокам с модом дальний рельеф этого мира. Выключите, если канал узкий");
        Property pServerRadius = cfg.get(CATEGORY_SERVER, KEY_SERVER_MAX_RADIUS_CHUNKS,
                DEF_SERVER_MAX_RADIUS_CHUNKS,
                "Насколько далеко от игрока сервер отдаёт рельеф, в чанках (32..256). Больше — заметнее расход канала",
                MIN_SERVER_MAX_RADIUS_CHUNKS, MAX_SERVER_MAX_RADIUS_CHUNKS);
        Property pServerBytes = cfg.get(CATEGORY_SERVER, KEY_SERVER_BYTES_PER_SECOND,
                DEF_SERVER_BYTES_PER_SECOND,
                "Лимит отдачи на одного игрока, байт в секунду (16384..4194304). По умолчанию 262144 — 256 КиБ/с",
                MIN_SERVER_BYTES_PER_SECOND, MAX_SERVER_BYTES_PER_SECOND);
        // Ползунков у серверных настроек нет намеренно: экран настроек —
        // клиентский класс, а эти параметры нужны выделенному серверу.

        // Значения читаем через Property и сами загоняем в диапазон: в файле
        // могло оказаться что угодно (в том числе NaN).
        boolean enabled = pEnabled.getBoolean(DEF_ENABLED);

        boolean buildInGame = pBuildInGame.getBoolean(DEF_BUILD_IN_GAME);

        boolean fromServer = pFromServer.getBoolean(DEF_FROM_SERVER);

        int radius = MathHelper.clamp_int(pRadius.getInt(DEF_RADIUS_CHUNKS),
                MIN_RADIUS_CHUNKS, MAX_RADIUS_CHUNKS);

        int fogStartPercent = MathHelper.clamp_int(pFogStart.getInt(DEF_FOG_START_PERCENT),
                MIN_FOG_START_PERCENT, MAX_FOG_START_PERCENT);

        boolean serverEnabled = pServerEnabled.getBoolean(DEF_SERVER_ENABLED);

        int serverMaxRadius = MathHelper.clamp_int(
                pServerRadius.getInt(DEF_SERVER_MAX_RADIUS_CHUNKS),
                MIN_SERVER_MAX_RADIUS_CHUNKS, MAX_SERVER_MAX_RADIUS_CHUNKS);

        int serverBytes = MathHelper.clamp_int(
                pServerBytes.getInt(DEF_SERVER_BYTES_PER_SECOND),
                MIN_SERVER_BYTES_PER_SECOND, MAX_SERVER_BYTES_PER_SECOND);

        return new LodConfig(enabled, buildInGame, fromServer, radius,
                fogStartPercent / 100.0F, serverEnabled, serverMaxRadius, serverBytes);
    }

    /**
     * Переносит устаревший дробный {@code fogStartFraction} (0..1) в целые
     * проценты {@code fogStartPercent} и удаляет старое свойство из категории,
     * чтобы на экране настроек не осталось двух ползунков.
     */
    private static void migrateLegacyFogStart() {
        if (!cfg.hasCategory(Configuration.CATEGORY_GENERAL)) {
            return;
        }
        if (!cfg.getCategory(Configuration.CATEGORY_GENERAL).containsKey(KEY_FOG_START_FRACTION_OLD)) {
            // Переносить нечего (или он уже был сделан раньше).
            return;
        }

        Property legacy = cfg.getCategory(Configuration.CATEGORY_GENERAL)
                .get(KEY_FOG_START_FRACTION_OLD);
        int percent = DEF_FOG_START_PERCENT;
        if (legacy != null) {
            double fraction = legacy.getDouble(DEF_FOG_START_PERCENT / 100.0D);
            if (Double.isNaN(fraction)) {
                // NaN сравнения не ловят — берём значение по умолчанию.
                percent = DEF_FOG_START_PERCENT;
            } else {
                percent = MathHelper.clamp_int((int) Math.round(fraction * 100.0D),
                        MIN_FOG_START_PERCENT, MAX_FOG_START_PERCENT);
            }
        }

        Property pFogStart = cfg.get(Configuration.CATEGORY_GENERAL, KEY_FOG_START_PERCENT,
                DEF_FOG_START_PERCENT,
                "С какой части дальности начинается туман, % (0 - сразу у игрока, 100 - у самого края)",
                MIN_FOG_START_PERCENT, MAX_FOG_START_PERCENT);
        pFogStart.set(percent);
        pFogStart.setLanguageKey(LANG_FOG_START_PERCENT);
        setSlider(pFogStart);

        cfg.getCategory(Configuration.CATEGORY_GENERAL).remove(KEY_FOG_START_FRACTION_OLD);
    }

    /**
     * Делает свойство ползунком — но только на клиенте.
     *
     * <p>{@link GuiConfigEntries} — клиентский класс экрана настроек Forge: на
     * выделенном сервере его в classpath нет, и обращение к нему уронило бы
     * сервер. Поэтому класс-литерал трогается лишь после проверки стороны.</p>
     *
     * @param property свойство конфига; {@code null} игнорируется
     */
    private static void setSlider(Property property) {
        if (property == null) {
            return;
        }
        if (!FMLCommonHandler.instance().getSide().isClient()) {
            // Выделенный сервер: ползунки не нужны и опасны.
            return;
        }
        property.setConfigEntryClass(GuiConfigEntries.NumberSliderEntry.class);
    }

    @Override
    public String toString() {
        return "LodConfig[enabled=" + this.enabled
                + ", buildInGame=" + this.buildInGame
                + ", fromServer=" + this.fromServer
                + ", radiusChunks=" + this.radiusChunks
                + ", fogStartFraction=" + this.fogStartFraction
                + ", serverEnabled=" + this.serverEnabled
                + ", serverMaxRadiusChunks=" + this.serverMaxRadiusChunks
                + ", serverBytesPerSecond=" + this.serverBytesPerSecond + "]";
    }
}
