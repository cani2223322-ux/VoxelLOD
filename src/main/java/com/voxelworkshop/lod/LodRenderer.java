package com.voxelworkshop.lod;

import java.nio.FloatBuffer;
import java.util.List;

import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

import net.minecraftforge.client.event.EntityViewRenderEvent;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Отрисовка далёкого рельефа LOD.
 *
 * <p>Рисуем в событии тумана: {@code EntityRenderer.setupFog} вызывает его
 * после отрисовки неба и до отрисовки чанков. Там мы ставим свою проекцию с
 * большой дальностью и свой туман, рисуем display list'ы регионов, а затем
 * очищаем буфер глубины — обычный мир ложится поверх, как будто LOD и не было.</p>
 */
public final class LodRenderer {

    /** Уже рисовали в этом кадре: событие тумана приходит несколько раз. */
    private static boolean drawnThisFrame;

    /**
     * В этом кадре был хотя бы один видимый регион, то есть LOD в кадре есть.
     * Пока флаг поднят, ванильный туман переопределяется на каждом событии
     * тумана — даже если рисовали мы уже в предыдущем событии этого кадра.
     */
    private static boolean hadRegionsThisFrame;

    /** Отрисовка падала: до перезапуска больше не пробуем. */
    private static boolean broken;

    /** Сторона региона в блоках (меш — от угла региона). */
    private static final double REGION_BLOCKS = 512.0D;
    /** Ближняя плоскость своей проекции. */
    private static final float NEAR = 2.0F;
    /** Запас дальности LOD: 20% сверх радиуса. */
    private static final float FAR_SLACK = 1.2F;

    /** getSunBrightness ночью. */
    private static final float SUN_NIGHT = 0.2F;
    /** Размах getSunBrightness: от ночи до дня. */
    private static final float SUN_SPAN = 0.8F;
    /** Яркость LOD в глухую ночь (обычный мир ночью куда темнее неба). */
    private static final float AMBIENT_NIGHT = 0.06F;
    /** Прибавка яркости LOD от ночи к полному дню. */
    private static final float AMBIENT_SPAN = 0.94F;
    /** Доля прибавки яркости от настройки игры «Яркость» (gamma 0..1). */
    private static final float GAMMA_BOOST = 0.25F;

    /**
     * Матрица проекции (16 float) для {@code glGetFloat}/{@code glLoadMatrix}:
     * буфер один на всю отрисовку и переиспользуется каждый кадр, чтобы не
     * создавать мусор в куче и не грузить GC.
     */
    private static final FloatBuffer PROJ_BUF = BufferUtils.createFloatBuffer(16);
    /** Ambient-цвет освещения (4 float): тоже переиспользуется. */
    private static final FloatBuffer AMBIENT_BUF = BufferUtils.createFloatBuffer(4);

    private LodRenderer() {
    }

    /** Новый кадр: разрешаем одну отрисовку. Вызывается из начала кадра. */
    public static void newFrame() {
        drawnThisFrame = false;
        hadRegionsThisFrame = false;
    }

    /** Точка входа из {@code RenderFogEvent}. */
    public static void render(EntityViewRenderEvent.RenderFogEvent e) {
        if (broken || e == null || e.fogMode < 0) {
            // fogMode < 0 — туман неба: мир ещё не рисуется, LOD тут не место.
            return;
        }
        // VoxelLod.preInit сначала выставляет logger, потом читает config и только
        // затем регистрирует обработчики, поэтому null тут быть не может.
        LodConfig config = VoxelLod.config();
        if (!config.enabled) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null) {
            return;
        }
        if (!drawnThisFrame) {
            drawnThisFrame = true;
            // Список видимых регионов нужен только пока мы ещё не рисовали:
            // в пределах кадра состояние менеджера не меняется.
            List<LodRegion> regions = LodManager.INSTANCE.visible();
            if (!regions.isEmpty()) {
                hadRegionsThisFrame = true;
                try {
                    draw(e, config, mc.theWorld, regions);
                } catch (Throwable t) {
                    broken = true;
                    VoxelLod.log().error("Voxel LOD: отрисовка отключена до перезапуска", t);
                }
            }
        }
        // Событие приходит в самом конце setupFog, поэтому туман, выставленный
        // здесь, переопределит ванильный для рельефа, сущностей и облаков:
        // ближний мир и LOD получают один туман до far, пояса на стыке нет.
        // Переопределяем только если в этом кадре LOD есть (был хотя бы один
        // видимый регион) — иначе ванильный туман остаётся нетронутым.
        // Под водой и в лаве ванильный туман тоже не трогаем.
        if (!broken && hadRegionsThisFrame
                && (e.block == null || e.block.getMaterial() == Material.air)) {
            applyFog(config);
        }
    }

    /** Дальность LOD в блоках: радиус в чанках плюс запас. */
    private static float farDistance(LodConfig config) {
        return config.radiusChunks * 16 * FAR_SLACK;
    }

    /**
     * Ванильный туман на дальность LOD. Вызывается в конце каждого события
     * тумана, уже после восстановления нашего состояния ({@code glPopAttrib}),
     * и из {@link #paint} — самому LOD нужен тот же туман, что и обычному миру.
     */
    private static void applyFog(LodConfig config) {
        float far = farDistance(config);
        GL11.glFogi(GL11.GL_FOG_MODE, GL11.GL_LINEAR);
        GL11.glFogf(GL11.GL_FOG_START, far * config.fogStartFraction);
        GL11.glFogf(GL11.GL_FOG_END, far);
    }

    /**
     * Яркость LOD: следует за солнцем (0.2 ночью … 1.0 днём → 0.06 … 1.0),
     * плюс прибавка от настройки игры «Яркость» (gamma 0..1).
     */
    private static float ambientBrightness(World world, float pt) {
        float sun = world.getSunBrightness(pt);
        float t = MathHelper.clamp_float((sun - SUN_NIGHT) / SUN_SPAN, 0.0F, 1.0F);
        float b = AMBIENT_NIGHT + AMBIENT_SPAN * t;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.gameSettings != null) {
            float gamma = MathHelper.clamp_float(mc.gameSettings.gammaSetting, 0.0F, 1.0F);
            b = b + (1.0F - b) * GAMMA_BOOST * gamma;
            b = MathHelper.clamp_float(b, 0.0F, 1.0F);
        }
        return b;
    }

    /**
     * Кадр LOD: своя проекция, состояние, регионы; в {@code finally} стек
     * матриц и атрибутов восстанавливается, а глубина очищается.
     */
    private static void draw(EntityViewRenderEvent.RenderFogEvent e, LodConfig config,
            World world, List<LodRegion> regions) {
        Entity v = e.entity;
        float pt = (float) e.renderPartialTicks;
        double cx = v.lastTickPosX + (v.posX - v.lastTickPosX) * pt;
        double cy = v.lastTickPosY + (v.posY - v.lastTickPosY) * pt;
        double cz = v.lastTickPosZ + (v.posZ - v.lastTickPosZ) * pt;
        float far = farDistance(config);

        boolean projPushed = false;
        boolean modelPushed = false;
        boolean attribPushed = false;
        try {
            // Перспектива: берём ванильную (FOV и аспект) и меняем только near/far.
            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glPushMatrix();
            projPushed = true;
            FloatBuffer m = PROJ_BUF;
            m.clear();
            // glGetFloat пишет в буфер с текущей позиции и её не двигает, поэтому
            // элементы near/far правим по абсолютным индексам, а перед
            // glLoadMatrix возвращаем позицию в начало.
            GL11.glGetFloat(GL11.GL_PROJECTION_MATRIX, m);
            m.put(10, -(far + NEAR) / (far - NEAR));
            m.put(14, -2.0F * far * NEAR / (far - NEAR));
            m.rewind();
            GL11.glLoadMatrix(m);
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glPushMatrix();
            modelPushed = true;
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_FOG_BIT
                    | GL11.GL_LIGHTING_BIT | GL11.GL_DEPTH_BUFFER_BIT
                    | GL11.GL_CURRENT_BIT | GL11.GL_POLYGON_BIT);
            attribPushed = true;

            paint(config, world, pt, cx, cy, cz, regions);
        } finally {
            if (attribPushed) {
                GL11.glPopAttrib();
            }
            if (modelPushed) {
                GL11.glPopMatrix();
            }
            if (projPushed) {
                GL11.glMatrixMode(GL11.GL_PROJECTION);
                GL11.glPopMatrix();
                GL11.glMatrixMode(GL11.GL_MODELVIEW);
            }
            if (attribPushed) {
                // Дальний рельеф не должен загораживать обычный мир: чистим глубину.
                GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
            }
        }
    }

    /** Состояние, освещение, туман и сами регионы. Стек уже расставлен. */
    private static void paint(LodConfig config, World world, float pt,
            double cx, double cy, double cz, List<LodRegion> regions) {
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(true);
        GL11.glShadeModel(GL11.GL_SMOOTH);

        // Освещение по солнцу: нормалей в мешах нет, поэтому только ambient,
        // а цвет вершины берём из glColor через COLOR_MATERIAL.
        float b = ambientBrightness(world, pt);
        GL11.glEnable(GL11.GL_LIGHTING);
        for (int i = 0; i < 8; i++) {
            GL11.glDisable(GL11.GL_LIGHT0 + i);
        }
        // Цвет ambient — только в этот буфер; перед заполнением чистим,
        // после — flip(), чтобы LWJGL видел ровно четыре записанных float.
        AMBIENT_BUF.clear();
        AMBIENT_BUF.put(b);
        AMBIENT_BUF.put(b);
        AMBIENT_BUF.put(b);
        AMBIENT_BUF.put(1.0F);
        AMBIENT_BUF.flip();
        GL11.glLightModel(GL11.GL_LIGHT_MODEL_AMBIENT, AMBIENT_BUF);
        GL11.glEnable(GL11.GL_COLOR_MATERIAL);
        GL11.glColorMaterial(GL11.GL_FRONT_AND_BACK, GL11.GL_AMBIENT_AND_DIFFUSE);

        // Туман свой — тот же, что получает обычный мир: от fogStartFraction*far
        // до far; цвет тумана оставляем ванильный.
        GL11.glEnable(GL11.GL_FOG);
        applyFog(config);

        // Меш региона задан в координатах от его угла (512x512 блоков).
        for (int i = 0; i < regions.size(); i++) {
            LodRegion r = regions.get(i);
            GL11.glPushMatrix();
            GL11.glTranslated(r.rx * REGION_BLOCKS - cx, -cy, r.rz * REGION_BLOCKS - cz);
            GL11.glCallList(r.displayList);
            GL11.glPopMatrix();
        }
    }
}
