package android.hardware.camera2;

import android.os.Handler;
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
    public void openCamera(String id, CameraDevice.StateCallback callback, Handler handler) { opens.incrementAndGet(); }
}
