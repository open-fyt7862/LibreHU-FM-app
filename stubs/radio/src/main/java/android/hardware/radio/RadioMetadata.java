package android.hardware.radio;

/** Compile-time stand-in (see build.gradle.kts): the framework's class is used on the device. */
public final class RadioMetadata {
    public static final String METADATA_KEY_RDS_PS = "android.hardware.radio.metadata.RDS_PS";
    public static final String METADATA_KEY_RDS_PTY = "android.hardware.radio.metadata.RDS_PTY";
    public static final String METADATA_KEY_RBDS_PTY = "android.hardware.radio.metadata.RBDS_PTY";
    public static final String METADATA_KEY_RDS_RT = "android.hardware.radio.metadata.RDS_RT";
    public static final String METADATA_KEY_TITLE = "android.hardware.radio.metadata.TITLE";
    public static final String METADATA_KEY_ARTIST = "android.hardware.radio.metadata.ARTIST";

    public boolean containsKey(String key) {
        throw new RuntimeException("stub");
    }

    public String getString(String key) {
        throw new RuntimeException("stub");
    }

    public int getInt(String key) {
        throw new RuntimeException("stub");
    }
}
