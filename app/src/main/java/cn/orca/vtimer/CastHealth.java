package cn.orca.vtimer;

/**
 * The media stream and the renderer control channel can make progress
 * independently. All clock samples are monotonic milliseconds.
 */
final class CastHealth {
    private static final long LOST_CONTROL = 90_000, BUFFER_GRACE = 180_000;
    private final boolean local;
    private long statusAt, mediaAt, positionAt, bytes, position=-1, duration=-1;
    private long lastChange;
    private boolean streaming;

    CastHealth(long now, boolean local, long durationMillis){
        this.local=local;
        statusAt=mediaAt=positionAt=now;
        duration=durationMillis;
    }
    void transfer(long now,long payload){
        if(payload>bytes){mediaAt=now;streaming=true;bytes=payload;}
    }
    void responded(long now){statusAt=now;}
    boolean receiving(long now){return streaming && now-mediaAt<LOST_CONTROL;}
    boolean lost(long now){
        return now-statusAt >= (local?LOST_CONTROL:30_000) && !receiving(now);
    }
    void position(long now,long relative,long length){
        if(duration<=0 && length>0)duration=length;
        if(relative>=0 && relative!=position){position=relative;lastChange=positionAt=now;}
    }
    void paused(long now){positionAt=now;}
    // Some TVs cache ahead for many minutes or freeze at the first minute.
    // A stale RelTime alone must never truncate the known remaining movie.
    boolean stalled(long now){
        if(now-mediaAt<BUFFER_GRACE || position<0)return false;
        long idle=now-positionAt;
        if(duration<=0)return idle>=1_800_000;
        return idle>=BUFFER_GRACE && idle-BUFFER_GRACE>=Math.max(0,duration-position);
    }
    boolean earlyStop(long now){
        if(duration<=0 || position<0)return false;
        return duration-position>3_500+Math.max(0,now-positionAt);
    }

    // Interpret an already expired stall. Elapsed time and buffered bytes
    // cannot prove that the TV reached the end of the requested programme.
    boolean nearEnd(int passes){
        if(duration<=0 || position<=0)return false;
        // A repeated file has one long time line. Limit the tolerance to
        // the last 5% of one pass, even for many copies of a short clip.
        long margin=Math.min(3500L,duration/Math.max(1,passes)/20);
        return Math.abs(duration-position)<=margin;
    }
    long lastPosition(){return position;}
    long totalDuration(){return duration;}
    long lastProgressAt(){return lastChange;}
}
