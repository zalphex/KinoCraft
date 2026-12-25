package ru.kinocraft;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

public final class Links {
    private Links(){}
    public static final String HOME="https://www.youtube.com/";
    // Keep only the validated time, never copy tracking parameters to viewers.
    private static final java.util.regex.Pattern TIME=java.util.regex.Pattern.compile(
        "(?:(\\d{1,2})h)?(?:(\\d{1,4})m)?(?:(\\d{1,5})s?)?");
    private static int seconds(String params){
        if(params==null)return 0;
        for(var pair:params.split("&")){
            if(!pair.startsWith("t=")&&!pair.startsWith("start=")&&!pair.startsWith("time_continue="))continue;
            var m=TIME.matcher(pair.substring(pair.indexOf('=')+1));
            if(!m.matches())continue;
            int value=0;
            for(int i=1;i<=3;i++)value=value*60+(m.group(i)==null?0:Integer.parseInt(m.group(i)));
            if(value>0&&value<=86400)return value;
        }
        return 0;
    }
    public static long startMillis(String canonical){
        return canonical.startsWith(HOME+"watch?v=")?1000L*seconds(canonical):0;
    }
    public static boolean samePage(String a,String b){
        if(a.equals(b))return true;
        String prefix=HOME+"watch?v=";
        return a.startsWith(prefix)&&b.startsWith(prefix)&&a.regionMatches(0,b,0,prefix.length()+11);
    }
    public static boolean movie(String link){
        return link.equals("demo")||link.startsWith(HOME+"watch?v=");
    }
    public static boolean youtube(String link){
        return link.startsWith(HOME);
    }
    public static String input(String text){
        String s=text==null?"":text.strip();
        if(s.isBlank()||s.length()>768)return "";
        String url=normalize(s);
        if(!url.isEmpty())return url;
        if(s.contains("://")||s.contains("@")||s.matches("\\S+[.:]\\S+"))return "";
        return normalize(HOME+"results?search_query="+java.net.URLEncoder.encode(s,java.nio.charset.StandardCharsets.UTF_8));
    }
    public static String query(String text){
        if(text==null||text.length()>256||text.chars().anyMatch(Character::isISOControl))return "";
        return text;
    }
    public static String normalize(String s) {
        if(s==null)return "";
        s=s.strip();
        if(s.equals("demo"))return s;
        if(s.length()>1024 || s.isEmpty())return "";
        if(!s.contains("://"))s="https://"+s;
        try {
            var uri=URI.create(s);
            String host=uri.getHost().toLowerCase(Locale.ROOT);
            if(!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo()!=null ||
               uri.getPort()!=-1 || !host.matches("[a-z0-9.-]+\\.[a-z]{2,}") ||
               host.matches(".*\\.(localhost|local|internal|lan|home|invalid|test|example)") ||
               !host.equalsIgnoreCase(uri.getRawAuthority())) return "";
            if(host.startsWith("accounts.")||host.startsWith("login.")||host.startsWith("auth.")
                ||host.startsWith("signin.")||host.startsWith("oauth."))return "";
            String path=uri.getPath().toLowerCase(Locale.ROOT);
            if(path.matches(".*(?:^|/)(auth|login|signin|sign-in|oauth2?|logout|account|password|reset|callback|checkout|session|sso|verify)(?:/.*|$)"))return "";
            if(Set.of("youtube.com","youtu.be","www.youtube.com","m.youtube.com","music.youtube.com","www.youtube-nocookie.com").contains(host)){
                String id="";
                if(host.equals("youtu.be"))id=uri.getPath().substring(1);
                else if(uri.getPath().matches("/(shorts|embed|live)/[^/]+"))id=uri.getPath().split("/")[2];
                else if(uri.getPath().equals("/watch") && uri.getQuery()!=null)
                    for(String p:uri.getQuery().split("&"))if(p.startsWith("v="))id=p.substring(2);
                if(id.matches("[A-Za-z0-9_-]{11}")){
                    int t=seconds(uri.getQuery());
                    if(t==0)t=seconds(uri.getFragment());
                    return HOME+"watch?v="+id+(t>0?"&t="+t+"s":"");
                }
                if("/".equals(uri.getPath()) && "themeRefresh=1".equals(uri.getQuery()))return HOME;
                if((uri.getPath().isEmpty()||uri.getPath().equals("/")) && uri.getQuery()==null)return HOME;
            }
            if(uri.getQuery()!=null){
                String q=uri.getQuery().toLowerCase(Locale.ROOT);
                for(String pair:q.split("[&;?]")){
                    String key=pair.split("=",2)[0];
                    if(key.matches(".*(?:token|auth|credential|secret|password|session|access_key|api_key|apikey|signature|jwt|ticket|code|passwd|cookie|email)|sid|key|sig"))return "";
                }
            }
            String ascii=uri.toASCIIString();
            int fragment=ascii.indexOf('#');
            if(fragment>=0)ascii=ascii.substring(0,fragment);
            if(uri.getPath().isEmpty()&&uri.getQuery()==null)ascii+="/";
            return ascii.length()<=1024 ? ascii : "";
        }catch(IllegalArgumentException|NullPointerException|IndexOutOfBoundsException ignored){return "";}
    }
    public static String display(String url){
        return url.equals("demo")?"KinoCraft  /  "+net.minecraft.network.chat.Component.translatable("kinocraft.ui.demo").getString():url;
    }
}
