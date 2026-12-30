package cn.orca.vtimer;

import static org.junit.Assert.*;
import org.junit.Test;

public final class CastHealthTest {
    @Test public void twoDifferentTvTracesCanTimeOutAtTheSameWallTime(){
        // Relative to 12:29:51. The phone first reported pass two at 12:50:08
        // and raised the no-progress warning at 13:13:23.
        long duration=2*1_215_125L, second=1_217_000L, warning=2_612_000L;
        CastHealth tail=new CastHealth(0,true,duration);
        tail.position(second,1_216_000,duration);
        tail.position(warning-180_000,duration,duration);
        tail.transfer(warning-180_000,200_000_000L);
        assertFalse(tail.stalled(warning-1));
        assertTrue(tail.stalled(warning));
        assertTrue(tail.nearEnd(2));

        CastHealth frozen=new CastHealth(0,true,duration);
        frozen.position(second,1_216_000,duration);
        frozen.transfer(second,150_000_000L);
        assertFalse(frozen.stalled(warning-1000));
        assertTrue(frozen.stalled(warning));
        assertFalse(frozen.nearEnd(2));
    }
    @Test public void onePassAt1832DistinguishesTheLastSecondsFromACachedMidpoint(){
        for(long position:new long[]{1_215_000,1_213_000,600_000}){
            CastHealth h=new CastHealth(0,true,-1);
            long last=position+2000;
            h.position(last,position,1_215_000);
            h.transfer(last,99_443_270);
            h.responded(1_397_000);
            h.position(1_397_000,position,1_215_000);
            assertFalse(h.lost(1_397_000));
            assertFalse(h.stalled(1_396_999));
            assertTrue(h.stalled(1_397_000));
            assertEquals(last,h.lastProgressAt());
            assertEquals(position>600_000,h.nearEnd(1));
        }
    }
    @Test public void unknownAndShortDurationsCannotMarkAWholeUnplayedClipAsNearItsEnd(){
        CastHealth h=new CastHealth(0,true,-1);
        h.position(1000,0,-1);assertFalse(h.nearEnd(1));
        h.position(2000,0,3000);assertFalse(h.nearEnd(1));
        h.position(3000,1000,3000);assertFalse(h.nearEnd(1));
        h.position(3300,3000,3000);assertTrue(h.nearEnd(1));
        h.paused(4000);assertEquals(3300,h.lastProgressAt());
        h.position(5000,12000,3000);assertFalse(h.nearEnd(1));
        CastHealth many=new CastHealth(0,true,100000);
        many.position(98000,98000,100000);
        assertFalse(many.nearEnd(100));
    }
    @Test public void frozenPositionDoesNotEndAPlayingStream(){
        CastHealth h=new CastHealth(0,true,3*1_215_126);
        h.position(0,0,0);h.position(5000,5000,0);
        for(long now=6000;now<3_645_000;now+=1000){
            h.transfer(now,now*80);
            assertFalse(h.stalled(now));
            assertFalse(h.lost(now));
        }
        assertFalse(h.earlyStop(3_645_000));
    }
    @Test public void cachedMovieGetsItsRemainingRuntimeAndGrace(){
        CastHealth h=new CastHealth(0,true,2*1_215_126);
        h.transfer(500,198_883_899);
        h.position(15000,15000,0);
        assertFalse(h.stalled(240_000));
        assertFalse(h.stalled(2_430_000));
        assertTrue(h.stalled(2_620_000));
        assertTrue(h.earlyStop(100_000));assertFalse(h.earlyStop(2_429_000));
    }
    @Test public void repeatedControlErrorsAllowFreshMediaButEventuallyReleaseAnIdlePeer(){
        CastHealth h=new CastHealth(0,true,-1);
        h.responded(1000);
        assertFalse(h.lost(60000));
        h.transfer(75000,65536);
        assertFalse(h.lost(100000));
        h.transfer(150000,65536);
        assertTrue(h.lost(166000));
        h.responded(167000);assertFalse(h.lost(168000));
    }
    @Test public void aPausedTvDoesNotConsumeItsRemainingPlayback(){
        CastHealth h=new CastHealth(0,true,60000);
        h.position(30000,30000,60000);
        h.paused(310000);
        assertFalse(h.stalled(311000));assertTrue(h.earlyStop(311000));
        h.position(339000,59000,60000);assertFalse(h.earlyStop(340000));
    }
}
