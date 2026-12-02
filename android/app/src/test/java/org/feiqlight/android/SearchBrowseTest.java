package org.feiqlight.android;

import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class SearchBrowseTest {
    @Test public void globalSearchExcludesClearedDeletedHiddenAndEscapesWildcards()throws Exception {
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            List<LanNode.Peer> peers=new ArrayList<>();
            for(int p=0;p<5;p++){
                LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:"+(32000+p)),"peer"+p,"test","联系人"+p,"");peers.add(peer);
                for(int i=0;i<60;i++){LanNode.Message message=new LanNode.Message();message.number=i+1;message.time=i+1;message.text="中文 Report "+i;message.state="已收到";message.files.add(new Protocol.Attachment(0,"中文材料.pdf",42,1));store.message(peer,message,false,false);}
            }
            LanNode.Message deleted=store.findMessage(peers.get(0).id(),1,false);store.deleteMessages(peers.get(0).id(),List.of(deleted));
            store.remove(peers.get(1).id(),true,false);store.remove(peers.get(4).id(),false,true);
            List<ChatStore.GlobalMatch> found=store.searchGlobal("report",()->true);
            assertEquals(3,found.size());assertEquals(59,found.stream().filter(row->row.peer.equals(peers.get(0).id())).findFirst().get().count);
            assertEquals(3,store.searchGlobal("中文材料",()->true).size());assertTrue(store.searchGlobal("%",()->true).isEmpty());
            store.message(peers.get(0),deleted,false,false);assertEquals(59,store.searchGlobal("report",()->true).stream().filter(row->row.peer.equals(peers.get(0).id())).findFirst().get().count);
            assertTrue(store.searchGlobal("report",()->false).isEmpty());
        }
    }
    @Test public void categoryPagingUsesSameLinksAndDeletedMessagesStayGone()throws Exception {
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32000"),"media","test","媒体","");
            for(int i=0;i<120;i++){LanNode.Message message=new LanNode.Message();message.number=i+1;message.time=i+1;message.text="网址（https://example.com/a(b)）";message.state="已收到";message.files.add(new Protocol.Attachment(0,i%2==0?"photo.jpg":"report.pdf",42,1));store.message(peer,message,false,false);}
            assertEquals(60,store.search(peer.id(),"",1,null,()->true,1).index.total);
            ChatStore.HistoryPage files=store.search(peer.id(),"",1,null,()->true,2);assertEquals(100,files.rows.size());assertEquals(20,store.search(peer.id(),"",2,files.index,()->true,2).rows.size());
            assertEquals(120,store.search(peer.id(),"",1,null,()->true,3).index.total);
            assertEquals("https://example.com/a(b)",MessageLinks.find("网址（https://example.com/a(b)）").get(0).url);
            store.deleteMessages(peer.id(),List.of(store.findMessage(peer.id(),1,false)));assertEquals(59,store.search(peer.id(),"",1,null,()->true,1).index.total);
        }
    }
}
