package android.hardware.radio;

import java.util.List;
import java.util.Map;

/** Compile-time stand-in (see build.gradle.kts): the framework's class is used on the device. */
public abstract class RadioTuner {
    public static final int DIRECTION_UP = 0;
    public static final int DIRECTION_DOWN = 1;

    public static final int TUNER_RESULT_OK = 0;
    public static final int TUNER_RESULT_TIMEOUT = 5;
    public static final int TUNER_RESULT_CANCELED = 6;

    public abstract void close();

    public abstract int setMute(boolean mute);

    public abstract int scan(int direction, boolean skipSubChannel);

    /** API 34+; earlier frameworks throw UnsupportedOperationException (use {@link #scan}). */
    public int seek(int direction, boolean skipSubChannel) {
        throw new RuntimeException("stub");
    }

    public abstract void tune(ProgramSelector selector);

    public abstract int cancel();

    public Map<String, String> setParameters(Map<String, String> parameters) {
        throw new RuntimeException("stub");
    }

    public Map<String, String> getParameters(List<String> keys) {
        throw new RuntimeException("stub");
    }

    public abstract static class Callback {
        public void onError(int status) {
        }

        public void onTuneFailed(int result, ProgramSelector selector) {
        }

        public void onProgramInfoChanged(RadioManager.ProgramInfo info) {
        }

        public void onControlChanged(boolean control) {
        }

        public void onParametersUpdated(Map<String, String> parameters) {
        }
    }
}
