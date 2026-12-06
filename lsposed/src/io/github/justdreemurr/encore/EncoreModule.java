package io.github.justdreemurr.encore;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;

import io.github.libxposed.api.XposedModule;

import java.io.PrintWriter;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class EncoreModule extends XposedModule {
    private static final String TAG = "Encore";
    private static final String VERSION = "0.8.1";
    private static final int EVENT_LIMIT = RouteSettings.DEBUG_BUILD ? 400 : 80;
    private static final long FALLBACK_WINDOW_MS = 10000;
    private static final String BLUETOOTH_PACKAGE = RouteSettings.BLUETOOTH_PACKAGE;
    private static final String TARGET_NAME = "OPPO Enco X4";
    private static final String LOW_LATENCY_STATE_MACHINE =
            "com.oplus.bluetooth.feature.lowlatency.BluetoothLowLatencyStateMachine";
    private static final String WEAR_CHECK = "com.oplus.bluetooth.feature.wearcheck.OplusBluetoothWearCheck";
    private static final String LOW_LATENCY_SERVICE = "com.oplus.bluetooth.feature.lowlatency.BluetoothLowLatencyService";
    private static final String DUAL_MODE_MANAGER = "com.oplus.bluetooth.btservice.OplusDualModeManagerImpl";
    private static final String LE_AUDIO_POLICY_EXT = "com.oplus.bluetooth.leaudio.OplusLeAudioPhonePolicyExt";
    private static final String ADM_EXT = "com.oplus.bluetooth.btservice.OplusActiveDeviceManagerExtImpl";
    private static final String WEAR_CHECK_TYPE = "com.oplus.bluetooth.common.interfaces.IOplusBluetoothWearCheck";
    private static final ParcelUuid LE_AUDIO_UUID = ParcelUuid.fromString("0000184E-0000-1000-8000-00805F9B34FB");
    private static final long ROUTE_SETTLE_MS = 250;
    private static final long VERIFY_DELAY_MS = 1500;
    private static final long STARTUP_FALLBACK_WINDOW_MS = 3000;
    private static final long HFP_RETRY_WINDOW_MS = 8000;
    private static final long DIRECT_ROUTE_WAIT_MS = 5000;
    private static final long LOW_LATENCY_EXIT_SETTLE_MS = 2000;
    private static final long CALL_END_SETTLE_MS = 1000;
    private static final long CALL_ROUTE_RETRY_MS = 1000;
    private static final long CALL_LE_WAIT_MS = 10000;
    private static final long CALL_GROUP_WAIT_MS = 3000;
    private static final long CALL_GROUP_POLL_MS = 200;
    private static final long CALL_ROUTE_VERIFY_MS = 2000;
    private static final long GAME_EXIT_KEEP_LE_MS = 3000;
    private static final long WALT_PREPARE_TIMEOUT_MS = 12000;
    private static final int USER_DISCONNECT_REASON = 1111;
    private static final long RECONNECT_POLL_MS = 400;
    private static final long RECONNECT_DISCONNECT_TIMEOUT_MS = 6000;
    private static final long RECONNECT_CONNECT_TIMEOUT_MS = 15000;
    private static final int INVALID_GROUP = -1;
    private static final String QTI_UPDATE_CODEC_CONFIG = "qti.intent.bluetooth.action.UPDATE_CODEC_CONFIG";
    private boolean bluetoothProcess;
    private boolean installed;
    private final ArrayDeque<String> events = new ArrayDeque<>();
    /** Binding state per feature: "pending", "ok" or "missing:<member>". route and dualMode are required. */
    private final Map<String, String> features = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Debug builds only: binding state of each trace hook, "ok" or "missing:<member>". */
    private final Map<String, String> traces = Collections.synchronizedMap(new LinkedHashMap<>());
    /** Hooks that change or observe Bluetooth behaviour, kept until unhooked; reported as the active hook count. */
    private final Set<HookHandle> hooks = ConcurrentHashMap.newKeySet();
    /** Debug builds only: observation hooks installed for "Encore debug:" traces. */
    private final AtomicInteger traceHooks = new AtomicInteger();

    {
        for (String name : List.of("route", "dualMode", "wear", "whitelist", "gameExit", "gameVnd", "leOnly",
                "connectLe")) {
            features.put(name, "pending");
        }
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        bluetoothProcess = BLUETOOTH_PACKAGE.equals(param.getProcessName());
        report(Log.INFO, "v" + VERSION + " loaded in " + param.getProcessName());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (BLUETOOTH_PACKAGE.equals(param.getPackageName())) {
            report(Log.INFO, "Bluetooth package loaded (first=" + param.isFirstPackage() + ")");
        }
    }

    @Override
    public synchronized void onPackageReady(PackageReadyParam param) {
        if (!bluetoothProcess || !BLUETOOTH_PACKAGE.equals(param.getPackageName()) || installed) {
            return;
        }
        report(Log.INFO, "Bluetooth package ready (first=" + param.isFirstPackage() + ")");
        try {
            RouteHooks route = new RouteHooks(param.getClassLoader());
            List<HookHandle> handles = new ArrayList<>();
            try {
                handles.add(install(route.admStart, chain -> {
                    Object adm = chain.getThisObject();
                    Object result = chain.proceed();
                    route.checkVendorFeatures(adm);
                    route.installWearCheckHooks(adm);
                    route.installWhitelistHooks(adm);
                    route.installGameExitHook(adm);
                    route.installLeOnlyHook(adm);
                    route.installConnectLeHooks(adm);
                    route.watchAudioMode(adm);
                    if (RouteSettings.DEBUG_BUILD) {
                        route.installDebugTraces(adm);
                    }
                    route.schedule(adm);
                    return result;
                }));
                handles.add(install(route.admDump, chain -> {
                    PrintWriter writer = (PrintWriter) chain.getArg(0);
                    writer.println("  Encore version: " + VERSION);
                    writer.println("  Encore features: " + featureLine());
                    writer.println("  Encore hooks: " + hookLine());
                    if (RouteSettings.DEBUG_BUILD) {
                        writer.println("  Encore firmware: " + Build.DISPLAY + " " + Build.FINGERPRINT);
                        writer.println("  Encore debug: " + mapLine(traces));
                    }
                    writer.println("  Encore: " + route.diagnostics());
                    writer.println("  Encore prerequisites: " + route.prerequisites(chain.getThisObject()));
                    dumpEvents(writer);
                    return chain.proceed();
                }));
                handles.add(install(route.profileActiveChanged, chain -> {
                    Object result = chain.proceed();
                    int profile = (int) chain.getArg(0);
                    if (RouteSettings.DEBUG_BUILD) {
                        route.traceActiveChange(profile, (BluetoothDevice) chain.getArg(1));
                    }
                    if (profile == BluetoothProfile.LE_AUDIO) {
                        route.onLeActiveChanged((BluetoothDevice) chain.getArg(1));
                    }
                    if (profile == BluetoothProfile.A2DP || profile == BluetoothProfile.LE_AUDIO) {
                        route.schedule(chain.getThisObject());
                    }
                    return result;
                }));
                handles.add(install(route.leSetInGame,
                        chain -> chain.proceed(new Object[] {route.inGameFor((boolean) chain.getArg(0))})));
                handles.add(install(route.profileConnectionChanged, chain -> {
                    Object result = chain.proceed();
                    int profile = (int) chain.getArg(0);
                    int state = (int) chain.getArg(3);
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(1);
                    if (profile == BluetoothProfile.A2DP && state == BluetoothProfile.STATE_DISCONNECTED) {
                        route.clearHfpRetry(device);
                        route.onA2dpDisconnected(device);
                    }
                    if (profile == BluetoothProfile.HEADSET && state == BluetoothProfile.STATE_DISCONNECTED) {
                        route.onHfpDisconnected(device);
                    }
                    if ((profile == BluetoothProfile.LE_AUDIO && state == BluetoothProfile.STATE_CONNECTED)
                            || (profile == BluetoothProfile.HEADSET
                                    && state == BluetoothProfile.STATE_DISCONNECTED
                                    && device != null && TARGET_NAME.equals(device.getName()))) {
                        route.schedule(chain.getThisObject());
                    }
                    return result;
                }));
                handles.add(install(route.hfpConnected, chain -> {
                    Object result = chain.proceed();
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                    if (device != null && TARGET_NAME.equals(device.getName())) {
                        route.schedule(chain.getThisObject());
                    }
                    return result;
                }));
                handles.add(install(route.hfpSetActive, chain -> {
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                    route.noteHfpActivation(device);
                    if (route.deferCallHfp(chain.getThisObject(), device)) {
                        return false;
                    }
                    return chain.proceed();
                }));
                handles.add(install(route.connectLeNative, chain -> {
                    route.prepareGameVnd(chain.getThisObject(), (BluetoothDevice) chain.getArg(0));
                    return chain.proceed();
                }));
                handles.add(install(route.setClassicActive, chain -> {
                    Object a2dp = chain.getThisObject();
                    Object adm = route.a2dpAdm.get(a2dp);
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                    if (RouteSettings.DEBUG_BUILD) {
                        route.traceA2dpActivation(device);
                    }
                    route.clearGameVndForOtherDevice(device);
                    if (route.keepX4OnLe(device)) {
                        return false;
                    }
                    if (route.deferA2dp(adm, a2dp, device)) {
                        return false;
                    }
                    Object result = chain.proceed();
                    if (Boolean.TRUE.equals(result)) {
                        route.schedule(adm);
                    }
                    return result;
                }));
                handles.add(install(route.setLeServiceActive, chain -> {
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                    if (device == null) {
                        if (RouteSettings.DEBUG_BUILD) {
                            route.traceLeRemoval("LeAudioService.setActiveDevice(null)");
                        }
                        if (route.handleLeRemoval(chain.getThisObject(), true)) {
                            return true;
                        }
                    } else {
                        route.clearGameVndForOtherDevice(device);
                    }
                    return chain.proceed();
                }));
                handles.add(install(route.removeLeServiceActive, chain -> {
                    if (RouteSettings.DEBUG_BUILD) {
                        route.traceLeRemoval("LeAudioService.removeActiveDevice(" + chain.getArg(0) + ")");
                    }
                    route.handleLeRemoval(chain.getThisObject(), false);
                    return chain.proceed();
                }));
            } catch (RuntimeException | LinkageError error) {
                release(handles);
                throw error;
            }
            installed = true;
            feature("route", null);
            route.watchRouteSettings();
            report(Log.INFO, "Ready: Enco X4 LE Audio routing only");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            feature("route", error);
            report(Log.WARN, "Required Bluetooth bindings missing; routing disabled", error);
            installStatusDump(param.getClassLoader());
            installed = true;
        }
    }

    /**
     * Without the routing bindings, still report the version, the missing member and recent events in
     * dumpsys bluetooth_manager so the manager can explain why Encore is inactive.
     */
    private void installStatusDump(ClassLoader loader) {
        try {
            Method dump = RouteHooks.method(RouteHooks.load(loader, "com.android.bluetooth.btservice.ActiveDeviceManager"),
                    "dump", PrintWriter.class);
            install(dump, chain -> {
                PrintWriter writer = (PrintWriter) chain.getArg(0);
                writer.println("  Encore version: " + VERSION);
                writer.println("  Encore features: " + featureLine());
                writer.println("  Encore hooks: " + hookLine());
                writer.println("  Encore prerequisites: state=unsupported");
                dumpEvents(writer);
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            report(Log.WARN, "Could not report Encore status in Bluetooth dump", error);
        }
    }

    /** Records whether a feature's firmware bindings resolved; error is null on success. */
    private void feature(String name, Throwable error) {
        features.put(name, error == null ? "ok" : "missing:" + missingMember(error));
    }

    private String featureLine() {
        return mapLine(features);
    }

    /** Installs a hook that keeps the original method running if the callback throws, and counts it as active. */
    private HookHandle install(Executable target, Hooker hooker) {
        HookHandle handle = hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(hooker);
        hooks.add(handle);
        return handle;
    }

    private void release(List<HookHandle> handles) {
        for (HookHandle handle : handles) {
            handle.unhook();
            hooks.remove(handle);
        }
    }

    private String hookLine() {
        return "active=" + hooks.size() + " traces=" + traceHooks.get();
    }

    private static String mapLine(Map<String, String> values) {
        StringBuilder line = new StringBuilder();
        synchronized (values) {
            for (Map.Entry<String, String> entry : values.entrySet()) {
                line.append(line.length() == 0 ? "" : " ").append(entry.getKey()).append('=').append(entry.getValue());
            }
        }
        return line.toString();
    }

    /** The class, method or field the firmware lacks, cut at the first space so it fits one dump token. */
    private static String missingMember(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && !(cause instanceof ReflectiveOperationException)) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        String member = message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
        return member.trim().split("\\s+")[0];
    }

    private void report(int level, String message) {
        Log.println(level, TAG, message);
        log(level, TAG, message);
        remember(level, message, null);
    }

    private void report(int level, String message, Throwable error) {
        Log.w(TAG, message, error);
        log(level, TAG, message, error);
        remember(level, message, error);
    }

    /** Keeps recent events in memory so diagnostics survive ColorOS log rate limiting. */
    private void remember(int level, String message, Throwable error) {
        String time = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        String levelName = level >= Log.ERROR ? "E" : level == Log.WARN ? "W" : "I";
        String detail = error == null ? "" : " (" + error.getClass().getSimpleName() + ": " + error.getMessage() + ")";
        synchronized (events) {
            if (events.size() == EVENT_LIMIT) {
                events.removeFirst();
            }
            events.addLast(time + " " + levelName + " " + message + detail);
        }
    }

    private void dumpEvents(PrintWriter writer) {
        synchronized (events) {
            for (String event : events) {
                writer.println("  Encore event: " + event);
            }
        }
    }

    private record PendingRoute(Object le, Object a2dp, BluetoothDevice classic, BluetoothDevice lead,
            AudioManager audio, Context context, Object extension, Field wiredOutput, int group,
            long startedAt, boolean retry, AtomicBoolean startupFallbackSuppressed) {}

    private record DeferredA2dp(Object adm, Handler handler, Object a2dp, BluetoothDevice device) {}

    private record DeferredHfp(Object adm, Handler handler, Object headset, BluetoothDevice device) {}

    private final class RouteHooks {
        final Method profileActiveChanged;
        final Method profileConnectionChanged;
        final Method hfpConnected;
        final Method hfpSetActive;
        final Method connectLeNative;
        final Method admStart;
        final Method admDump;
        final Method setClassicActive;
        final Method setLeServiceActive;
        final Method removeLeServiceActive;
        final Method leSetInGame;
        final Field a2dpAdm;
        private final Field handler;
        private final Field adapter;
        private final Field adapterAdm;
        private final Field leNativeAdapter;
        private final Field audioManager;
        private final Field admExtension;
        private final Field admLock;
        private final Field hfpConnectedDevices;
        private final Method broadcasting;
        private final Method hearingAids;
        private final Method leActive;
        private final Method setLeActive;
        private final Method a2dpService;
        private final Method headsetService;
        private final Method headsetConnectionState;
        private final Method leService;
        private final Method a2dpActive;
        private final Method a2dpConnectionState;
        private final Method restoreA2dp;
        private final Method findBrDevice;
        private final Method leConnected;
        private final Method leActiveGroup;
        private final Method leConnectionState;
        private final Method leGroup;
        private final Method leLead;
        private final Method leStreamAvailable;
        private final Method leGroupDevices;
        private final Method propertyBoolean;
        private final Method leSetInGameNative;
        private final Field leNativeInterface;
        private boolean systemInGame;
        private boolean appliedInGame;
        private volatile boolean x4LeActive;
        private volatile String sceneDecision = "Follow system";
        private final ThreadLocal<Boolean> wearKeepsLe = new ThreadLocal<>();
        private volatile boolean wearHooksInstalled;
        private volatile String wearDecision = "Waiting for wear check";
        private final ThreadLocal<Boolean> checkingX4DualConnection = new ThreadLocal<>();
        private final ThreadLocal<Boolean> whitelistAppsChanged = new ThreadLocal<>();
        private volatile boolean whitelistHooksInstalled;
        private volatile String whitelistDecision = "Waiting for dual-mode check";
        private Object modeWatchAdm;
        private AudioManager modeWatchAudio;
        private AudioManager.OnModeChangedListener modeWatch;
        private final AtomicReference<DeferredHfp> deferredHfp = new AtomicReference<>();
        private BluetoothDevice hfpHeldOnce;
        private volatile long callLeadSeenAt;
        private final Object queueLock = new Object();
        private Handler queuedHandler;
        private Handler routeHandler;
        private final AtomicInteger scheduled = new AtomicInteger();
        private final AtomicInteger executed = new AtomicInteger();
        private final AtomicReference<PendingRoute> pendingRoute = new AtomicReference<>();
        private final AtomicReference<PendingRoute> hfpRetry = new AtomicReference<>();
        private final AtomicReference<DeferredA2dp> deferredA2dp = new AtomicReference<>();
        private final SharedPreferences routeSettings;
        private final SharedPreferences.OnSharedPreferenceChangeListener routeSettingChanged =
                this::onRouteSettingChanged;
        private GameVndControl gameVnd;
        private BluetoothDevice gameVndClassic;
        private BluetoothDevice gameVndLead;
        private BluetoothDevice gameVndRemote;
        private long gameVndRequestId;
        private volatile String gameVndDecision = "Waiting for X4";
        private volatile String gameVndRemoteDecision = "No earbud WALT notification";
        private volatile String gameCodecDecision = "Not requested";
        private boolean gameCodecApplied;
        private BluetoothDevice directTried;
        private volatile String directResult;
        private volatile String lastFailure;
        private volatile int lastRequestedGroup = INVALID_GROUP;
        private volatile long lowLatencyExitAt;
        private volatile long gameExitKeepLeUntil;
        private volatile boolean gameExitHookInstalled;
        private volatile boolean leOnlyHookInstalled;
        /** Name of the firmware LE Audio selection gate running on this thread, if routing is enabled. */
        private final ThreadLocal<String> leGate = new ThreadLocal<>();
        /** Whether the gate's latest dual-connection check on this thread was for X4. */
        private final ThreadLocal<Boolean> leGateX4 = new ThreadLocal<>();
        private volatile boolean connectLeHooksInstalled;
        private volatile String connectLeDecision = "Waiting for an LE Audio selection";
        private volatile long connectLeReportedAt;
        private volatile boolean debugTracesInstalled;
        private volatile long x4LeLostAt;
        private final Map<String, String> traceResults = new ConcurrentHashMap<>();
        private volatile String leOnlyDecision = "Waiting for pairing";
        private volatile String lastDecision;
        private volatile String lastRequest;
        private volatile String lastRemoval;
        private volatile String lastVerification;
        private final Field adapterInstance;
        private final Method bondedDevices;
        private final Method deviceConnected;
        private final Method disconnectProfiles;
        private final Method connectProfiles;
        private final Handler reconnectHandler = Handler.createAsync(Looper.getMainLooper());
        private long reconnectId;
        private volatile String reconnectStatus = "0 IDLE";
        private VendorBindings vendor;
        private PrerequisiteBindings prerequisiteBindings;

        RouteHooks(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> adm = load(loader, "com.android.bluetooth.btservice.ActiveDeviceManager");
            Class<?> adapterType = load(loader, "com.android.bluetooth.btservice.AdapterService");
            Class<?> a2dp = load(loader, "com.android.bluetooth.a2dp.A2dpService");
            Class<?> headset = load(loader, "com.android.bluetooth.hfp.HeadsetService");
            Class<?> le = load(loader, "com.android.bluetooth.le_audio.LeAudioService");
            Class<?> leNative = load(loader, "com.android.bluetooth.le_audio.LeAudioNativeInterface");
            Class<?> properties = load(loader, "android.os.SystemProperties");

            profileActiveChanged = method(adm, "profileActiveDeviceChanged", int.class, BluetoothDevice.class);
            profileConnectionChanged = method(adm, "profileConnectionStateChanged", int.class, BluetoothDevice.class,
                    int.class, int.class);
            hfpConnected = method(adm, "handleHfpConnected", BluetoothDevice.class);
            hfpSetActive = method(headset, "setActiveDevice", BluetoothDevice.class);
            connectLeNative = method(leNative, "connectLeAudio", BluetoothDevice.class);
            admStart = method(adm, "start");
            admDump = method(adm, "dump", PrintWriter.class);
            setClassicActive = method(a2dp, "setActiveDevice", BluetoothDevice.class);
            setLeServiceActive = method(le, "setActiveDevice", BluetoothDevice.class);
            removeLeServiceActive = method(le, "removeActiveDevice", boolean.class);
            leSetInGame = method(leNative, "setInGame", boolean.class);
            leSetInGameNative = method(leNative, "setInGameNative", boolean.class);
            leNativeInterface = field(le, "mNativeInterface");
            a2dpAdm = field(a2dp, "mActiveDeviceManager");
            handler = field(adm, "mHandler");
            adapter = field(adm, "mAdapterService");
            adapterAdm = field(adapterType, "mActiveDeviceManager");
            leNativeAdapter = field(leNative, "mAdapterService");
            audioManager = field(adm, "mAudioManager");
            admExtension = field(adm, "mOplusAdmExt");
            admLock = field(adm, "mLock");
            hfpConnectedDevices = field(adm, "mHfpConnectedDevices");
            broadcasting = method(adm, "isBroadcastingAudio");
            hearingAids = method(adm, "getHearingAidActiveDevices");
            leActive = method(adm, "getLeAudioActiveDevice");
            setLeActive = method(adm, "setLeAudioActiveDevice", BluetoothDevice.class, boolean.class);
            a2dpService = method(adapterType, "getA2dpService");
            headsetService = method(adapterType, "getHeadsetService");
            headsetConnectionState = method(headset, "getConnectionState", BluetoothDevice.class);
            leService = method(adapterType, "getLeAudioService");
            a2dpActive = method(a2dp, "getActiveDevice");
            a2dpConnectionState = method(a2dp, "getConnectionState", BluetoothDevice.class);
            restoreA2dp = method(adm, "setA2dpActiveDevice", BluetoothDevice.class, boolean.class);
            findBrDevice = method(BluetoothDevice.class, "findBrDevice");
            leConnected = method(le, "getConnectedDevices");
            leActiveGroup = method(le, "getActiveGroupId");
            leConnectionState = method(le, "getConnectionState", BluetoothDevice.class);
            leGroup = method(le, "getGroupId", BluetoothDevice.class);
            leLead = method(le, "getLeadDevice", BluetoothDevice.class);
            leStreamAvailable = method(le, "isGroupAvailableForStream", int.class);
            leGroupDevices = method(le, "getGroupDevices", int.class);
            propertyBoolean = method(properties, "getBoolean", String.class, boolean.class);
            adapterInstance = field(adapterType, "sAdapterService");
            bondedDevices = method(adapterType, "getBondedDevices");
            deviceConnected = method(adapterType, "isConnected", BluetoothDevice.class);
            disconnectProfiles = method(adapterType, "disconnectAllEnabledProfiles", BluetoothDevice.class, int.class);
            connectProfiles = method(adapterType, "connectAllEnabledProfiles", BluetoothDevice.class);
            SharedPreferences remote = null;
            try {
                remote = getRemotePreferences(RouteSettings.FILE);
            } catch (RuntimeException error) {
                report(Log.WARN, "Could not read Game_Vnd setting", error);
            }
            routeSettings = remote;
        }

        String diagnostics() {
            return "enabled=" + routingEnabled() + ", scheduled=" + scheduled.get() + ", executed=" + executed.get()
                    + ", decision=" + lastDecision + ", failure=" + lastFailure
                    + "\n  Encore request: " + lastRequest
                    + "\n  Encore removal: " + lastRemoval
                    + "\n  Encore direct: " + directResult
                    + "\n  Encore Game_Vnd: " + gameVndDecision
                    + "\n  Encore earbud WALT: " + gameVndRemoteDecision
                    + "\n  Encore Game_Vnd codec: " + gameCodecDecision
                    + "\n  Encore verification: " + lastVerification
                    + "\n  Encore scene: " + sceneDecision
                    + "\n  Encore wear: " + wearDecision
                    + "\n  Encore whitelist: " + whitelistDecision
                    + "\n  Encore LE-only: " + leOnlyDecision
                    + "\n  Encore connect LE: " + connectLeDecision
                    + "\n  Encore reconnect: " + reconnectStatus;
        }

        /**
         * Reports the firmware's own dual-connection conditions for X4, as OplusDualModeManagerImpl evaluates them,
         * followed by a second line listing the installed dual-mode whitelist apps.
         */
        String prerequisites(Object adm) {
            try {
                Object extension = admExtension.get(adm);
                Object adapterService = adapter.get(adm);
                if (extension == null || adapterService == null) {
                    return "state=unavailable\n  Encore low latency apps: ";
                }
                VendorBindings vendor = vendorBindings(extension);
                Object dual = vendor.dualInstance.get(null);
                if (dual == null) {
                    return "state=unavailable\n  Encore low latency apps: ";
                }
                PrerequisiteBindings bindings = prerequisiteBindings(dual.getClass());
                boolean lowLatency = flag(bindings.hasLowLatency, dual);
                StringBuilder out = new StringBuilder("state=ok")
                        .append(" feature=").append(bindings.featureEnabled.getBoolean(dual))
                        .append(" powerSave=").append(bindings.powerSave.getBoolean(dual))
                        .append(" lowLatency=").append(lowLatency)
                        .append(" whitelistBypass=").append(whitelistHooksInstalled && routingEnabled());
                BluetoothDevice x4 = null;
                for (Object item : (Set<?>) bondedDevices.invoke(adapterService)) {
                    if (item instanceof BluetoothDevice device && TARGET_NAME.equals(device.getName())
                            && (x4 == null || flag(bindings.supportDual, dual, device))) {
                        x4 = device;
                    }
                }
                if (x4 == null) {
                    out.append(" device=none");
                } else {
                    out.append(" device=found")
                            .append(" dual=").append(flag(bindings.supportDual, dual, x4))
                            .append(" pref=").append(flag(bindings.preference, dual, x4))
                            .append(" needed=").append(flag(vendor.dualNeeded, dual, x4));
                    Object preferences = bindings.preferenceManager.get(dual);
                    Object keyDevice = bindings.keyDevice.invoke(dual, x4);
                    Object key = preferences == null || keyDevice == null ? null
                            : bindings.generateKey.invoke(preferences, keyDevice);
                    BluetoothDevice master = keyDevice instanceof BluetoothDevice device ? device : x4;
                    out.append(" prefKey=").append(key)
                            .append(" hfp=").append(policy(service(headsetService, adapterService), master))
                            .append(" a2dp=").append(policy(service(a2dpService, adapterService), master));
                    Object le = service(leService, adapterService);
                    if (le != null) {
                        int leDevices = 0;
                        for (Object item : (List<?>) leConnected.invoke(le)) {
                            if (item instanceof BluetoothDevice device && TARGET_NAME.equals(device.getName())) {
                                leDevices++;
                            }
                        }
                        out.append(" le=").append(leDevices);
                    }
                }
                Object helper = bindings.helper.get(dual);
                Object apps = helper == null ? null : bindings.installedApps.get(helper);
                out.append("\n  Encore low latency apps: ");
                if (apps instanceof Set<?> set) {
                    synchronized (set) {
                        out.append(String.join(",", set.stream().map(String::valueOf).sorted().toList()));
                    }
                }
                return out.toString();
            } catch (ReflectiveOperationException | RuntimeException error) {
                return "state=error " + error.getClass().getSimpleName() + "\n  Encore low latency apps: ";
            }
        }

        /** The profile's connection policy for the device, or the failure as text. */
        private String policy(Object profile, BluetoothDevice device) {
            if (profile == null) {
                return "none";
            }
            try {
                Method method = profile.getClass().getMethod("getConnectionPolicy", BluetoothDevice.class);
                method.setAccessible(true);
                return String.valueOf(method.invoke(profile, device));
            } catch (java.lang.reflect.InvocationTargetException error) {
                return "error:" + error.getCause().getClass().getSimpleName();
            } catch (ReflectiveOperationException | RuntimeException error) {
                return "error:" + error.getClass().getSimpleName();
            }
        }

        void watchRouteSettings() {
            if (routeSettings != null) {
                try {
                    routeSettings.registerOnSharedPreferenceChangeListener(routeSettingChanged);
                } catch (RuntimeException error) {
                    report(Log.WARN, "Could not observe X4 routing settings", error);
                }
            }
        }

        private boolean routingEnabled() {
            return routeSettings == null
                    || routeSettings.getBoolean(RouteSettings.ROUTE_ENABLED, RouteSettings.DEFAULT_ROUTE_ENABLED);
        }

        private boolean gameVndEnabled() {
            return routingEnabled() && routeSettings != null && routeSettings.getBoolean(RouteSettings.GAME_VND, false);
        }

        private boolean sceneLockedToGame() {
            return routeSettings != null && RouteSettings.SCENE_GAME.equals(
                    routeSettings.getString(RouteSettings.SCENE_LOCK, RouteSettings.SCENE_FOLLOW));
        }

        /** Records the system's own game state and returns the value the LE Audio stack should receive. */
        synchronized boolean inGameFor(boolean requested) {
            systemInGame = requested;
            appliedInGame = requested || (sceneLockedToGame() && x4LeActive);
            describeScene();
            return appliedInGame;
        }

        void onLeActiveChanged(BluetoothDevice device) {
            x4LeActive = device != null && TARGET_NAME.equals(device.getName());
            applySceneLock();
        }

        /** Debug builds: marks X4 leaving LE Audio and a following switch to A2DP as a fallback. */
        void traceActiveChange(int profile, BluetoothDevice device) {
            boolean x4 = isX4(device);
            if (profile == BluetoothProfile.LE_AUDIO) {
                if (x4 && !x4LeActive) {
                    trace("X4 became the LE Audio device");
                } else if (!x4 && x4LeActive) {
                    x4LeLostAt = SystemClock.elapsedRealtime();
                    trace("X4 left LE Audio, LE Audio device is now " + describe(device));
                }
            } else if (profile == BluetoothProfile.A2DP && x4) {
                long since = SystemClock.elapsedRealtime() - x4LeLostAt;
                trace(x4LeLostAt != 0 && since <= FALLBACK_WINDOW_MS
                        ? "FALLBACK: X4 moved from LE Audio to A2DP " + since + " ms after leaving LE Audio"
                        : "X4 became the A2DP device, LE Audio active=" + x4LeActive);
            }
        }

        /** Debug builds: who removes the LE Audio device while X4 uses it. */
        void traceLeRemoval(String source) {
            if (x4LeActive) {
                trace(source + " while X4 is on LE Audio" + callers());
            }
        }

        /** Debug builds: who makes X4 the A2DP device. */
        void traceA2dpActivation(BluetoothDevice device) {
            if (isX4(device)) {
                trace("A2dpService.setActiveDevice(X4), LE Audio active=" + x4LeActive + callers());
            }
        }

        /**
         * Debug builds: records calls to the firmware methods that decide whether X4 stays on LE Audio, including
         * those that changed in newer firmware (CSIP member gate, HFP audio handling, LE Audio disconnection).
         * The hooks only observe; a member this firmware lacks is reported as missing in "Encore debug:".
         */
        synchronized void installDebugTraces(Object adm) {
            if (debugTracesInstalled) {
                return;
            }
            Object extension;
            try {
                extension = admExtension.get(adm);
            } catch (ReflectiveOperationException error) {
                return;
            }
            if (extension == null) {
                return;
            }
            debugTracesInstalled = true;
            ClassLoader aosp = adm.getClass().getClassLoader();
            ClassLoader vendor = extension.getClass().getClassLoader();
            String le = "com.android.bluetooth.le_audio.LeAudioService";
            String adms = "com.android.bluetooth.btservice.ActiveDeviceManager";
            String admExt = ADM_EXT;
            traceCalls("csipMember", aosp, "com.android.bluetooth.csip.CsipSetCoordinatorService",
                    "notifySetMemberAvailable", false, false);
            traceCalls("csipGate", vendor, "com.oplus.bluetooth.leaudio.OplusLeAudioRemoteDevice",
                    "oplusShouldNotifySetMemberAvailable", false, false);
            traceCalls("hfpAudio", aosp, "com.android.bluetooth.hfp.HeadsetService",
                    "onAudioStateChangedFromStateMachine", false, false);
            traceCalls("leDisconnected", aosp, le, "deviceDisconnected", true, false);
            traceCalls("leGroupActive", aosp, le, "handleGroupTransitToActive", false, false);
            traceCalls("leGroupInactive", aosp, le, "handleGroupTransitToInactive", true, false);
            traceCalls("fallbackDevice", aosp, adms, "setFallbackDeviceActiveLocked", true, false);
            traceCalls("dualModeUpdate", aosp, adms, "updateLeAudioActiveDeviceIfDualMode", true, false);
            traceCalls("dualNeeded", vendor, DUAL_MODE_MANAGER, "isDualConnectionNeeded", false, true);
            traceCalls("needLeaActive", vendor, DUAL_MODE_MANAGER, "needLeaActive", false, true);
            traceCalls("switchToBr", vendor, DUAL_MODE_MANAGER, "shouldSwitchToBrWhenLeDisconnected", true, false);
            traceCalls("preferenceDisconnect", vendor, DUAL_MODE_MANAGER, "disconnectLeaGroupForPreference", true,
                    false);
            traceCalls("multiConn", vendor, DUAL_MODE_MANAGER, "handleEarbudsMultiConnOccupied", false, false);
            traceCalls("leaConnected", vendor, admExt, "oplusHandleLeaConnected", false, false);
            traceCalls("dualModeLe", vendor, admExt, "trySetLeAudioActiveDeviceWhenDualModeNeeded", false, false);
            traceCalls("a2dpBefore", vendor, "com.oplus.bluetooth.a2dp.OplusA2dpServiceExtImpl",
                    "oplusSetActiveBefore", false, false);
            traceCalls("lowLatencyEnter", vendor, LOW_LATENCY_STATE_MACHINE + "$NormalState",
                    "processEnterLowLatency", false, false);
            traceCalls("lowLatencyExit", vendor, LOW_LATENCY_STATE_MACHINE + "$LowLatencyState",
                    "processExitLowLatency", false, false);
        }

        /**
         * Hooks every overload of the method. Calls with Bluetooth device arguments are recorded only when one of
         * them is X4; changesOnly records a call only when its result differs from the previous one.
         */
        private void traceCalls(String key, ClassLoader loader, String className, String methodName,
                boolean withCallers, boolean changesOnly) {
            try {
                String label = className.substring(className.lastIndexOf('.') + 1) + "." + methodName;
                int hooked = 0;
                for (Method target : load(loader, className).getDeclaredMethods()) {
                    if (!target.getName().equals(methodName) || Modifier.isAbstract(target.getModifiers())) {
                        continue;
                    }
                    boolean returns = target.getReturnType() != void.class;
                    hook(target).setExceptionMode(ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        recordCall(label, chain.getArgs(), returns ? String.valueOf(result) : null, withCallers,
                                changesOnly);
                        return result;
                    });
                    traceHooks.incrementAndGet();
                    hooked++;
                }
                if (hooked == 0) {
                    throw new NoSuchMethodException(className + "." + methodName);
                }
                traces.put(key, "ok");
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                traces.put(key, "missing:" + missingMember(error));
            }
        }

        private void recordCall(String label, List<Object> args, String result, boolean withCallers,
                boolean changesOnly) {
            boolean hasDevice = false;
            boolean hasX4 = false;
            StringBuilder call = new StringBuilder(label).append('(');
            for (int index = 0; index < args.size(); index++) {
                Object arg = args.get(index);
                call.append(index == 0 ? "" : ", ");
                if (arg instanceof BluetoothDevice device) {
                    hasDevice = true;
                    hasX4 |= isX4(device);
                    call.append(describe(device));
                } else {
                    call.append(arg);
                }
            }
            call.append(')');
            if (hasDevice && !hasX4) {
                return;
            }
            if (changesOnly && result != null && result.equals(traceResults.put(call.toString(), result))) {
                return;
            }
            trace(call + (result == null ? "" : " -> " + result) + (withCallers ? callers() : ""));
        }

        private void trace(String message) {
            report(Log.INFO, "TRACE " + message + " [" + Thread.currentThread().getName() + "]");
        }

        /** The nearest Bluetooth and OPLUS frames on the current stack, innermost first. */
        private String callers() {
            StringBuilder callers = new StringBuilder();
            int count = 0;
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                String owner = frame.getClassName();
                if ((owner.startsWith("com.oplus.") || owner.startsWith("com.android.bluetooth.")) && count < 10) {
                    callers.append(" <- ").append(owner.substring(owner.lastIndexOf('.') + 1)).append('.')
                            .append(frame.getMethodName());
                    count++;
                }
            }
            return callers.toString();
        }

        private boolean isX4(BluetoothDevice device) {
            return device != null && TARGET_NAME.equals(device.getName());
        }

        private String describe(BluetoothDevice device) {
            if (device == null) {
                return "null";
            }
            String address = device.getAddress();
            return device.getName() + " " + address.substring(Math.max(0, address.length() - 5));
        }

        /**
         * Resolves the vendor bindings that routing and Game_Vnd need once the OPLUS extension exists, so missing
         * firmware members show up in diagnostics before X4 connects.
         */
        void checkVendorFeatures(Object adm) {
            Object extension;
            try {
                extension = admExtension.get(adm);
            } catch (ReflectiveOperationException error) {
                return;
            }
            if (extension == null) {
                return;
            }
            try {
                vendorBindings(extension);
                feature("dualMode", null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                feature("dualMode", error);
                report(Log.WARN, "Dual-mode bindings unavailable; X4 routing disabled", error);
            }
            try {
                GameVndControl.verify(extension.getClass().getClassLoader());
                feature("gameVnd", null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                feature("gameVnd", error);
                report(Log.WARN, "Game_Vnd bindings unavailable", error);
            }
        }

        /**
         * ColorOS wear detection re-selects earbuds when they are put on. For dual-mode earbuds it chooses LE Audio
         * only while the system is in ultra game mode and otherwise makes them the HFP and A2DP device, which drops
         * X4 back to LHDC. While X4 routing is enabled, answer that one check as if game mode were on so the
         * firmware takes its own LE Audio branch; it still skips LE Audio when the earbuds' SCO or CIS is occupied.
         */
        synchronized void installWearCheckHooks(Object adm) {
            if (wearHooksInstalled) {
                return;
            }
            try {
                Object extension = admExtension.get(adm);
                if (extension == null) {
                    return;
                }
                ClassLoader loader = extension.getClass().getClassLoader();
                Method process = method(load(loader, WEAR_CHECK), "processHeadsetStatusChanged",
                        String.class, boolean.class, boolean.class, boolean.class);
                Method ultraGameMode = method(load(loader, LOW_LATENCY_SERVICE), "isUltraGameMode");
                install(process, chain -> {
                    noteWearStatus((String) chain.getArg(0), (boolean) chain.getArg(1), (boolean) chain.getArg(2),
                            (boolean) chain.getArg(3));
                    if (!wearSelectsX4((String) chain.getArg(0), (boolean) chain.getArg(1))) {
                        return chain.proceed();
                    }
                    wearKeepsLe.set(true);
                    try {
                        return chain.proceed();
                    } finally {
                        wearKeepsLe.remove();
                    }
                });
                install(ultraGameMode, chain -> {
                    Object result = chain.proceed();
                    if (Boolean.TRUE.equals(wearKeepsLe.get()) && !Boolean.TRUE.equals(result)
                            && calledByWearStatusChange()) {
                        wearDecision = "Kept X4 on LE Audio after it was put on";
                        report(Log.INFO, wearDecision);
                        return true;
                    }
                    return result;
                });
                deoptimize(process);
                wearHooksInstalled = true;
                feature("wear", null);
                wearDecision = "Watching wear check";
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                wearHooksInstalled = true;
                feature("wear", error);
                wearDecision = "Wear check bindings unavailable";
                report(Log.WARN, wearDecision, error);
            }
        }

        /**
         * ColorOS keeps the LE Audio connection of dual-mode earbuds only while an app from its dual-mode whitelist
         * is installed (OplusDualModeManagerImpl.isDualConnectionNeeded → hasLowLatencyPackage). While X4 routing is
         * enabled, answer that one condition as met when the firmware evaluates X4, so no whitelist app is needed.
         * The other conditions, and every other headset, keep the firmware's own answer.
         * When the last whitelist app is removed, onLowLatencyPackageChanged disconnects LE Audio from every
         * dual-mode headset without asking isDualConnectionNeeded; that disconnect is skipped for X4 only.
         */
        synchronized void installWhitelistHooks(Object adm) {
            if (whitelistHooksInstalled) {
                return;
            }
            try {
                Object extension = admExtension.get(adm);
                if (extension == null) {
                    return;
                }
                ClassLoader loader = extension.getClass().getClassLoader();
                Class<?> dualMode = load(loader, DUAL_MODE_MANAGER);
                Method needed = method(dualMode, "isDualConnectionNeeded", BluetoothDevice.class);
                Method installedApp = method(dualMode, "hasLowLatencyPackage");
                Method appsChanged = method(dualMode, "onLowLatencyPackageChanged", boolean.class, boolean.class);
                Method leDisconnect = method(load(loader, "com.android.bluetooth.le_audio.LeAudioService"),
                        "disconnect", BluetoothDevice.class);
                install(needed, chain -> {
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                    if (device == null || !routingEnabled() || !TARGET_NAME.equals(device.getName())) {
                        return chain.proceed();
                    }
                    checkingX4DualConnection.set(true);
                    try {
                        return chain.proceed();
                    } finally {
                        checkingX4DualConnection.remove();
                    }
                });
                install(installedApp, chain -> {
                    Object result = chain.proceed();
                    if (Boolean.TRUE.equals(checkingX4DualConnection.get()) && !Boolean.TRUE.equals(result)) {
                        noteWhitelistDecision("Passed the dual-mode whitelist check for X4");
                        return true;
                    }
                    return result;
                });
                install(appsChanged, chain -> {
                    if (!routingEnabled()) {
                        return chain.proceed();
                    }
                    whitelistAppsChanged.set(true);
                    try {
                        return chain.proceed();
                    } finally {
                        whitelistAppsChanged.remove();
                    }
                });
                install(leDisconnect, chain -> {
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                    if (Boolean.TRUE.equals(whitelistAppsChanged.get()) && device != null
                            && TARGET_NAME.equals(device.getName())) {
                        noteWhitelistDecision("Kept X4 LE Audio after the last whitelist app was removed");
                        return false;
                    }
                    return chain.proceed();
                });
                deoptimize(needed);
                deoptimize(appsChanged);
                whitelistHooksInstalled = true;
                feature("whitelist", null);
                whitelistDecision = "Watching dual-mode whitelist check";
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                whitelistHooksInstalled = true;
                feature("whitelist", error);
                whitelistDecision = "Dual-mode whitelist bindings unavailable";
                report(Log.WARN, whitelistDecision, error);
            }
        }

        /**
         * Leaving a whitelist game, ColorOS's LowLatencyState.processExitLowLatency restores the codec settings and,
         * while LE Audio is active, removes the LE Audio device and waits in ExitingLowLatencyState to restore classic
         * audio, which drops X4 to LHDC. For X4 with routing enabled, run it as if LE Audio were inactive: the codec
         * settings are still restored and the machine goes straight back to NormalState, whose own attempt to drop
         * LE Audio shortly after is refused by keepLeThroughGameExit.
         */
        synchronized void installGameExitHook(Object adm) {
            if (gameExitHookInstalled) {
                return;
            }
            try {
                Object extension = admExtension.get(adm);
                if (extension == null) {
                    return;
                }
                ClassLoader loader = extension.getClass().getClassLoader();
                Class<?> machine = load(loader, LOW_LATENCY_STATE_MACHINE);
                Class<?> lowLatencyState = load(loader, LOW_LATENCY_STATE_MACHINE + "$LowLatencyState");
                Method exit = method(lowLatencyState, "processExitLowLatency");
                Method processMessage = method(lowLatencyState, "processMessage", Message.class);
                Field outer = field(lowLatencyState, "this$0");
                Field leAudioActive = field(machine, "mIsLEAudioActive");
                Field lowLatencyDevice = field(machine, "mDevice");
                install(exit, chain -> {
                    Object stateMachine = outer.get(chain.getThisObject());
                    BluetoothDevice device = (BluetoothDevice) lowLatencyDevice.get(stateMachine);
                    if (!routingEnabled() || !x4LeActive || device == null || !TARGET_NAME.equals(device.getName())
                            || !leAudioActive.getBoolean(stateMachine)) {
                        return chain.proceed();
                    }
                    gameExitKeepLeUntil = SystemClock.elapsedRealtime() + GAME_EXIT_KEEP_LE_MS;
                    leAudioActive.setBoolean(stateMachine, false);
                    try {
                        return chain.proceed();
                    } finally {
                        leAudioActive.setBoolean(stateMachine, true);
                        report(Log.INFO, "Kept X4 on LE Audio while leaving game low latency");
                    }
                });
                deoptimize(processMessage);
                gameExitHookInstalled = true;
                feature("gameExit", null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                gameExitHookInstalled = true;
                feature("gameExit", error);
                report(Log.WARN, "Game low latency exit bindings unavailable", error);
            }
        }

        /**
         * When a headset is first paired, OplusLeAudioPhonePolicyExt.oplusInitProfilePriorities allows LE Audio only if
         * auto-connect profiles are supported or the headset is an OPPO dual-mode one, so other LE Audio headsets end
         * up with LE Audio forbidden. With the LE-only option on, pass auto-connect as supported for headsets that
         * advertise LE Audio and are not dual-mode: the firmware then allows LE Audio and volume control and, in its
         * own non-coexistence branch, forbids HFP and A2DP, so the headset uses LE Audio (LC3) only. The firmware only
         * initialises unset policies, so this takes effect when a headset is paired again.
         */
        synchronized void installLeOnlyHook(Object adm) {
            if (leOnlyHookInstalled) {
                return;
            }
            try {
                Object extension = admExtension.get(adm);
                if (extension == null) {
                    return;
                }
                ClassLoader loader = extension.getClass().getClassLoader();
                Method init = method(load(loader, LE_AUDIO_POLICY_EXT), "oplusInitProfilePriorities", boolean.class,
                        BluetoothDevice.class, ParcelUuid[].class);
                Class<?> dualMode = load(loader, DUAL_MODE_MANAGER);
                Field dualInstance = field(dualMode, "sInstance");
                Method supportDual = method(dualMode, "isSupportDualConnection", BluetoothDevice.class);
                install(init, chain -> {
                    BluetoothDevice device = (BluetoothDevice) chain.getArg(1);
                    ParcelUuid[] uuids = (ParcelUuid[]) chain.getArg(2);
                    if ((boolean) chain.getArg(0) || !leOnlyEnabled() || device == null || uuids == null
                            || !Arrays.asList(uuids).contains(LE_AUDIO_UUID)) {
                        return chain.proceed();
                    }
                    Object dual = dualInstance.get(null);
                    if (dual != null && flag(supportDual, dual, device)) {
                        return chain.proceed();
                    }
                    String address = device.getAddress();
                    leOnlyDecision = "Allowed LE Audio only for " + address.substring(address.length() - 5) + " ("
                            + device.getName() + ")";
                    report(Log.INFO, leOnlyDecision);
                    return chain.proceed(new Object[] {true, device, uuids});
                });
                leOnlyHookInstalled = true;
                feature("leOnly", null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                leOnlyHookInstalled = true;
                feature("leOnly", error);
                report(Log.WARN, "LE-only pairing bindings unavailable", error);
            }
        }

        /**
         * Outside ultra game mode, ColorOS picks classic audio for dual-mode earbuds wherever it chooses between LE
         * Audio and classic audio: when LE Audio connects (oplusHandleLeaConnected), when another device's ACL drops
         * (trySetLeAudioActiveDeviceWhenDualModeNeeded) and when the earbuds' other connection is released or another
         * app asks (needLeaActive). Each gate first checks isDualConnectionNeeded for the device it is about to choose
         * and then isUltraGameMode. While X4 routing is enabled, answer isUltraGameMode as true inside these gates when
         * that check was for X4, so the firmware takes its own LE Audio branch with its SCO, CIS and wear checks
         * instead of activating A2DP first and leaving Encore to route X4 back.
         */
        synchronized void installConnectLeHooks(Object adm) {
            if (connectLeHooksInstalled) {
                return;
            }
            try {
                Object extension = admExtension.get(adm);
                if (extension == null) {
                    return;
                }
                ClassLoader loader = extension.getClass().getClassLoader();
                Class<?> admExt = load(loader, ADM_EXT);
                Class<?> dualMode = load(loader, DUAL_MODE_MANAGER);
                List<Method> gates = List.of(
                        method(admExt, "oplusHandleLeaConnected", BluetoothDevice.class),
                        method(admExt, "trySetLeAudioActiveDeviceWhenDualModeNeeded", load(loader, WEAR_CHECK_TYPE),
                                String.class),
                        method(dualMode, "needLeaActive", BluetoothDevice.class));
                Method needed = method(dualMode, "isDualConnectionNeeded", BluetoothDevice.class);
                Method ultraGameMode = method(load(loader, LOW_LATENCY_SERVICE), "isUltraGameMode");
                List<HookHandle> handles = new ArrayList<>();
                try {
                    for (Method gate : gates) {
                        String name = gate.getName();
                        handles.add(install(gate, chain -> {
                            if (!routingEnabled()) {
                                return chain.proceed();
                            }
                            String outer = leGate.get();
                            leGate.set(name);
                            leGateX4.remove();
                            try {
                                return chain.proceed();
                            } finally {
                                if (outer == null) {
                                    leGate.remove();
                                } else {
                                    leGate.set(outer);
                                }
                                leGateX4.remove();
                            }
                        }));
                    }
                    handles.add(install(needed, chain -> {
                        Object result = chain.proceed();
                        if (leGate.get() != null) {
                            leGateX4.set(isX4((BluetoothDevice) chain.getArg(0)));
                        }
                        return result;
                    }));
                    handles.add(install(ultraGameMode, chain -> {
                        Object result = chain.proceed();
                        String gate = leGate.get();
                        if (gate != null && Boolean.TRUE.equals(leGateX4.get()) && !Boolean.TRUE.equals(result)
                                && routingEnabled()) {
                            noteConnectLe("Chose LE Audio for X4 in " + gate);
                            return true;
                        }
                        return result;
                    }));
                } catch (RuntimeException | LinkageError error) {
                    release(handles);
                    throw error;
                }
                for (Method gate : gates) {
                    deoptimize(gate);
                }
                connectLeHooksInstalled = true;
                feature("connectLe", null);
                connectLeDecision = "Watching LE Audio selection";
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                connectLeHooksInstalled = true;
                feature("connectLe", error);
                connectLeDecision = "LE Audio selection bindings unavailable";
                report(Log.WARN, connectLeDecision, error);
            }
        }

        /** needLeaActive is also a binder call other apps make; report a repeated decision at most every 10 s. */
        private void noteConnectLe(String decision) {
            long now = SystemClock.elapsedRealtime();
            if (!decision.equals(connectLeDecision) || now - connectLeReportedAt > 10000) {
                connectLeDecision = decision;
                connectLeReportedAt = now;
                report(Log.INFO, decision);
            }
        }

        private boolean leOnlyEnabled() {
            return routeSettings != null && routeSettings.getBoolean(RouteSettings.LE_ONLY_THIRD_PARTY, false);
        }

        /** Refuses the low latency state machine's LE Audio removal for X4 right after leaving game low latency. */
        private boolean keepLeThroughGameExit() {
            if (!x4LeActive || SystemClock.elapsedRealtime() > gameExitKeepLeUntil) {
                return false;
            }
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().startsWith(LOW_LATENCY_STATE_MACHINE)) {
                    lastRemoval = "Kept X4 on LE Audio after game low latency exit <- " + frame.getClassName() + "."
                            + frame.getMethodName();
                    report(Log.INFO, lastRemoval);
                    return true;
                }
            }
            return false;
        }

        /** The firmware checks dual connection often; report only when the decision changes. */
        private void noteWhitelistDecision(String decision) {
            if (!decision.equals(whitelistDecision)) {
                whitelistDecision = decision;
                report(Log.INFO, decision);
            }
        }

        private boolean wearSelectsX4(String address, boolean wearing) {
            if (!wearing || address == null || !routingEnabled()) {
                return false;
            }
            try {
                BluetoothDevice device = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address);
                return TARGET_NAME.equals(device.getName());
            } catch (RuntimeException error) {
                return false;
            }
        }

        /** Diagnostic: records every wear status change the firmware processes. */
        private void noteWearStatus(String address, boolean wearing, boolean switchOn, boolean realBroadcast) {
            String name = null;
            try {
                name = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address).getName();
            } catch (RuntimeException ignored) {
                // Keep the event even if the name cannot be read.
            }
            String tail = address == null || address.length() < 5 ? String.valueOf(address)
                    : address.substring(address.length() - 5);
            report(Log.INFO, "Wear status " + tail + " (" + name + ") wearing=" + wearing + " switch=" + switchOn
                    + " real=" + realBroadcast + " x4Le=" + x4LeActive);
        }

        /**
         * While X4 is the active LE Audio device, refuses to make it the A2DP device. ColorOS does the same in
         * OplusA2dpServiceExtImpl.oplusSetActiveBefore, but only in ultra game mode; without it, wear check's AVRCP
         * handler (earbuds put back on and resuming playback) activates A2DP and the dual-mode logic drops LE Audio.
         */
        boolean keepX4OnLe(BluetoothDevice device) {
            if (device == null || !x4LeActive || !routingEnabled() || !TARGET_NAME.equals(device.getName())) {
                return false;
            }
            StringBuilder caller = new StringBuilder("Kept X4 on LE Audio, refused A2DP activation");
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                String owner = frame.getClassName();
                if ((owner.startsWith("com.oplus.") || owner.startsWith("com.android.bluetooth."))
                        && !owner.startsWith("com.android.bluetooth.a2dp.")) {
                    caller.append(" <- ").append(owner).append('.').append(frame.getMethodName());
                    break;
                }
            }
            wearDecision = caller.toString();
            report(Log.INFO, wearDecision);
            return true;
        }

        /** True only when the wear-status handler itself asks, not its helper checks. */
        private boolean calledByWearStatusChange() {
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(WEAR_CHECK)) {
                    return frame.getMethodName().equals("processHeadsetStatusChanged");
                }
            }
            return false;
        }

        /** Records who selects X4 for calls while its LE Audio route is active; ColorOS then drops LE Audio. */
        void noteHfpActivation(BluetoothDevice device) {
            if (device == null || !x4LeActive || !TARGET_NAME.equals(device.getName())) {
                return;
            }
            StringBuilder caller = new StringBuilder("HFP activation while X4 LE Audio active");
            for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                String owner = frame.getClassName();
                if (owner.startsWith("com.oplus.") || owner.startsWith("com.android.bluetooth.")
                        || owner.startsWith("android.bluetooth.")) {
                    caller.append(" <- ").append(owner).append('.').append(frame.getMethodName());
                }
            }
            report(Log.INFO, caller.toString());
        }

        /** Keeps the LE Audio stack in game state while X4 is the active LE Audio device and the lock is on. */
        private synchronized void applySceneLock() {
            boolean desired = systemInGame || (sceneLockedToGame() && x4LeActive);
            if (desired != appliedInGame) {
                try {
                    Object le = service(leService, adapterInstance.get(null));
                    Object nativeInterface = le == null ? null : leNativeInterface.get(le);
                    if (nativeInterface == null) {
                        sceneDecision = "LE Audio service unavailable";
                        return;
                    }
                    leSetInGameNative.invoke(nativeInterface, desired);
                    appliedInGame = desired;
                    report(Log.INFO, "LE Audio in-game state set to " + desired);
                } catch (ReflectiveOperationException | RuntimeException error) {
                    sceneDecision = "Could not apply scene lock";
                    report(Log.WARN, sceneDecision, error);
                    return;
                }
            }
            describeScene();
        }

        private void describeScene() {
            sceneDecision = "lock=" + (sceneLockedToGame() ? RouteSettings.SCENE_GAME : RouteSettings.SCENE_FOLLOW)
                    + " x4Active=" + x4LeActive + " system=" + systemInGame + " applied=" + appliedInGame;
        }

        private void onRouteSettingChanged(SharedPreferences settings, String key) {
            if (RouteSettings.RECONNECT_REQUEST.equals(key)) {
                long id = settings.getLong(key, 0);
                reconnectHandler.post(() -> startReconnect(id));
                return;
            }
            if (RouteSettings.SCENE_LOCK.equals(key)) {
                Handler.createAsync(Looper.getMainLooper()).post(this::applySceneLock);
                return;
            }
            if (RouteSettings.ROUTE_ENABLED.equals(key) || RouteSettings.GAME_VND.equals(key)) {
                Handler.createAsync(Looper.getMainLooper()).post(() -> {
                    if (!gameVndEnabled()) {
                        clearGameVnd();
                    }
                    if (!routingEnabled()) {
                        pendingRoute.set(null);
                        hfpRetry.set(null);
                        lastRequestedGroup = INVALID_GROUP;
                        DeferredA2dp deferred = deferredA2dp.get();
                        if (deferred != null) {
                            Handler.createAsync(deferred.handler().getLooper()).post(() -> finishDirectRoute(deferred));
                        }
                        DeferredHfp held = deferredHfp.get();
                        if (held != null) {
                            Handler.createAsync(held.handler().getLooper()).post(() -> finishCallHfpWait(held));
                        }
                    }
                });
            }
        }

        private void startReconnect(long id) {
            if (id <= reconnectId) {
                return;
            }
            reconnectId = id;
            reconnectHandler.removeCallbacksAndMessages(null);
            try {
                Object adapterService = adapterInstance.get(null);
                List<BluetoothDevice> members = new ArrayList<>();
                if (adapterService != null) {
                    for (Object item : (Set<?>) bondedDevices.invoke(adapterService)) {
                        if (item instanceof BluetoothDevice device && TARGET_NAME.equals(device.getName())) {
                            members.add(device);
                        }
                    }
                }
                if (members.isEmpty()) {
                    reconnectState(id, adapterService == null ? "FAILED" : "NO_DEVICE");
                    return;
                }
                reconnectState(id, "DISCONNECTING");
                for (BluetoothDevice member : members) {
                    disconnectProfiles.invoke(adapterService, member, USER_DISCONNECT_REASON);
                }
                long deadline = SystemClock.uptimeMillis() + RECONNECT_DISCONNECT_TIMEOUT_MS;
                reconnectHandler.postDelayed(() -> awaitDisconnect(id, adapterService, members, deadline),
                        RECONNECT_POLL_MS);
            } catch (ReflectiveOperationException | RuntimeException error) {
                reconnectState(id, "FAILED");
                report(Log.WARN, "Could not disconnect X4", error);
            }
        }

        private void awaitDisconnect(long id, Object adapterService, List<BluetoothDevice> members, long deadline) {
            if (id != reconnectId) {
                return;
            }
            try {
                if (anyConnected(adapterService, members) && SystemClock.uptimeMillis() < deadline) {
                    reconnectHandler.postDelayed(() -> awaitDisconnect(id, adapterService, members, deadline),
                            RECONNECT_POLL_MS);
                    return;
                }
                reconnectState(id, "CONNECTING");
                for (BluetoothDevice member : members) {
                    connectProfiles.invoke(adapterService, member);
                }
                long connectDeadline = SystemClock.uptimeMillis() + RECONNECT_CONNECT_TIMEOUT_MS;
                reconnectHandler.postDelayed(() -> awaitConnect(id, adapterService, members, connectDeadline),
                        RECONNECT_POLL_MS);
            } catch (ReflectiveOperationException | RuntimeException error) {
                reconnectState(id, "FAILED");
                report(Log.WARN, "Could not reconnect X4", error);
            }
        }

        private void awaitConnect(long id, Object adapterService, List<BluetoothDevice> members, long deadline) {
            if (id != reconnectId) {
                return;
            }
            try {
                if (anyConnected(adapterService, members)) {
                    reconnectState(id, "DONE");
                } else if (SystemClock.uptimeMillis() < deadline) {
                    reconnectHandler.postDelayed(() -> awaitConnect(id, adapterService, members, deadline),
                            RECONNECT_POLL_MS);
                } else {
                    reconnectState(id, "TIMEOUT");
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                reconnectState(id, "FAILED");
                report(Log.WARN, "Could not check X4 connection", error);
            }
        }

        private boolean anyConnected(Object adapterService, List<BluetoothDevice> members)
                throws ReflectiveOperationException {
            for (BluetoothDevice member : members) {
                if (flag(deviceConnected, adapterService, member)) {
                    return true;
                }
            }
            return false;
        }

        private void reconnectState(long id, String state) {
            reconnectStatus = id + " " + state;
            report(Log.INFO, "X4 reconnect " + reconnectStatus);
        }

        void prepareGameVnd(Object nativeInterface, BluetoothDevice device) {
            if (device == null || !gameVndEnabled()) {
                return;
            }
            try {
                BluetoothDevice classic = (BluetoothDevice) findBrDevice.invoke(device);
                if (classic == null) {
                    classic = device;
                }
                if (!TARGET_NAME.equals(classic.getName())) {
                    return;
                }
                Object adapterService = leNativeAdapter.get(nativeInterface);
                Object adm = adapterAdm.get(adapterService);
                Handler current = adm == null ? null : (Handler) handler.get(adm);
                if (current == null) {
                    return;
                }
                Object a2dp = service(a2dpService, adapterService);
                Object extension = admExtension.get(adm);
                if (a2dp == null || extension == null) {
                    return;
                }
                Object active = a2dpActive.invoke(a2dp);
                if ((active != null && !classic.equals(active))
                        || routeBlocker(adm, (Context) adapterService, extension) != null) {
                    return;
                }
                VendorBindings bindings = vendorBindings(extension);
                Object dual = bindings.dualInstance.get(null);
                if (dual != null && flag(bindings.dualNeeded, dual, classic)
                        && !flag(bindings.occupied, dual, classic)) {
                    requestGameVnd(extension, a2dp, classic, null, current);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                report(Log.WARN, "Could not prepare WALT before X4 LE connection", error);
            }
        }

        private synchronized void requestGameVnd(Object extension, Object a2dp, BluetoothDevice classic,
                BluetoothDevice lead, Handler prepareHandler) {
            if (!gameVndEnabled()) {
                clearGameVnd();
                gameVndDecision = "Off";
                return;
            }
            if (classic.equals(gameVndClassic)) {
                if (lead != null) {
                    gameVndLead = lead;
                }
                notifyEarbudWalt(a2dp, classic);
                return;
            }
            if (extension == null) {
                return;
            }
            try {
                if (gameVnd == null) {
                    gameVnd = new GameVndControl(extension.getClass().getClassLoader());
                }
                if (prepareHandler != null) {
                    long requestId = ++gameVndRequestId;
                    Handler timeout = Handler.createAsync(prepareHandler.getLooper());
                    if (!timeout.postDelayed(() -> expireUnclaimedGameVnd(requestId), WALT_PREPARE_TIMEOUT_MS)) {
                        return;
                    }
                }
                gameVnd.setMode(false, true);
                gameVndClassic = classic;
                gameVndLead = lead;
                gameVndDecision = prepareHandler == null ? "Requested WALT for active X4 route"
                        : "Requested WALT before X4 LE routing";
                report(Log.INFO, gameVndDecision);
                applyGameCodecConfig(true);
                notifyEarbudWalt(a2dp, classic);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                gameVndClassic = null;
                gameVndLead = null;
                gameVndDecision = "Could not request WALT";
                report(Log.WARN, gameVndDecision, error);
            }
        }

        private void notifyEarbudWalt(Object a2dp, BluetoothDevice classic) {
            if (classic.equals(gameVndRemote)) {
                return;
            }
            try {
                if ((int) a2dpConnectionState.invoke(a2dp, classic) == BluetoothProfile.STATE_CONNECTED) {
                    gameVnd.sendEarbudMode(classic, true);
                    gameVndRemote = classic;
                    gameVndRemoteDecision = "Requested earbud WALT for X4";
                    report(Log.INFO, gameVndRemoteDecision);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                gameVndRemoteDecision = "Could not request earbud WALT";
                report(Log.WARN, gameVndRemoteDecision, error);
            }
        }

        private synchronized void expireUnclaimedGameVnd(long requestId) {
            if (requestId == gameVndRequestId && gameVndLead == null) {
                clearGameVnd();
            }
        }

        synchronized void clearGameVndForOtherDevice(BluetoothDevice device) {
            if (device != null && gameVndClassic != null
                    && !gameVndClassic.equals(device) && !device.equals(gameVndLead)) {
                clearGameVnd();
            }
        }

        private synchronized void clearGameVnd() {
            if (gameVndClassic == null) {
                return;
            }
            try {
                boolean systemGame = flag(propertyBoolean, null, "persist.bluetooth.real.gamemode", false);
                boolean systemWalt = gameVnd.isSystemWalt();
                gameVnd.setMode(systemGame, systemWalt);
                gameVndRequestId++;
                gameVndClassic = null;
                gameVndLead = null;
                gameVndDecision = "Released X4 WALT request";
                if (systemGame) {
                    gameCodecApplied = false;
                    gameCodecDecision = "Left to system game mode";
                } else {
                    applyGameCodecConfig(false);
                }
                if (gameVndRemote != null) {
                    try {
                        gameVnd.sendEarbudMode(gameVndRemote, systemWalt);
                        gameVndRemoteDecision = "Requested restore of X4 earbud WALT";
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                        gameVndRemoteDecision = "Could not request restore of X4 earbud WALT";
                        report(Log.WARN, gameVndRemoteDecision, error);
                    } finally {
                        gameVndRemote = null;
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                gameVndDecision = "Could not release WALT";
                report(Log.WARN, gameVndDecision, error);
            }
        }

        /**
         * The platform half of ColorOS game low latency, as OplusBluetoothLeaLowLatency.setLeAudioCodecConfig does it
         * on Qualcomm: broadcasts the LC3 codec config to the Qualcomm Bluetooth stack (GCP_TX for game, MEDIA_TX
         * otherwise) and tells the audio HAL the game mode, 2 with WALT and 0 when released. Releasing only undoes a
         * config Encore applied.
         */
        private void applyGameCodecConfig(boolean game) {
            if (!game && !gameCodecApplied) {
                return;
            }
            try {
                Context context = (Context) adapterInstance.get(null);
                if (context == null) {
                    gameCodecDecision = "Adapter service unavailable";
                    return;
                }
                Intent intent = new Intent(QTI_UPDATE_CODEC_CONFIG)
                        .putExtra("qti.bluetooth.extra.CODEC_ID", "LC3")
                        .putExtra("qti.bluetooth.extra.CODEC_CONFIG", game ? "GCP_TX" : "MEDIA_TX")
                        .putExtra("qti.bluetooth.extra.CHANNEL_MODE", "STEREO");
                context.sendBroadcastAsUser(intent, allUsers());
                AudioManager audio = context.getSystemService(AudioManager.class);
                if (audio != null) {
                    audio.setParameters(game ? "AudioGameMode=2" : "AudioGameMode=0");
                }
                gameCodecApplied = game;
                gameCodecDecision = game ? "GCP_TX, AudioGameMode=2" : "MEDIA_TX, AudioGameMode=0";
                report(Log.INFO, "Game_Vnd codec config: " + gameCodecDecision);
            } catch (ReflectiveOperationException | RuntimeException error) {
                gameCodecDecision = "Could not apply codec config";
                report(Log.WARN, gameCodecDecision, error);
            }
        }

        /** UserHandle.ALL is hidden; the Bluetooth process can read it, otherwise fall back to its own user. */
        private UserHandle allUsers() {
            try {
                return (UserHandle) UserHandle.class.getField("ALL").get(null);
            } catch (ReflectiveOperationException | RuntimeException error) {
                return android.os.Process.myUserHandle();
            }
        }

        boolean deferA2dp(Object adm, Object a2dp, BluetoothDevice device) throws ReflectiveOperationException {
            if (adm == null || device == null || !routingEnabled()) {
                return false;
            }
            DeferredA2dp existing = deferredA2dp.get();
            if (existing != null && !existing.device().equals(device)) {
                deferredA2dp.compareAndSet(existing, null);
            }
            if (!TARGET_NAME.equals(device.getName()) || a2dpActive.invoke(a2dp) != null) {
                return false;
            }
            Object adapterService = adapter.get(adm);
            AudioManager audio = (AudioManager) audioManager.get(adm);
            Object le = service(leService, adapterService);
            if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL || le == null
                    || gameModeActive((Context) adapterService)) {
                return false;
            }
            synchronized (queueLock) {
                if (!routingEnabled()) {
                    return false;
                }
                existing = deferredA2dp.get();
                if (existing != null) {
                    return existing.adm() == adm && existing.device().equals(device);
                }
                if (device.equals(directTried) || (int) leActiveGroup.invoke(le) != INVALID_GROUP) {
                    return false;
                }
                Handler current = (Handler) handler.get(adm);
                if (current == null) {
                    return false;
                }
                DeferredA2dp request = new DeferredA2dp(adm, current, a2dp, device);
                deferredA2dp.set(request);
                Handler timeout = Handler.createAsync(current.getLooper());
                if (!timeout.postDelayed(() -> finishDirectRoute(request), DIRECT_ROUTE_WAIT_MS)) {
                    deferredA2dp.compareAndSet(request, null);
                    return false;
                }
                directTried = device;
                directResult = "Waiting for X4 LE Audio before A2DP";
            }
            Object extension = admExtension.get(adm);
            requestGameVnd(extension, a2dp, device, null, (Handler) handler.get(adm));
            schedule(adm);
            return true;
        }

        void onA2dpDisconnected(BluetoothDevice device) {
            synchronized (queueLock) {
                if (device != null && device.equals(directTried)) {
                    directTried = null;
                    deferredA2dp.set(null);
                }
            }
            synchronized (this) {
                if (device != null && device.equals(gameVndClassic)) {
                    clearGameVnd();
                }
            }
        }

        private void finishDirectRoute(DeferredA2dp request) {
            if (!deferredA2dp.compareAndSet(request, null)) {
                return;
            }
            try {
                Object adm = request.adm();
                if (handler.get(adm) != request.handler() || a2dpActive.invoke(request.a2dp()) != null
                        || (int) a2dpConnectionState.invoke(request.a2dp(), request.device())
                                != BluetoothProfile.STATE_CONNECTED) {
                    directResult = "A2DP replay no longer applicable";
                    return;
                }
                Object le = service(leService, adapter.get(adm));
                if (le != null && (int) leActiveGroup.invoke(le) != INVALID_GROUP) {
                    directResult = "LE Audio active at the end of the A2DP wait";
                    return;
                }
                clearGameVnd();
                directResult = "A2DP fallback accepted=" + flag(restoreA2dp, adm, request.device(), false);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                lastFailure = error + " cause=" + error.getCause();
                report(Log.WARN, "Could not finish direct X4 route selection", error);
            }
        }

        /**
         * A route check that runs during a call stops at "Audio mode is not normal", and when X4's LE Audio connects
         * mid-call the firmware's own LE selection skips it because SCO is busy. None of the events that queue a
         * route check fire when the call ends, so X4 would stay on A2DP. Recheck once the call has ended; Telecom
         * restores MODE_NORMAL just before HFP tears SCO down, so wait for that to finish before checking.
         */
        synchronized void watchAudioMode(Object adm) {
            if (adm == modeWatchAdm) {
                return;
            }
            try {
                AudioManager audio = (AudioManager) audioManager.get(adm);
                Handler currentHandler = (Handler) handler.get(adm);
                if (audio == null || currentHandler == null) {
                    report(Log.WARN, "Audio mode watch unavailable: active device manager not ready");
                    return;
                }
                if (modeWatch != null && modeWatchAudio != null) {
                    try {
                        modeWatchAudio.removeOnModeChangedListener(modeWatch);
                    } catch (RuntimeException ignored) {
                        // The previous listener belonged to a stopped manager; nothing else to release.
                    }
                }
                AudioManager.OnModeChangedListener listener = mode -> {
                    if (mode != AudioManager.MODE_NORMAL || !routingEnabled()) {
                        return;
                    }
                    report(Log.INFO, "Audio mode returned to normal; rechecking X4 route");
                    currentHandler.postDelayed(() -> schedule(adm), CALL_END_SETTLE_MS);
                };
                audio.addOnModeChangedListener(currentHandler::post, listener);
                modeWatchAdm = adm;
                modeWatchAudio = audio;
                modeWatch = listener;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                report(Log.WARN, "Audio mode watch unavailable", error);
            }
        }

        void schedule(Object adm) {
            if (adm == null || !routingEnabled()) {
                return;
            }
            try {
                Handler currentHandler = (Handler) handler.get(adm);
                if (currentHandler == null) {
                    report(Log.INFO, "Route check skipped: active device handler not ready");
                    return;
                }
                synchronized (queueLock) {
                    if (queuedHandler == currentHandler) {
                        return;
                    }
                    Looper looper = currentHandler.getLooper();
                    if (routeHandler == null || routeHandler.getLooper() != looper) {
                        routeHandler = Handler.createAsync(looper);
                    }
                    boolean queued = routeHandler.postDelayed(() -> {
                        synchronized (queueLock) {
                            if (queuedHandler != currentHandler) {
                                return;
                            }
                            queuedHandler = null;
                        }
                        reevaluate(adm, currentHandler);
                    }, ROUTE_SETTLE_MS);
                    if (queued) {
                        queuedHandler = currentHandler;
                        scheduled.incrementAndGet();
                    } else {
                        lastFailure = "Route handler rejected task";
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                lastFailure = error.toString();
                report(Log.WARN, "Could not queue route check", error);
            }
        }

        boolean handleLeRemoval(Object le, boolean allowStartupProtection) {
            if (!routingEnabled()) {
                return false;
            }
            if (allowStartupProtection && keepLeThroughGameExit()) {
                return true;
            }
            try {
                int group = lastRequestedGroup;
                if (group == INVALID_GROUP || (int) leActiveGroup.invoke(le) != group) {
                    return false;
                }
                PendingRoute request = pendingRoute.get();
                boolean fromNormalState = false;
                boolean fromModeChange = false;
                boolean fromVendorLeSelection = false;
                boolean fromHfpSetup = false;
                boolean fromLowLatencyExit = false;
                StringBuilder caller = new StringBuilder("Group " + group + " deactivation");
                for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                    String owner = frame.getClassName();
                    String name = frame.getMethodName();
                    if (owner.startsWith("com.oplus.bluetooth.") || owner.startsWith("com.android.bluetooth.")) {
                        caller.append(" <- ").append(owner).append('.').append(name);
                    }
                    fromNormalState |= owner.equals(LOW_LATENCY_STATE_MACHINE + "$NormalState")
                            && name.equals("enter");
                    fromModeChange |= owner.equals(LOW_LATENCY_STATE_MACHINE + "$BaseState")
                            && name.equals("processLowLatencyModeChanged");
                    fromVendorLeSelection |= owner.equals(LOW_LATENCY_STATE_MACHINE)
                            && name.equals("setActiveDeviceForLea");
                    fromHfpSetup |= owner.equals("com.android.bluetooth.btservice.ActiveDeviceManager")
                            && (name.equals("handleHfpConnected") || name.equals("handleHfpActiveDeviceChanged"));
                    fromLowLatencyExit |= owner.equals(LOW_LATENCY_STATE_MACHINE + "$LowLatencyState")
                            && name.equals("processExitLowLatency");
                }
                boolean eligible = request != null && request.le() == le && request.group() == group
                        && pendingRoute.get() == request && canKeepRoute(request);
                boolean suppressed = eligible && routingEnabled() && allowStartupProtection && fromNormalState && fromModeChange
                        && fromVendorLeSelection && request.startupFallbackSuppressed().compareAndSet(false, true);
                if (!suppressed && request != null && request.le() == le && request.group() == group
                        && pendingRoute.compareAndSet(request, null)
                        && eligible && fromHfpSetup && !request.retry()) {
                    hfpRetry.set(request);
                }
                lastRemoval = (suppressed ? "Suppressed startup fallback: " : "Allowed: ") + caller;
                if (!suppressed) {
                    clearGameVnd();
                }
                if (!suppressed && fromLowLatencyExit) {
                    lowLatencyExitAt = SystemClock.elapsedRealtime();
                    lastRequestedGroup = INVALID_GROUP;
                    lastRemoval = "Will route X4 back to LE Audio after game low latency exit. " + lastRemoval;
                } else if (!suppressed && fromHfpSetup) {
                    lastRequestedGroup = INVALID_GROUP;
                    lastRemoval = "Will route X4 back to LE Audio after HFP setup. " + lastRemoval;
                }
                report(Log.INFO, lastRemoval);
                return suppressed;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                lastFailure = error + " cause=" + error.getCause();
                report(Log.WARN, "Could not check LE deactivation", error);
                return false;
            }
        }

        private boolean canKeepRoute(PendingRoute request) throws ReflectiveOperationException {
            if (SystemClock.elapsedRealtime() - request.startedAt() > STARTUP_FALLBACK_WINDOW_MS
                    || request.audio().getMode() != AudioManager.MODE_NORMAL
                    || request.wiredOutput().getBoolean(request.extension())
                    || gameModeActive(request.context())) {
                return false;
            }
            BluetoothDevice current = (BluetoothDevice) a2dpActive.invoke(request.a2dp());
            return (current == null || current.equals(request.classic()))
                    && (int) leConnectionState.invoke(request.le(), request.lead()) == BluetoothProfile.STATE_CONNECTED
                    && (int) leGroup.invoke(request.le(), request.lead()) == request.group();
        }

        void clearHfpRetry(BluetoothDevice device) {
            PendingRoute retry = hfpRetry.get();
            if (retry != null && retry.classic().equals(device)) {
                hfpRetry.compareAndSet(retry, null);
            }
        }

        private void reevaluate(Object adm, Handler currentHandler) {
            executed.incrementAndGet();
            try {
                if (!routingEnabled()) {
                    return;
                }
                if (handler.get(adm) != currentHandler) {
                    decision("Active device handler changed");
                    return;
                }
                Object adapterService = adapter.get(adm);
                Object a2dp = service(a2dpService, adapterService);
                Object le = service(leService, adapterService);
                if (a2dp == null || le == null) {
                    decision("Waiting for A2DP and LE Audio services");
                    return;
                }
                AudioManager audio = (AudioManager) audioManager.get(adm);
                if (audio != null && audio.getMode() == AudioManager.MODE_IN_CALL) {
                    routeCallToLe(adm, currentHandler, adapterService, le);
                    return;
                }
                BluetoothDevice classic = (BluetoothDevice) a2dpActive.invoke(a2dp);
                DeferredA2dp direct = deferredA2dp.get();
                boolean selectingDirect = classic == null && direct != null
                        && direct.adm() == adm && direct.a2dp() == a2dp;
                if (selectingDirect) {
                    classic = direct.device();
                    if ((int) a2dpConnectionState.invoke(a2dp, classic) != BluetoothProfile.STATE_CONNECTED) {
                        return;
                    }
                }
                PendingRoute retry = hfpRetry.get();
                if (retry != null && (SystemClock.elapsedRealtime() - retry.startedAt() > HFP_RETRY_WINDOW_MS
                        || (classic != null && !classic.equals(retry.classic())))) {
                    hfpRetry.compareAndSet(retry, null);
                    retry = null;
                }
                if (classic == null || !TARGET_NAME.equals(classic.getName())) {
                    if (classic != null || leActive.invoke(adm) == null) {
                        lastRequestedGroup = INVALID_GROUP;
                    }
                    decision("Classic media route is not X4");
                    return;
                }
                Object extension = admExtension.get(adm);
                if (extension == null) {
                    decision("Waiting for OPLUS route extension");
                    return;
                }
                String blocker = routeBlocker(adm, (Context) adapterService, extension);
                if (blocker != null) {
                    decision(blocker);
                    return;
                }
                if ((int) leActiveGroup.invoke(le) != INVALID_GROUP) {
                    decision("An LE Audio group is already active");
                    return;
                }
                Object dual = vendor.dualInstance.get(null);
                if (dual == null || !flag(vendor.dualNeeded, dual, classic)) {
                    decision("Waiting for X4 dual connection eligibility");
                    return;
                }
                if (flag(vendor.occupied, dual, classic)) {
                    decision("X4 SCO/CIS is occupied");
                    return;
                }
                BluetoothDevice lead = findConnectedLead(le, classic);
                if (lead == null) {
                    decision("Waiting for a stream-ready X4 LE Audio group");
                    return;
                }
                int groupId = (int) leGroup.invoke(le, lead);
                long exitSettling = lowLatencyExitAt + LOW_LATENCY_EXIT_SETTLE_MS - SystemClock.elapsedRealtime();
                if (lowLatencyExitAt != 0 && exitSettling > 0) {
                    decision("Waiting for game low latency exit to settle");
                    Handler.createAsync(currentHandler.getLooper()).postDelayed(() -> schedule(adm), exitSettling);
                    return;
                }
                boolean recoveringHfpFallback = retry != null && retry.le() == le
                        && retry.group() == groupId && retry.classic().equals(classic);
                if (groupId == lastRequestedGroup && !recoveringHfpFallback) {
                    decision("Already requested X4 group " + groupId + " for this route");
                    return;
                }
                if (hfpSetupPending(adm, adapterService, classic)) {
                    decision("Waiting for X4 HFP connection handling");
                    return;
                }
                Object activeClassic = a2dpActive.invoke(a2dp);
                if (selectingDirect ? activeClassic != null || deferredA2dp.get() != direct
                        : !classic.equals(activeClassic)) {
                    decision("Classic media route changed before activation");
                    return;
                }
                if (recoveringHfpFallback && !hfpRetry.compareAndSet(retry, null)) {
                    return;
                }
                lastRequestedGroup = groupId;
                PendingRoute request = new PendingRoute(le, a2dp, classic, lead,
                        (AudioManager) audioManager.get(adm), (Context) adapterService,
                        extension, vendor.wiredOutput, groupId,
                        SystemClock.elapsedRealtime(), recoveringHfpFallback, new AtomicBoolean());
                pendingRoute.set(request);
                requestGameVnd(extension, a2dp, classic, lead, null);
                boolean accepted = false;
                try {
                    accepted = routingEnabled() && flag(setLeActive, adm, lead, false);
                } finally {
                    if (!accepted) {
                        pendingRoute.compareAndSet(request, null);
                        clearGameVnd();
                    }
                }
                lastRequest = "X4 group " + groupId + " LE route request accepted=" + accepted
                        + ", direct=" + selectingDirect + ", HFP fallback retry=" + recoveringHfpFallback;
                decision(lastRequest);
                if (accepted) {
                    Handler verificationHandler = Handler.createAsync(currentHandler.getLooper());
                    verificationHandler.postDelayed(() -> verifyActiveGroup(adm, currentHandler, le, groupId),
                            VERIFY_DELAY_MS);
                    verificationHandler.postDelayed(() -> pendingRoute.compareAndSet(request, null),
                            STARTUP_FALLBACK_WINDOW_MS);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                lastFailure = error + " cause=" + error.getCause();
                report(Log.WARN, "X4 route check failed", error);
            }
        }

        /**
         * When X4 connects during a phone call, HFP usually becomes active first and takes the call over SCO, and
         * ColorOS then keeps the call there because the earbuds are occupied. Moving a call off SCO later makes the
         * earbuds drop out or play in one ear only, so hold X4's HFP activation instead (deferCallHfp) while its LE
         * Audio connects, then route the call straight to LE Audio here, the way Telecom moves it from the earpiece
         * when LE Audio is up first. Calls already on HFP, on another device, the earpiece or the speaker are left
         * alone, and so are VoIP calls (MODE_IN_COMMUNICATION), whose apps choose their own route.
         */
        private void routeCallToLe(Object adm, Handler currentHandler, Object adapterService, Object le)
                throws ReflectiveOperationException {
            DeferredHfp held = deferredHfp.get();
            if (held == null || held.adm() != adm) {
                decision("No held X4 call route");
                return;
            }
            if (leActive.invoke(adm) != null || !((Set<?>) hearingAids.invoke(adm)).isEmpty()
                    || flag(broadcasting, adm)) {
                decision("An LE Audio, hearing aid or broadcast route is active");
                return;
            }
            Object extension = admExtension.get(adm);
            if (extension == null || vendorBindings(extension).wiredOutput.getBoolean(extension)) {
                decision("Wired output is active or cannot be checked");
                return;
            }
            BluetoothDevice lead = findConnectedLead(le, held.device());
            if (lead == null) {
                currentHandler.postDelayed(() -> {
                    if (deferredHfp.get() == held) {
                        schedule(adm);
                    }
                }, CALL_ROUTE_RETRY_MS);
                decision("Waiting for a stream-ready X4 LE Audio group for the call");
                return;
            }
            int group = (int) leGroup.invoke(le, lead);
            long now = SystemClock.elapsedRealtime();
            if (callLeadSeenAt == 0) {
                callLeadSeenAt = now;
            }
            int missing = missingGroupMembers(le, group);
            if (missing > 0 && now - callLeadSeenAt < CALL_GROUP_WAIT_MS) {
                currentHandler.postDelayed(() -> {
                    if (deferredHfp.get() == held) {
                        schedule(adm);
                    }
                }, CALL_GROUP_POLL_MS);
                decision("Waiting for the other X4 earbud on LE Audio");
                return;
            }
            boolean accepted = routingEnabled() && flag(setLeActive, adm, lead, false);
            decision("Routed the call on X4 to LE Audio group " + group + " (" + missing
                    + " earbud(s) not connected), accepted=" + accepted);
            if (accepted && deferredHfp.compareAndSet(held, null)) {
                AudioManager audio = (AudioManager) audioManager.get(adm);
                currentHandler.postDelayed(() -> reportCallRoute(audio), CALL_ROUTE_VERIFY_MS);
            }
        }

        /**
         * Refuses to make X4 the HFP device during a phone call while its LE Audio is connecting or expected, so the
         * call never starts on SCO; routeCallToLe then routes it to LE Audio once both earbuds are connected, or
         * CALL_GROUP_WAIT_MS after the first one when only one is in use. Each HFP connection is held once, for at
         * most CALL_LE_WAIT_MS, after which HFP is activated so the call is not left without the earbuds.
         */
        boolean deferCallHfp(Object headset, BluetoothDevice device) {
            if (device == null || !routingEnabled() || !TARGET_NAME.equals(device.getName())) {
                return false;
            }
            try {
                Object adapterService = adapterInstance.get(null);
                Object adm = adapterService == null ? null : adapterAdm.get(adapterService);
                if (adm == null) {
                    return false;
                }
                AudioManager audio = (AudioManager) audioManager.get(adm);
                if (audio == null || audio.getMode() != AudioManager.MODE_IN_CALL) {
                    return false;
                }
                synchronized (queueLock) {
                    DeferredHfp existing = deferredHfp.get();
                    if (existing != null) {
                        return existing.device().equals(device);
                    }
                    if (device.equals(hfpHeldOnce)) {
                        return false;
                    }
                    Object le = service(leService, adapterService);
                    if (le == null || (int) leActiveGroup.invoke(le) != INVALID_GROUP
                            || !leExpected(adm, le, device)) {
                        return false;
                    }
                    Handler current = (Handler) handler.get(adm);
                    if (current == null) {
                        return false;
                    }
                    DeferredHfp request = new DeferredHfp(adm, current, headset, device);
                    if (!current.postDelayed(() -> finishCallHfpWait(request), CALL_LE_WAIT_MS)) {
                        return false;
                    }
                    deferredHfp.set(request);
                    hfpHeldOnce = device;
                    callLeadSeenAt = 0;
                }
                decision("Held X4 HFP during the call while LE Audio connects");
                schedule(adm);
                return true;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                lastFailure = error + " cause=" + error.getCause();
                report(Log.WARN, "Could not hold X4 HFP for LE Audio", error);
                return false;
            }
        }

        /**
         * A call stream is configured for the earbuds connected when the group is activated; an earbud that connects
         * a moment later does not join it, so the call plays in one ear. Counts the group members not yet connected.
         */
        private int missingGroupMembers(Object le, int group) throws ReflectiveOperationException {
            int missing = 0;
            for (Object item : (List<?>) leGroupDevices.invoke(le, group)) {
                if (item instanceof BluetoothDevice member
                        && (int) leConnectionState.invoke(le, member) != BluetoothProfile.STATE_CONNECTED) {
                    missing++;
                }
            }
            return missing;
        }

        private boolean leExpected(Object adm, Object le, BluetoothDevice device) throws ReflectiveOperationException {
            int state = (int) leConnectionState.invoke(le, device);
            if (state == BluetoothProfile.STATE_CONNECTING || state == BluetoothProfile.STATE_CONNECTED) {
                return true;
            }
            Object extension = admExtension.get(adm);
            if (extension == null) {
                return false;
            }
            VendorBindings bindings = vendorBindings(extension);
            Object dual = bindings.dualInstance.get(null);
            return dual != null && flag(bindings.dualNeeded, dual, device);
        }

        /** Ends an HFP hold: if LE Audio did not take X4 in time, activate HFP so calls keep reaching the earbuds. */
        private void finishCallHfpWait(DeferredHfp request) {
            if (!deferredHfp.compareAndSet(request, null)) {
                return;
            }
            try {
                Object le = service(leService, adapter.get(request.adm()));
                if (le != null && (int) leActiveGroup.invoke(le) != INVALID_GROUP) {
                    decision("LE Audio active at the end of the X4 HFP hold");
                    return;
                }
                if ((int) headsetConnectionState.invoke(request.headset(), request.device())
                        != BluetoothProfile.STATE_CONNECTED) {
                    decision("X4 HFP disconnected during the hold");
                    return;
                }
                decision("X4 LE Audio was not ready; released HFP, accepted="
                        + flag(hfpSetActive, request.headset(), request.device()));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                lastFailure = error + " cause=" + error.getCause();
                report(Log.WARN, "Could not release X4 HFP", error);
            }
        }

        void onHfpDisconnected(BluetoothDevice device) {
            synchronized (queueLock) {
                if (device != null && device.equals(hfpHeldOnce)) {
                    hfpHeldOnce = null;
                    DeferredHfp held = deferredHfp.get();
                    if (held != null && held.device().equals(device)) {
                        deferredHfp.compareAndSet(held, null);
                    }
                }
            }
        }

        /** Diagnostic: where the call actually plays after it was routed to LE Audio. */
        private void reportCallRoute(AudioManager audio) {
            AudioDeviceInfo device = audio.getCommunicationDevice();
            report(Log.INFO, "Call communication device after LE Audio routing: "
                    + (device == null ? "none" : "type=" + device.getType() + " " + device.getProductName()));
        }

        private void decision(String message) {
            if (!message.equals(lastDecision)) {
                lastDecision = message;
                report(Log.INFO, message);
            }
        }

        private boolean hfpSetupPending(Object adm, Object adapterService, BluetoothDevice device)
                throws ReflectiveOperationException {
            Object headset = service(headsetService, adapterService);
            if (headset == null) {
                return false;
            }
            int state = (int) headsetConnectionState.invoke(headset, device);
            if (state == BluetoothProfile.STATE_CONNECTING) {
                return true;
            }
            synchronized (admLock.get(adm)) {
                return state == BluetoothProfile.STATE_CONNECTED
                        && !((List<?>) hfpConnectedDevices.get(adm)).contains(device);
            }
        }

        private synchronized VendorBindings vendorBindings(Object extension) throws ReflectiveOperationException {
            if (vendor == null) {
                vendor = new VendorBindings(extension.getClass().getClassLoader());
            }
            return vendor;
        }

        private synchronized PrerequisiteBindings prerequisiteBindings(Class<?> dual) throws ReflectiveOperationException {
            if (prerequisiteBindings == null) {
                prerequisiteBindings = new PrerequisiteBindings(dual);
            }
            return prerequisiteBindings;
        }

        private String routeBlocker(Object adm, Context context, Object extension)
                throws ReflectiveOperationException {
            AudioManager audio = (AudioManager) audioManager.get(adm);
            if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL) {
                return "Audio mode is not normal";
            }
            if (vendorBindings(extension).wiredOutput.getBoolean(extension)) {
                return "Wired output is active or cannot be checked";
            }
            if (leActive.invoke(adm) != null || !((Set<?>) hearingAids.invoke(adm)).isEmpty()
                    || flag(broadcasting, adm)) {
                return "An LE Audio, hearing aid or broadcast route is active";
            }
            if (gameModeActive(context)) {
                return "System Bluetooth game mode has not exited";
            }
            return null;
        }

        private boolean gameModeActive(Context context) throws ReflectiveOperationException {
            return Settings.Global.getInt(context.getContentResolver(), "debug_gamemode_value", 0) != 0
                    || flag(propertyBoolean, null, "persist.bluetooth.real.gamemode", false);
        }

        private BluetoothDevice findConnectedLead(Object le, BluetoothDevice classic)
                throws ReflectiveOperationException {
            int classicGroup = (int) leGroup.invoke(le, classic);
            BluetoothDevice result = null;
            for (Object item : (List<?>) leConnected.invoke(le)) {
                if (!(item instanceof BluetoothDevice candidate)) {
                    continue;
                }
                int group = (int) leGroup.invoke(le, candidate);
                if (group == INVALID_GROUP || (group != classicGroup && !classic.equals(candidate)
                        && !classic.equals(findBrDevice.invoke(candidate)))) {
                    continue;
                }
                if (!flag(leStreamAvailable, le, group)) {
                    continue;
                }
                BluetoothDevice lead = (BluetoothDevice) leLead.invoke(le, candidate);
                if (lead == null || (int) leGroup.invoke(le, lead) != group
                        || (int) leConnectionState.invoke(le, lead) != BluetoothProfile.STATE_CONNECTED) {
                    continue;
                }
                if (result != null && !result.equals(lead)) {
                    report(Log.WARN, "Ambiguous X4 group; left route unchanged");
                    return null;
                }
                result = lead;
            }
            return result;
        }

        private void verifyActiveGroup(Object adm, Handler currentHandler, Object le, int groupId) {
            try {
                if (handler.get(adm) != currentHandler) {
                    return;
                }
                boolean active = (int) leActiveGroup.invoke(le) == groupId;
                if (!active) {
                    clearGameVnd();
                }
                lastVerification = "X4 group " + groupId + " active in LE Audio service=" + active;
                report(Log.INFO, lastVerification);
            } catch (ReflectiveOperationException | RuntimeException error) {
                report(Log.WARN, "Could not verify LE route", error);
            }
        }

        private static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
            return Class.forName(name, false, loader);
        }

        private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
            Field result = owner.getDeclaredField(name);
            result.setAccessible(true);
            return result;
        }

        private static Method method(Class<?> owner, String name, Class<?>... types) throws NoSuchMethodException {
            Method result = owner.getDeclaredMethod(name, types);
            result.setAccessible(true);
            return result;
        }

        private static boolean flag(Method method, Object receiver, Object... args)
                throws ReflectiveOperationException {
            return Boolean.TRUE.equals(method.invoke(receiver, args));
        }

        private static Object service(Method method, Object receiver) throws ReflectiveOperationException {
            return ((Optional<?>) method.invoke(receiver)).orElse(null);
        }
    }

    private static final class GameVndControl {
        private final Object channel;
        private final Object latency;
        private final Object smartAudio;
        private final Method setMode;
        private final Method getWalt;
        private final Method sendWalt;

        GameVndControl(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> cache = RouteHooks.load(loader, "com.oplus.bluetooth.common.OplusFeatureCache");
            Class<?> common = RouteHooks.load(loader, "com.oplus.bluetooth.common.IOplusCommonFeature");
            Class<?> channelType = RouteHooks.load(loader,
                    "com.oplus.bluetooth.common.interfaces.IOplusBluetoothNativeChannel");
            Class<?> channelImpl = RouteHooks.load(loader,
                    "com.oplus.bluetooth.feature.nativechannel.OplusBtNativeChannel");
            Class<?> latencyType = RouteHooks.load(loader,
                    "com.oplus.bluetooth.common.interfaces.IBluetoothA2dpLowLatencyMode");
            Class<?> smartAudioType = RouteHooks.load(loader,
                    "com.oplus.bluetooth.common.interfaces.IOplusBluetoothSmartAudio");
            Method get = RouteHooks.method(cache, "get", common);
            channel = channelImpl.cast(get.invoke(null, RouteHooks.field(channelType, "DEFAULT").get(null)));
            latency = get.invoke(null, RouteHooks.field(latencyType, "DEFAULT").get(null));
            smartAudio = get.invoke(null, RouteHooks.field(smartAudioType, "DEFAULT").get(null));
            setMode = RouteHooks.method(channelImpl, "setGameMode", boolean.class, boolean.class);
            getWalt = latency.getClass().getMethod("getWaltMode");
            sendWalt = RouteHooks.method(smartAudioType, "sendWaltMode", BluetoothDevice.class, boolean.class);
        }

        /**
         * Checks that the WALT entry points exist. The feature cache only hands out the real native channel once
         * the stack is up, so the instance itself is created when Game_Vnd is first requested.
         */
        static void verify(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> cache = RouteHooks.load(loader, "com.oplus.bluetooth.common.OplusFeatureCache");
            RouteHooks.method(cache, "get", RouteHooks.load(loader, "com.oplus.bluetooth.common.IOplusCommonFeature"));
            for (String type : List.of("com.oplus.bluetooth.common.interfaces.IOplusBluetoothNativeChannel",
                    "com.oplus.bluetooth.common.interfaces.IBluetoothA2dpLowLatencyMode")) {
                RouteHooks.field(RouteHooks.load(loader, type), "DEFAULT");
            }
            RouteHooks.method(RouteHooks.load(loader, "com.oplus.bluetooth.feature.nativechannel.OplusBtNativeChannel"),
                    "setGameMode", boolean.class, boolean.class);
            Class<?> smartAudioType = RouteHooks.load(loader,
                    "com.oplus.bluetooth.common.interfaces.IOplusBluetoothSmartAudio");
            RouteHooks.field(smartAudioType, "DEFAULT");
            RouteHooks.method(smartAudioType, "sendWaltMode", BluetoothDevice.class, boolean.class);
        }

        void setMode(boolean game, boolean walt) throws ReflectiveOperationException {
            setMode.invoke(channel, game, walt);
        }

        boolean isSystemWalt() throws ReflectiveOperationException {
            return RouteHooks.flag(getWalt, latency);
        }

        void sendEarbudMode(BluetoothDevice device, boolean enabled) throws ReflectiveOperationException {
            sendWalt.invoke(smartAudio, device, enabled);
        }
    }

    private static final class VendorBindings {
        final Field wiredOutput;
        final Field dualInstance;
        final Method dualNeeded;
        final Method occupied;

        VendorBindings(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> dual = RouteHooks.load(loader, DUAL_MODE_MANAGER);
            Class<?> adm = RouteHooks.load(loader, ADM_EXT);
            wiredOutput = RouteHooks.field(adm, "mOplusHasAddedWiredDevice");
            dualInstance = RouteHooks.field(dual, "sInstance");
            dualNeeded = RouteHooks.method(dual, "isDualConnectionNeeded", BluetoothDevice.class);
            occupied = RouteHooks.method(dual, "isEarbudsMultiConnOccupied", BluetoothDevice.class);
        }
    }

    private static final class PrerequisiteBindings {
        final Field featureEnabled;
        final Field powerSave;
        final Field helper;
        final Field preferenceManager;
        final Field installedApps;
        final Method supportDual;
        final Method preference;
        final Method hasLowLatency;
        final Method keyDevice;
        final Method generateKey;

        PrerequisiteBindings(Class<?> dual) throws ReflectiveOperationException {
            featureEnabled = RouteHooks.field(dual, "mIsDualModeFeatureEnabled");
            powerSave = RouteHooks.field(dual, "mIsPowerSaveMode");
            helper = RouteHooks.field(dual, "mDualModeHelper");
            preferenceManager = RouteHooks.field(dual, "mPreferenceManager");
            installedApps = RouteHooks.field(helper.getType(), "mInstalledLowLatencyPackages");
            supportDual = RouteHooks.method(dual, "isSupportDualConnection", BluetoothDevice.class);
            preference = RouteHooks.method(dual, "getDualConnectionPreference", BluetoothDevice.class);
            hasLowLatency = RouteHooks.method(dual, "hasLowLatencyPackage");
            keyDevice = RouteHooks.method(dual, "getPreferenceKeyDevice", BluetoothDevice.class);
            generateKey = RouteHooks.method(preferenceManager.getType(), "generatePreferenceKey", BluetoothDevice.class);
        }
    }
}
