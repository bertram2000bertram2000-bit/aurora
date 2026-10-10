package com.aurora.agent.service;

interface ISystemBridge {
    String runCommand(String id, String command, String cwd, int timeoutSeconds) = 0;
    void cancel(String id) = 1;
    int uid() = 2;
    byte[] screenshot(String id) = 3;
    int displayCreate(int width, int height, int dpi) = 4;
    byte[] displayShot() = 5;
    void displayDestroy() = 6;
    void destroy() = 16777114;
}
