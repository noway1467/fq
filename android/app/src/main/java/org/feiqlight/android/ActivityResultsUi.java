package org.feiqlight.android;

import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.widget.RadioGroup;
import java.io.IOException;
import java.util.List;

/** 接收系统选择器结果，按当前窗口和授权所有权提交变更。 */
final class ActivityResultsUi {
    private final MainActivity a;

    ActivityResultsUi(MainActivity activity) {
        a = activity;
    }

    void handleActivityResult(int request, int result, Intent data) {
        if (a.historyStorageUi.result(request, result, data)) return;
        if (request == 49) {
            if (result == MainActivity.RESULT_OK && data != null && a.service != null) {
                a.service.pairCode(data.getStringExtra(QrScanActivity.EXTRA_TEXT));
            }
            return;
        }
        if (request == 25 && (result != MainActivity.RESULT_OK || data == null || data.getData() == null)) {
            a.avatarImageRequest = null;
            return;
        }
        if (result != MainActivity.RESULT_OK || data == null) return;
        if (request != 20 && request != 27 && data.getData() == null) return;
        if (request == 28) {
            try {
                Uri tree = data.getData();
                if (!DocumentsContract.isTreeUri(tree)) throw new IllegalArgumentException("请选择系统授权的文件夹");
                if (a.service == null) throw new IOException("连接服务未就绪，请重新选择");
                List<Uri> chosen = a.service.guestHost.guestFiles();
                if (!chosen.contains(tree)) chosen.add(tree);
                a.service.guestHost.selectGuestFiles(chosen);
                a.guestSharingUi.showGuest();
            } catch (IOException | RuntimeException e) {
                a.error("文件夹授权失败：" + e.getMessage());
            }
            return;
        }
        if (request == 27) {
            try {
                List<Uri> chosen = MainActivity.selectedFiles(data);
                if (a.service == null) throw new IOException("连接服务未就绪，请重新选择");
                a.service.guestHost.selectGuestFiles(chosen);
                a.guestSharingUi.showGuest();
            } catch (IOException | RuntimeException e) {
                a.error("文件授权失败：" + e.getMessage());
            }
            return;
        }
        if (request == 25) {
            handleAvatarResult(data.getData());
            return;
        }
        if (request == 24) {
            ChatService expected = a.service;
            if (expected == null) {
                a.error("连接服务未就绪，请重新选择");
                return;
            }
            try {
                new SharedFolderSettings(a).acquire(data.getData(), data.getFlags());
            } catch (IOException e) {
                a.error(e.getMessage());
                return;
            }
            expected.shareFolder(data.getData(), success -> {
                if (success && !a.isFinishing() && !a.isDestroyed() && a.service == expected) {
                    a.guestSharingUi.sharing();
                }
            });
            return;
        }
        if (request == 26) {
            ChatStore.Conversation peer = a.conversation(a.pickerPeer);
            if (a.service == null || peer == null) {
                a.error("联系人已失效");
                return;
            }
            try {
                Uri tree = data.getData();
                DocumentGrants.get(a).tryTakeForSend(tree);
                a.service.sendFolder(peer.peer, data.getData());
            } catch (IOException | RuntimeException e) {
                a.error("目录授权失败：" + e.getMessage());
            }
            return;
        }
        if (request == 23) {
            handleWallpaperResult(data.getData());
            return;
        }
        if (request == 22) {
            Uri tree = data.getData();
            int flags = data.getFlags();
            long requestId = ++a.folderRequest;
            a.readFile(() -> {
                a.receivedStorage.validateTree(tree, flags);
                return tree;
            },
                    () -> requestId == a.folderRequest,
                    resultTree -> {
                        a.receivedStorage.setTree(resultTree);
                        if (a.folderLabel != null) a.folderLabel.setText(a.receivedStorage.folderLabel());
                        if (a.service != null) a.service.receiveSettingsChanged();
                        a.error("保存目录已更新，之后接收的文件会自动保存到此目录");
                    });
            return;
        }
        if (request != 20) return;
        if (a.service == null) {
            a.error("连接服务尚未就绪，请重新选择文件");
            return;
        }
        ChatStore.Conversation peer = a.conversation(a.pickerPeer);
        try {
            List<Uri> files = MainActivity.selectedFiles(data);
            if ((data.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
                for (Uri uri : files) {
                    DocumentGrants.get(a).tryTakeForSend(uri);
                }
            }
            if (peer != null) a.service.sendFiles(peer.peer, files);
            else a.error("联系人已失效，请重新选择");
        } catch (IOException | IllegalArgumentException e) {
            a.error(e.getMessage());
        }
    }

    private void handleAvatarResult(Uri uri) {
        AvatarSelection expected = a.avatarImageRequest;
        int revision = a.avatarImageRevision;
        a.avatarImageRequest = null;
        if (expected == null || a.avatarSelection != expected || expected.revision != revision
                || !expected.dialog.isShowing()) {
            return;
        }
        String identity = "device:" + a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE)
                .getString("device_id", "");
        expected.loading = true;
        a.appearanceUi.updateAvatarPicker(expected, identity);
        a.avatarLoader.execute(() -> {
            // 窗口实例和选择版本都要匹配；较慢的本地图不能覆盖后来选择的默认/内置头像。
            try {
                String value = UserAvatar.read(a, uri);
                a.runOnUiThread(() -> {
                    if (currentAvatarRequest(expected, revision)) {
                        expected.loading = false;
                        expected.value = value;
                        a.appearanceUi.updateAvatarPicker(expected, identity);
                    }
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    if (currentAvatarRequest(expected, revision)) {
                        expected.loading = false;
                        a.appearanceUi.updateAvatarPicker(expected, identity);
                        a.error("头像未更改：" + e.getMessage());
                    }
                });
            }
        });
    }

    private void handleWallpaperResult(Uri uri) {
        long requestId = ++a.wallpaperRequest;
        RadioGroup owner = a.wallpaperChoices;
        if (owner == null) return;
        a.readFile(() -> {
            try (ParcelFileDescriptor fd = a.getContentResolver().openFileDescriptor(uri, "r")) {
                if (fd != null && fd.getStatSize() > 20 * 1024 * 1024) {
                    throw new IOException("请选择不超过 20 MiB 的图片");
                }
            }
            Bitmap validated = ChatWallpaper.load(a, uri);
            validated.recycle();
            DocumentGrants.get(a).takePermanent(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return uri;
        }, () -> requestId == a.wallpaperRequest && a.wallpaperChoices == owner, validatedUri -> {
            AppearanceSettingsUi.State appearance = (AppearanceSettingsUi.State) owner.getTag();
            appearance.pendingBackgroundImage = validatedUri.toString();
            if (a.wallpaperChoices != null && a.wallpaperChoices.getChildCount() > 0) {
                a.wallpaperChoices.check(a.wallpaperChoices.getChildAt(a.wallpaperChoices.getChildCount() - 1).getId());
            }
            a.error("背景图片已选择，保存外观设置后生效");
        });
    }

    private boolean currentAvatarRequest(AvatarSelection state, int revision) {
        return !a.isDestroyed() && !a.isFinishing() && a.avatarSelection == state
                && state.revision == revision && state.dialog.isShowing();
    }
}
