package android.media;

import android.os.Handler;
import android.view.Surface;

/** The SDK stub's reader has no surface to give a capture session. */
public class ImageReader implements AutoCloseable {
    private final Surface surface;
    public ImageReader(Surface surface) { this.surface = surface; }
    public static ImageReader newInstance(int width, int height, int format, int maxImages) { return new ImageReader(null); }
    public interface OnImageAvailableListener { void onImageAvailable(ImageReader reader); }
    public void setOnImageAvailableListener(OnImageAvailableListener listener, Handler handler) { }
    public Surface getSurface() { return surface; }
    @Override public void close() { }
}
