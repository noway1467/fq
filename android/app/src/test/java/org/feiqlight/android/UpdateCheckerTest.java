package org.feiqlight.android;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.json.JSONObject;
import java.io.IOException;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public final class UpdateCheckerTest {
    private JSONObject release(String version)throws Exception {
        return new JSONObject().put("tag_name",version).put("html_url",UpdateChecker.REPOSITORY+"/releases/tag/"+version).put("draft",false).put("prerelease",false);
    }
    @Test public void comparesVersionsNumericallyAndAcceptsPublishedFixTags()throws Exception {
        assertTrue(UpdateChecker.compare(UpdateChecker.parse(release("v0.10.0").toString()).version,"0.9.9")>0);
        assertEquals(0,UpdateChecker.compare(UpdateChecker.parse(release("0.9.9-fix").toString()).version,"0.9.9"));
        assertTrue(UpdateChecker.compare("0.9.8","0.9.9")<0);
    }
    @Test public void refusesDraftsPrereleasesMalformedAndForeignLinks()throws Exception {
        for(String flag:new String[]{"draft","prerelease"}){
            String draft=release("0.9.10").put(flag,true).toString();assertThrows(IOException.class,()->UpdateChecker.parse(draft));
        }
        String foreign=release("0.9.10").put("html_url","https://example.com/download").toString();assertThrows(IOException.class,()->UpdateChecker.parse(foreign));
        for(String invalid:new String[]{"{}","[]","not-json",release("future").toString(),release("999999999999999.1.1").toString()})assertThrows(IOException.class,()->UpdateChecker.parse(invalid));
    }

    @Test public void parsesReleaseNotesAndIgnoresMissingOrNullBody() throws Exception {
        String withBody = release("v1.0.2")
                .put("body", "### 更新内容\r\n- **修复连接**：兼容 `TLS 1.2` 与 [说明](https://example.com/a)\r\n\r\n\r\n- **切网保护**：旧连接不恢复在线")
                .toString();
        UpdateChecker parsed = UpdateChecker.parse(withBody);
        assertEquals("更新内容\n• 修复连接：兼容 TLS 1.2 与 说明\n\n• 切网保护：旧连接不恢复在线", parsed.notes);
        assertEquals("", UpdateChecker.parse(release("v1.0.2").toString()).notes);
        assertEquals("", UpdateChecker.parse(release("v1.0.2").put("body", JSONObject.NULL).toString()).notes);
        assertEquals(4000, UpdateChecker.normalizeNotes("A".repeat(4050)).length());
    }
}
