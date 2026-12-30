package Ellithium.Utilities.interactions;

/** Test-only bridge to ClickEffectMonitor's package-private route-rule names. */
public final class ClickEffectMonitorRouteAccess {
    private ClickEffectMonitorRouteAccess() {}

    public static String secretNames() {
        return ClickEffectMonitor.SECRET_PARAM_NAMES_JS;
    }
}
