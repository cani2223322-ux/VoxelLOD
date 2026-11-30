package com.voxelworkshop.lod;

import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.EntityViewRenderEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.event.world.WorldEvent;

import cpw.mods.fml.client.event.ConfigChangedEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

import com.voxelworkshop.lod.net.ClientSync;

/**
 * Клиентские события мода: тик (что грузить), начало кадра (что собирать),
 * отрисовка LOD в событии тумана (без шейдеров) и в конце кадра (с шейдерами).
 *
 * <p>Один объект регистрируется сразу на двух шинах: тики приходят из шины
 * FML, туман, конец кадра и выгрузка мира — из {@code MinecraftForge.EVENT_BUS}.</p>
 */
public final class ClientEvents {

    /** Тиков между пересчётом нужных регионов. */
    private static final int TICK_PERIOD = 20;
    /** Сколько display list'ов собирать за кадр. */
    private static final int UPLOAD_PER_FRAME = 4;

    /** Счётчик тиков (только главный поток). */
    private int ticks;

    /**
     * Подключает приём рельефа с сервера: слушатель готовых регионов и
     * регистрация сетевых обработчиков.
     *
     * <p>Вызывать только из клиентской ветки preInit: {@link ClientSync} помечен
     * {@code @SideOnly(CLIENT)}, на выделенном сервере его грузить нельзя.</p>
     */
    public static void registerServerTerrain() {
        ClientSync.INSTANCE.setListener(new ClientSync.Listener() {
            @Override
            public void regionReady(int dim, int rx, int rz) {
                LodManager.INSTANCE.serverRegionReady(dim, rx, rz);
            }
        });
        ClientSync.INSTANCE.register();
    }

    /**
     * Раз в секунду пересчитываем, какие регионы нужны, и ставим загрузку.
     */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent e) {
        if (e.phase != TickEvent.Phase.END) {
            return;
        }
        this.ticks++;
        if (this.ticks < TICK_PERIOD) {
            return;
        }
        this.ticks = 0;
        LodManager.INSTANCE.tick(Minecraft.getMinecraft());
    }

    /**
     * Начало кадра: новый кадр для отрисовки и сборка готовых мешей в списки.
     */
    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent e) {
        if (e.phase != TickEvent.Phase.START) {
            return;
        }
        LodRenderer.newFrame();
        LodManager.INSTANCE.uploadPending(UPLOAD_PER_FRAME);
    }

    /** Мир выгружается: забываем регионы, списки удалятся в главном потоке. */
    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload e) {
        if (e.world != null && e.world.isRemote) {
            LodManager.INSTANCE.clear();
        }
    }

    /** Отрисовка далёкого рельефа — в событии тумана, между небом и чанками. */
    @SubscribeEvent
    public void onRenderFog(EntityViewRenderEvent.RenderFogEvent e) {
        LodRenderer.render(e);
    }

    /**
     * Конец кадра: с шейдерами ванильный мир уже в буфере глубины, поэтому LOD
     * можно рисовать здесь — он пройдёт тест глубины только по небу. Без
     * шейдеров обработчик ничего не делает (см. {@code LodRenderer}).
     */
    @SubscribeEvent
    public void onRenderWorldLast(RenderWorldLastEvent e) {
        LodRenderer.renderAfterWorld(e);
    }

    /**
     * Экран настроек сохранён: перечитываем значения из того же Configuration и
     * сбрасываем регионы, чтобы они перезагрузились с новой дальностью.
     *
     * <p>Событие приходит по шине FML в главном потоке, поэтому чистить списки
     * (см. {@link LodManager#clear()}) безопасно.</p>
     */
    @SubscribeEvent
    public void onConfigChanged(ConfigChangedEvent.OnConfigChangedEvent e) {
        if (e == null || !VoxelLod.MODID.equals(e.modID)) {
            return;
        }
        VoxelLod.setConfig(LodConfig.reload());
        LodManager.INSTANCE.clear();
    }
}
