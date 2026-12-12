package com.tapuseai.stealth;

interface IVirtualDisplayService {
    void destroy() = 16777114;

    int ensureDisplay(int width, int height, int densityDpi) = 1;
    int getDisplayId() = 2;
    void releaseDisplay() = 3;
    byte[] captureJpeg(int maxLongEdge, int quality) = 4;
    String launchComponent(String componentName) = 5;
    boolean tap(float x, float y) = 6;
    boolean swipe(float x1, float y1, float x2, float y2, int durationMs) = 7;
    boolean sendKeyEvent(int keyCode) = 8;
    String getDiagnostics() = 9;
    void setKeepAwake(boolean enabled) = 10;
    boolean keepDisplayAwake() = 11;
    int getDisplayGroupId() = 12;
    String inspectDisplaySecurity() = 13;
}
