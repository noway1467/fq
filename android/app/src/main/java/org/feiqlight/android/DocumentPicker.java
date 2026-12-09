package org.feiqlight.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import java.util.function.Consumer;

final class DocumentPicker {
    private DocumentPicker() { }

    static boolean open(Activity activity, Intent intent, int request, Consumer<String> error) {
        try {
            activity.startActivityForResult(intent, request);
            return true;
        } catch (ActivityNotFoundException missing) {
            error.accept("系统没有可用的文件选择器");
        } catch (SecurityException denied) {
            error.accept("系统拒绝打开文件选择器，请检查系统文件管理器是否可用");
        }
        return false;
    }
}
