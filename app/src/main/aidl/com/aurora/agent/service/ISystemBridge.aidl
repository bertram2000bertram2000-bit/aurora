package com.aurora.agent.service;

interface ISystemBridge {
    String runCommand(String id, String command, String cwd, int timeoutSeconds) = 0;
    void cancel(String id) = 1;
    int uid() = 2;
    byte[] screenshot(String id) = 3;
    /** Opens one more background screen (up to four at once) and returns its display number. */
    int displayCreate(int width, int height, int dpi) = 4;
    /** Closes every background screen. */
    void displayDestroy() = 6;
    /** A JPEG of background screen [displayId], its longest side at most [maxEdge] pixels. */
    byte[] displayShotOf(int displayId, int maxEdge) = 7;
    /** Closes one background screen and the apps on it. */
    void displayDestroyOne(int displayId) = 8;
    /** Frame counts, frames per second, brightness and change since the last call, as JSON. */
    String displayStats(int displayId) = 9;
    /** The open background screens' numbers, as a JSON array. */
    String displayList() = 10;
    /** A finger from (x1, y1) to (x2, y2) over durationMs on background screen displayId (a tap when both points match). Empty when sent, otherwise why not. */
    String displayTouch(int displayId, int x1, int y1, int x2, int y2, int durationMs) = 11;
    /** One key press on background screen displayId (4 = back). Empty when sent, otherwise why not. */
    String displayKey(int displayId, int keyCode) = 12;
    /** Changes background screen displayId's size in place; the apps on it stay. */
    void displayResize(int displayId, int width, int height, int dpi) = 13;
    void destroy() = 16777114;
}
