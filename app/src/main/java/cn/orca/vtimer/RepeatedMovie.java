package cn.orca.vtimer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * One seekable movie for an entire finite repeat session. Only the original
 * index is held in memory. Repeated tables and offsets are projected into
 * each HTTP range, even when the requested range splits a table entry.
 */
final class RepeatedMovie {
    private static final int MAX_INDEX=5*1024*1024;
    private final long shift;
    private static final int MAX_LOGICAL_INDEX=256*1024*1024;
    private final NavigableMap<Integer,Part> header;
    private final int head;
    private final long data,bytes;
    final long length,passMillis;
    final int passes;

    private RepeatedMovie(Builder b,long base){
        header=b.parts;head=b.size;shift=head-b.data;
        data=base+b.data;bytes=b.bytes;passMillis=b.millis;passes=b.passes;
        length=head+passes*bytes;
    }

    /** For chunk addresses translate absolute file offsets to logical mdat
     * offsets. stsc, stss and stps only change the first field of each row. */
    private static final class Part {
        final ByteBuffer source;
        final int from,unit,row,width,increment;
        final boolean offsets;
        Part(ByteBuffer source,int from,int unit,int row,int width,int increment,boolean offsets){
            this.source=source;this.from=from;this.unit=unit;this.row=row;
            this.width=width;this.increment=increment;this.offsets=offsets;
        }
        void fill(ByteBuffer dst,int pos,int n,long shift,long bytes){
            int end=pos+n;
            while(pos<end){
                int rel=pos%unit, pass=pos/unit;
                if(row==0){
                    int take=Math.min(end-pos,unit-rel);
                    dst.put(source.array(),from+rel,take);pos+=take;continue;
                }
                int field=rel%row;
                if(!offsets && field>=4){
                    int take=Math.min(end-pos,row-field);
                    dst.put(source.array(),from+rel,take);pos+=take;continue;
                }
                int address=from+(rel/row)*width;
                long value=width==8?source.getLong(address):Integer.toUnsignedLong(source.getInt(address));
                value+=offsets?shift+pass*bytes:(long)pass*increment;
                int len=offsets?row:4;
                if(field==0 && end-pos>=len){
                    if(len==8)dst.putLong(value);else dst.putInt((int)value);
                    pos+=len;
                }else{
                    dst.put((byte)(value>>>(8*(len-1-field))));pos++;
                }
            }
        }
    }

    int read(FileChannel file,ByteBuffer target,long position)throws IOException{
        if(position<0 || position>=length)return -1;
        if(position<head){
            int at=(int)position,end=Math.min(head-at,target.remaining())+at;
            while(at<end){
                Map.Entry<Integer,Part> part=header.floorEntry(at);
                Integer next=header.higherKey(at);
                int take=(next==null?end:Math.min(next,end))-at;
                part.getValue().fill(target,at-part.getKey(),take,shift,bytes);
                at+=take;
            }
            return end-(int)position;
        }
        long relative=(position-head)%bytes;
        target.limit(target.position()+(int)Math.min(target.remaining(),bytes-relative));
        return file.read(target,data+relative);
    }

    private static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("Unsupported movie layout");
    }
    private static ByteBuffer block(FileChannel f,long pos,int size)throws IOException{
        ByteBuffer b=ByteBuffer.allocate(size);
        while(b.hasRemaining())require(f.read(b,pos+b.position())>0);
        b.flip();return b;
    }
    private static String tag(ByteBuffer b,int p){return new String(b.array(),p,4,StandardCharsets.ISO_8859_1);}
    static RepeatedMovie tryOpen(FileChannel f,long base,long size,int passes){
        try{
            require(passes>=2 && passes<=9999 && base>=0 && size>=64 &&
                size<=(Long.MAX_VALUE-MAX_LOGICAL_INDEX)/passes && base<=f.size()-size);
            ByteBuffer type=null,index=null;
            long data=-1,bytes=0;
            int count=0;
            for(long p=0;p<size;){
                require(++count<=256 && size-p>=8);
                ByteBuffer box=block(f,base+p,8);
                long n=Integer.toUnsignedLong(box.getInt(0));
                int h=8;
                if(n==1){require(size-p>=16);n=block(f,base+p+8,8).getLong();h=16;}
                else if(n==0)n=size-p;
                require(n>=h && n<=size-p);
                switch(tag(box,4)){
                    case "ftyp":require(type==null && n<=4096 && h==8);
                        type=block(f,base+p,(int)n);break;
                    case "moov":require(index==null && n<=MAX_INDEX && h==8);
                        index=block(f,base+p,(int)n);break;
                    case "mdat":if(data<0)data=p+h;bytes=p+n-data;break;
                    case "free":case "wide":case "skip":case "uuid":break;
                    default:return null;
                }
                p+=n;
            }
            require(type!=null && index!=null && data>=0 && bytes>0);
            return new Builder(index,type,data,bytes,passes).build(base);
        }catch(IOException|RuntimeException invalid){return null;}
    }

    private static final class Builder {
        final ByteBuffer in;
        final long data,bytes;
        final int passes;
        final boolean wide;
        final NavigableMap<Integer,Part> parts=new TreeMap<>();
        int boxes,size,offsetTables;
        long millis;
        boolean video;
        Builder(ByteBuffer in,ByteBuffer type,long data,long bytes,int passes)throws IOException{
            this.in=in;this.data=data;this.bytes=bytes;this.passes=passes;
            wide=passes*bytes>0xffffffffL-MAX_LOGICAL_INDEX;
            append(new Part(type,0,type.capacity(),0,0,0,false),1);
        }
        RepeatedMovie build(long base)throws IOException{
            container(0,"moov");
            require(video && millis>0 && offsetTables>0);
            ByteBuffer mdat=ByteBuffer.allocate(wide?16:8);
            mdat.putInt(wide?1:(int)(8+passes*bytes)).putInt(0x6d646174);
            if(wide)mdat.putLong(16+passes*bytes);
            append(new Part(mdat,0,mdat.capacity(),0,0,0,false),1);
            return new RepeatedMovie(this,base);
        }
        void append(Part part,int times)throws IOException{
            long amount=(long)part.unit*times;
            require(amount>=0 && amount<=MAX_LOGICAL_INDEX-size);
            if(amount>0){parts.put(size,part);size+=amount;}
        }
        void copy(int p,int n)throws IOException{
            append(new Part(in,p,n,0,0,0,false),1);
        }
        List<Integer> children(int p)throws IOException{
            int end=p+in.getInt(p);
            List<Integer> list=new ArrayList<>();
            for(int j=p+8;j<end;){
                require(++boxes<=2048 && end-j>=8);
                int n=in.getInt(j);
                require(n>=8 && n<=end-j);
                list.add(j);j+=n;
            }
            return list;
        }
        void container(int p,String parent)throws IOException{
            int begin=size;copy(p,8);
            List<Integer> list=children(p);
            int samples=0,chunks=0;
            if(parent.equals("stbl")){
                for(int j:list){
                    String t=tag(in,j+4);
                    if(t.equals("stsz")){require(samples==0);samples=in.getInt(j+16);}
                    if(t.equals("stco")||t.equals("co64")){require(chunks==0);chunks=in.getInt(j+12);}
                }
                require(samples>0 && samples<=10000000 && chunks>0 && chunks<=samples);
            }
            for(int j:list){
                String t=tag(in,j+4);
                int n=in.getInt(j);
                if(parent.equals("stbl"))table(j,n,t,samples,chunks);
                else if((parent.equals("moov")&&t.equals("trak")) ||
                        (parent.equals("trak")&&(t.equals("edts")||t.equals("mdia"))) ||
                        (parent.equals("mdia")&&t.equals("minf")) ||
                        (parent.equals("minf")&&t.equals("stbl")))container(j,t);
                else{
                    require(!t.equals("mvex") && !t.equals("cmov") && !t.equals("pssh"));
                    copy(j,n);
                    if(t.equals("mvhd")||t.equals("tkhd")||t.equals("mdhd")){
                        int v=in.get(j+8);
                        require(v==0||v==1);
                        int pos=(t.equals("tkhd")?28:24)+8*v;
                        require(n>=pos+4+4*v);
                        long duration=scaleTime(j+pos,v);
                        if(t.equals("mvhd")){
                            int scale=in.getInt(j+pos-4);
                            require(scale>0 && duration>0 && duration<Long.MAX_VALUE/1000);
                            millis=duration*1000/scale;
                        }
                    }else if(t.equals("elst")){
                        int v=in.get(j+8);
                        int count=in.getInt(j+12),stride=12+8*v;
                        require((v==0||v==1) && (count==1||count==2) && n==16+count*stride);
                        if(count==2)require((v==0?in.getInt(j+20):in.getLong(j+24))==-1);
                        require(in.getInt(j+n-4)==65536);
                        scaleTime(j+n-stride,v);
                    }else if(t.equals("hdlr")&&parent.equals("mdia")&&tag(in,j+16).equals("vide"))video=true;
                }
            }
            in.putInt(p,size-begin);
        }
        long scaleTime(int p,int version)throws IOException{
            long value=version==0?Integer.toUnsignedLong(in.getInt(p)):in.getLong(p);
            require(value>=0 && value<=(version==0?0xfffffffeL:Long.MAX_VALUE)/passes);
            if(version==0)in.putInt(p,(int)(passes*value));else in.putLong(p,passes*value);
            return value;
        }
        void table(int j,int n,String t,int samples,int chunks)throws IOException{
            int k=size,h=16,step;
            switch(t){
                case "stsd":
                    require(n>=24 && in.getInt(j+12)==1 && !tag(in,j+20).matches("encv|enca"));
                    copy(j,n);return;
                case "sgpd":case "free":case "gama":copy(j,n);return;
                case "stco":case "co64":step=t.equals("stco")?4:8;break;
                case "cslg":return; // optional summary of composition offsets, stale after extension
                case "stss":case "stps":step=4;break;
                case "stsc":step=12;break;
                case "stts":case "ctts":step=8;break;
                case "sbgp":h=in.get(j+8)==1?24:20;step=8;break;
                case "stsz":h=20;step=in.getInt(j+12)==0?4:0;break;
                case "sdtp":
                    require(n==12+samples);copy(j,12);
                    append(new Part(in,j+12,samples,0,0,0,false),passes);
                    in.putInt(j,size-k);return;
                default:throw new IOException("Unknown sample table");
            }
            int count=in.getInt(j+h-4);
            require(count>=0 && count<=10000000 && count<=Integer.MAX_VALUE/passes && h+(long)count*step==n);
            if(t.equals("stss") && count>0)require(in.getInt(j+h)==1);
            copy(j,h);
            if(t.equals("stco")||t.equals("co64")){
                int row=wide?8:step;
                if(row==8)in.putInt(j+4,0x636f3634);
                for(int i=0;i<count;i++){
                    int pos=j+h+i*step;
                    long orig=step==8?in.getLong(pos):Integer.toUnsignedLong(in.getInt(pos));
                    require(orig>=data && orig<data+bytes);
                }
                offsetTables++;
                append(new Part(in,j+h,count*row,row,step,0,true),passes);
            }else if(t.equals("stsc")||t.equals("stss")||t.equals("stps")){
                int delta=t.equals("stsc")?chunks:samples;
                for(int i=0;i<count;i++){
                    int original=in.getInt(j+h+i*step);
                    require(original>=1 && original<=delta);
                }
                append(new Part(in,j+h,n-h,step,step,delta,false),passes);
            }else append(new Part(in,j+h,n-h,0,0,0,false),passes);
            in.putInt(j,size-k);in.putInt(j+h-4,count*passes);
        }
    }
}
