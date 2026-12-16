package us.potatoboy.timeoutout.test;

import com.mojang.authlib.GameProfile;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.local.LocalChannel;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.EventLoopGroupHolder;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.ServerConnectionListener;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import net.minecraft.util.Util;
import us.potatoboy.timeoutout.TimeOutOut;
import us.potatoboy.timeoutout.TimeOutOutConfig;

public class TimeoutTest implements FabricClientGameTest {
    @Override
    public void runTest(ClientGameTestContext context) {
        TimeOutOutConfig config = TimeOutOut.getConfig();
        int read = config.readTimeoutSeconds;
        long login = config.loginTimeoutTicks;
        long keepAlive = config.keepAlivePacketIntervalSeconds;
        try (TestSingleplayerContext world = context.worldBuilder().create()) {
            world.getServer().runOnServer(server -> {
                try {
                    TimeOutOutConfig defaults = new TimeOutOutConfig();
                    check(defaults.readTimeoutSeconds == 120 && defaults.loginTimeoutTicks == 2400
                            && defaults.keepAlivePacketIntervalSeconds == 15, "config defaults");
                    for (int scenario = 0; scenario < 2; scenario++) {
                        config.readTimeoutSeconds = scenario == 0 ? defaults.readTimeoutSeconds : 73;
                        config.loginTimeoutTicks = scenario == 0 ? defaults.loginTimeoutTicks : 43;
                        config.keepAlivePacketIntervalSeconds = scenario == 0 ? defaults.keepAlivePacketIntervalSeconds : 37;
                        testReadTimeout(server, config.readTimeoutSeconds);
                        testLogin(server, config.loginTimeoutTicks);
                        testKeepAlive(server, config.keepAlivePacketIntervalSeconds);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    config.readTimeoutSeconds = read;
                    config.loginTimeoutTicks = login;
                    config.keepAlivePacketIntervalSeconds = keepAlive;
                }
            });
            world.getConnection().waitForChunksRender();
            context.takeScreenshot("timeout-tests-passed");
        }
    }

    private static Object field(Class<?> owner, Object instance, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static void set(Class<?> owner, Object instance, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(instance, value);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        System.out.println("TIMEOUTOUT PASS: " + message);
    }

    private static void checkPipeline(Channel channel, int expected, String side) {
        ReadTimeoutHandler handler = (ReadTimeoutHandler) channel.pipeline().get("timeout");
        check(handler != null && handler.getReaderIdleTimeInMillis() == expected * 1000L,
                side + " read timeout = " + expected + " seconds");
    }

    @SuppressWarnings("unchecked")
    private static void testReadTimeout(MinecraftServer server, int seconds) throws Exception {
        ServerConnectionListener listener = new ServerConnectionListener(server);
        Channel client = null;
        Connection accepted = null;
        try {
            listener.startTcpServerListener(InetAddress.getLoopbackAddress(), 0);
            List<ChannelFuture> bindings = (List<ChannelFuture>) field(ServerConnectionListener.class, listener, "channels");
            InetSocketAddress address = (InetSocketAddress) bindings.getFirst().channel().localAddress();
            client = Connection.connect(address, EventLoopGroupHolder.remote(false),
                    new Connection(PacketFlow.CLIENTBOUND)).syncUninterruptibly().channel();
            Queue<Connection> pending = (Queue<Connection>) field(ServerConnectionListener.class, listener, "pendingConnections");
            long deadline = System.nanoTime() + 5_000_000_000L;
            while ((accepted = pending.peek()) == null && System.nanoTime() < deadline) Thread.sleep(1);
            if (accepted == null) throw new AssertionError("TCP server did not accept connection");
            Channel serverChannel;
            while ((serverChannel = (Channel) field(Connection.class, accepted, "channel")) == null
                    && System.nanoTime() < deadline) Thread.sleep(1);
            checkPipeline(client, seconds, "client TCP");
            checkPipeline(serverChannel, seconds, "server TCP");
            LocalChannel wrapped = new LocalChannel();
            try {
                Connection.fromChannel(wrapped, PacketFlow.CLIENTBOUND, null);
                checkPipeline(wrapped, seconds, "fromChannel");
            } finally {
                wrapped.close().syncUninterruptibly();
            }
        } finally {
            if (client != null) client.close().syncUninterruptibly();
            if (accepted != null) {
                Channel channel = (Channel) field(Connection.class, accepted, "channel");
                if (channel != null) channel.close().syncUninterruptibly();
            }
            listener.stop();
        }
    }

    private static void testLogin(MinecraftServer server, long ticks) throws Exception {
        // Advance the real listener's counter instead of waiting two minutes.
        LoginProbe probe = new LoginProbe(server);
        if (ticks > 601) {
            set(ServerLoginPacketListenerImpl.class, probe, "tick", 600);
            probe.tick();
            check(probe.reason == null, "login survives vanilla 600 tick limit");
        }
        set(ServerLoginPacketListenerImpl.class, probe, "tick", (int) ticks - 2);
        probe.tick();
        check(probe.reason == null, "login stays connected before " + ticks + " ticks");
        probe.tick();
        check(Component.translatable("multiplayer.disconnect.slow_login").equals(probe.reason),
                "login disconnects at " + ticks + " ticks");
    }

    private static void testKeepAlive(MinecraftServer server, long seconds) throws Exception {
        // Use the real keep-alive method with controlled elapsed time and recorded I/O.
        KeepAliveProbe probe = new KeepAliveProbe(server);
        set(ServerCommonPacketListenerImpl.class, probe, "keepAliveTime", Util.getMillis() - (seconds * 1000 - 2000));
        probe.runKeepAlive();
        check(probe.packets == 0 && probe.reason == null, "keep-alive waits before " + seconds + " seconds");
        set(ServerCommonPacketListenerImpl.class, probe, "keepAliveTime", Util.getMillis() - seconds * 1000 - 1);
        probe.runKeepAlive();
        check(probe.packets == 1 && probe.reason == null, "keep-alive sends after " + seconds + " seconds");
        set(ServerCommonPacketListenerImpl.class, probe, "keepAliveTime", Util.getMillis() - seconds * 1000 - 1);
        probe.runKeepAlive();
        check(Component.translatable("disconnect.timeout").equals(probe.reason),
                "unanswered keep-alive disconnects after " + seconds + " seconds");
    }

    private static class LoginProbe extends ServerLoginPacketListenerImpl {
        private Component reason;

        LoginProbe(MinecraftServer server) {
            super(server, new Connection(PacketFlow.SERVERBOUND), false);
        }

        @Override
        public void disconnect(Component reason) { this.reason = reason; }
    }

    private static class KeepAliveProbe extends ServerConfigurationPacketListenerImpl {
        private int packets;
        private Component reason;

        KeepAliveProbe(MinecraftServer server) {
            super(server, new Connection(PacketFlow.SERVERBOUND), CommonListenerCookie.createInitial(
                    new GameProfile(UUID.fromString("b7333e9a-363c-4843-96db-a5e436a278f5"), "TimeoutProbe"), false));
        }

        void runKeepAlive() { keepConnectionAlive(); }

        @Override
        public void send(Packet<?> packet) {
            if (packet instanceof ClientboundKeepAlivePacket) packets++;
        }

        @Override
        public void disconnect(Component reason) { this.reason = reason; }
    }
}
