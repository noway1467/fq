package org.feiqlight.android;

import android.Manifest;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.widget.Button;
import android.widget.LinearLayout;
import java.io.IOException;

/** 接收目录操作共用提交后刷新；目录请求代次与标签仍归 MainActivity 持有。 */
final class ReceivedDirectoryUi {
    private final MainActivity a;

    ReceivedDirectoryUi(MainActivity activity) { a = activity; }

    void build(LinearLayout box) {
        a.folderLabel = a.text(I18n.dynamic(a.receivedStorage.folderLabel()), 13, a.MUTED);
        a.folderLabel.setPadding(0, a.dp(10), 0, a.dp(10));
        a.folderLabel.setContentDescription(I18n.t("文件保存目录"));
        box.addView(a.folderLabel);
        Button choose = a.button(I18n.t("选择保存文件夹"), false);
        Button reset = a.button(I18n.t("恢复默认目录"), false);
        box.addView(a.settingsUi.settingActions(choose, reset));
        choose.setOnClickListener(v -> a.fileActionsUi.chooseFolder());
        reset.setOnClickListener(v -> {
            a.folderRequest++;
            select(null);
        });
        Button openFolder = a.button(I18n.t("打开保存文件夹"), false);
        Button migrate = a.button(I18n.t("迁移应用内已接收文件"), false);
        box.addView(a.settingsUi.settingActions(openFolder, migrate), a.settingsUi.settingSpacing(8, 0));
        openFolder.setOnClickListener(v -> a.fileActionsUi.openReceiveFolder(
                a.receivedStorage.tree(), ReceivedStorage.DEFAULT_FOLDER));
        migrate.setOnClickListener(v -> {
            ChatService source = a.service;
            if (source == null) {
                a.error("连接服务尚未就绪，请稍后重试");
                return;
            }
            if (!a.fileActionsUi.ensureDownloadPermission()) return;
            a.fileActionsUi.confirm(
                    "迁移已接收文件",
                    I18n.tf("将应用内已接收的文件保存到 {0}。复制并校验成功后移除内部副本，聊天与传输记录保留。同名文件另取名字。",
                            I18n.dynamic(a.receivedStorage.folderLabel())),
                    "迁移文件",
                    () -> source.migrateReceivedFiles(result -> {
                        if (a.service == source) {
                            a.error(result.skipped > 0
                                    ? I18n.tf("已迁移 {0} 个文件；保留 {1} 个正在处理或已变动的文件", result.files, result.skipped)
                                    : I18n.tf("已迁移 {0} 个文件", result.files));
                        }
                    }));
        });
        if (Build.VERSION.SDK_INT < 29) {
            Button grant = a.button(I18n.t("授权默认下载目录"), false);
            box.addView(grant, a.settingsUi.settingSpacing(8, 0));
            grant.setOnClickListener(v -> {
                if (a.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED) {
                    a.error("下载目录权限已就绪");
                } else {
                    a.requestPermissions(new String[]{
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    }, 72);
                }
            });
        }
    }

    void select(Uri directory) {
        try {
            a.receivedStorage.setTree(directory);
            if (a.folderLabel != null) a.folderLabel.setText(I18n.dynamic(a.receivedStorage.folderLabel()));
            if (a.service != null) a.service.receiveSettingsChanged();
            if (directory != null) a.error("保存目录已更新，之后接收的文件会自动保存到此目录");
        } catch (IOException failure) {
            a.error(failure.getMessage());
        }
    }
}
