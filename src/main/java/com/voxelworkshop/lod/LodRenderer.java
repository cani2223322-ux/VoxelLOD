package com.voxelworkshop.lod;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.List;

import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.entity.Entity;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;

import net.minecraftforge.client.event.EntityViewRenderEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

/**
 * Отрисовка далёкого рельефа LOD.
 *
 * <p>Без шейдеров рисуем в событии тумана: {@code EntityRenderer.setupFog}
 * вызывает его после отрисовки неба и до отрисовки чанков. Там мы ставим свою
 * проекцию с большой дальностью и свой туман, рисуем display list'ы регионов, а
 * затем очищаем буфер глубины — обычный мир ложится поверх, как будто LOD и не
 * было.</p>
 *
 * <p>С включённым шейдер-паком ShadersModCore мир рисуется в G-буфер, а глубину
 * читают composite-проходы шейдера: очистка превратила бы весь LOD в «небо», а
 * рисование до чанков — закрыло бы их собой. Поэтому в этом режиме LOD рисуется
 * в самом конце кадра ({@code RenderWorldLastEvent}), когда ванильный мир уже
 * записан в буфер глубины, и попадает в узкую полосу глубины за ним: обычный
 * мир остаётся впереди, LOD виден только по небу
 * (см. {@link #renderAfterWorld}).</p>
 */
public final class LodRenderer {

    /** Уже рисовали в этом кадре: событие тумана приходит несколько раз. */
    private static boolean drawnThisFrame;

    /** С шейдерами рисовали в конце кадра: свой флаг, событие тоже может прийти не раз. */
    private static boolean drawnAfterWorld;

    /**
     * В этом кадре был хотя бы один видимый регион, то есть LOD в кадре есть.
     * Пока флаг поднят, ванильный туман переопределяется на каждом событии
     * тумана — даже если рисовали мы уже в предыдущем событии этого кадра.
     */
    private static boolean hadRegionsThisFrame;

    /** Отрисовка падала: до перезапуска больше не пробуем. */
    private static boolean broken;

    /** Про шейдерный режим уже написали в лог — пишем один раз за запуск. */
    private static boolean shaderModeLogged;

    /** Белая текстура 1x1 для шейдера рельефа; создаётся при первом кадре. */
    private static int whiteTexture = -1;

    /** Сторона региона в блоках (меш — от угла региона). */
    private static final double REGION_BLOCKS = 512.0D;
    /** Ближняя плоскость своей проекции. */
    private static final float NEAR = 2.0F;
    /** Запас дальности LOD: 20% сверх радиуса. */
    private static final float FAR_SLACK = 1.2F;

    /**
     * Верхняя граница сжатого диапазона глубины: строго меньше 1, иначе
     * composite-проходы шейдера считают пиксель небом.
     */
    private static final double DEPTH_MAX = 0.9999999D;
    /** Вырожденная матрица проекции: просто кладём LOD в самый конец диапазона. */
    private static final double DEPTH_FALLBACK = 0.9999D;
    /** Начало полосы: 98% дальней плоскости ванильной проекции. */
    private static final double DEPTH_BEYOND_VANILLA = 0.98D;
    /** Минимальная ширина полосы: уже буфер глубины не различит. */
    private static final double DEPTH_MIN_BAND = 2.0E-6D;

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

    /** Новый кадр: разрешаем отрисовку в обоих путях. Вызывается из начала кадра. */
    public static void newFrame() {
        drawnThisFrame = false;
        drawnAfterWorld = false;
        hadRegionsThisFrame = false;
    }

    /** Точка входа из {@code RenderFogEvent} (без шейдеров; с шейдерами — только туман). */
    public static void render(EntityViewRenderEvent.RenderFogEvent e) {
        if (broken || e == null || e.fogMode < 0) {
            // fogMode < 0 — туман неба: мир ещё не рисуется, LOD тут не место.
            return;
        }
        // Теневой проход шейдеров: там они рисуют свою геометрию теней, наш LOD и
        // переопределённый туман только мешают — молча выходим, туман не трогаем.
        if (ShaderCompat.shadowPass()) {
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
                // С шейдерами здесь не рисуем: чанки ещё впереди, и LOD закрыл бы их
                // собой. Рисуем в конце кадра — см. renderAfterWorld. Флаг
                // hadRegionsThisFrame всё равно нужен для тумана ниже.
                if (!ShaderCompat.active() && e.entity != null) {
                    try {
                        draw(e.entity, (float) e.renderPartialTicks, config, mc.theWorld,
                                regions, false);
                    } catch (Throwable t) {
                        broken = true;
                        VoxelLod.log().error("Voxel LOD: отрисовка отключена до перезапуска", t);
                    }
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

    /**
     * Точка входа из {@code RenderWorldLastEvent}: отрисовка LOD с шейдерами.
     *
     * <p>К этому моменту ванильный мир уже записан в буфер глубины, поэтому LOD
     * с полосой глубины за ним (см. {@link #shaderDepthStart}) проходит тест
     * {@code GL_LEQUAL} только там, где глубина больше, — то есть по небу.
     * Обычные горы в пределах ванильной дальности всегда остаются впереди.</p>
     *
     * <p>Без шейдеров событие ничего не делает: там LOD рисуется раньше, в
     * событии тумана.</p>
     */
    public static void renderAfterWorld(RenderWorldLastEvent e) {
        if (broken || e == null) {
            return;
        }
        // Теневой проход — не наш кадр; без шейдеров есть путь через туман.
        if (ShaderCompat.shadowPass() || !ShaderCompat.active()) {
            return;
        }
        // VoxelLod.preInit сначала выставляет logger, потом читает config и только
        // затем регистрирует обработчики, поэтому null тут быть не может.
        LodConfig config = VoxelLod.config();
        if (!config.enabled) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.renderViewEntity == null) {
            return;
        }
        if (drawnAfterWorld) {
            return;
        }
        drawnAfterWorld = true;
        List<LodRegion> regions = LodManager.INSTANCE.visible();
        if (regions.isEmpty()) {
            return;
        }
        try {
            draw(mc.renderViewEntity, e.partialTicks, config, mc.theWorld, regions, true);
        } catch (Throwable t) {
            broken = true;
            VoxelLod.log().error("Voxel LOD: отрисовка отключена до перезапуска", t);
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
     * Глубина окна, которую получила бы точка на расстоянии {@code z} блоков в
     * ванильной проекции, или {@code NaN}, если матрица вырождена.
     *
     * <p>Для стандартной gluPerspective {@code m10 = -(f+n)/(f-n)} и
     * {@code m14 = -2fn/(f-n)}, при этом {@code ndc(z) = -m10 + m14/z}
     * (z — расстояние впереди камеры), а глубина окна — {@code (ndc + 1) / 2}.</p>
     *
     * @param m10 элемент [2][2] ванильной матрицы проекции (до правки near/far)
     * @param m14 элемент [2][3] ванильной матрицы проекции (до правки near/far)
     * @param z расстояние в блоках
     */
    private static double vanillaDepth(float m10, float m14, double z) {
        if (z <= 0.0D) {
            return Double.NaN;
        }
        double ndc = -m10 + (double) m14 / z;
        return (ndc + 1.0D) * 0.5D;
    }

    /**
     * Начало полосы глубины LOD в шейдерном режиме: за самой дальней точкой
     * ванильного мира.
     *
     * <p>Дальняя плоскость ванильной матрицы — {@code f = m14 / (m10 + 1)}.
     * Берём точку на 98% этой дальности и считаем её глубину окна: она заведомо
     * больше глубины любой ванильной геометрии, поэтому с тестом
     * {@code GL_LEQUAL} LOD проходит только по небу (там глубина 1.0).</p>
     */
    private static double shaderDepthStart(float m10, float m14) {
        double k = (double) m10 + 1.0D;
        if ((m10 == 0.0F && m14 == 0.0F) || k == 0.0D) {
            return DEPTH_FALLBACK;
        }
        double far = (double) m14 / k;
        if (Double.isNaN(far) || Double.isInfinite(far) || far <= 0.0D) {
            return DEPTH_FALLBACK;
        }
        double d0 = vanillaDepth(m10, m14, far * DEPTH_BEYOND_VANILLA);
        if (Double.isNaN(d0) || Double.isInfinite(d0)) {
            return DEPTH_FALLBACK;
        }
        if (d0 < 0.0D) {
            d0 = 0.0D;
        }
        // Полоса не должна схлопнуться в точку: оставляем буферу глубины зазор.
        double max = DEPTH_MAX - DEPTH_MIN_BAND;
        return d0 > max ? max : d0;
    }

    /** Один раз за запуск сообщаем, что включён режим совместимости с шейдерами. */
    private static void logShaderModeOnce(int program, double d0) {
        if (shaderModeLogged) {
            return;
        }
        shaderModeLogged = true;
        VoxelLod.log().info("Voxel LOD: шейдеры ShadersModCore — включён совместимый режим"
                + " (программа " + program + ", глубина " + d0 + ".." + DEPTH_MAX
                + ", отрисовка в конце кадра)");
    }

    /**
     * Кадр LOD: своя проекция, состояние, регионы; в {@code finally} стек
     * матриц и атрибутов восстанавливается, а глубина очищается.
     *
     * <p>С шейдерами глубина не чистится (LOD стал бы «небом» в G-буфере): она
     * сжимается в полосу за ванильным миром, а рисование идёт программой
     * рельефа.</p>
     *
     * @param viewer камера: от неё считаются координаты мешей
     * @param partialTicks доля текущего тика для интерполяции позиции камеры
     * @param shaders рисовать шейдерным путём (режим совместимости включён)
     */
    private static void draw(Entity viewer, float partialTicks, LodConfig config,
            World world, List<LodRegion> regions, boolean shaders) {
        float pt = partialTicks;
        double cx = viewer.lastTickPosX + (viewer.posX - viewer.lastTickPosX) * pt;
        double cy = viewer.lastTickPosY + (viewer.posY - viewer.lastTickPosY) * pt;
        double cz = viewer.lastTickPosZ + (viewer.posZ - viewer.lastTickPosZ) * pt;
        float far = farDistance(config);

        boolean projPushed = false;
        boolean modelPushed = false;
        boolean attribPushed = false;
        boolean depthRangeSet = false;
        boolean programSet = false;
        int prevProgram = -1;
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
            // near/far ванильной матрицы нужны до перезаписи: по ним считаем, где
            // в буфере глубины оказалась бы дальность обычного мира.
            float vanillaM10 = m.get(10);
            float vanillaM14 = m.get(14);
            m.put(10, -(far + NEAR) / (far - NEAR));
            m.put(14, -2.0F * far * NEAR / (far - NEAR));
            m.rewind();
            GL11.glLoadMatrix(m);
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glPushMatrix();
            modelPushed = true;
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_FOG_BIT
                    | GL11.GL_LIGHTING_BIT | GL11.GL_DEPTH_BUFFER_BIT
                    | GL11.GL_CURRENT_BIT | GL11.GL_POLYGON_BIT
                    // С шейдерами трогаем привязку текстур в paint.
                    | (shaders ? GL11.GL_TEXTURE_BIT : 0));
            attribPushed = true;

            if (shaders) {
                // Начало полосы — за ванильным миром: он уже в буфере глубины
                // (рендер идёт в конце кадра), поэтому LOD пройдёт тест GL_LEQUAL
                // только по небу. Конец полосы строго меньше 1, чтобы
                // composite-проходы не сочли LOD небом.
                double d0 = shaderDepthStart(vanillaM10, vanillaM14);
                depthRangeSet = true;
                GL11.glDepthRange(d0, DEPTH_MAX);
                int terrain = ShaderCompat.terrainProgram();
                if (terrain >= 0) {
                    // Активной может быть чужая программа — нам нужен рельеф.
                    prevProgram = ShaderCompat.currentProgram();
                    ShaderCompat.useProgram(terrain);
                    programSet = true;
                }
                logShaderModeOnce(terrain, d0);
            }

            paint(config, world, pt, cx, cy, cz, regions, shaders);
        } finally {
            if (programSet) {
                // Программа, активная до нас, должна вернуться на место.
                ShaderCompat.useProgram(prevProgram);
            }
            if (depthRangeSet) {
                GL11.glDepthRange(0.0D, 1.0D);
            }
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
            if (attribPushed && !shaders) {
                // Дальний рельеф не должен загораживать обычный мир: чистим глубину.
                // С шейдерами чистить нельзя — composite прочитал бы LOD как небо.
                GL11.glClear(GL11.GL_DEPTH_BUFFER_BIT);
            }
        }
    }

    /** Состояние, освещение, туман и сами регионы. Стек уже расставлен. */
    private static void paint(LodConfig config, World world, float pt,
            double cx, double cy, double cz, List<LodRegion> regions, boolean shaders) {
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_ALPHA_TEST);
        GL11.glEnable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(true);
        GL11.glShadeModel(GL11.GL_SMOOTH);

        if (shaders) {
            // Шейдер освещает сам: фиксированный конвейер не настраиваем, только
            // выставляем атрибуты вершины, которых ждёт программа рельефа.
            int prevTex = shaderAttributes();
            try {
                drawRegions(config, cx, cy, cz, regions);
            } finally {
                restoreShaderAttributes(prevTex);
            }
            return;
        }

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

        drawRegions(config, cx, cy, cz, regions);
    }

    /** Туман и сами регионы — общая часть обоих путей. */
    private static void drawRegions(LodConfig config, double cx, double cy, double cz,
            List<LodRegion> regions) {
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

    /**
     * Атрибуты вершины для шейдера рельефа: в мешах есть только позиция и цвет,
     * поэтому нормаль постоянная (вверх), текстурные координаты — центр белой
     * текстуры, лайтмапа — полный свет неба (тени и ночь доделает шейдер).
     *
     * @return прежняя привязка текстуры в unit 0 — её надо вернуть
     */
    private static int shaderAttributes() {
        // Всё это состояние unit 0: с ним работает ванильный мир.
        OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glEnable(GL11.GL_TEXTURE_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, whiteTexture());
        GL11.glTexCoord2f(0.5F, 0.5F);
        GL11.glNormal3f(0.0F, 1.0F, 0.0F);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240.0F, 240.0F);
        return prevTex;
    }

    /** Возвращаем привязку текстуры в unit 0 (он же активный, как в ванили). */
    private static void restoreShaderAttributes(int prevTex) {
        OpenGlHelper.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
    }

    /** Белая текстура 1x1: цвет LOD уже в вершинах, текстура нужна как заглушка. */
    private static int whiteTexture() {
        if (whiteTexture < 0) {
            whiteTexture = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, whiteTexture);
            ByteBuffer px = BufferUtils.createByteBuffer(4);
            for (int i = 0; i < 4; i++) {
                px.put((byte) 0xFF);
            }
            px.flip();
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, 1, 1, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, px);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_CLAMP);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_CLAMP);
        }
        return whiteTexture;
    }
}
