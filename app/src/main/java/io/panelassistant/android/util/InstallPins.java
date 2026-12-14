package io.panelassistant.android.util;

/** Package and certificate pairs accepted by both the app installer and the root helper. */
public final class InstallPins {
    public static final String APP_PACKAGE = "io.panelassistant.android";
    public static final String APP_CERT_SHA256 =
            "ac6193307fb0b70113aae205d7549406f96e063bc5491b67b1d5694a34b0e339";
    public static final String COMPANION_PACKAGE = "io.homeassistant.companion.android.minimal";
    public static final String COMPANION_CERT_SHA256 =
            "11194ba809b42ddf0e1a7dec6842a59c7ff1119c5482e95febffd5c6014daa5a";
    public static final String WEBVIEW_PACKAGE = "com.android.webview";
    public static final String WEBVIEW_CERT_SHA256_A =
            "518325ef7f96c0d1194c2e856b040d636166ffb846717d72fa87f4fae5be7bbb";
    public static final String WEBVIEW_CERT_SHA256_B =
            "32a2fc74d731105859e5a85df16d95f102d85b22099b8064c5d8915c61dad1e0";

    private InstallPins() {}

    public static boolean allows(String packageName, String certSha256) {
        if (APP_PACKAGE.equals(packageName)) return APP_CERT_SHA256.equals(certSha256);
        if (COMPANION_PACKAGE.equals(packageName)) return COMPANION_CERT_SHA256.equals(certSha256);
        if (WEBVIEW_PACKAGE.equals(packageName)) {
            return WEBVIEW_CERT_SHA256_A.equals(certSha256) ||
                    WEBVIEW_CERT_SHA256_B.equals(certSha256);
        }
        return false;
    }
}
