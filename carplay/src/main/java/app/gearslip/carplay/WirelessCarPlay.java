/* SPDX-License-Identifier: GPL-3.0-only
 * Wireless setup translated from DroidCar, commit
 * 1325ea70bff4a7027f425f157414e92d09fa63e6, bt/Iap2BluetoothServer.kt,
 * net/WifiCarPlayConnector.kt and net/CarPlayCtrlAdvertiser.kt.
 * Uses public Android APIs, explicit selected peer and system Wi-Fi consent.
 */
package app.gearslip.carplay;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Owns Bluetooth/iAP2 -> app-scoped Wi-Fi -> Bonjour/control-invite setup. */
@SuppressLint("MissingPermission")
public final class WirelessCarPlay implements Closeable {
    public interface Listener {
        void onStatus(String message);
        void onReady(Receiver receiver);
        void onError(String message);
        default void onNetworkLost() {}
    }
    public static final class Receiver {
        public final String host, sourceVersion;
        public final int port;
        public final byte[] publicKey;
        public final boolean legacy;
        public final Network network;
        Receiver(String host, int port, byte[] key, String version, boolean legacy) {
            this(host, port, key, version, legacy, null);
        }
        Receiver(String host, int port, byte[] key, String version, boolean legacy, Network network) {
            this.host = host; this.port = port; this.publicKey = key == null ? null : key.clone();
            this.sourceVersion = version; this.legacy = legacy;
            this.network = network;
        }
    }
    private static final UUID PHONE = UUID.fromString("00000000-deca-fade-deca-deafdecacafe");
    private static final UUID ACCESSORY = UUID.fromString("00000000-deca-fade-deca-deafdecacaff");
    private static final UUID SECOND = UUID.fromString("02030302-1d19-415f-86f2-22a2106a0a77");
    private static final UUID CARPLAY = UUID.fromString("2d8d2466-e14d-451c-88bc-7301abea291a");
    private final Context context;
    private final Listener listener;
    private final String targetAddress, localAddress;
    private final BluetoothAdapter adapter;
    private final ConnectivityManager connectivity;
    private final NsdManager nsd;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean delivered = new AtomicBoolean();
    private final AtomicBoolean everDelivered = new AtomicBoolean();
    private final ScheduledExecutorService tasks = Executors.newScheduledThreadPool(3, r -> {
        Thread t = new Thread(r, "carplay-wireless"); t.setDaemon(true); return t;
    });
    private final CallbackDispatcher callbacks = new CallbackDispatcher(tasks,
            error -> fail("Discovery callback failed: " + error.getClass().getSimpleName() + ": " + error.getMessage()));
    private final List<BluetoothServerSocket> listeners = new ArrayList<>();
    private volatile BluetoothSocket activeSocket, dialingSocket;
    private boolean activeOutbound;
    private volatile Iap2WirelessSession iap2;
    private volatile Network network;
    private volatile LinkProperties linkProperties;
    private volatile int networkEpoch;
    private volatile ConnectivityManager.NetworkCallback networkCallback;
    private volatile ConnectivityManager.NetworkCallback defaultObserver;
    private volatile NsdManager.RegistrationListener registration;
    private volatile NsdManager.DiscoveryListener discovery;
    private volatile ServerSocket controlServer;
    private volatile WifiManager.MulticastLock multicast;
    private volatile Receiver candidate;
    private Boolean advertisedHap;
    private byte[] advertisedKey;
    private boolean metadataWaitStarted, metadataWaitExpired;
    private volatile boolean invited;
    private volatile String requestedSsid;
    private Iap2WirelessSession.WifiConfig requestedConfig;

    public WirelessCarPlay(Context context, String targetAddress, String localAddress, Listener listener) {
        this.context = context.getApplicationContext(); this.listener = listener;
        if (!BluetoothAdapter.checkBluetoothAddress(targetAddress) ||
                !BluetoothAdapter.checkBluetoothAddress(localAddress) ||
                "02:00:00:00:00:00".equals(localAddress))
            throw new IllegalArgumentException("Select the stereo and enter this phone's actual Bluetooth address");
        this.targetAddress = targetAddress; this.localAddress = localAddress;
        BluetoothManager manager = this.context.getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        connectivity = this.context.getSystemService(ConnectivityManager.class);
        nsd = this.context.getSystemService(NsdManager.class);
    }

    public void start() throws IOException {
        if (closed.get()) throw new IOException("Wireless setup stopped");
        if (adapter == null || !adapter.isEnabled()) throw new IOException("Turn Bluetooth on and pair the stereo in Android Settings");
        BluetoothDevice device = adapter.getRemoteDevice(targetAddress);
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) throw new IOException("Pair the selected stereo in Android Bluetooth Settings first");
        defaultObserver = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network route) {
                status("Default Internet route=" + route + "; stereo route=" + network + " (tracked separately)");
            }
            @Override public void onLost(Network route) {
                status("Default Internet route " + route + " lost; stereo route=" + network);
            }
        };
        try { connectivity.registerDefaultNetworkCallback(defaultObserver); }
        catch (RuntimeException error) { defaultObserver = null; status("Default-route diagnostics unavailable"); }
        publishBluetooth("Wireless iAP", PHONE, true);
        // Extra advertised services let receivers recognize this as a CarPlay phone.
        try { publishBluetooth("Wireless iAP v2", SECOND, true); }
        catch (IOException ignored) { status("Primary iAP service ready; second service unavailable"); }
        try { publishBluetooth("CarPlay", CARPLAY, false); }
        catch (IOException ignored) { status("Primary iAP service ready; CarPlay marker unavailable"); }
        status("Bluetooth ready. Select this phone for CarPlay on the stereo");
        tasks.schedule(() -> dial(device), 5, TimeUnit.SECONDS);
        tasks.schedule(() -> {
            if (!closed.get() && !everDelivered.get()) fail("Wireless setup timed out; check the stereo's CarPlay pairing screen");
        }, 120, TimeUnit.SECONDS);
    }

    private void publishBluetooth(String name, UUID uuid, boolean session) throws IOException {
        BluetoothServerSocket server = adapter.listenUsingRfcommWithServiceRecord(name, uuid);
        synchronized (listeners) {
            if (closed.get()) { server.close(); return; }
            listeners.add(server);
        }
        daemon("carplay-bt-listen", () -> {
            while (!closed.get()) {
                try {
                    BluetoothSocket socket = server.accept();
                    if (!session || !targetAddress.equals(socket.getRemoteDevice().getAddress())) socket.close();
                    else accept(socket, false);
                } catch (IOException | SecurityException error) {
                    if (!closed.get()) status("Bluetooth listener ended: " + error.getClass().getSimpleName());
                    return;
                }
            }
        });
    }

    private void dial(BluetoothDevice device) {
        if (closed.get() || activeSocket != null) return;
        BluetoothSocket socket = null;
        try {
            adapter.cancelDiscovery();
            socket = device.createRfcommSocketToServiceRecord(ACCESSORY);
            dialingSocket = socket;
            BluetoothSocket pending = socket;
            tasks.schedule(() -> { if (activeSocket != pending) closeQuietly(pending); }, 12, TimeUnit.SECONDS);
            socket.connect();
            accept(socket, true);
        } catch (IOException | SecurityException error) {
            closeQuietly(socket);
            if (!closed.get() && activeSocket == null)
                status("Waiting for the stereo to call this phone's CarPlay service");
        } finally { dialingSocket = null; }
    }

    private synchronized void accept(BluetoothSocket socket, boolean outbound) throws IOException {
        if (closed.get()) { socket.close(); return; }
        if (activeSocket != null) {
            if (!outbound && activeOutbound && requestedSsid == null && (iap2 == null || !iap2.isLinkReady())) {
                status("Stereo initiated a connection while outbound iAP2 was pending; accepting the stereo's connection");
                Iap2WirelessSession previous = iap2;
                BluetoothSocket old = activeSocket;
                activeSocket = null; iap2 = null;
                if (previous != null) previous.close();
                closeQuietly(old);
            } else { socket.close(); return; }
        }
        activeSocket = socket;
        activeOutbound = outbound;
        BluetoothSocket pending = dialingSocket;
        if (pending != socket) closeQuietly(pending);
        status("Bluetooth connected (" + (outbound ? "phone-initiated" : "stereo-initiated") + "); negotiating iAP2");
        Iap2WirelessSession session = new Iap2WirelessSession(socket.getInputStream(), socket.getOutputStream(),
                localAddress, new Iap2WirelessSession.Listener() {
            @Override public void onStatus(String message) { if (activeSocket == socket) status(message); }
            @Override public void onWifiCredentials(Iap2WirelessSession.WifiConfig config) {
                synchronized (WirelessCarPlay.this) { if (activeSocket == socket) joinWifi(config); }
            }
            @Override public void onEndpoint(Iap2WirelessSession.Endpoint endpoint) {
                synchronized (WirelessCarPlay.this) { if (activeSocket == socket) considerEndpoint(endpoint); }
            }
            @Override public void onError(Exception error) {
                bluetoothEnded(socket, error);
            }
        });
        iap2 = session;
        session.start();
    }

    private synchronized void joinWifi(Iap2WirelessSession.WifiConfig config) {
        if (closed.get()) return;
        if (requestedSsid != null) {
            if (requestedSsid.equals(config.ssid) && requestedConfig.securityType == config.securityType
                    && requestedConfig.passphrase.equals(config.passphrase)) {
                if (network != null && controlServer != null && iap2 != null) iap2.markWifiConnected();
                return;
            }
            status("Stereo updated Wi-Fi credentials; replacing the local-only network request");
            ConnectivityManager.NetworkCallback previous = networkCallback;
            networkCallback = null; // Late callbacks from the old request must be ignored.
            if (previous != null) try { connectivity.unregisterNetworkCallback(previous); } catch (RuntimeException ignored) {}
            if (network != null) networkLost(network);
        }
        requestedSsid = config.ssid;
        requestedConfig = config;
        try {
            WifiNetworkSpecifier.Builder specifier = new WifiNetworkSpecifier.Builder().setSsid(config.ssid);
            if (config.securityType == 2 || config.securityType == 3 || (config.securityType == 0 && !config.passphrase.isEmpty()))
                specifier.setWpa2Passphrase(config.passphrase);
            else if (config.securityType == 4) specifier.setWpa3Passphrase(config.passphrase);
            else if (config.securityType != 0) throw new IOException("Stereo Wi-Fi security mode is unsupported");
            NetworkRequest request = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(specifier.build()).build();
            ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network available) {
                    synchronized (WirelessCarPlay.this) { if (networkCallback == this) networkAvailable(available); }
                }
                @Override public void onLinkPropertiesChanged(Network available, LinkProperties properties) {
                    synchronized (WirelessCarPlay.this) { if (networkCallback == this) networkProperties(available, properties); }
                }
                @Override public void onCapabilitiesChanged(Network available, NetworkCapabilities caps) {
                    if (!closed.get() && networkCallback == this) status("Stereo network " + available + ": internet="
                            + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) + ", validated="
                            + caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) + " (Internet is not required)");
                }
                @Override public void onBlockedStatusChanged(Network available, boolean blocked) {
                    if (!closed.get() && networkCallback == this) status("Stereo network " + available + ": traffic blocked=" + blocked);
                }
                @Override public void onLosing(Network available, int ttl) {
                    if (!closed.get() && networkCallback == this) status("Stereo network " + available + " may be released in " + ttl + "ms; app still holds its request");
                }
                @Override public void onUnavailable() {
                    synchronized (WirelessCarPlay.this) {
                        if (!closed.get() && networkCallback == this) fail("Stereo Wi-Fi was unavailable or the connection was declined");
                    }
                }
                @Override public void onLost(Network lost) {
                    synchronized (WirelessCarPlay.this) { if (networkCallback == this) networkLost(lost); }
                }
            };
            networkCallback = callback;
            status("Approve Android's request to join the stereo's Wi-Fi");
            connectivity.requestNetwork(request, callback, 45000);
        } catch (IOException | RuntimeException error) { fail("Cannot request stereo Wi-Fi: " + error.getMessage()); }
    }

    private synchronized void networkAvailable(Network available) {
        if (closed.get()) return;
        if (available.equals(network)) return;
        if (network != null) networkLost(network);
        network = available;
        status("Stereo network " + available + " available; waiting for its IP configuration");
    }

    private synchronized void networkProperties(Network available, LinkProperties properties) {
        if (closed.get() || !available.equals(network)) return;
        linkProperties = properties;
        status("Stereo network " + available + ": interface=" + properties.getInterfaceName()
                + ", addresses=" + properties.getLinkAddresses());
        if (controlServer != null || properties.getLinkAddresses().isEmpty()) return;
        try {
            // Android 13+ can scope NSD directly to the local-only network.
            // Older releases need the temporary process binding during discovery.
            if (Build.VERSION.SDK_INT < 33 && !connectivity.bindProcessToNetwork(available))
                throw new IOException("Unable to route discovery over the stereo's Wi-Fi");
            status("Stereo Wi-Fi joined; advertising CarPlay control service");
            startBonjour();
            Iap2WirelessSession current = iap2;
            if (current != null) current.markWifiConnected();
        } catch (IOException | RuntimeException error) { fail("Wi-Fi setup failed: " + error.getMessage()); }
    }

    private synchronized void bluetoothEnded(BluetoothSocket socket, Exception error) {
        if (closed.get() || activeSocket != socket) return;
        closeQuietly(socket); activeSocket = null; iap2 = null;
        if (network != null || requestedSsid != null) {
            status("Bluetooth iAP2 ended (" + error.getClass().getSimpleName()
                    + "); retaining the stereo Wi-Fi request and media sockets");
            return;
        }
        status("iAP2 connection ended before Wi-Fi setup: " + error.getMessage()
                + "; continuing to listen for the stereo until the setup deadline");
    }

    private synchronized void networkLost(Network lost) {
        if (closed.get() || !lost.equals(network)) return;
        int epoch = ++networkEpoch;
        status("Stereo network " + lost + " lost; keeping its local-only request for recovery");
        releaseProcessRouting();
        network = null; linkProperties = null;
        delivered.set(false); invited = false; candidate = null; advertisedHap = null; advertisedKey = null;
        metadataWaitStarted = false; metadataWaitExpired = false;
        stopBonjour();
        listener.onNetworkLost();
        if (activeSocket == null) tasks.schedule(() -> dial(adapter.getRemoteDevice(targetAddress)), 1, TimeUnit.SECONDS);
        tasks.schedule(() -> {
            synchronized (WirelessCarPlay.this) {
                if (!closed.get() && networkEpoch == epoch && !delivered.get())
                    fail("Stereo Wi-Fi did not recover within 45 seconds; the connection log distinguishes network loss from pairing errors");
            }
        }, 45, TimeUnit.SECONDS);
    }

    private synchronized void considerEndpoint(Iap2WirelessSession.Endpoint endpoint) {
        if (closed.get() || endpoint.host == null || endpoint.host.isEmpty() || endpoint.port < 1) return;
        byte[] key = advertisedKey != null ? advertisedKey : ReceiverFeatures.publicKey(endpoint.publicKey);
        candidate = new Receiver(endpoint.host, endpoint.port, key, endpoint.sourceVersion, Boolean.FALSE.equals(advertisedHap));
        maybeReady();
    }

    private synchronized void startBonjour() throws IOException {
        if (closed.get()) return;
        if (controlServer != null) return;
        final int epoch = networkEpoch;
        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi != null) {
            multicast = wifi.createMulticastLock("carplay-poc");
            multicast.setReferenceCounted(false); multicast.acquire();
        }
        ServerSocket server = new ServerSocket(0);
        controlServer = server;
        daemon("carplay-control-invite", () -> inviteLoop(server));
        NsdServiceInfo service = new NsdServiceInfo();
        service.setServiceName("sender"); service.setServiceType("_carplay-ctrl._tcp."); service.setPort(server.getLocalPort());
        service.setAttribute("id", localAddress); service.setAttribute("srcvers", "950.7.1");
        if (Build.VERSION.SDK_INT >= 33) service.setNetwork(network);
        NsdManager.RegistrationListener registered = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo info) { status("CarPlay advertised; waiting for the stereo's invitation"); }
            @Override public void onRegistrationFailed(NsdServiceInfo info, int code) { if (!closed.get() && epoch == networkEpoch) fail("CarPlay advertisement failed (" + code + ")"); }
            @Override public void onServiceUnregistered(NsdServiceInfo info) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo info, int code) {}
        };
        registration = registered;
        nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, registered);
        NsdManager.DiscoveryListener browser = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onServiceFound(NsdServiceInfo info) {
                if (closed.get() || epoch != networkEpoch) return;
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override public void onResolveFailed(NsdServiceInfo service, int code) {}
                    @Override public void onServiceResolved(NsdServiceInfo service) { considerService(service, epoch); }
                });
            }
            @Override public void onServiceLost(NsdServiceInfo info) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onStartDiscoveryFailed(String type, int code) { status("Waiting for iAP2 receiver endpoint; discovery failed (" + code + ")"); }
            @Override public void onStopDiscoveryFailed(String type, int code) {}
        };
        discovery = browser;
        if (Build.VERSION.SDK_INT >= 33)
            nsd.discoverServices("_airplay._tcp.", NsdManager.PROTOCOL_DNS_SD, network, callbacks, browser);
        else nsd.discoverServices("_airplay._tcp.", NsdManager.PROTOCOL_DNS_SD, browser);
    }

    private void inviteLoop(ServerSocket server) {
        while (!closed.get()) {
            try (Socket socket = server.accept()) {
                if (!onCarNetwork(socket.getInetAddress())) continue;
                socket.setSoTimeout(3000);
                RtspConnection.Message request = RtspConnection.readMessage(socket.getInputStream());
                if (server != controlServer || closed.get()) continue;
                if (!request.firstLine.startsWith("GET /ctrl-int/")) continue;
                String protocol = request.firstLine.endsWith("RTSP/1.0") ? "RTSP/1.0" : "HTTP/1.1";
                String seq = request.headers.get("cseq");
                String response = protocol + " 200 OK\r\n" +
                        (seq != null && seq.matches("[0-9]+") ? "CSeq: " + seq + "\r\n" : "") +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n";
                socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                invited = true;
                status("Stereo invited CarPlay; resolving its media endpoint");
                maybeReady();
            } catch (IOException error) {
                if (server.isClosed()) return;
                if (!closed.get()) status("Waiting for the next CarPlay invitation");
            }
        }
    }

    private synchronized void considerService(NsdServiceInfo service, int epoch) {
        if (closed.get() || epoch != networkEpoch || service.getHost() == null || !onCarNetwork(service.getHost())) return;
        Map<String, byte[]> attributes = service.getAttributes();
        String features = text(attributes.get("features"));
        advertisedHap = ReceiverFeatures.requiresHap(features);
        byte[] publicKey = ReceiverFeatures.publicKey(text(attributes.get("pk")));
        if (publicKey != null) advertisedKey = publicKey;
        Receiver previous = candidate;
        if (publicKey == null && previous != null) publicKey = previous.publicKey;
        candidate = new Receiver(service.getHost().getHostAddress(), service.getPort(), publicKey,
                text(attributes.get("srcvers")), Boolean.FALSE.equals(advertisedHap));
        maybeReady();
    }

    private synchronized void maybeReady() {
        if (closed.get() || network == null || !invited || candidate == null || candidate.port < 1) return;
        if (advertisedHap == null && !metadataWaitExpired) {
            if (!metadataWaitStarted) {
                metadataWaitStarted = true;
                final int epoch = networkEpoch;
                tasks.schedule(() -> {
                    synchronized (WirelessCarPlay.this) {
                        if (epoch == networkEpoch) { metadataWaitExpired = true; maybeReady(); }
                    }
                }, 2, TimeUnit.SECONDS);
            }
            return;
        }
        if (delivered.compareAndSet(false, true)) {
            everDelivered.set(true);
            status("Wireless setup complete; opening " + (candidate.legacy ? "legacy" : "HAP") + " CarPlay media session");
            listener.onReady(new Receiver(candidate.host, candidate.port, candidate.publicKey, candidate.sourceVersion, candidate.legacy, network));
        }
    }

    private boolean onCarNetwork(InetAddress address) {
        Network current = network;
        if (current == null || address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) return false;
        LinkProperties properties = linkProperties;
        if (properties == null) return false;
        byte[] target = address.getAddress();
        for (LinkAddress link : properties.getLinkAddresses()) {
            byte[] local = link.getAddress().getAddress();
            if (local.length != target.length) continue;
            int prefix = link.getPrefixLength(), whole = prefix / 8, bits = prefix % 8;
            boolean same = true;
            for (int n = 0; n < whole; n++) if (target[n] != local[n]) same = false;
            if (same && (bits == 0 || ((target[whole] ^ local[whole]) & (255 << (8 - bits))) == 0)) return true;
        }
        return false;
    }

    static String text(byte[] value) { return value == null ? "" : new String(value, StandardCharsets.UTF_8); }
    private void status(String message) { if (!closed.get()) listener.onStatus(message); }
    /** After the media sockets are explicitly network-bound, restore Internet routing for the UI. */
    public synchronized void releaseProcessRouting() {
        if (network != null && network.equals(connectivity.getBoundNetworkForProcess()))
            connectivity.bindProcessToNetwork(null);
    }
    private void fail(String message) {
        if (closed.get()) return;
        close(); listener.onError(message);
    }
    private static void daemon(String name, Runnable work) { Thread t = new Thread(work, name); t.setDaemon(true); t.start(); }
    private static void closeQuietly(Closeable object) { if (object != null) try { object.close(); } catch (IOException ignored) {} }

    private void stopBonjour() {
        closeQuietly(controlServer); controlServer = null;
        if (discovery != null) try { nsd.stopServiceDiscovery(discovery); } catch (RuntimeException ignored) {}
        if (registration != null) try { nsd.unregisterService(registration); } catch (RuntimeException ignored) {}
        discovery = null; registration = null;
        if (multicast != null && multicast.isHeld()) multicast.release();
        multicast = null;
    }

    @Override public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        callbacks.close();
        tasks.shutdownNow();
        Iap2WirelessSession session = iap2;
        if (session != null) session.close();
        closeQuietly(activeSocket); closeQuietly(dialingSocket);
        synchronized (listeners) { for (BluetoothServerSocket server : listeners) closeQuietly(server); listeners.clear(); }
        stopBonjour();
        Network owned = network;
        if (owned != null && owned.equals(connectivity.getBoundNetworkForProcess())) connectivity.bindProcessToNetwork(null);
        if (networkCallback != null) try { connectivity.unregisterNetworkCallback(networkCallback); } catch (RuntimeException ignored) {}
        if (defaultObserver != null) try { connectivity.unregisterNetworkCallback(defaultObserver); } catch (RuntimeException ignored) {}
    }
}
