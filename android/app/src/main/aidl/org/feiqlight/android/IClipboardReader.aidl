package org.feiqlight.android;

import android.os.Bundle;

interface IClipboardReader {
    String readText() = 0;
    String initializationError() = 1;
    Bundle readContent(String previousImageSource) = 2;
    void destroy() = 16777114;
}
