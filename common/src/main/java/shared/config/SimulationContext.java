package shared.config;

/**
 * Shared simulation context singleton.
 * Holds settings that were previously accessed via BoundaryController / ServerController
 * from shared/ classes, breaking the circular dependency.
 *
 * Values are set by BoundaryController at initialization and when settings change.
 * Values are read by shared/ classes (ResultOutputManager, LinkStatusRecorder, ClientTimeManager).
 */
public class SimulationContext {
    private static final SimulationContext INSTANCE = new SimulationContext();

    private volatile String resultDir = "src/result";
    private volatile boolean largeScaleMode = false;
    private volatile LinkAccessor linkAccessor = null;

    private SimulationContext() {}

    public static SimulationContext getInstance() {
        return INSTANCE;
    }

    public String getResultDir() {
        return resultDir;
    }

    public void setResultDir(String dir) {
        this.resultDir = dir;
    }

    public boolean isLargeScaleMode() {
        return largeScaleMode;
    }

    public void setLargeScaleMode(boolean mode) {
        this.largeScaleMode = mode;
    }

    public LinkAccessor getLinkAccessor() {
        return linkAccessor;
    }

    public void setLinkAccessor(LinkAccessor accessor) {
        this.linkAccessor = accessor;
    }
}
