package io.github.lengsukq.opaldesk.daemon.platform;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioDeviceCallback;
import android.os.Handler;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** AOSP media-strategy non-default device APIs; unsupported vendors fail without forced speaker. */
final class AndroidHostMediaDeviceBackend implements HostMediaDevicePolicy.Backend {
    private final Context context;
    private AudioManager observedAudioManager;
    private AudioDeviceCallback audioDeviceCallback;
    AndroidHostMediaDeviceBackend(Context context) { this.context = context; }

    synchronized void observe(Handler handler, Runnable onChanged) {
        if (audioDeviceCallback != null || context == null) return;
        try {
            AudioManager manager = context.getSystemService(AudioManager.class);
            if (manager == null) return;
            AudioDeviceCallback callback = new AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { onChanged.run(); }
                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { onChanged.run(); }
            };
            manager.registerAudioDeviceCallback(callback, handler);
            observedAudioManager = manager;
            audioDeviceCallback = callback;
        } catch (RuntimeException | LinkageError e) {
            System.err.println("OPALDESK_AUDIO_DEVICE_OBSERVER_UNAVAILABLE " + e.getClass().getSimpleName());
        }
    }

    synchronized void stopObserving() {
        if (observedAudioManager != null && audioDeviceCallback != null) {
            try { observedAudioManager.unregisterAudioDeviceCallback(audioDeviceCallback); }
            catch (RuntimeException ignored) {}
        }
        observedAudioManager = null;
        audioDeviceCallback = null;
    }

    @Override public Set<HostMediaDevicePolicy.Device> displayOutputs() {
        AudioManager manager = context == null ? null : context.getSystemService(AudioManager.class);
        if (manager == null) throw new IllegalStateException("AudioManager unavailable");
        Set<HostMediaDevicePolicy.Device> devices = new LinkedHashSet<>();
        for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (HostMediaDevicePolicy.isDisplayOutput(info.getType())) {
                devices.add(new HostMediaDevicePolicy.Device(info.getType(), info.getAddress()));
            }
        }
        return devices;
    }

    private Object service() {
        Object audio = AndroidServices.getServiceInterface("audio", "android.media.IAudioService$Stub");
        if (audio == null) throw new IllegalStateException("audio service unavailable");
        return audio;
    }

    private int mediaStrategy() throws Exception {
        Class<?> strategy = Class.forName("android.media.audiopolicy.AudioProductStrategy");
        Class<?> attributes = Class.forName("android.media.AudioAttributes");
        Class<?> builder = Class.forName("android.media.AudioAttributes$Builder");
        Object b = builder.getConstructor().newInstance();
        builder.getMethod("setUsage", int.class).invoke(b, 1);
        Object media = builder.getMethod("build").invoke(b);
        Method supports = strategy.getMethod("supportsAudioAttributes", attributes);
        for (Object item : (List<?>) strategy.getMethod("getAudioProductStrategies").invoke(null)) {
            if (Boolean.TRUE.equals(supports.invoke(item, media))) {
                return ((Number) strategy.getMethod("getId").invoke(item)).intValue();
            }
        }
        throw new IllegalStateException("media strategy unavailable");
    }

    @Override public Set<HostMediaDevicePolicy.Device> nonDefaultOutputs() throws Exception {
        Object audio = service();
        Method get = audio.getClass().getMethod("getNonDefaultDevicesForStrategy", int.class);
        Object result = get.invoke(audio, mediaStrategy());
        if (!(result instanceof List)) throw new IllegalStateException("non-default query unavailable");
        Set<HostMediaDevicePolicy.Device> devices = new LinkedHashSet<>();
        for (Object item : (List<?>) result) {
            int type = ((Number) item.getClass().getMethod("getType").invoke(item)).intValue();
            if (HostMediaDevicePolicy.isDisplayOutput(type)) {
                String address = (String) item.getClass().getMethod("getAddress").invoke(item);
                devices.add(new HostMediaDevicePolicy.Device(type, address));
            }
        }
        return devices;
    }

    private boolean change(String method, HostMediaDevicePolicy.Device device) throws Exception {
        Object audio = service();
        Class<?> attr = Class.forName("android.media.AudioDeviceAttributes");
        Object value = attr.getConstructor(int.class, int.class, String.class)
                .newInstance(2, device.type, device.address);
        Object status = audio.getClass().getMethod(method, int.class, attr)
                .invoke(audio, mediaStrategy(), value);
        return status instanceof Number && ((Number) status).intValue() == 0;
    }

    @Override public boolean exclude(HostMediaDevicePolicy.Device device) throws Exception {
        return change("setDeviceAsNonDefaultForStrategy", device);
    }
    @Override public boolean restore(HostMediaDevicePolicy.Device device) throws Exception {
        return change("removeDeviceAsNonDefaultForStrategy", device);
    }
}
