package android.hardware.camera2.params;

import android.util.Size;

/** One output size, which the stubs report as empty and so within any cap. */
public class StreamConfigurationMap {
    public Size[] getOutputSizes(int format) { return new Size[] { new Size(640, 480) }; }
}
