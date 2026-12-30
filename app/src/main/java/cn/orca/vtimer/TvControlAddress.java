package cn.orca.vtimer;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Use only the literal TV IP which supplied the description. Never look up an advertised alternate host. */
final class TvControlAddress {
    private static final Pattern HOST=Pattern.compile(
        "^(?:\\[[0-9A-Fa-f:.%]+\\]|[a-zA-Z0-9_.-]*)(?::([0-9]{1,5}))?$");
    private static final Pattern SCHEME=Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:.*");
    private static final Pattern BARE=Pattern.compile("^(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]{1,5})?/.*");
    private static final String RESERVED=" <>\"{}|^\u0060[]";
    static final class Choice {
        final Set<String> urls=new LinkedHashSet<>();
        String note="";
        void add(Inet4Address peer,int port,String suffix){
            if(port==0 || port>65535 || !suffix.startsWith("/"))return;
            String origin="http://"+peer.getHostAddress()+(port>0?":"+port:"");
            try{
                URI u=URI.create(origin+suffix);
                if(u.getUserInfo()!=null || u.getFragment()!=null || u.getPort()!=port ||
                    !peer.getHostAddress().equals(u.getHost()) || u.toASCIIString().length()>2048)return;
                urls.add(u.toASCIIString());
            }catch(IllegalArgumentException ignored){}
        }
    }
    static Choice fix(URI base,URI location,Inet4Address peer,String value) throws IOException{
        Choice result=new Choice();
        if(value==null || value.length()>2048 || value.matches("(?s).*[\\p{Cntrl}].*"))
            throw new IOException("控制地址含无效字符");
        String path=value.trim().replace('\\','/');
        int hash=path.indexOf('#');
        if(hash>=0)path=path.substring(0,hash);
        if(path.isEmpty())throw new IOException("缺少控制路径");
        int port=base.getPort();
        boolean absolute=path.regionMatches(true,0,"http:",0,5);
        boolean slash=path.startsWith("//");
        if(absolute || slash || BARE.matcher(path).matches()){
            String rest=absolute?path.substring(5):path;
            if(rest.startsWith("//"))rest=rest.substring(2);
            else if(absolute && rest.startsWith("/"))rest=rest.substring(1);
            int cut=rest.indexOf('/');
            String authority=(cut<0?rest:rest.substring(0,cut)).trim();
            Matcher m=HOST.matcher(authority);
            boolean hostLike=authority.contains(".") || authority.contains(":") || authority.equalsIgnoreCase("localhost");
            if(slash && !hostLike){
                if(authority.contains("@"))throw new IOException("控制地址带有身份信息");
                result.note="已校正重复的路径斜线";
                result.add(peer,port,escape(path));
                path="/"+rest;
            }else{
                if(!m.matches() || cut<0)throw new IOException("无法解析控制地址的主机或端口");
                if(m.group(1)!=null){
                    int p=Integer.parseInt(m.group(1));
                    if(p>0 && p<=65535)port=p;
                }
                path=rest.substring(cut);
                result.note="已用电视实际回应的 IP 校正控制地址";
            }
        }else if(SCHEME.matcher(path).matches())throw new IOException("控制地址协议不兼容");
        String encoded=escape(path);
        if(!encoded.startsWith("/")){
            String basePath=base.getRawPath();
            if(basePath==null || !basePath.startsWith("/"))basePath="/";
            String directory=basePath.substring(0,basePath.lastIndexOf('/')+1);
            result.add(peer,port,directory+encoded);
            encoded="/"+encoded;
        }
        result.add(peer,port,encoded);
        if(port!=base.getPort())result.add(peer,base.getPort(),encoded);
        if(port!=location.getPort())result.add(peer,location.getPort(),encoded);
        if(result.urls.isEmpty())throw new IOException("无法还原控制路径");
        if(result.note.isEmpty())result.note="已规范化电视的控制路径";
        return result;
    }
    private static String escape(String raw){
        StringBuilder b=new StringBuilder();
        for(int i=0;i<raw.length();i++){
            char ch=raw.charAt(i);
            if(RESERVED.indexOf(ch)>=0 || (ch=='%' && (i+2>=raw.length() ||
                Character.digit(raw.charAt(i+1),16)<0 || Character.digit(raw.charAt(i+2),16)<0))){
                b.append('%').append(Integer.toHexString(ch));
            }else b.append(ch);
        }
        return b.toString();
    }
}
