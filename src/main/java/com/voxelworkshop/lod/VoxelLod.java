package com.voxelworkshop.lod;

import java.io.File;

import net.minecraftforge.common.MinecraftForge;

import org.apache.logging.log4j.Logger;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;

/**
 * Voxel LOD — клиентский мод далёкой прорисовки рельефа.
 *
 * <p>Мод только читает готовые файлы `.vlod`, которые собирает внешний
 * инструмент `lod-build`, и рисует по ним далёкий рельеф. На сервере мод
 * ничего не делает: `acceptableRemoteVersions = "*"` позволяет заходить на
 * серверы без мода, а обработчики регистрируются только на клиенте.</p>
 */
@Mod(modid = VoxelLod.MODID, name = VoxelLod.NAME, version = VoxelLod.VERSION,
        acceptableRemoteVersions = "*", guiFactory = "com.voxelworkshop.lod.LodGuiFactory")
public class VoxelLod {

    /** Идентификатор мода. */
    public static final String MODID = "voxellod";
    /** Отображаемое имя. */
    public static final String NAME = "Voxel LOD";
    /** Версия мода (должна совпадать с version в build.gradle). */
    public static final String VERSION = "0.1.0";

    /** Логгер мода; доступен после preInit. */
    private static Logger logger;

    /**
     * Настройки мода; {@code null} до preInit или на сервере. Поле volatile:
     * после экрана настроек его меняет обработчик {@code OnConfigChangedEvent},
     * а читают его и тик, и отрисовка.
     */
    private static volatile LodConfig config;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        logger = event.getModLog();
        if (!event.getSide().isClient()) {
            // Мод клиентский: на сервере ничего не грузим и не читаем.
            logger.info("Voxel LOD: серверная сторона — мод не активен");
            return;
        }
        File configFile = event.getSuggestedConfigurationFile();
        config = LodConfig.load(configFile);
        // Обработчики: тики — шина FML, туман и выгрузка мира — шина Forge.
        ClientEvents handler = new ClientEvents();
        FMLCommonHandler.instance().bus().register(handler);
        MinecraftForge.EVENT_BUS.register(handler);
        logger.info("Voxel LOD {} загружен: enabled={}, radiusChunks={}, fogStartFraction={}",
                VERSION, Boolean.valueOf(config.enabled),
                Integer.valueOf(config.radiusChunks),
                Float.valueOf(config.fogStartFraction));
    }

    /** Настройки мода ({@code null} до preInit или на серверной стороне). */
    public static LodConfig config() {
        return config;
    }

    /**
     * Заменяет настройки после экрана настроек (пакетный доступ: вызывается из
     * {@link ClientEvents} по событию {@code OnConfigChangedEvent}).
     */
    static void setConfig(LodConfig newConfig) {
        config = newConfig;
        if (logger != null && newConfig != null) {
            logger.info("Voxel LOD: настройки обновлены — {}", newConfig.toString());
        }
    }

    /** Логгер мода (может быть {@code null} до preInit). */
    public static Logger log() {
        return logger;
    }
}
