package android.hardware.radio;

import android.os.Handler;

import java.util.List;
import java.util.Map;

/** Compile-time stand-in (see build.gradle.kts): the framework's class is used on the device. */
public class RadioManager {
    public static final int STATUS_OK = 0;
    public static final int CLASS_AM_FM = 0;
    public static final int BAND_AM = 0;
    public static final int BAND_FM = 1;

    public int listModules(List<ModuleProperties> modules) {
        throw new RuntimeException("stub");
    }

    public RadioTuner openTuner(int moduleId, BandConfig config, boolean withAudio, RadioTuner.Callback callback,
            Handler handler) {
        throw new RuntimeException("stub");
    }

    public static class ModuleProperties {
        public int getId() {
            throw new RuntimeException("stub");
        }

        public String getServiceName() {
            throw new RuntimeException("stub");
        }

        public int getClassId() {
            throw new RuntimeException("stub");
        }

        public String getImplementor() {
            throw new RuntimeException("stub");
        }

        public String getProduct() {
            throw new RuntimeException("stub");
        }

        public BandDescriptor[] getBands() {
            throw new RuntimeException("stub");
        }
    }

    public static class BandDescriptor {
        public int getType() {
            throw new RuntimeException("stub");
        }

        public boolean isFmBand() {
            throw new RuntimeException("stub");
        }

        public int getLowerLimit() {
            throw new RuntimeException("stub");
        }

        public int getUpperLimit() {
            throw new RuntimeException("stub");
        }

        public int getSpacing() {
            throw new RuntimeException("stub");
        }
    }

    public static class BandConfig {
    }

    public static class ProgramInfo {
        public ProgramSelector getSelector() {
            throw new RuntimeException("stub");
        }

        public ProgramSelector.Identifier getLogicallyTunedTo() {
            throw new RuntimeException("stub");
        }

        public boolean isTuned() {
            throw new RuntimeException("stub");
        }

        public boolean isStereo() {
            throw new RuntimeException("stub");
        }

        public boolean isTrafficProgram() {
            throw new RuntimeException("stub");
        }

        public boolean isTrafficAnnouncementActive() {
            throw new RuntimeException("stub");
        }

        public int getSignalStrength() {
            throw new RuntimeException("stub");
        }

        public RadioMetadata getMetadata() {
            throw new RuntimeException("stub");
        }

        public Map<String, String> getVendorInfo() {
            throw new RuntimeException("stub");
        }
    }
}
