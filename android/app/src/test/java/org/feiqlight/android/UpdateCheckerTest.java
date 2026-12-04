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
}
