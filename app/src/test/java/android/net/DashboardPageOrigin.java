package android.net;

import android.os.Parcel;
import java.util.Collections;
import java.util.List;

/**
 * A page origin as the WebView reports it, on the plain JVM: a {@link Uri} whose text is the origin.
 *
 * The SDK's {@code Uri.parse} answers null without Android, and {@code Uri} can only be subclassed from this
 * package. The dashboard reads a permission request's origin only as text, so nothing else is answered.
 */
public final class DashboardPageOrigin extends Uri {
    private final String origin;

    public DashboardPageOrigin(String origin) {
        this.origin = origin;
    }

    @Override public String toString() { return origin; }

    @Override public Builder buildUpon() { return null; }
    @Override public String getAuthority() { return null; }
    @Override public String getEncodedAuthority() { return null; }
    @Override public String getEncodedFragment() { return null; }
    @Override public String getEncodedPath() { return null; }
    @Override public String getEncodedQuery() { return null; }
    @Override public String getEncodedSchemeSpecificPart() { return null; }
    @Override public String getEncodedUserInfo() { return null; }
    @Override public String getFragment() { return null; }
    @Override public String getHost() { return null; }
    @Override public String getLastPathSegment() { return null; }
    @Override public String getPath() { return null; }
    @Override public List<String> getPathSegments() { return Collections.emptyList(); }
    @Override public int getPort() { return -1; }
    @Override public String getQuery() { return null; }
    @Override public String getScheme() { return null; }
    @Override public String getSchemeSpecificPart() { return null; }
    @Override public String getUserInfo() { return null; }
    @Override public boolean isHierarchical() { return true; }
    @Override public boolean isRelative() { return false; }
    @Override public int describeContents() { return 0; }
    @Override public void writeToParcel(Parcel out, int flags) { }
}
