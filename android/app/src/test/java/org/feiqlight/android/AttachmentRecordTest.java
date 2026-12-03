package org.feiqlight.android;

import java.util.*;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class AttachmentRecordTest {
    @Test public void singleAttachmentDeletionSurvivesLateSnapshotsAndRestart()throws Exception {
        LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31000"),"files","test","附件测试","");
        LanNode.Message message=new LanNode.Message();message.number=77;message.time=1;message.text="正文 中文 English 😀";message.state="已送达";message.outgoing=true;
        message.files.add(new Protocol.Attachment(2,"删除.txt",2,1));message.files.add(new Protocol.Attachment(9,"保留.txt",3,1));
        message.localPaths.add("first.txt");message.localPaths.add("second.txt");
        LanNode.Message stale=message.copy();
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            store.message(peer,message,false,true);store.deleteAttachmentRecord(peer.id(),77,true,2);
            assertEquals(1,store.findMessage(peer.id(),77,true).files.size());
        }
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            store.message(peer,stale.copy(),true,true);
            store.transfer(ChatService.fileKey(peer.id(),77,2,true),peer.id(),77,100,"对方已校验保存");
            LanNode.Message kept=store.findMessage(peer.id(),77,true);
            assertEquals(message.text,kept.text);assertEquals(9,kept.files.get(0).id);assertEquals(1,kept.files.size());
            assertEquals(Collections.singletonList("second.txt"),kept.localPaths);assertNull(store.transfer(ChatService.fileKey(peer.id(),77,2,true)));
            store.deleteAttachmentRecord(peer.id(),77,true,9);assertEquals(message.text,store.findMessage(peer.id(),77,true).text);assertTrue(store.fileTasks().isEmpty());
            LanNode.Message empty=stale.copy();empty.number=78;empty.text="";empty.files=new ArrayList<>(Collections.singletonList(empty.files.get(0)));empty.localPaths=new ArrayList<>(Collections.singletonList("first.txt"));
            store.message(peer,empty,false,true);store.deleteAttachmentRecord(peer.id(),78,true,2);assertNull(store.findMessage(peer.id(),78,true));
            assertFalse(store.message(peer,empty.copy(),true,true));assertNull(store.findMessage(peer.id(),78,true));
        }
    }
}
