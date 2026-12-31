package android.hardware.camera2;

import android.hardware.camera2.params.InputConfiguration;
import android.hardware.camera2.params.OutputConfiguration;
import android.os.Handler;
import android.view.Surface;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** A camera that answers its configuration at once. Android keeps the constructors to this package. */
public class TestCamera extends CameraDevice {
    public final AtomicInteger captures = new AtomicInteger();
    public volatile boolean closed;
    private final Runnable whileBuildingRequest;

    public TestCamera(Runnable whileBuildingRequest) {
        this.whileBuildingRequest = whileBuildingRequest;
    }

    @Override public String getId() { return "0"; }
    @Override public void close() { closed = true; }
    @Override public CaptureRequest.Builder createCaptureRequest(int template) {
        whileBuildingRequest.run();
        return new CaptureRequest.Builder();
    }
    @Override public void createCaptureSession(List<Surface> outputs, CameraCaptureSession.StateCallback callback, Handler handler) {
        callback.onConfigured(new Session());
    }
    @Override public CaptureRequest.Builder createReprocessCaptureRequest(TotalCaptureResult result) { throw new UnsupportedOperationException(); }
    @Override public void createCaptureSessionByOutputConfigurations(List<OutputConfiguration> outputs, CameraCaptureSession.StateCallback callback, Handler handler) { throw new UnsupportedOperationException(); }
    @Override public void createReprocessableCaptureSession(InputConfiguration input, List<Surface> outputs, CameraCaptureSession.StateCallback callback, Handler handler) { throw new UnsupportedOperationException(); }
    @Override public void createReprocessableCaptureSessionByConfigurations(InputConfiguration input, List<OutputConfiguration> outputs, CameraCaptureSession.StateCallback callback, Handler handler) { throw new UnsupportedOperationException(); }
    @Override public void createConstrainedHighSpeedCaptureSession(List<Surface> outputs, CameraCaptureSession.StateCallback callback, Handler handler) { throw new UnsupportedOperationException(); }

    private final class Session extends CameraCaptureSession {
        @Override public CameraDevice getDevice() { return TestCamera.this; }
        @Override public int setRepeatingRequest(CaptureRequest request, CaptureCallback callback, Handler handler) { return captures.incrementAndGet(); }
        @Override public void close() { }
        @Override public void prepare(Surface surface) { throw new UnsupportedOperationException(); }
        @Override public void finalizeOutputConfigurations(List<OutputConfiguration> outputs) { throw new UnsupportedOperationException(); }
        @Override public int capture(CaptureRequest request, CaptureCallback callback, Handler handler) { throw new UnsupportedOperationException(); }
        @Override public int captureBurst(List<CaptureRequest> requests, CaptureCallback callback, Handler handler) { throw new UnsupportedOperationException(); }
        @Override public int setRepeatingBurst(List<CaptureRequest> requests, CaptureCallback callback, Handler handler) { throw new UnsupportedOperationException(); }
        @Override public void stopRepeating() { }
        @Override public void abortCaptures() { }
        @Override public boolean isReprocessable() { return false; }
        @Override public Surface getInputSurface() { return null; }
    }
}
