package org.feiqlight.android;

import android.content.Intent;
import android.net.Uri;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;
import java.util.regex.*;

/** 只允许网页链接；文件路径和应用私有协议不自动执行。 */
final class MessageLinks {
    private static final Pattern URL=Pattern.compile("(?:https?://|www\\.)[^\\s<>\"，。！？；：、]+",Pattern.CASE_INSENSITIVE);
    static String normalize(String value) {
        if(value.regionMatches(true,0,"www.",0,4))value="https://"+value;
        Uri uri=Uri.parse(value);String scheme=uri.getScheme();
        return ("http".equalsIgnoreCase(scheme)||"https".equalsIgnoreCase(scheme))&&uri.getHost()!=null&&!uri.getHost().isEmpty()&&uri.getUserInfo()==null?value:null;
    }
    static void apply(TextView view,int color) {
        SpannableString spans=new SpannableString(view.getText());java.util.List<Link> links=find(view.getText().toString());
        for(Link link:links){final String url=link.url;
            spans.setSpan(new ClickableSpan(){@Override public void onClick(View widget){
                try {widget.getContext().startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));}
                catch(RuntimeException e){Toast.makeText(widget.getContext(),"没有可用浏览器，或系统拒绝打开链接",Toast.LENGTH_LONG).show();}
            }},link.start,link.end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if(!links.isEmpty()){view.setText(spans);view.setLinkTextColor(color);view.setMovementMethod(LinkMovementMethod.getInstance());}
    }
    static final class Link {final int start,end;final String url;Link(int start,int end,String url){this.start=start;this.end=end;this.url=url;}}
    static java.util.List<Link> find(String text) {
        java.util.List<Link> links=new java.util.ArrayList<>();Matcher matcher=URL.matcher(text==null?"":text);
        int offset=0;
        while(matcher.find(offset)) {
            String value=matcher.group();
            int asciiDepth=0,wideDepth=0,length=0;
            for(;length<value.length();length++){
                char c=value.charAt(length);
                if(c=='(')asciiDepth++;
                else if(c=='（')wideDepth++;
                else if(c==')'){if(asciiDepth==0)break;asciiDepth--;}
                else if(c=='）'){if(wideDepth==0)break;wideDepth--;}
            }
            offset=matcher.start()+length;
            value=value.substring(0,length).replaceAll("[.,!?;:'\"]+$","");
            final String url=normalize(value);if(url==null)continue;
            links.add(new Link(matcher.start(),matcher.start()+value.length(),url));
        }
        return links;
    }
}
