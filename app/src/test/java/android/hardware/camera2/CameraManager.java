package android.hardware.camera2;

import android.os.Handler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** One camera that counts the opens it is asked for and never answers them. */
public class CameraManager {
    public final AtomicInteger opens = new AtomicInteger();
    private final Runnable whileListing;

    public CameraManager(Runnable whileListing) { this.whileListing = whileListing; }

    public String[] getCameraIdList() {
        whileListing.run();
        return new String[] { "0" };
    }
    public CameraCharacteristics getCameraCharacteristics(String id) { return new CameraCharacteristics(); }

    public abstract static class AvailabilityCallback {
        public void onCameraAvailable(String cameraId) { }
        public void onCameraUnavailable(String cameraId) { }
    }

    /** Everybody watching for the camera to be opened or closed. */
    public final List<AvailabilityCallback> watchers = new ArrayList<>();
    private boolean inUse;

    /** Android tells a new watcher how things stand, and every watcher about each change. */
    public void registerAvailabilityCallback(AvailabilityCallback callback, Handler handler) {
        watchers.add(callback);
        tell(callback);
    }
    public void unregisterAvailabilityCallback(AvailabilityCallback callback) { watchers.remove(callback); }

    /** Somebody other than the caller of {@link #openCamera} opens or closes the camera. */
    public void setInUse(boolean inUse) {
        this.inUse = inUse;
        new ArrayList<>(watchers).forEach(this::tell);
    }
    private void tell(AvailabilityCallback callback) {
        if (inUse) callback.onCameraUnavailable("0"); else callback.onCameraAvailable("0");
    }

    public void openCamera(String id, CameraDevice.StateCallback callback, Handler handler) { opens.incrementAndGet(); }
}
