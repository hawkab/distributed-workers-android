package local.hwak.fleetworker;

import static org.junit.Assert.*;
import org.junit.Test;

public class AdmissionTest {
    private static final long MB = 1L << 20;
    private int capacity(boolean charging, boolean screen, int heat, Double cpu, Double headroom, double process) {
        return Admission.capacity(8, 240*MB, 256*MB, 1024*MB, false, charging, screen, false,
                heat, cpu, headroom, process, 0, 3);
    }
    @Test public void batteryScreenAndMildHeatStaySingle() {
        assertEquals(1,capacity(false,false,0,null,null,0));
        assertEquals(1,capacity(true,true,0,.01,null,0));
        assertEquals(1,capacity(true,false,1,null,null,0));
        assertEquals(0,capacity(true,false,2,null,null,0));
    }
    @Test public void idleChargingHonoursObservedCapacityAndAppLoad() {
        assertEquals(2,capacity(true,false,0,.01,null,0));
        assertEquals(2,capacity(true,false,0,null,.98,0));
        assertEquals(0,capacity(true,false,0,null,0.0,0));
        assertEquals(2,capacity(true,false,0,null,null,.1));
        assertEquals(1,capacity(true,false,0,null,null,3));
        assertEquals(0,capacity(true,false,0,.95,null,0));
    }
    @Test public void televisionUsesTwoLightLanesOnlyWhileIdleAndCool() {
        assertEquals(2, Admission.capacity(4,120*MB,128*MB,200*MB,false,true,false,true,0,null,null,0,0,1));
        assertEquals(1, Admission.capacity(4,120*MB,128*MB,200*MB,false,true,true,true,0,null,null,0,2,2));
        assertEquals(1, Admission.capacity(4,120*MB,128*MB,200*MB,false,true,false,true,1,null,null,0,0,2));
        assertEquals(1, Admission.capacity(1,120*MB,128*MB,200*MB,false,true,false,true,0,null,null,0,0,1));
        assertEquals(1, Admission.capacity(4,80*MB,128*MB,200*MB,false,true,false,true,0,null,null,0,0,1));
        assertEquals(0, Admission.capacity(4,120*MB,128*MB,200*MB,false,true,false,true,2,null,null,0,0,2));
        assertEquals(0, Admission.capacity(4,120*MB,128*MB,200*MB,false,true,false,true,0,.98,null,0,0,1));
        assertEquals(0, Admission.capacity(4,120*MB,128*MB,200*MB,true,true,false,true,0,null,null,0,0,1));
    }
    @Test public void tvPlaybackIncludesBufferingAndSeekingButEndsOnPauseOrStop() {
        assertTrue(TvPlaybackMonitor.activeState(android.media.session.PlaybackState.STATE_PLAYING));
        assertTrue(TvPlaybackMonitor.activeState(android.media.session.PlaybackState.STATE_BUFFERING));
        assertTrue(TvPlaybackMonitor.activeState(android.media.session.PlaybackState.STATE_FAST_FORWARDING));
        assertFalse(TvPlaybackMonitor.activeState(android.media.session.PlaybackState.STATE_PAUSED));
        assertFalse(TvPlaybackMonitor.activeState(android.media.session.PlaybackState.STATE_STOPPED));
    }
    @Test public void memorySetsAHardCeilingForActiveAndNewJobs() {
        assertEquals(3, Admission.capacity(16, 250*MB, 256*MB, 800*MB, false,true,false,false,0,.01,null,0,2,3));
        assertEquals(0, Admission.capacity(8, 250*MB, 256*MB, 20*MB, false,true,false,false,0,.01,null,0,0,2));
        assertEquals(0, Admission.capacity(8, 60*MB, 256*MB, 800*MB, false,true,false,false,0,.01,null,0,2,2));
    }
}
