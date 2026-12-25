package org.feiqlight.android;

import java.util.*;
import org.feiqlight.android.core.Protocol;

final class TaskSource {
    final String key,name,avatar;
    final long time;
    TaskSource(String key,String name,String avatar,long time) {
        this.key=key;
        this.name=name;
        this.avatar=avatar;
        this.time=time;
    }

    static List<TaskSource> sorted(Map<String, Long> times, Map<String, String> names, Map<String, String> avatars) {
        List<TaskSource> result = new ArrayList<>();
        for (Map.Entry<String, Long> entry : times.entrySet()) {
            String key = entry.getKey();
            if (key.equals("guest")) {
                result.add(new TaskSource(key, I18n.t("浏览器访客"), null, entry.getValue()));
                continue;
            }
            String peer = key.substring(5);
            String avatar = avatars.get(peer);
            String name = names.containsKey(peer) ? names.get(peer) : I18n.t("已移除的设备");
            result.add(new TaskSource(key, name,
                    avatar == null ? null : Protocol.normalizeAvatar(avatar), entry.getValue()));
        }
        result.sort(Comparator.comparingLong((TaskSource item) -> item.time).reversed()
                .thenComparing(item -> item.name).thenComparing(item -> item.key));
        return result;
    }
}
