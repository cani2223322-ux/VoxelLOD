package com.voxelworkshop.lod;

import java.io.File;

import net.minecraftforge.common.MinecraftForge;

import org.apache.logging.log4j.Logger;

import com.voxelworkshop.lod.net.LodNetwork;
import com.voxelworkshop.lod.net.ServerSync;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;

/**
 * Voxel LOD — далёкая прорисовка рельефа по готовым файлам {@code .vlod}.
 *
 * <p>На клиенте мод читает файлы {@code .vlod} (их собирает внешний инструмент
 * {@code lod-build} или фоновая сборка прямо в игре) и рисует по ним далёкий
 * рельеф. На выделенном сервере мод ничего не рисует: он собирает файлы LOD
 * этого мира и раздаёт их игрокам с модом по сети
 * (см. {@link ServerSync}). В одиночной игре сторона — {@code CLIENT},
 * поэтому серверная раздача там не запускается.</p>
 *
 * <p>{@code acceptableRemoteVersions = "*"}: на сервер без мода можно
 * заходить, а сервер с модом пускает клиентов без него — раздача рельефа
 * просто не используется.</p>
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
     * Настройки мода; {@code null} до preInit. Поле volatile: после экрана
     * настроек его меняет обработчик {@code OnConfigChangedEvent}, а читают его
     * и тик, и отрисовка, и серверная раздача.
     */
    private static volatile LodConfig config;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        logger = event.getModLog();
        // Конфиг читается на обеих сторонах: серверу нужны serverEnabled,
        // serverMaxRadiusChunks и serverBytesPerSecond.
        File configFile = event.getSuggestedConfigurationFile();
        config = LodConfig.load(configFile);
        // Канал создаётся тоже на обеих сторонах: по нему сервер раздаёт файлы.
        LodNetwork.init();
        if (!event.getSide().isClient()) {
            if (logger != null) {
                logger.info("Voxel LOD: серверная сторона, раздача рельефа = {}",
                        Boolean.valueOf(config.serverEnabled));
            }
            return;
        }
        // Обработчики: тики — шина FML, туман и выгрузка мира — шина Forge.
        ClientEvents handler = new ClientEvents();
        FMLCommonHandler.instance().bus().register(handler);
        MinecraftForge.EVENT_BUS.register(handler);
        // Приём дальнего рельефа с сервера (только клиент).
        ClientEvents.registerServerTerrain();
        if (logger != null) {
            logger.info("Voxel LOD {} загружен: enabled={}, radiusChunks={}, fogStartFraction={}",
                    VERSION, Boolean.valueOf(config.enabled),
                    Integer.valueOf(config.radiusChunks),
                    Float.valueOf(config.fogStartFraction));
        }
    }

    /**
     * Сервер запущен: включаем раздачу дальнего рельефа. Только выделенный
     * сервер — в одиночной игре сторона {@code CLIENT}, и раздача не нужна.
     */
    @Mod.EventHandler
    public void serverStarted(FMLServerStartedEvent event) {
        if (!FMLCommonHandler.instance().getSide().isServer()) {
            return;
        }
        ServerSync.instance().start(config);
    }

    /** Сервер останавливается: гасим раздачу и сборщики. Безопасно всегда. */
    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        ServerSync.instance().stop();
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
