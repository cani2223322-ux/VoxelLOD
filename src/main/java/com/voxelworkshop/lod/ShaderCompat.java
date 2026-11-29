package com.voxelworkshop.lod;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Мост к ShadersModCore (karyonix) без compile-time зависимости: всё общение
 * через рефлексию, поэтому мод собирается и работает и без шейдеров.
 *
 * <p>Поля и методы ищутся один раз при первом обращении и кешируются. Любая
 * ошибка (мод не установлен, другие имена, SecurityException) означает режим
 * «шейдеров нет» и отрисовку обычным путём: отсутствие мода — обычный случай,
 * о нём пишем уровнем info, остальные ошибки — warn.</p>
 *
 * <p>Проверки состояния — это чтение статических полей, они дешёвые: спрашивать
 * {@link #active()} можно каждый кадр.</p>
 */
final class ShaderCompat {

    /** Класс со статическим состоянием ShadersModCore. */
    private static final String SHADERS = "shadersmodcore.client.Shaders";
    /** Класс пустого (выключенного) шейдер-пака. */
    private static final String PACK_NONE = "shadersmodcore.client.ShaderPackNone";

    /** Рефлексия уже искалась. */
    private static boolean inited;
    /** Рефлексия удалась: состояние ShadersModCore доступно. */
    private static boolean available;

    private static Field fShadowPass;
    private static Field fRenderingWorld;
    private static Field fActiveProgram;
    private static Field fShaderPack;
    private static Method mUseProgram;

    /** Номер программы рельефа (ProgramTerrain пак читает сам). */
    private static int programTerrain = -1;
    /** Класс пустого пака: если его нет — обойдёмся проверкой на null. */
    private static Class<?> cPackNone;

    private ShaderCompat() {
    }

    /** Один раз ищем всё нужное; при любой ошибке — режим «шейдеров нет». */
    private static synchronized void init() {
        if (inited) {
            return;
        }
        inited = true;
        Class<?> c;
        try {
            c = Class.forName(SHADERS);
        } catch (Throwable t) {
            // Самый обычный случай: ShadersModCore не установлен.
            VoxelLod.log().info(
                    "Voxel LOD: ShadersModCore не найден — совместимость с шейдерами выключена");
            return;
        }
        try {
            fShadowPass = c.getField("isShadowPass");
            fRenderingWorld = c.getField("isRenderingWorld");
            fActiveProgram = c.getField("activeProgram");
            // Значение читаем, а не хардкодим: номера программ могут отличаться.
            programTerrain = c.getField("ProgramTerrain").getInt(null);
            mUseProgram = c.getMethod("useProgram", int.class);
            Field pack = c.getDeclaredField("shaderPack");
            pack.setAccessible(true);
            fShaderPack = pack;
            try {
                cPackNone = Class.forName(PACK_NONE);
            } catch (Throwable ignored) {
                // Класса нет — хватит проверки на null.
            }
            available = true;
            VoxelLod.log().info("Voxel LOD: ShadersModCore найден, программа рельефа "
                    + programTerrain);
        } catch (Throwable t) {
            available = false;
            VoxelLod.log().warn(
                    "Voxel LOD: ShadersModCore несовместим — совместимость с шейдерами выключена", t);
        }
    }

    private static boolean ready() {
        if (!inited) {
            init();
        }
        return available;
    }

    /** Ошибка во время работы: один раз предупреждаем и больше не трогаем мод. */
    private static void fail(Throwable t) {
        if (available) {
            available = false;
            VoxelLod.log().warn(
                    "Voxel LOD: ошибка обращения к ShadersModCore — совместимость с шейдерами выключена",
                    t);
        }
    }

    /** Активен ли шейдер-пак: класс есть, пак не None и мир сейчас рисуется. */
    static boolean active() {
        if (!ready()) {
            return false;
        }
        try {
            Object pack = fShaderPack.get(null);
            if (pack == null) {
                return false;
            }
            if (cPackNone != null && cPackNone.isInstance(pack)) {
                return false;
            }
            return fRenderingWorld.getBoolean(null);
        } catch (Throwable t) {
            fail(t);
            return false;
        }
    }

    /** Идёт теневой проход шейдеров. */
    static boolean shadowPass() {
        if (!ready()) {
            return false;
        }
        try {
            return fShadowPass.getBoolean(null);
        } catch (Throwable t) {
            fail(t);
            return false;
        }
    }

    /** Номер текущей шейдерной программы ({@code -1}, если неизвестен). */
    static int currentProgram() {
        if (!ready()) {
            return -1;
        }
        try {
            return fActiveProgram.getInt(null);
        } catch (Throwable t) {
            fail(t);
            return -1;
        }
    }

    /** Переключить шейдерную программу. */
    static void useProgram(int program) {
        if (!ready() || program < 0) {
            return;
        }
        try {
            mUseProgram.invoke(null, Integer.valueOf(program));
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Номер программы рельефа ({@code -1}, если шейдеров нет). */
    static int terrainProgram() {
        return ready() ? programTerrain : -1;
    }
}
