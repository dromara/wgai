package org.jeecg.modules.ros2.service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public class NavigationCaptureCheck {
    public static void main(String[] args) {
        LocalizationTrace trace = new LocalizationTrace();
        trace.event("before", Collections.emptyMap());
        Map<String, Object> start = trace.startNavigationCapture(Collections.singletonMap("mapName", "test-map"));
        String id = (String) start.get("captureId");
        long now=System.nanoTime();
        trace.plcTiming("feedback","read","block",now,now+1000000,null);
        trace.event("nav2-plan", Collections.singletonMap("pointCount", 23));
        trace.markStop(System.nanoTime(), System.currentTimeMillis(), 8, "unstable", Collections.emptyMap());
        trace.event("emergency-stop", Collections.singletonMap("s7AssertReturnedAfterMs", 15.0));
        reject(() -> trace.startNavigationCapture(Collections.emptyMap()));
        reject(() -> trace.finishNavigationCapture("wrong-id"));
        Map<String, Object> result = trace.finishNavigationCapture(id);
        List<?> rows = (List<?>) result.get("samples");
        String[] expected = {"before", "nav2-plan", "localization-stop", "emergency-stop"};
        if (rows.size() != expected.length) throw new AssertionError("Incomplete capture");
        for (int i = 0; i < expected.length; i++) {
            if (!expected[i].equals(((Map<?, ?>) rows.get(i)).get("source"))) {
                throw new AssertionError("Incorrect timeline ordering");
            }
        }
        trace.event("after", Collections.emptyMap());
        // PLC rows and columns are arrays recreated on export. Compare the wire content, not array identity.
        com.google.gson.Gson gson = new com.google.gson.Gson();
        if (!gson.toJsonTree(result).equals(gson.toJsonTree(trace.finishNavigationCapture(id))) || trace.status() == null) {
            throw new AssertionError("Retry changed the export or cleared the automatic stop trace");
        }
        System.out.println("PASS: pre-roll, navigation and stop events, stale IDs, retryable export and independent automatic stop trace");
    }

    private static void reject(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Invalid capture request was accepted");
    }
}
