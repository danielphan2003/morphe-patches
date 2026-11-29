package app.danielphan2003.patches.zalo;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;

/**
 * Returns Zalo's original vendor signing certificate from PackageManager.getPackageInfo for
 * com.zing.zalo without runtime native hooking or dynamic code loading.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class SignatureSpoof {
    private static final String ZALO_PACKAGE = "com.zing.zalo";

    // Original vendor certificate DER bytes (CN=zingtalk, RSA-1024, SHA-256 d86efe15...a25df).
    private static final String ORIGINAL_CERT_HEX =
        "3082019d30820106a00302010202044f178971300d06092a864886f70d010105050030133111300f" +
        "060355040313087a696e6774616c6b301e170d3132303131393033303933375a170d333730313132" +
        "3033303933375a30133111300f060355040313087a696e6774616c6b30819f300d06092a864886f7" +
        "0d010101050003818d0030818902818100d8dc86eeaccd8d7fe722391a3a1ae034082b24af0ca632" +
        "44d2ff12cc9fda4d6a9c1bdff5c587c648ac3e99e54852ca52cee01203cb99f594593ab1e023bcd8" +
        "a6be9b1e056c3de73631c56f85f5ed8576e850f67ddbca000b5338481df238a0d27c293b9e28b69a" +
        "ce24c9c9263063223832094c85201001b7be7f2107a452835f0203010001300d06092a864886f70d" +
        "010105050003818100aebd8af27fc3178b6082d1db7a5f66aad1db55c823145c5dd21fe721e229f9" +
        "0b7702738654432b5c5e8667f4995e9d206adb7d26c3db70f2c971638d44b762416df5d510a08526" +
        "ed91fdd1c1e8e6751d8832ec32154c11680e647e605c0e8612702c70524324a611424c69c4d3e43a" +
        "2756551eec5f4e4de966331194c74484a1";

    private static final Signature ORIGINAL_SIGNATURE = new Signature(ORIGINAL_CERT_HEX);

    private SignatureSpoof() {
    }

    public static PackageInfo getPackageInfo(PackageManager pm, String packageName, int flags)
        throws PackageManager.NameNotFoundException {
        PackageInfo info = pm.getPackageInfo(packageName, flags);
        spoofIfZalo(info, packageName);
        return info;
    }

    public static PackageInfo getPackageInfo(
        PackageManager pm,
        String packageName,
        PackageManager.PackageInfoFlags flags
    ) throws PackageManager.NameNotFoundException {
        PackageInfo info;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            info = pm.getPackageInfo(packageName, flags);
        } else {
            info = pm.getPackageInfo(packageName, 0);
        }
        spoofIfZalo(info, packageName);
        return info;
    }

    private static void spoofIfZalo(PackageInfo info, String packageName) {
        if (info == null || !ZALO_PACKAGE.equals(packageName)) {
            return;
        }
        if (info.signatures != null) {
            info.signatures = new Signature[] { ORIGINAL_SIGNATURE };
        }
    }
}
