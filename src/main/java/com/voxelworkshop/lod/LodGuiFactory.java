package com.voxelworkshop.lod;

import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;

import cpw.mods.fml.client.IModGuiFactory;

/**
 * Точка входа экрана настроек: Forge сам создаёт экран по кнопке «Config» в
 * списке модов. Подключается через {@code guiFactory} в {@code @Mod}.
 */
public final class LodGuiFactory implements IModGuiFactory {

    /** Инициализация не нужна: экран создаётся при открытии. */
    @Override
    public void initialize(Minecraft minecraftInstance) {
        // Ничего не делаем.
    }

    /** Главный (и единственный) экран настроек мода. */
    @Override
    public Class<? extends GuiScreen> mainConfigGuiClass() {
        return LodConfigGui.class;
    }

    /** Категорий вне главного экрана у нас нет. */
    @Override
    public Set<RuntimeOptionCategoryElement> runtimeGuiCategories() {
        return null;
    }

    /** Своих обработчиков «Run time options» нет. */
    @Override
    public RuntimeOptionGuiHandler getHandlerFor(RuntimeOptionCategoryElement element) {
        return null;
    }
}
