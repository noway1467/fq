package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import org.json.*;
import org.feiqlight.android.core.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;

final class HistoryStorageUi {
    static final int EXPORT = 61, IMPORT = 62, DIRECTORY = 63, PROTECTED_EXPORT = 64;
    static final String EXPORT_LABEL = "导出聊天记录";
    static final String PROTECTED_LABEL = "口令加密导出";
    static final String IMPORT_LABEL = "导入聊天记录";
    static final String MERGE_HINT = "导入会合并新记录，保留本机记录和删除标记。附件文件需另行保存。";
    private final MainActivity host;
    private ArrayList<String> exportIds;
    private TextView location,status;
    private boolean busy;
    private HistoryArchive.Backup pendingImport;
    void close(){if(pendingImport!=null){pendingImport.close();pendingImport=null;}}
    HistoryStorageUi(MainActivity host) { this.host = host; }
    void save(Bundle state){if(exportIds!=null)state.putStringArrayList("history_export_ids",exportIds);}
    void restore(Bundle state){if(state!=null)exportIds=state.getStringArrayList("history_export_ids");}
    private boolean current(ChatService service){return !host.isFinishing()&&!host.isDestroyed()&&host.service==service;}
    private void result(String text){String display = I18n.dynamic(text); if(status!=null)status.setText(display);host.error(text);}
    void show() {
        ChatService service=host.service;if(service==null){host.error("连接服务尚未就绪");return;}
        LinearLayout box=host.column();location=host.text(service.historyMirror.location().isEmpty()?I18n.t("应用内保存"):Uri.decode(service.historyMirror.location()),13,host.MUTED);box.addView(location);
        box.addView(host.text(I18n.t("所选文件夹自动保存加密副本，迁移后原副本保留。"),13,host.MUTED));
        Button choose = host.button(I18n.t("选择保存文件夹并迁移"), false), reset = host.button(I18n.t("使用应用内保存"), false);
        Button export = host.button(I18n.t(EXPORT_LABEL), false), locked = host.button(I18n.t(PROTECTED_LABEL), true);
        Button importButton = host.button(I18n.t(IMPORT_LABEL), false);
        for (Button button : new Button[]{choose, reset, export, locked, importButton}) {
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(-1, -2);
            slot.topMargin = host.dp(10);
            box.addView(button, slot);
        }
        box.addView(host.text(I18n.t(MERGE_HINT), 12, host.MUTED));
        status=host.text(I18n.dynamic(service.historyMirror.status()),13,host.MUTED);status.setContentDescription(I18n.t("聊天记录操作结果"));box.addView(status);
        host.sheet("聊天记录管理",box,null,null);
        choose.setOnClickListener(v->launch(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION|Intent.FLAG_GRANT_PREFIX_URI_PERMISSION),DIRECTORY));
        reset.setOnClickListener(v->{if(busy)return;busy=true;service.historyMirror.useInternal(text->{busy=false;if(current(service)){location.setText(service.historyMirror.location().isEmpty()?I18n.t("应用内保存"):Uri.decode(service.historyMirror.location()));result(text);}});});
        export.setOnClickListener(v -> chooseExport(EXPORT));
        locked.setOnClickListener(v -> chooseExport(PROTECTED_EXPORT));
        importButton.setOnClickListener(v->launch(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),IMPORT));
    }
    private void chooseExport(int request) {
        load(() -> {
            JSONArray contacts = new JSONArray();
            try (ChatStore store = new ChatStore(host)) {
                for (ChatStore.Conversation item : store.backupConversations()) {
                    contacts.put(HistoryArchive.contact(item).put("messages", new JSONArray()));
                }
            }
            return contacts;
        }, contacts -> select(contacts, false, selected -> {
            exportIds = new ArrayList<>(selected);
            launch(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_TITLE, "飞Q聊天记录-" + System.currentTimeMillis() + ".fqh"), request);
        }));
    }
    private EditText passwordField(LinearLayout box, String label) {
        EditText field = new EditText(host);
        field.setHint(I18n.t(label));
        field.setTextColor(host.INK);
        field.setHintTextColor(host.MUTED);
        field.setSingleLine();
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return field;
    }
    private void askPassword(boolean creating, Consumer<String> accept) {
        LinearLayout box = host.column();
        box.addView(host.text(I18n.t(HistoryCipher.PASSWORD_HINT), 13, host.MUTED));
        EditText first = passwordField(box, "备份口令");
        EditText second = creating ? passwordField(box, "再次输入口令") : null;
        host.sheet(creating ? "设置备份口令" : "输入备份口令", box, creating ? "加密导出" : "校验备份", dialog -> {
            String password = first.getText().toString();
            if (!HistoryCipher.validPassword(password)) {
                first.setError(I18n.t(HistoryCipher.PASSWORD_HINT));
                return;
            }
            if (second != null && !password.contentEquals(second.getText())) {
                second.setError(I18n.t("两次口令不一致，请重新输入。"));
                return;
            }
            dialog.dismiss();
            accept.accept(password);
        });
    }
    private void export(Uri uri, Set<String> selected, String password) {
        load(() -> {
            byte[] bytes;
            try (ChatStore store = new ChatStore(host)) {
                JSONObject bundle = HistoryArchive.export(store, selected);
                if (HistoryArchive.contactsWithMessages(bundle.getJSONArray("contacts")).length() == 0) {
                    throw new IOException("所选联系人没有可导出的聊天记录");
                }
                bytes = HistoryArchive.encode(bundle, password);
            }
            try (OutputStream output = host.getContentResolver().openOutputStream(uri, "wt")) {
                if (output == null) throw new IOException("无法创建备份文件");
                output.write(bytes);
                output.flush();
            }
            return bytes.length;
        }, length -> result("已导出 " + selected.size() + " 个联系人 · " + length + " 字节"));
    }
    private void launch(Intent intent, int request) {
        if (busy) {
            host.error("正在处理聊天记录，请稍候");
            return;
        }
        DocumentPicker.open(host, intent, request, this::result);
    }
    void associate(ChatStore.Conversation target) {
        ChatService service=host.service;
        if(service==null||service.node==null||!service.node.isPeerTrusted(target.peer)){host.error("请先向当前设备发送一条消息，在两端核对身份后再关联旧会话");return;}
        load(()->{try(ChatStore reader=new ChatStore(host)){return reader.backupConversations();}},contacts->{
            Set<String> online=new HashSet<>();for(ChatStore.Conversation item:service.conversations())if(item.peer.online)online.add(item.peer.id());
            LinearLayout choices=host.column();Dialog picker=host.sheet("选择旧会话",choices,null,null);
            int count=0;
            for(ChatStore.Conversation old:contacts){
                if(old.peer.id().equals(target.peer.id())||online.contains(old.peer.id()))continue;
                LinearLayout choose=host.conversationChoice(old,false);
                choose.setContentDescription("关联旧会话："+old.displayName());
                LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(-1,-2);slot.topMargin=count==0?0:host.dp(8);choices.addView(choose,slot);count++;
                choose.setOnClickListener(view->{
                    picker.dismiss();LinearLayout content=host.column();content.addView(host.text(I18n.tf("将「{0}」的历史合并到「{1}」。旧会话保留，附件文件仍从旧会话打开；旧信任和传输任务不会迁移。", old.displayName(), target.displayName()),14,host.INK),new LinearLayout.LayoutParams(-1,-2));
                    host.sheet("关联旧会话",content,"关联并合并",confirm->{
                        if(busy)return;confirm.dismiss();busy=true;
                        boolean accepted = service.queue(()->{try{
                            if(service.node==null||!service.node.isPeerTrusted(target.peer)||service.node.peers().stream().anyMatch(peer->peer.id().equals(old.peer.id())&&peer.online))throw new IOException("设备状态已变化，请重新选择并核对身份");
                            int added=HistoryArchive.associate(service.store,old.peer.id(),target);service.publish();service.historyMirror.changed();
                            service.main.post(()->{busy=false;if(current(service))result(added==0?"旧会话已关联，没有新增记录":"已合并 "+added+" 条记录");});
                        }catch(Exception error){service.main.post(()->{busy=false;if(current(service))result("关联未完成："+error.getMessage());});}});
                        if (!accepted) {
                            busy = false;
                            result("服务已停止，请重试");
                        }
                    });
                });
            }
            if(count==0){picker.dismiss();host.error("没有可关联的离线会话");}
        });
    }
    private <T> void load(java.util.concurrent.Callable<T> action,Consumer<T> ready) {
        ChatService source=host.service;if(source==null||busy)return;busy=true;if(status!=null)status.setText(I18n.t("正在处理…"));
        try{source.archive.execute(()->{try{T value=action.call();source.main.post(()->{busy=false;if(current(source))ready.accept(value);else if(value instanceof HistoryArchive.Backup)((HistoryArchive.Backup)value).close();});}catch(Exception error){source.main.post(()->{busy=false;if(current(source))result("操作未完成："+error.getMessage());});}});}catch(java.util.concurrent.RejectedExecutionException stopped){busy=false;result("服务已停止，请重新打开聊天记录管理");}
    }
    void select(JSONArray contacts,boolean importing,Consumer<Set<String>> accept) {
        if(importing){
            try{JSONArray filtered=HistoryArchive.contactsWithMessages(contacts);if(filtered.length()==0){close();result("备份中没有可导入的聊天记录");return;}if(filtered.length()!=contacts.length()){select(filtered,true,accept);return;}}
            catch(JSONException error){close();result("备份联系人无效");return;}
        }
        LinearLayout box=host.column();TextView count=host.text("",13,host.MUTED);box.addView(count);
        LinearLayout tools=host.row();Button all=host.button(I18n.t("全选"),false),none=host.button(I18n.t("全不选"),false);tools.addView(all);LinearLayout.LayoutParams gap=new LinearLayout.LayoutParams(-2,-2);gap.leftMargin=host.dp(8);tools.addView(none,gap);box.addView(tools);
        ListView rows=new ListView(host);rows.setDividerHeight(0);box.addView(rows,new LinearLayout.LayoutParams(-1,host.dp(Math.min(360,Math.max(64,contacts.length()*64)))));
        Set<String> selected=new LinkedHashSet<>();List<String> ids=new ArrayList<>(),names=new ArrayList<>(),avatars=new ArrayList<>();
        try {for(int i=0;i<contacts.length();i++) {
            JSONObject contact=contacts.getJSONObject(i);String id=contact.getString("id"),name=HistoryArchive.string(contact,"note");if(name.isEmpty())name=HistoryArchive.string(contact,"name");
            ids.add(id);names.add(name+(importing?" · "+I18n.tf("{0} 条", contact.optLong("messageCount",contact.getJSONArray("messages").length())):""));avatars.add(HistoryArchive.string(contact,"avatar"));selected.add(id);
        }}catch(JSONException error){if(importing)close();result("备份联系人无效");return;}
        BaseAdapter adapter=new BaseAdapter(){
            public int getCount(){return ids.size();}public Object getItem(int position){return ids.get(position);}public long getItemId(int position){return position;}
            public View getView(int position,View recycled,ViewGroup parent){
                LinearLayout row;if(recycled instanceof LinearLayout)row=(LinearLayout)recycled;else {
                    row=host.row();row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(0,host.dp(6),0,host.dp(6));TextView face=host.text("",18,host.INK);row.addView(face,new LinearLayout.LayoutParams(host.dp(44),host.dp(44)));
                    CheckBox check=new CheckBox(host);check.setTextColor(host.INK);check.setButtonTintList(android.content.res.ColorStateList.valueOf(host.BLUE));check.setTextSize(15);check.setMinHeight(host.dp(48));LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,-2,1);slot.leftMargin=host.dp(12);row.addView(check,slot);
                }
                String id=ids.get(position),name=names.get(position);TextView face=(TextView)row.getChildAt(0);host.bindAvatar(face,id,name,false,avatars.get(position));CheckBox check=(CheckBox)row.getChildAt(1);
                check.setOnCheckedChangeListener(null);check.setText(name);check.setChecked(selected.contains(id));check.setContentDescription("选择联系人："+name);
                check.setOnCheckedChangeListener((button,value)->{if(value)selected.add(id);else selected.remove(id);count.setText(I18n.tf("已选 {0} / {1}", selected.size(), contacts.length()));});row.setOnClickListener(v->check.setChecked(!check.isChecked()));return row;
            }
        };rows.setAdapter(adapter);
        if(contacts.length()==0)box.addView(host.text(I18n.t("暂无可选择的联系人"),14,host.MUTED));count.setText(I18n.tf("已选 {0} / {1}", selected.size(), contacts.length()));
        all.setOnClickListener(v->{selected.addAll(ids);adapter.notifyDataSetChanged();count.setText(I18n.tf("已选 {0} / {1}", selected.size(), contacts.length()));});none.setOnClickListener(v->{selected.clear();adapter.notifyDataSetChanged();count.setText(I18n.tf("已选 {0} / {1}", 0, contacts.length()));});
        final HistoryArchive.Backup staged=importing?pendingImport:null;
        if(staged!=null)box.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            public void onViewAttachedToWindow(View view){}
            public void onViewDetachedFromWindow(View view){if(pendingImport==staged)close();}
        });
        host.sheet(importing?"选择要导入的联系人":"选择要导出的联系人",box,importing?"导入所选":"导出所选",dialog->{
            if(selected.isEmpty()){host.error("请至少选择一个联系人");return;}
            // 先移交临时库，再关闭选择窗，避免窗口清理与实际导入争用同一数据库。
            if(staged!=null&&pendingImport==staged)pendingImport=null;
            dialog.dismiss();accept.accept(new HashSet<>(selected));
        });
    }
    boolean result(int request,int code,Intent data) {
        boolean exporting = request == EXPORT || request == PROTECTED_EXPORT;
        if (!exporting && request != IMPORT && request != DIRECTORY) return false;
        if (code != Activity.RESULT_OK || data == null || data.getData() == null) {
            if (exporting) exportIds = null;
            return true;
        }
        Uri uri=data.getData();ChatService source=host.service;if(source==null){host.error("服务已断开，请重新操作");return true;}
        if(request==DIRECTORY){busy=true;source.historyMirror.migrate(uri,data.getFlags(),text->{busy=false;if(current(source)){if(location!=null)location.setText(source.historyMirror.location().isEmpty()?I18n.t("应用内保存"):Uri.decode(source.historyMirror.location()));result(text);}});return true;}
        if (exporting) {
            if (exportIds == null) {
                result("联系人选择已失效，请重新导出");
                return true;
            }
            Set<String> selected = new HashSet<>(exportIds);
            exportIds = null;
            if (request == PROTECTED_EXPORT) askPassword(true, password -> export(uri, selected, password));
            else export(uri, selected, null);
            return true;
        }
        close();
        load(() -> {
            try (InputStream raw = host.getContentResolver().openInputStream(uri)) {
                if (raw == null) throw new IOException("无法打开备份文件");
                byte[] header = new byte[8];
                int offset = 0;
                while (offset < header.length) {
                    int count = raw.read(header, offset, header.length - offset);
                    if (count < 0) return false;
                    offset += count;
                }
                return HistoryCipher.protectedHeader(header);
            }
        }, locked -> {
            if (locked) askPassword(false, password -> importBackup(source, uri, password));
            else importBackup(source, uri, null);
        });
        return true;
    }
    private void importBackup(ChatService source, Uri uri, String password) {
        if (!current(source)) return;
        load(() -> HistoryArchive.readStream(host, host.getContentResolver().openInputStream(uri), password), bundle -> {
            pendingImport = bundle;
            select(bundle.contacts, true, selected -> {
                if (pendingImport == bundle) pendingImport = null;
                if (!current(source)) {
                    bundle.close();
                    return;
                }
                busy = true;
                if (status != null) status.setText(I18n.t("正在合并记录…"));
                boolean accepted = source.queue(() -> {
                    try (HistoryArchive.Backup staged = bundle) {
                        int added = HistoryArchive.importSelected(source.store, staged, selected, () -> !source.stopped);
                        source.publish();
                        source.historyMirror.changed();
                        source.main.post(() -> {
                            busy = false;
                            if (current(source)) result(added == 0 ? "没有新增记录，重复或已删除的记录已跳过"
                                    : "已导入 " + added + " 条记录，重复或已删除记录已跳过");
                        });
                    } catch (Exception error) {
                        source.main.post(() -> {
                            busy = false;
                            if (current(source)) result("导入未完成：" + error.getMessage());
                        });
                    }
                });
                if (!accepted) {
                    bundle.close();
                    busy = false;
                    result("服务已停止，请重新导入");
                }
            });
        });
    }
}
