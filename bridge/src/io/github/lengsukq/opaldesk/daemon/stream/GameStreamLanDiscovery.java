package io.github.lengsukq.opaldesk.daemon.stream;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.InterfaceAddress;
import java.util.Enumeration;

/** LAN-only discovery; failure leaves explicit IP connection available. */
final class GameStreamLanDiscovery {
    private static volatile Endpoint lastGood;

    static final class Endpoint {
        final Inet4Address address;
        final int prefix;
        Endpoint(Inet4Address address,int prefix){this.address=address;this.prefix=prefix;}
    }

    static synchronized Endpoint selectEndpoint() throws Exception {
        Endpoint found;
        try { found = scan(); } catch (Exception transientFailure) { found = null; }
        if (found != null) {
            lastGood = found;
            return found;
        }
        // Enumeration can miss Wi-Fi briefly during roaming/CPU spikes; reuse a verified address.
        if (lastGood != null && isLocalLanAddress(lastGood.address, lastGood.prefix)) return lastGood;
        lastGood = null;
        return null;
    }

    private static Endpoint scan() throws Exception {
        Endpoint ethernet=null;
        Enumeration<NetworkInterface> nics=NetworkInterface.getNetworkInterfaces();
        while(nics!=null&&nics.hasMoreElements()){
            NetworkInterface nic=nics.nextElement();
            if(!nic.isUp()||nic.isLoopback()||nic.isVirtual())continue;
            String name=nic.getName();
            boolean wlan=name.startsWith("wlan")||name.startsWith("swlan");
            boolean eth=name.startsWith("eth")&&!NetworkInterfaceClassifier.isUsbTetheringInterface(name);
            if(!wlan&&!eth)continue;
            for(InterfaceAddress entry:nic.getInterfaceAddresses()){
                if(!(entry.getAddress() instanceof Inet4Address)||!entry.getAddress().isSiteLocalAddress()
                        ||entry.getNetworkPrefixLength()<8||entry.getNetworkPrefixLength()>32)continue;
                Endpoint endpoint=new Endpoint((Inet4Address)entry.getAddress(),entry.getNetworkPrefixLength());
                if(wlan)return endpoint;
                if(ethernet==null)ethernet=endpoint;
            }
        }
        return ethernet;
    }

    static boolean isLocalLanAddressWithRetry(Inet4Address addr,int prefix) throws InterruptedException {
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                if (isLocalLanAddress(addr, prefix)) return true;
            } catch (RuntimeException ignored) {
            }
            if (attempt < 3) Thread.sleep(200);
        }
        return false;
    }

    static boolean isLocalLanAddress(Inet4Address addr,int prefix){
        try{
            NetworkInterface nic=NetworkInterface.getByInetAddress(addr);
            if(nic==null||!nic.isUp()||nic.isLoopback()||nic.isVirtual())return false;
            String name=nic.getName();
            if(!name.startsWith("wlan")&&!name.startsWith("swlan")&&!name.startsWith("eth"))return false;
            for(InterfaceAddress entry:nic.getInterfaceAddresses())
                if(addr.equals(entry.getAddress())&&prefix==entry.getNetworkPrefixLength())return true;
        }catch(Exception ignored){}
        return false;
    }

}
