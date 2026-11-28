package com.voxelworkshop.lod;

import java.io.File;

import net.minecraft.util.MathHelper;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import cpw.mods.fml.client.config.GuiConfigEntries;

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
    private static final int DEF_RADIUS_CHUNKS = 128;
    private static final int DEF_FOG_START_PERCENT = 75;
    /** Границы дальности прорисовки в чанках. */
    private static final int MIN_RADIUS_CHUNKS = 32;
    private static final int MAX_RADIUS_CHUNKS = 256;
    /** Границы начала тумана в процентах дальности. */
    private static final int MIN_FOG_START_PERCENT = 0;
    private static final int MAX_FOG_START_PERCENT = 100;

    /** Имена параметров в файле конфига. */
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BUILD_IN_GAME = "buildInGame";
    private static final String KEY_RADIUS_CHUNKS = "radiusChunks";
    private static final String KEY_FOG_START_PERCENT = "fogStartPercent";
    /** Устаревший дробный параметр (0..1): переносится в проценты и удаляется. */
    private static final String KEY_FOG_START_FRACTION_OLD = "fogStartFraction";

    /** Ключи перевода (лежат в assets/voxellod/lang). */
    private static final String LANG_ENABLED = "voxellod.config.enabled";
    private static final String LANG_BUILD_IN_GAME = "voxellod.config.buildInGame";
    private static final String LANG_RADIUS_CHUNKS = "voxellod.config.radiusChunks";
    private static final String LANG_FOG_START_PERCENT = "voxellod.config.fogStartPercent";

    /** Конфиг Forge; {@code null}, пока не вызван {@link #load(File)}. */
    private static Configuration cfg;

    /** Включена ли далёкая прорисовка. */
    public final boolean enabled;
    /** Собирать ли файлы LOD в фоне прямо во время игры. */
    public final boolean buildInGame;
    /** Дальность прорисовки LOD в чанках (32..256). */
    public final int radiusChunks;
    /** Доля дальности, с которой начинается туман (0.0..1.0). */
    public final float fogStartFraction;

    private LodConfig(boolean enabled, boolean buildInGame, int radiusChunks,
            float fogStartFraction) {
        this.enabled = enabled;
        this.buildInGame = buildInGame;
        this.radiusChunks = radiusChunks;
        this.fogStartFraction = fogStartFraction;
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
            return new LodConfig(DEF_ENABLED, DEF_BUILD_IN_GAME, DEF_RADIUS_CHUNKS,
                    DEF_FOG_START_PERCENT / 100.0F);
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

        // Дальность: ползунок от MIN до MAX чанков.
        Property pRadius = cfg.get(Configuration.CATEGORY_GENERAL, KEY_RADIUS_CHUNKS,
                DEF_RADIUS_CHUNKS, "Дальность прорисовки LOD в чанках",
                MIN_RADIUS_CHUNKS, MAX_RADIUS_CHUNKS);
        pRadius.setLanguageKey(LANG_RADIUS_CHUNKS);
        pRadius.setConfigEntryClass(GuiConfigEntries.NumberSliderEntry.class);

        // Начало тумана: целые проценты 0..100. Дробный ползунок Forge 1.7.10
        // округлял значение до целого, поэтому доля 0..1 показывалась как 0/1.
        Property pFogStart = cfg.get(Configuration.CATEGORY_GENERAL, KEY_FOG_START_PERCENT,
                DEF_FOG_START_PERCENT,
                "С какой части дальности начинается туман, % (0 - сразу у игрока, 100 - у самого края)",
                MIN_FOG_START_PERCENT, MAX_FOG_START_PERCENT);
        pFogStart.setLanguageKey(LANG_FOG_START_PERCENT);
        pFogStart.setConfigEntryClass(GuiConfigEntries.NumberSliderEntry.class);

        // Значения читаем через Property и сами загоняем в диапазон: в файле
        // могло оказаться что угодно (в том числе NaN).
        boolean enabled = pEnabled.getBoolean(DEF_ENABLED);

        boolean buildInGame = pBuildInGame.getBoolean(DEF_BUILD_IN_GAME);

        int radius = MathHelper.clamp_int(pRadius.getInt(DEF_RADIUS_CHUNKS),
                MIN_RADIUS_CHUNKS, MAX_RADIUS_CHUNKS);

        int fogStartPercent = MathHelper.clamp_int(pFogStart.getInt(DEF_FOG_START_PERCENT),
                MIN_FOG_START_PERCENT, MAX_FOG_START_PERCENT);

        return new LodConfig(enabled, buildInGame, radius, fogStartPercent / 100.0F);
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
        pFogStart.setConfigEntryClass(GuiConfigEntries.NumberSliderEntry.class);

        cfg.getCategory(Configuration.CATEGORY_GENERAL).remove(KEY_FOG_START_FRACTION_OLD);
    }

    @Override
    public String toString() {
        return "LodConfig[enabled=" + this.enabled
                + ", buildInGame=" + this.buildInGame
                + ", radiusChunks=" + this.radiusChunks
                + ", fogStartFraction=" + this.fogStartFraction + "]";
    }
}
