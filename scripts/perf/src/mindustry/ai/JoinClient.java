package mindustry.ai;

import arc.*;
import arc.backend.headless.*;
import arc.files.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.*;
import mindustry.core.*;
import mindustry.core.GameState.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.net.*;
import mindustry.net.Packets.*;
import mindustry.ui.*;
import mindustry.ui.fragments.*;

import java.util.zip.*;

import static mindustry.Vars.*;

/**
 * Headless client: {@code JoinClient <host> <port> <version sent> <seconds> [worlds]}. Joins, loads the world, handles
 * snapshots, asks for /sync once and waits until it got the world [worlds] times (default 2: join and /sync).
 * Compiled against one server jar it runs on the classes of another, so it checks old clients on a new server.
 * Exit: 0 ok, 2 not all worlds arrived, 3 an exception while reading a packet.
 */
public class JoinClient implements ApplicationListener{
    static String host;
    static int port, version, seconds, wanted;
    ObjectIntMap<String> got = new ObjectIntMap<>();
    int worlds, errors;
    boolean asked;
    long loadedAt, started = Time.millis();

    public static void main(String[] args){
        host = args[0];
        port = Integer.parseInt(args[1]);
        version = Integer.parseInt(args[2]);
        seconds = Integer.parseInt(args[3]);
        wanted = args.length > 4 ? Integer.parseInt(args[4]) : 2;
        new HeadlessApplication(new JoinClient(), 1f / 60f, t -> {
            t.printStackTrace();
            System.exit(1);
        });
    }

    @Override
    public void init(){
        long pid = ProcessHandle.current().pid();
        Fi data = new Fi("joindata/" + pid);
        data.deleteDirectory();
        Core.settings.setDataDirectory(data);
        headless = true;
        Vars.loadSettings();
        Vars.init();
        UI.loadColors();
        Fonts.loadContentIconsHeadless();
        content.createBaseContent();
        content.createModContent();
        content.init();
        bases.load();
        net = new mindustry.net.Net(new ArcNetProvider());
        logic = new Logic();
        netServer = new NetServer();
        Version.init();
        System.out.println("client build " + Version.build + "." + Version.revision + ", sends " + version);
        netClient = new NetClient();
        logic.init();
        //Net touches ui.loadfrag for every stream chunk; an instance without a scene is enough
        try{
            var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            var unsafe = (sun.misc.Unsafe)field.get(null);
            ui = (UI)unsafe.allocateInstance(UI.class);
            ui.loadfrag = (LoadingFragment)unsafe.allocateInstance(QuietLoad.class);
        }catch(Exception e){
            throw new RuntimeException(e);
        }
        player = Player.create();
        player.name = "join" + pid;

        net.handleClient(Connect.class, p -> {
            try{
                var field = Class.forName("mindustryX.features.LogicExt").getDeclaredField("mockProtocol");
                field.setAccessible(true);
                field.setInt(null, version);
            }catch(ReflectiveOperationException e){
                e.printStackTrace();
            }
            ConnectPacket packet = new ConnectPacket();
            packet.name = player.name;
            packet.locale = "en";
            packet.mods = new Seq<>();
            packet.versionType = "official";
            packet.color = 0xffffffff;
            packet.version = version;
            byte[] uuid = new byte[8], usid = new byte[8];
            new Rand(pid).nextBytes(uuid);
            new Rand(pid + 1).nextBytes(usid);
            packet.uuid = new String(Base64Coder.encode(uuid));
            packet.usid = new String(Base64Coder.encode(usid));
            net.send(packet, true);
        });
        net.handleClient(Disconnect.class, p -> {
            System.out.println("DISCONNECTED " + p.reason + " after " + (Time.millis() - started) + " ms");
            finish();
        });
        net.handleClient(KickCallPacket.class, p -> System.out.println("KICK text: " + p.reason));
        net.handleClient(KickCallPacket2.class, p -> System.out.println("KICK reason: " + p.reason));
        count(StateSnapshotCallPacket.class);
        count(EntitySnapshotCallPacket.class);
        count(BlockSnapshotCallPacket.class);
        net.handleClient(WorldStream.class, d -> {
            int size = d.stream.available();
            //to the end, so that the checksum of the zlib stream is checked too
            try(var in = new InflaterInputStream(d.stream)){
                NetworkIO.loadWorld(new java.io.ByteArrayInputStream(in.readAllBytes()));
            }catch(java.io.IOException e){
                errors++;
                e.printStackTrace();
                return;
            }
            state.set(State.playing);
            net.setClientLoaded(true);
            worlds++;
            loadedAt = Time.millis();
            System.out.println("WORLD " + worlds + " LOADED " + size + " B " + world.width() + "x" + world.height() + " builds=" + Groups.build.size() + " wave=" + state.wave + " map=" + state.map.name());
            Call.connectConfirm();
        });
        net.connect(host, port, () -> System.out.println("tcp connected"));
    }

    /** Counts the packet, then handles it as the game would. */
    <T extends Packet> void count(Class<T> type){
        net.handleClient(type, p -> {
            got.increment(type.getSimpleName().replace("CallPacket", ""));
            try{
                p.handleClient();
            }catch(Throwable e){
                if(errors++ < 3) e.printStackTrace();
            }
        });
    }

    @Override
    public void update(){
        if(worlds > 0 && !asked && Time.timeSinceMillis(loadedAt) > 3000){
            asked = true;
            Call.sendChatMessage("/sync");
        }
        if(worlds >= wanted && Time.timeSinceMillis(loadedAt) > seconds * 1000L){
            System.out.println("OK players=" + Groups.player.size() + " units=" + Groups.unit.size() + " builds=" + Groups.build.size() + " wave=" + state.wave + " errors=" + errors + " connected=" + net.client() + " packets=" + got);
            net.disconnect();
            finish();
        }else if(Time.timeSinceMillis(started) > 90_000){
            System.out.println("TIMEOUT, worlds " + worlds + " of " + wanted);
            finish();
        }
    }

    void finish(){
        System.exit(errors > 0 ? 3 : worlds >= wanted ? 0 : 2);
    }

    static class QuietLoad extends LoadingFragment{
        @Override
        public boolean showingProgress(){
            return false;
        }
    }
}
