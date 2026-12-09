package android.hardware.radio;

/** Compile-time stand-in (see build.gradle.kts): the framework's class is used on the device. */
public final class ProgramSelector {
    public static final int IDENTIFIER_TYPE_AMFM_FREQUENCY = 1;
    public static final int IDENTIFIER_TYPE_RDS_PI = 2;

    public static ProgramSelector createAmFmSelector(int band, int frequencyKhz) {
        throw new RuntimeException("stub");
    }

    public Identifier getPrimaryId() {
        throw new RuntimeException("stub");
    }

    public Identifier[] getSecondaryIds() {
        throw new RuntimeException("stub");
    }

    public static final class Identifier {
        public int getType() {
            throw new RuntimeException("stub");
        }

        public long getValue() {
            throw new RuntimeException("stub");
        }
    }
}
