package com.voxelworkshop.lod.net;

import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;

import cpw.mods.fml.common.network.FMLEventChannel;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.internal.FMLProxyPacket;

/**
 * Обёртка над сетевым каналом мода: создание канала и отправка пакетов.
 *
 * <p>Канал создаётся один раз в {@link #init()} при инициализации мода
 * на общей стороне; до этого {@link #channel()} возвращает null.</p>
 */
public final class LodNetwork {

    /** Созданный канал; null до вызова {@link #init()}. */
    private static FMLEventChannel channel;

    /** Утилитарный класс: экземпляры не нужны. */
    private LodNetwork() {
    }

    /** Создаёт сетевой канал; повторный вызов ничего не делает. */
    public static synchronized void init() {
        if (channel == null) {
            channel = NetworkRegistry.INSTANCE.newEventDrivenChannel(LodProtocol.CHANNEL);
        }
    }

    /** Возвращает канал или null, если {@link #init()} ещё не вызывался. */
    public static FMLEventChannel channel() {
        return channel;
    }

    /** Отправляет буфер конкретному игроку; молча ничего не делает, если канала или игрока нет. */
    public static void sendTo(ByteBuf buf, EntityPlayerMP player) {
        FMLEventChannel ch = channel;
        if (ch == null || player == null || buf == null) {
            return;
        }
        ch.sendTo(new FMLProxyPacket(buf, LodProtocol.CHANNEL), player);
    }

    /** Отправляет буфер на сервер; без канала ничего не делает. */
    public static void sendToServer(ByteBuf buf) {
        FMLEventChannel ch = channel;
        if (ch == null || buf == null) {
            return;
        }
        ch.sendToServer(new FMLProxyPacket(buf, LodProtocol.CHANNEL));
    }
}
