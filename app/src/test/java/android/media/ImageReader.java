package android.media;

import android.view.Surface;

/** The SDK stub's reader has no surface to give a capture session. */
public class ImageReader implements AutoCloseable {
    private final Surface surface;
    public ImageReader(Surface surface) { this.surface = surface; }
    public Surface getSurface() { return surface; }
    @Override public void close() { }
}
