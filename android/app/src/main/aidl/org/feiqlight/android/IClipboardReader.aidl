package org.feiqlight.android;

interface IClipboardReader {
    String readText() = 0;
    String initializationError() = 1;
    void destroy() = 16777114;
}
