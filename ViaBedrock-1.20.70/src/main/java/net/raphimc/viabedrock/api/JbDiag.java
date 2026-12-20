package net.raphimc.viabedrock.api;

import com.viaversion.viaversion.api.connection.ProtocolInfo;
import com.viaversion.viaversion.api.connection.UserConnection;
import io.netty.channel.Channel;
import net.raphimc.viabedrock.ViaBedrock;
import net.raphimc.viabedrock.api.protocol.BedrockBaseProtocol;
import net.raphimc.viabedrock.protocol.BedrockProtocol;
import net.raphimc.viabedrock.protocol.storage.GameSessionStorage;

import java.security.CodeSource;
import java.util.logging.Level;
import java.util.stream.Collectors;

public final class JbDiag {

    private JbDiag() {}

    public static void log(final String msg) {
        log(msg, null);
    }

    public static void log(final String msg, final Throwable t) {
        ViaBedrock.getPlatform().getLogger().log(Level.INFO, "[JB-DIAG] " + msg, t);
    }

    public static String id(final Object o) {
        return o == null ? "null" : o.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(o));
    }

    public static String where(final Class<?> c) {
        final CodeSource cs = c.getProtectionDomain().getCodeSource();
        return c.getName() + " loader=" + c.getClassLoader() + " src=" + (cs == null ? "?" : cs.getLocation());
    }

    public static String snapshot(final UserConnection user) {
        final ProtocolInfo info = user.getProtocolInfo();
        final Channel ch = user.getChannel();
        return "user=" + id(user)
                + " clientState=" + info.getClientState() + " serverState=" + info.getServerState()
                + " clientVer=" + info.protocolVersion() + " serverVer=" + info.serverProtocolVersion()
                + " pipes=" + info.getPipeline().pipes().stream().map(p -> p.getClass().getSimpleName()).collect(Collectors.toList())
                + " hasBedrockBase=" + info.getPipeline().contains(BedrockBaseProtocol.class)
                + " hasBedrockProtocol=" + info.getPipeline().contains(BedrockProtocol.class)
                + " hasGameSession=" + user.has(GameSessionStorage.class)
                + " channelOpen=" + (ch != null && ch.isOpen())
                + " stored=" + user.getStoredObjects().keySet().stream().map(Class::getSimpleName).collect(Collectors.toList());
    }
}
