package io.panelassistant.android.helper;

import com.android.apksig.ApkVerifier;
import com.android.apksig.apk.ApkFormatException;
import com.android.apksig.apk.ApkUtils;
import com.android.apksig.internal.apk.AndroidBinXmlParser;
import com.android.apksig.util.DataSource;
import com.android.apksig.util.DataSources;
import io.panelassistant.android.util.InstallPins;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.List;

/** Exit status consumed by the native helper before package installation. */
public final class VerifyApk {
    public static void main(String[] args) {
        int status = 20;
        String verdict = null;
        try {
            if (args.length == 2 && new File(args[1]).isAbsolute()) {
                int sdk = Integer.parseInt(args[0]);
                if (sdk >= 26) {
                    try (RandomAccessFile input = new RandomAccessFile(args[1], "r")) {
                        String acceptedPackage = acceptedPackage(DataSources.asDataSource(input), sdk);
                        if (acceptedPackage == null) {
                            status = 10;
                        } else {
                            status = InstallPins.COMPANION_PACKAGE.equals(acceptedPackage) ? 11 : 0;
                            verdict = status == 11
                                    ? "HAPANELD_APK_VERIFIED COMPANION\n"
                                    : "HAPANELD_APK_VERIFIED ALLOW\n";
                        }
                    }
                }
            }
        } catch (ApkFormatException | AndroidBinXmlParser.XmlParserException invalid) {
            status = 10;
        } catch (Exception | LinkageError unavailable) {
            status = 20;
        }
        if (verdict != null) {
            System.out.print(verdict);
            System.out.flush();
            if (System.out.checkError()) status = 20;
        }
        System.exit(status);
    }

    private static String acceptedPackage(DataSource apk, int sdk) throws Exception {
        ApkVerifier.Result result = new ApkVerifier.Builder(apk)
                .setMinCheckedPlatformVersion(sdk).setMaxCheckedPlatformVersion(sdk)
                .build().verify();
        if (!result.isVerified() || !(result.isVerifiedUsingV2Scheme() ||
                result.isVerifiedUsingV3Scheme() || result.isVerifiedUsingV31Scheme())) return null;
        List<X509Certificate> signers = result.getSignerCertificates();
        if (signers.size() != 1) return null;
        X509Certificate signer = signers.get(0);
        // apksig's summary reports the last v3 record when signers target different SDKs.
        // Require one identity across every scheme checked for this device.
        List<ApkVerifier.Result.V2SchemeSignerInfo> v2 = result.getV2SchemeSigners();
        if (v2.size() > 1 || (!v2.isEmpty() && !signer.equals(v2.get(0).getCertificate())) ||
                !sameV3Signer(result.getV3SchemeSigners(), signer) ||
                !sameV3Signer(result.getV31SchemeSigners(), signer)) return null;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(signer.getEncoded());
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) {
            hex.append(Character.forDigit((b & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(b & 15, 16));
        }
        String packageName = packageName(ApkUtils.getAndroidManifest(apk));
        return InstallPins.allows(packageName, hex.toString()) ? packageName : null;
    }

    private static boolean sameV3Signer(List<ApkVerifier.Result.V3SchemeSignerInfo> records,
                                        X509Certificate signer) {
        if (records.isEmpty()) return true;
        if (records.size() != 1) return false;
        ApkVerifier.Result.V3SchemeSignerInfo record = records.get(0);
        return signer.equals(record.getCertificate()) &&
                (record.getSigningCertificateLineage() == null ||
                        record.getSigningCertificateLineage().size() <= 1);
    }

    // Only the unqualified, literal package attribute on the manifest root names the package.
    private static String packageName(ByteBuffer manifest) throws AndroidBinXmlParser.XmlParserException {
        AndroidBinXmlParser xml = new AndroidBinXmlParser(manifest);
        while (xml.next() != AndroidBinXmlParser.EVENT_END_DOCUMENT) {
            if (xml.getEventType() != AndroidBinXmlParser.EVENT_START_ELEMENT) continue;
            if (!"manifest".equals(xml.getName()) || !xml.getNamespace().isEmpty()) return null;
            String name = null;
            for (int i = 0; i < xml.getAttributeCount(); i++) {
                if (!"package".equals(xml.getAttributeName(i))) continue;
                if (name != null || !xml.getAttributeNamespace(i).isEmpty() ||
                        xml.getAttributeValueType(i) != AndroidBinXmlParser.VALUE_TYPE_STRING) return null;
                name = xml.getAttributeStringValue(i);
            }
            return name;
        }
        return null;
    }
}
