package io.github.lengsukq.opaldesk.daemon.stream;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.security.SelfSignedCertGenerator;
import io.github.lengsukq.opaldesk.daemon.stream.gamestream.*;
import io.github.lengsukq.opaldesk.daemon.util.DaemonStorage;
import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import io.github.lengsukq.opaldesk.daemon.plugin.PluginCodeRuntime;
import io.github.lengsukq.opaldesk.daemon.plugin.sdk.MoonlightControlPlane;
import io.github.lengsukq.opaldesk.daemon.plugin.sdk.MoonlightSession;
import io.github.lengsukq.opaldesk.daemon.plugin.sdk.MoonlightDiscovery;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Explicitly enabled, private-LAN-only GameStream host. No listener when disabled. */
final class GameStreamHost implements MoonlightControlPlane.DesktopBackend, AutoCloseable {
    private final AndroidServices services;
    private final DaemonConfig config;
    private final Supplier<GameStreamDesktopResources> reserve;
    private final Supplier<Collection<Integer>> uids;
    private final Runnable changed;
    private final AtomicReference<MoonlightSession> active=new AtomicReference<>();
    private final LinkedHashSet<String> usedKeys=new LinkedHashSet<>();
    private MoonlightControlPlane server;
    private MoonlightDiscovery discovery;
    private java.util.concurrent.ScheduledExecutorService networkWatch;
    private Inet4Address bind;
    private volatile GameStreamEncoderCapabilities capabilities;
    private boolean permanentlyClosed;
    private boolean disabling;
    private volatile boolean enabled;

    GameStreamHost(AndroidServices services, DaemonConfig config,
            Supplier<GameStreamDesktopResources> reserve,Supplier<Collection<Integer>> uids,Runnable changed){
        this.services=services;this.config=config;this.reserve=reserve;this.uids=uids;this.changed=changed;
    }

    synchronized boolean enable(Inet4Address address,int prefix) throws Exception {
        if(permanentlyClosed||disabling||!address.isSiteLocalAddress())return false;
        if(enabled)return address.equals(bind);
        if(active.get()!=null||!GameStreamNativeLibrary.load())return false;
        capabilities=GameStreamEncoderCapabilities.detect();
        if(!capabilities.available())return false;
        var identity=SelfSignedCertGenerator.loadOrCreateGameStreamIdentity(
                new File(DaemonStorage.CONFIG,"gamestream_identity.p12"),"OpalDesk","OpalDeskGameStreamLocal".toCharArray());
        MoonlightControlPlane candidate=null;
        try{
            candidate=PluginCodeRuntime.moonlight().controlPlane(address,prefix,identity,
                    new File(DaemonStorage.CONFIG,"gamestream_pins"),this);
            bind=address;server=candidate;enabled=true;
            candidate.start();
            discovery=PluginCodeRuntime.moonlight().discovery(services.context,address);
            discovery.start();
            networkWatch=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{
                Thread t=new Thread(r,"OpalGameStreamLanWatch");t.setDaemon(true);return t;
            });
            final java.util.concurrent.ScheduledExecutorService watch = networkWatch;
            networkWatch.scheduleWithFixedDelay(()->{
                synchronized(this){if(!enabled || networkWatch != watch)return;}
                boolean lanOk;
                try {
                    lanOk = GameStreamLanDiscovery.isLocalLanAddressWithRetry(address, prefix);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if(!lanOk) {disable(watch);return;}
                synchronized(this){if(enabled && networkWatch == watch && discovery!=null)discovery.start();}
            },2,2,java.util.concurrent.TimeUnit.SECONDS);
            return true;
        }catch(Exception|LinkageError failure){
            enabled=false;server=null;bind=null;
            if(discovery!=null){discovery.close();discovery=null;}
            if(networkWatch!=null){networkWatch.shutdownNow();networkWatch=null;}
            if(candidate!=null)candidate.close();
            throw failure;
        }
    }

    boolean isEnabled(){return enabled;}
    boolean isPlaying(){var session=active.get();return session!=null&&session.isPlaying();}
    org.json.JSONObject stats() throws org.json.JSONException {
        var session=active.get();return session==null?new org.json.JSONObject():session.stats();
    }
    synchronized String bindAddress(){return bind==null?"":bind.getHostAddress();}
    synchronized boolean discovered(){return discovery!=null&&discovery.isRegistered();}
    @Override public boolean active(){return active.get()!=null;}
    @Override public int codecSupport(){var c=capabilities;return c==null?1:c.codecSupport();}
    @Override public int hevcPixels(){var c=capabilities;return c==null?0:c.hevcPixels();}
    GameStreamStreamConfig.Limits limits(){var c=capabilities;return c==null?GameStreamStreamConfig.Limits.p0():c.limits();}
    GameStreamDesktopResources.Geometry geometry(){var session=active.get();return session==null?null:session.geometry();}
    int displayId(){var g=geometry();return g==null?-1:g.displayId;}
    void syncAudioUids(){var session=active.get();if(session!=null)session.syncAudioUids();}
    synchronized MoonlightControlPlane.Request pending(){return server==null?null:server.pending();}
    synchronized boolean approve(String requestId,String pin)throws Exception{
        return enabled&&server!=null&&server.approve(requestId,pin);
    }
    synchronized boolean reject(String requestId){return server!=null&&server.reject(requestId);}
    synchronized java.util.Set<String> pins(){return server==null?java.util.Collections.emptySet():server.pins();}

    @Override public synchronized String launch(String peer,String fingerprint,byte[] key,int keyId)throws Exception{
        if(!enabled||active.get()!=null||server==null||!server.pins().contains(fingerprint))return null;
        InetAddress ip=InetAddress.getByName(peer);
        if(!(ip instanceof Inet4Address)||!ip.isSiteLocalAddress())return null;
        // Refuse nonce reuse for the lifetime of this daemon, including canceled launches.
        String digest=SelfSignedCertGenerator.sha256Hex(key);
        if(usedKeys.contains(digest)||usedKeys.size()>=4096)return null;
        var desktop=reserve.get();
        if(desktop==null)return null;
        usedKeys.add(digest);
        MoonlightSession session=null;
        try{
            session=PluginCodeRuntime.moonlight().createSession(fingerprint,desktop,services.context,bind,(Inet4Address)ip,
                    key,keyId,config.getCastAudioBitrate(),config.getAudioRouteMode()==BridgeProtocol.AUDIO_ROUTE_SPLIT_BY_APP,
                    uids,capabilities,this::ended);
            if(session==null)throw new IllegalStateException("Moonlight session unavailable");
            active.set(session);
            String url=session.open();
            changed.run();
            return url;
        }catch(Exception|LinkageError failure){
            if(session!=null){
                // The session's drain callback owns release once construction succeeded.
                // Never release the display while another close is still draining media.
                session.close();
            }else desktop.close();
            return null;
        }
    }

    private void ended(MoonlightSession session){
        if(active.compareAndSet(session,null))changed.run();
    }
    @Override public String resume(String peer,String fingerprint,byte[] key,int keyId)throws Exception{
        var old=active.get();
        if(old!=null){
            if(!old.fingerprint().equals(fingerprint))return null;
            // Reject a replay before disrupting the current desktop.
            synchronized(this){
                if(!enabled||server==null||!server.pins().contains(fingerprint)
                        ||usedKeys.contains(SelfSignedCertGenerator.sha256Hex(key)))return null;
            }
            old.close();
            if(!old.awaitDrained(3000))return null;
        }
        // Re-negotiate a fresh transport and key. Desktop preservation requires a separate
        // display/transport lifetime and is deliberately not claimed by this fallback.
        return launch(peer,fingerprint,key,keyId);
    }
    @Override public boolean cancel(String fingerprint){
        var session=active.get();
        if(session==null)return true;
        if(!session.fingerprint().equals(fingerprint))return false;
        session.close();return session.awaitDrained(3000);
    }
    boolean disconnect(){var session=active.get();if(session==null)return true;session.close();return session.awaitDrained(3000);}
    boolean revoke(String fingerprint)throws Exception{
        synchronized(this){if(server==null||!server.revoke(fingerprint))return false;}
        cancel(fingerprint);return true;
    }
    void disable(){ disable(null); }
    private void disable(java.util.concurrent.ScheduledExecutorService expectedWatch){
        MoonlightControlPlane old;
        MoonlightDiscovery oldDiscovery;
        java.util.concurrent.ScheduledExecutorService oldWatch;
        synchronized(this){
            if(disabling || (expectedWatch != null && networkWatch != expectedWatch))return;
            disabling=true;
            enabled=false;old=server;server=null;bind=null;
            oldDiscovery=discovery;discovery=null;oldWatch=networkWatch;networkWatch=null;
        }
        try{
            if(oldWatch!=null)oldWatch.shutdown();
            if(oldDiscovery!=null)oldDiscovery.close();
            if(old!=null)old.close();
            disconnect();
        }finally{
            synchronized(this){disabling=false;}
            changed.run();
        }
    }
    @Override public void close(){
        synchronized(this){permanentlyClosed=true;}
        disable();
    }
}
