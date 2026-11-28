package com.voxelworkshop.lod;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.common.config.ConfigElement;
import net.minecraftforge.common.config.Configuration;

import cpw.mods.fml.client.config.GuiConfig;
import cpw.mods.fml.client.config.IConfigElement;

/**
 * Экран настроек мода. Стандартный {@link GuiConfig} сам рисует флажки и
 * ползунки и сохраняет значения обратно в {@link LodConfig#configuration()};
 * после закрытия приходит {@code OnConfigChangedEvent}, и мод перечитывает
 * конфиг (см. {@link ClientEvents#onConfigChanged}).
 */
public final class LodConfigGui extends GuiConfig {

    /**
     * @param parent экран, на который вернёмся (список модов)
     */
    public LodConfigGui(GuiScreen parent) {
        super(parent, buildElements(), VoxelLod.MODID, false, false,
                "Voxel LOD \u2014 далёкая прорисовка");
    }

    /** Все параметры категории general — по одному элементу на свойство. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<IConfigElement> buildElements() {
        Configuration cfg = LodConfig.configuration();
        if (cfg == null) {
            // Конфиг не загружен (например, до preInit) — пустой список, чтобы
            // экран не падал.
            return new ArrayList<IConfigElement>();
        }
        ConfigElement element = new ConfigElement(cfg.getCategory(Configuration.CATEGORY_GENERAL));
        // getChildElements() в разных сборках Forge объявлен с разной
        // генерикой, поэтому приводим через сырой тип.
        return (List<IConfigElement>) (List) element.getChildElements();
    }
}
