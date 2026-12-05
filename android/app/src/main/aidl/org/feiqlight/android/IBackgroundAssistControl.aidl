package org.feiqlight.android;

interface IBackgroundAssistControl {
    String restoreAssist() = 0;
    oneway void cancel() = 1;
    void destroy() = 16777114;
}
