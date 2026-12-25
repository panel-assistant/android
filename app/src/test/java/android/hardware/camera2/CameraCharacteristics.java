package android.hardware.camera2;

import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Range;

/** The SDK stub describes no camera at all; this one offers an output size and nothing else. */
public class CameraCharacteristics {
    public static final class Key<T> { }

    public static final Key<Integer> LENS_FACING = new Key<>();
    public static final Key<Range<Integer>[]> CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES = new Key<>();
    public static final Key<StreamConfigurationMap> SCALER_STREAM_CONFIGURATION_MAP = new Key<>();

    @SuppressWarnings("unchecked")
    public <T> T get(Key<T> key) {
        return key == SCALER_STREAM_CONFIGURATION_MAP ? (T) new StreamConfigurationMap() : null;
    }
}
