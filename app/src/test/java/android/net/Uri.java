package android.net;

import android.os.Parcelable;
import java.net.URI;
import java.util.List;

/** Opt-in web addresses for caller tests; otherwise {@code parse} answers null, as the SDK stub does. */
public abstract class Uri implements Parcelable {
    private static final ThreadLocal<Boolean> parsing = new ThreadLocal<>();

    public static void beginAddressTest() { parsing.set(true); }
    public static void endAddressTest() { parsing.remove(); }

    public static Uri parse(String text) {
        // The SDK parses lazily and never throws for text; it does throw for null.
        return parsing.get() == null ? null : new Address(URI.create(text));
    }
    public static Uri fromParts(String scheme, String part, String fragment) { return null; }

    /** The parts of an address the app reads, as Android answers them: absent parts are null, no path is "". */
    private static final class Address extends DashboardPageOrigin {
        private final URI uri;
        Address(URI uri) { super(uri.toString()); this.uri = uri; }
        @Override public String getScheme() { return uri.getScheme(); }
        @Override public String getHost() { return uri.getHost(); }
        @Override public int getPort() { return uri.getPort(); }
        @Override public String getPath() { return uri.getPath(); }
        @Override public String getEncodedPath() { return uri.getRawPath(); }
        @Override public String getQuery() { return uri.getQuery(); }
        @Override public String getEncodedQuery() { return uri.getRawQuery(); }
        @Override public String getFragment() { return uri.getFragment(); }
        @Override public String getEncodedFragment() { return uri.getRawFragment(); }
    }

    public static final class Builder { }

    public abstract Builder buildUpon();
    public abstract String getAuthority();
    public abstract String getEncodedAuthority();
    public abstract String getEncodedFragment();
    public abstract String getEncodedPath();
    public abstract String getEncodedQuery();
    public abstract String getEncodedSchemeSpecificPart();
    public abstract String getEncodedUserInfo();
    public abstract String getFragment();
    public abstract String getHost();
    public abstract String getLastPathSegment();
    public abstract String getPath();
    public abstract List<String> getPathSegments();
    public abstract int getPort();
    public abstract String getQuery();
    public abstract String getScheme();
    public abstract String getSchemeSpecificPart();
    public abstract String getUserInfo();
    public abstract boolean isHierarchical();
    public abstract boolean isRelative();
}
