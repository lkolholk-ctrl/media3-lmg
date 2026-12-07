#!/usr/bin/env python3
"""Regression checks for legacy dual-renderer lifecycle fixes.

Adapted from the user's Astra audit harness. Executes patched fade/clock AAR bytecode
and complete source-extracted internal methods with fake Android/renderers/periods.
Checks transitions and cancellation, not hardware audibility or the user's incident.
"""
from pathlib import Path
import argparse, hashlib, json, re, subprocess, zipfile

# Derived from the supplied Astra audit harness. Full source methods, fake platform only.

def mask_java(s):
    # Retain offsets while ignoring braces inside comments/literals.
    return re.sub(r'/\*.*?\*/|//[^\n]*|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
                  lambda m: ''.join('\n' if c=='\n' else ' ' for c in m[0]), s, flags=re.S)

def method(s, name):
    clean=mask_java(s)
    matches=list(re.finditer(r'(?m)^  (?:private|public|protected)\s+(?:static\s+)?[^\n{;=]*?\b'+re.escape(name)+r'\s*\(',clean))
    if len(matches)!=1: raise ValueError((name,len(matches)))
    start=matches[0].start(); opening=clean.index('{',matches[0].end()); level=1; i=opening+1
    while level:
        if clean[i]=='{':level+=1
        elif clean[i]=='}':level-=1
        i+=1
    return s[start:i]

STUBS = {
'androidx/media3/common/Format.java':'package androidx.media3.common; public final class Format {}',
'androidx/media3/exoplayer/RendererConfiguration.java':'package androidx.media3.exoplayer; public final class RendererConfiguration {}',
'androidx/media3/exoplayer/source/MediaSource.java':'package androidx.media3.exoplayer.source; public interface MediaSource { public static final class MediaPeriodId {} }',
'androidx/media3/exoplayer/trackselection/ExoTrackSelection.java':'package androidx.media3.exoplayer.trackselection; public interface ExoTrackSelection {}',
'androidx/annotation/Nullable.java': 'package androidx.annotation; public @interface Nullable {}',
'androidx/media3/common/C.java': 'package androidx.media3.common; public final class C { public static final int INDEX_UNSET=-1,TRACK_TYPE_AUDIO=1; public static final long TIME_UNSET=-9223372036854775807L,TIME_END_OF_SOURCE=Long.MIN_VALUE; }',
'androidx/media3/common/Player.java': 'package androidx.media3.common; public interface Player { int REPEAT_MODE_OFF=0,REPEAT_MODE_ONE=1,STATE_READY=3; }',
'androidx/media3/common/PlaybackParameters.java': '''package androidx.media3.common;
public final class PlaybackParameters {
 public static final PlaybackParameters DEFAULT=new PlaybackParameters(1f,1f);
 public final float speed,pitch; public PlaybackParameters(float s,float p){speed=s;pitch=p;}
 public long getMediaTimeUsForPlayoutTimeMs(long ms){return (long)(ms*1000.0*speed);}
 public boolean equals(Object o){return o instanceof PlaybackParameters && ((PlaybackParameters)o).speed==speed && ((PlaybackParameters)o).pitch==pitch;}
 public int hashCode(){return Float.floatToIntBits(speed)^Float.floatToIntBits(pitch);}
}''',
'androidx/media3/common/util/Clock.java': 'package androidx.media3.common.util; public interface Clock { long elapsedRealtime(); long currentTimeMillis(); long nanoTime(); }',
'androidx/media3/common/util/Assertions.java': 'package androidx.media3.common.util; public final class Assertions { public static <T>T checkNotNull(T v){if(v==null)throw new NullPointerException();return v;} public static void checkState(boolean v){if(!v)throw new IllegalStateException();} }',
'androidx/media3/common/util/Util.java': 'package androidx.media3.common.util; public final class Util {public static long msToUs(long x){return x*1000;} }',
'androidx/media3/common/util/Log.java': '''package androidx.media3.common.util;
public final class Log { public static final java.util.List<String> events=new java.util.ArrayList<>();
public static void e(String t,String m){events.add(t+":"+m);} public static void e(String t,String m,Throwable x){events.add(t+":"+m+":"+x);} public static void d(String t,String m){} }''',
'androidx/media3/exoplayer/ExoPlaybackException.java': 'package androidx.media3.exoplayer; public class ExoPlaybackException extends Exception { public ExoPlaybackException(){super();} }',
'androidx/media3/exoplayer/Renderer.java': '''package androidx.media3.exoplayer;
import androidx.media3.exoplayer.source.SampleStream;
public interface Renderer {
 int STATE_DISABLED=0,STATE_ENABLED=1,STATE_STARTED=2,MSG_SET_VOLUME=2,MSG_SET_WAKEUP_LISTENER=11;
 interface WakeupListener {void onSleep();void onWakeup();}
 void reset();
 void enable(RendererConfiguration c,androidx.media3.common.Format[] f,SampleStream s,long p,boolean j,boolean may,long start,long offset,androidx.media3.exoplayer.source.MediaSource.MediaPeriodId id);
 int getState(); int getTrackType(); void start() throws ExoPlaybackException; void stop(); void disable();
 boolean isReady(); boolean isEnded(); boolean hasReadStreamToEnd(); SampleStream getStream();
 MediaClock getMediaClock(); void handleMessage(int type,Object msg) throws ExoPlaybackException;
 void setCurrentStreamFinal(); boolean isCurrentStreamFinal();
}''',
'androidx/media3/exoplayer/source/SampleStream.java':'package androidx.media3.exoplayer.source; public interface SampleStream {}',
'androidx/media3/exoplayer/MediaPeriodInfo.java':'''package androidx.media3.exoplayer;
final class MediaPeriodInfo { final long durationUs; long startPositionUs; boolean isFinal=true; final androidx.media3.exoplayer.source.MediaSource.MediaPeriodId id=new androidx.media3.exoplayer.source.MediaSource.MediaPeriodId();
 MediaPeriodInfo(long d){durationUs=d;} }''',
'androidx/media3/exoplayer/MediaPeriodHolder.java':'''package androidx.media3.exoplayer;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.trackselection.TrackSelectorResult;
final class MediaPeriodHolder {
 final Object uid=new Object(); final MediaPeriodInfo info; boolean prepared=true;
 final SampleStream[] sampleStreams=new SampleStream[2]; int idx; long offset;
 MediaPeriodHolder next,previous;
 MediaPeriodHolder(int i,long d){idx=i;info=new MediaPeriodInfo(d);}
 int getRendererIdx(){return idx;} void setRendererIdx(int i){idx=i;} long getStartPositionRendererTime(){return offset+info.startPositionUs;} MediaPeriodHolder getNext(){return next;}
 MediaPeriodHolder getPrevious(){return previous;} long toPeriodTime(long t){return t-offset;}
 long getRendererOffset(){return offset;}
 TrackSelectorResult getTrackSelectorResult(){return new TrackSelectorResult();}
}''',
'androidx/media3/exoplayer/trackselection/TrackSelectorResult.java':'''package androidx.media3.exoplayer.trackselection;
public final class TrackSelectorResult {
 public final androidx.media3.exoplayer.RendererConfiguration[] rendererConfigurations={new androidx.media3.exoplayer.RendererConfiguration(),null};
 public final ExoTrackSelection[] selections={new ExoTrackSelection(){},null};
 public boolean isRendererEnabled(int i){return i==0;}}''',
}

WRAPPER=r'''package androidx.media3.exoplayer;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Player;
import androidx.media3.common.util.Log;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.trackselection.TrackSelectorResult;
import static androidx.media3.exoplayer.Renderer.*;
import androidx.media3.common.Format;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
final class InternalExtract {
 static final String TAG="fixture";
 static class FakeQueue { MediaPeriodHolder playing,reading; MediaPeriodHolder getPlayingPeriod(){return playing;} MediaPeriodHolder getReadingPeriod(){return reading;} }
 static class Config {boolean enabled=true;long durationUs=6000000;boolean isEnabled(){return enabled;} }
 static class Info {long positionUs;int playbackState=3;}
 final FakeQueue queue=new FakeQueue(); final Config crossfadeConfiguration=new Config(); final Info playbackInfo=new Info();
 final AuditHost.ManualClock clock; final Renderer[] renderers;
 final PlayerAudioFadeControl audioFadeControl; final DefaultMediaClock mediaClock;
 int primaryAudioRendererIndex=0,secondaryAudioRendererIndex=1,enabledRendererCount=2;
 long lastFadeDiagLogMs=0,fadeStartedAtMs=C.TIME_UNSET,rendererPositionUs=0;
 boolean shouldStartCrossFade,shouldDisplayFadeInMetadata;
 InternalExtract(AuditHost.ManualClock c,Renderer[] r,PlayerAudioFadeControl f,DefaultMediaClock m){clock=c;renderers=r;audioFadeControl=f;mediaClock=m;}
 static void logXfade(String s){}
 void maybeTriggerOnRendererReadyChanged(int i,boolean allowsPlayback){}
 boolean hasReachedServerSideInsertedAdsTransition(Renderer r,MediaPeriodHolder h){return false;}
 boolean areSequentialAlbumTracks(MediaPeriodHolder a,MediaPeriodHolder b){return false;}
 boolean isFadeableMediaType(MediaPeriodHolder h){return true;}
 void applyRecipeCurveIfAny(){}
 final java.util.Set<Renderer> renderersToReset=new java.util.HashSet<>();
 boolean requestForRendererSleep,dynamicSchedulingEnabled,offloadSchedulingEnabled;
 static final int MSG_DO_SOME_WORK=2;
 static class Handler {void sendEmptyMessage(int i){}}
 final Handler handler=new Handler();
 boolean playWhenReady=true;
 boolean shouldPlayWhenReady(){return playWhenReady;}
 Format[] getFormats(ExoTrackSelection s){return new Format[]{new Format()};}
 void setCurrentStreamFinal(Renderer r,long time){r.setCurrentStreamFinal();}
// EXACT METHODS INSERTED FROM THE SUPPLIED SOURCES.JAR BELOW.
@METHODS@
 boolean readingFinished(){return hasReadingPeriodFinishedReading();}
 SampleStream expected(MediaPeriodHolder h,int i){return expectedStreamFor(h,i);}
 boolean enableIncoming(MediaPeriodHolder h)throws Exception{return updateFadeInPeriodRenderers(h);}
 void tickWatchdog() throws Exception{maybeUpdateFadeInPeriod();}
 void stopAll() throws Exception{stopRenderers();}
 void startAll() throws Exception{startRenderers();}
 void terminalLoop(){
   MediaPeriodHolder readingPeriodHolder=queue.getReadingPeriod();
@TERMINAL@
 }
}
'''

STUBS['androidx/media3/common/util/Clock.java']=STUBS['androidx/media3/common/util/Clock.java'].replace('interface Clock {','interface Clock { Clock DEFAULT=null;')
STUBS['androidx/media3/exoplayer/Renderer.java']=STUBS['androidx/media3/exoplayer/Renderer.java'].replace(' void reset();',''' void reset(); void enableMayRenderStartOfStream(); long getReadingPositionUs();
 void replaceStream(androidx.media3.common.Format[] f,SampleStream s,long start,long offset,androidx.media3.exoplayer.source.MediaSource.MediaPeriodId id);''')
STUBS['androidx/media3/exoplayer/MediaPeriodInfo.java']=STUBS['androidx/media3/exoplayer/MediaPeriodInfo.java'].replace('MediaPeriodInfo(long d){durationUs=d;}','MediaPeriodInfo(long d){durationUs=d;} MediaPeriodInfo copyWithStartPositionUs(long p){MediaPeriodInfo n=new MediaPeriodInfo(durationUs);n.startPositionUs=p;return n;}')
STUBS['androidx/media3/exoplayer/MediaPeriodHolder.java']=STUBS['androidx/media3/exoplayer/MediaPeriodHolder.java'].replace('final MediaPeriodInfo info','MediaPeriodInfo info').replace(' int idx; long offset;', ''' int idx; long offset; boolean allRenderersInCorrectState; int releases;
 final TrackSelectorResult tracks=new TrackSelectorResult();
 final Period mediaPeriod=new Period();
 static class Period {int seeks;long adjustment;long seekToUs(long pos){seeks++;return pos+adjustment;}}
 void setRendererOffset(long x){offset=x;} void setPrevious(MediaPeriodHolder h){previous=h;} void release(){releases++;}
''').replace('return new TrackSelectorResult();','return tracks;')
STUBS['androidx/media3/exoplayer/ExoPlayer.java']='''package androidx.media3.exoplayer; public interface ExoPlayer {
 class CrossfadeConfiguration {public long durationUs=6000000,entryOffsetUs;public boolean isEnabled(){return durationUs>0;}}
}'''
WRAPPER=WRAPPER.replace('import static androidx.media3.exoplayer.Renderer.*;', 'import static androidx.media3.exoplayer.Renderer.*;\nimport static androidx.media3.common.util.Assertions.checkNotNull;\nimport static java.lang.Math.max;')
WRAPPER=WRAPPER.replace('MediaPeriodHolder getReadingPeriod(){return reading;}', 'MediaPeriodHolder getReadingPeriod(){return reading;} void setCrossfadeEntryOffsetUs(long n){}')
WRAPPER=WRAPPER.replace('final Config crossfadeConfiguration=new Config();','ExoPlayer.CrossfadeConfiguration crossfadeConfiguration=new ExoPlayer.CrossfadeConfiguration();')
WRAPPER=WRAPPER.replace('boolean shouldStartCrossFade,shouldDisplayFadeInMetadata;', '''boolean shouldStartCrossFade,shouldDisplayFadeInMetadata,fadeInOffsetShifted;
 long fadePausedAtMs=C.TIME_UNSET;MediaPeriodHolder rejectedFadeOutPeriod;Object lmgLiveLease;
 void lmgReleaseForUserControl(){}
 void setOffloadSchedulingEnabled(boolean b){offloadSchedulingEnabled=b;}
''')
WRAPPER=WRAPPER.replace(' boolean readingFinished()', ''' void cancel(String reason)throws Exception{cancelLegacyCrossfade(reason);}
 void config(boolean enabled)throws Exception{ExoPlayer.CrossfadeConfiguration c=new ExoPlayer.CrossfadeConfiguration();c.durationUs=enabled?6000000:0;setCrossfadeConfigurationInternal(c);}
 void finish()throws Exception{maybeReleaseFadeOutPeriod(true);}
 int slot(MediaPeriodHolder h,int i){return trackSelectionIndexFor(h,i);}
 boolean selected(MediaPeriodHolder h,int i){return rendererSelectedFor(h,i);}
 void inherit(MediaPeriodHolder a,MediaPeriodHolder b){inheritAudioRenderer(a,b);}
 boolean replace()throws Exception{return replaceStreamsOrDisableRendererForTransition();}
 void enable(int i)throws Exception{enableRenderer(i,false,rendererPositionUs);}
 long maxRead(){return getMaxRendererReadPositionUs();}
 boolean readingFinished()''')
HOST=r'''package androidx.media3.exoplayer;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.C;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.audio.LmgTransitionGainSink;
import java.lang.reflect.Field;
public final class AuditHost {
 static int passed;
 static void check(boolean b,String m){if(!b)throw new AssertionError(m);}
 static void ok(String n){passed++;System.out.println("PASS "+n);}
 static Object get(Object o,String n)throws Exception{Field f=o.getClass().getDeclaredField(n);f.setAccessible(true);return f.get(o);}
 static class ManualClock implements androidx.media3.common.util.Clock {
  long ms=100000,wall=100000;public long elapsedRealtime(){return ms;}public long currentTimeMillis(){return wall;}public long nanoTime(){return ms*1000000;}
 }
 static class FakeClock implements MediaClock {
  long us;PlaybackParameters p=PlaybackParameters.DEFAULT;
  public long getPositionUs(){return us;}public void setPlaybackParameters(PlaybackParameters x){p=x;}public PlaybackParameters getPlaybackParameters(){return p;}
 }
 static final class Stream implements SampleStream {}
 static final class R implements Renderer {
  int state=STATE_STARTED,starts,disables,replaces,resets,allow;boolean ready=true,ended,readEnded,finalFlag;long readPosition;
  SampleStream stream;final FakeClock mc=new FakeClock();float gain=1;
  public int getState(){return state;}public int getTrackType(){return 1;}
  public void start(){check(state==STATE_ENABLED,"start only enabled");state=STATE_STARTED;starts++;}
  public void stop(){check(state==STATE_STARTED,"stop only started");state=STATE_ENABLED;}
  public void disable(){check(state==STATE_ENABLED,"disable only stopped");state=STATE_DISABLED;stream=null;disables++;}
  public void reset(){check(state==STATE_DISABLED,"reset only disabled");resets++;}
  public void enable(RendererConfiguration c,androidx.media3.common.Format[] f,SampleStream s,long p,boolean j,boolean may,long start,long offset,androidx.media3.exoplayer.source.MediaSource.MediaPeriodId id){check(state==0,"enable only disabled");check(c!=null&&s!=null,"configured stream");state=1;stream=s;mc.us=p;finalFlag=false;}
  public void replaceStream(androidx.media3.common.Format[] f,SampleStream s,long start,long offset,androidx.media3.exoplayer.source.MediaSource.MediaPeriodId id){check(s!=null&&!finalFlag,"replace valid non-final stream");stream=s;replaces++;}
  public long getReadingPositionUs(){return readPosition;}public void enableMayRenderStartOfStream(){allow++;}
  public boolean isReady(){return ready;}public boolean isEnded(){return ended;}public boolean hasReadStreamToEnd(){return readEnded;}public SampleStream getStream(){return stream;}public MediaClock getMediaClock(){return mc;}
  public void handleMessage(int type,Object msg){if(msg instanceof Float)gain=(Float)msg;else if(msg instanceof LmgTransitionGainSink.Update)gain=((LmgTransitionGainSink.Update)msg).combined();else check(type==MSG_SET_WAKEUP_LISTENER,"known message");}
  public void setCurrentStreamFinal(){finalFlag=true;}public boolean isCurrentStreamFinal(){return finalFlag;}
 }
 static final class Setup {
  final ManualClock clock=new ManualClock();final R a=new R(),b=new R();final R[] rs={a,b};
  final MediaPeriodHolder A=new MediaPeriodHolder(0,120000000),B=new MediaPeriodHolder(1,180000000);
  final PlayerAudioFadeControl fade=new PlayerAudioFadeControl(rs,clock);final DefaultMediaClock mc=new DefaultMediaClock(p->{},clock);
  final InternalExtract h=new InternalExtract(clock,rs,fade,mc);
  Setup()throws Exception{
   A.next=B;B.previous=A;a.stream=new Stream();b.stream=new Stream();A.sampleStreams[0]=a.stream;B.sampleStreams[0]=b.stream;
   B.offset=120000000;fade.setCrossFadeState(1);fade.setCrossFadeDurationUs(6000000);fade.prepareForCrossFade(A,B);
   h.queue.playing=A;h.queue.reading=A;h.fadeStartedAtMs=clock.ms;mc.onRendererEnabled(a);mc.onRendererEnabled(b);mc.start();
  }
  void handoff()throws Exception{h.queue.playing=B;h.queue.reading=B;h.shouldDisplayFadeInMetadata=true;mc.onRendererDisabled(a);mc.onRendererEnabled(b);}
  void settled()throws Exception{handoff();h.finish();}
 }
 public static void main(String[] args)throws Exception {
  System.out.println("Real patched fade/clock bytecode; complete extracted internal methods; fake renderer/period/Android.");
  Setup s=new Setup();s.b.state=1;check(s.h.enableIncoming(s.B)&&s.b.state==2&&s.b.starts==1,"matching enabled starts");ok("incoming_enabled_starts");
  s=new Setup();s.b.stream=new Stream();check(!s.h.enableIncoming(s.B)&&s.b.starts==0,"wrong stream rejected");ok("incoming_busy_rejected");
  s=new Setup();s.b.stop();s.b.disable();check(s.h.enableIncoming(s.B)&&s.b.stream==s.B.sampleStreams[0]&&s.b.state==2,"disabled enabled and started");ok("incoming_disabled_initialization");
  for(boolean buffering:new boolean[]{false,true}){s=new Setup();s.b.state=1;s.h.playWhenReady=buffering;s.h.playbackInfo.playbackState=buffering?2:3;check(s.h.enableIncoming(s.B)&&s.b.state==1,"paused/buffering must not start");}ok("incoming_respects_pause_and_buffering");
  s=new Setup();s.h.stopAll();check(Boolean.TRUE.equals(get(s.fade,"paused")),"paused flag after renderer stops");s.clock.ms+=20000;s.h.tickWatchdog();check(s.b.disables==0,"paused timer excluded");s.h.startAll();check(Boolean.FALSE.equals(get(s.fade,"paused")),"resume clears paused");s.h.tickWatchdog();check(s.b.disables==0,"resume no false timeout");ok("long_pause_resume_no_watchdog");
  s=new Setup();s.clock.ms+=1000;s.h.stopAll();s.clock.ms+=30000;s.h.stopAll();s.clock.ms+=10000;s.h.startAll();check(s.h.fadeStartedAtMs==140000,"repeated stop must preserve pause start");s.clock.ms+=10000;s.h.tickWatchdog();check(s.a.state==2&&s.b.state==0,"running time still reaches watchdog");ok("watchdog_counts_only_running_time");
  s=new Setup();s.h.stopAll();s.fade.reset();check(Boolean.FALSE.equals(get(s.fade,"paused")),"reset clears pause");s.h.startAll();s.fade.prepareForCrossFade(s.A,s.B);check(Boolean.FALSE.equals(get(s.fade,"paused")),"next fade isn't stuck paused");ok("reset_drops_stale_paused_flag");
  s=new Setup();s.a.mc.us=119000000;s.clock.wall-=3600000;s.clock.ms+=1000;s.fade.doCrossFade(s.A,s.B,s.a.mc.us);check(s.b.gain>0&&s.a.gain<1,"monotonic fade update despite wall clock jump");ok("calendar_clock_change_does_not_freeze_fade");
  s=new Setup();s.B.mediaPeriod.adjustment=100;s.clock.ms+=10000;s.h.tickWatchdog();check(s.a.state==2&&s.a.gain==1&&s.b.state==0,"pre handoff keeps outgoing");check(s.B.mediaPeriod.seeks==1&&s.B.info.startPositionUs==100&&s.B.offset==119999900,"rewind preserves next renderer start");check(s.B.idx==0,"next owner restored for gapless");check(!s.fade.isCrossFadeInProgress()&&s.h.rejectedFadeOutPeriod==s.A,"cancel state and no rearm");ok("watchdog_before_handoff_rewinds_incoming");
  s=new Setup();s.handoff();s.clock.ms+=10000;s.h.tickWatchdog();check(s.a.state==0&&s.b.state==2&&s.b.gain==1,"post handoff keeps B");check(s.A.releases==1&&s.B.previous==null,"old period released");check(get(s.mc,"rendererClockSource")==s.b,"B clock retained");ok("watchdog_after_handoff_keeps_playing_and_clock");
  s=new Setup();s.h.config(false);check(!s.fade.isCrossFadeInProgress()&&s.b.state==0&&s.a.gain==1,"disable before handoff cleanup");ok("disable_configuration_before_handoff");
  s=new Setup();s.handoff();s.h.playWhenReady=false;s.h.stopAll();s.h.config(false);check(s.b.state==1&&s.a.state==0&&!s.fade.isCrossFadeInProgress(),"disable while paused must not start B");s.h.playWhenReady=true;s.h.startAll();check(s.b.state==2&&get(s.mc,"rendererClockSource")==s.b,"resume survivor");ok("disable_configuration_after_handoff_while_paused");
  s=new Setup();s.handoff();s.mc.onRendererDisabled(s.b);s.h.cancel("TEST");check(get(s.mc,"rendererClockSource")==s.b,"cleanup selects current clock explicitly");ok("cancellation_restores_missing_current_clock");
  s=new Setup();s.settled();check(s.h.expected(s.B,0)==null&&s.h.expected(s.B,1)==s.b.stream,"single physical owner");check(!s.h.selected(s.B,0)&&s.h.selected(s.B,1),"selection follows ownership");ok("secondary_owner_no_duplicate_primary_alias");
  s.b.readEnded=true;s.b.readPosition=C.TIME_END_OF_SOURCE;check(s.h.readingFinished(),"routed EOF completes");s.B.next=null;s.h.terminalLoop();check(s.b.finalFlag&&!s.a.finalFlag,"only real stream marked final");check(s.h.maxRead()==C.TIME_END_OF_SOURCE,"EOF position routed");ok("secondary_eof_final_and_read_position");
  s=new Setup();s.settled();s.b.readPosition=87654;check(s.h.maxRead()==120000000,"offset lower bound");s.b.readPosition=130000000;check(s.h.maxRead()==130000000,"read position routed");ok("routed_max_read_position");
  s=new Setup();s.settled();s.b.stop();s.b.disable();s.h.enable(1);check(s.b.stream==s.B.sampleStreams[0]&&s.b.state==2&&s.B.idx==1,"re-enable after selection retains owner");check(s.h.slot(s.B,0)==C.INDEX_UNSET,"other physical remains unassigned");ok("routed_reenable_after_stream_reselection");
  s=new Setup();s.settled();MediaPeriodHolder c=new MediaPeriodHolder(-1,190000000);c.sampleStreams[0]=new Stream();s.B.next=c;s.h.inherit(s.B,c);s.h.queue.reading=c;check(c.idx==1&&s.h.replace()&&s.b.stream==c.sampleStreams[0]&&s.a.state==0,"gapless B to C on secondary");
  s.h.queue.playing=c;s.h.queue.reading=c;s.h.startAll();check(s.b.state==2,"C starts");MediaPeriodHolder d=new MediaPeriodHolder(-1,200000000);d.sampleStreams[0]=new Stream();c.next=d;check(s.h.enableIncoming(d)&&d.idx==0&&s.a.stream==d.sampleStreams[0],"next fade flips back to primary");ok("a_b_c_d_gapless_then_alternating_crossfade");
  s=new Setup();s.settled();c=new MediaPeriodHolder(-1,190000000);c.sampleStreams[0]=new Stream();s.h.inherit(s.B,c);s.h.queue.reading=c;s.b.finalFlag=true;check(!s.h.replace(),"final old stream must drain");s.b.ended=true;check(s.h.replace()&&s.b.state==0,"disable only after drain");s.h.queue.playing=c;s.h.enable(1);check(s.b.stream==c.sampleStreams[0]&&s.b.state==2,"new stream reenabled after drain");ok("final_stream_drain_before_reenable");
  s=new Setup();s.handoff();s.h.cancel("RESELECT");check(s.A.releases==1&&s.b.stream==s.B.sampleStreams[0],"cancel keeps current stream");s.h.cancel("RESELECT");check(s.A.releases==1,"idempotent cancellation");ok("cancel_idempotent_no_double_release");
  s=new Setup();s.h.queue.reading=s.B;check(!s.h.enableIncoming(s.B),"reading ahead blocks double attachment");ok("gapless_read_ahead_cannot_arm_duplicate_decoder");
  s=new Setup();s.B.sampleStreams[0]=s.a.stream;check(!s.h.enableIncoming(s.B),"same SampleStream cannot have two consumers");ok("shared_sample_stream_cannot_arm_duplicate_decoder");
  s=new Setup();s.A.idx=-1;check(!s.h.enableIncoming(s.B),"unknown owner cannot pick arbitrary decoder");ok("unknown_outgoing_owner_rejects_fade");
  s=new Setup();s.A.idx=1;s.B.idx=0;s.a.stream=s.B.sampleStreams[0];s.b.stream=s.A.sampleStreams[0];s.fade.prepareForCrossFade(s.A,s.B);s.handoff();s.h.cancel("REVERSE");check(s.a.state==2&&s.b.state==0&&get(s.mc,"rendererClockSource")==s.a,"reverse handoff survivor");ok("reverse_handoff_cancel_keeps_primary");
  System.out.println("TOTAL "+passed+" lifecycle regression checks; no hardware-audibility claim");
 }
}
'''

def main():
 p=argparse.ArgumentParser();p.add_argument('--source',required=True,type=Path);p.add_argument('--aar',required=True,type=Path);p.add_argument('--out',required=True,type=Path);a=p.parse_args();a.out.mkdir(parents=True,exist_ok=False)
 text=a.source.read_text()
 names=['trackSelectionIndexFor','rendererSelectedFor','inheritAudioRenderer','expectedStreamFor','hasReadingPeriodFinishedReading','ensureStopped','disableRenderer','isRendererEnabled','startRenderers','stopRenderers','maybeUpdateFadeInPeriod','updateFadeInPeriodRenderers','cancelLegacyCrossfade','setCrossfadeConfigurationInternal','maybeReleaseFadeOutPeriod','shouldReleaseFadeOutPeriod','replaceStreamsOrDisableRendererForTransition','enableRenderer','getMaxRendererReadPositionUs']
 extracts={n:method(text,n) for n in names}
 body=method(text,'maybeUpdateReadingPeriod');clean=mask_java(body);begin=body.index('        for (int i = 0; i < renderers.length; i++)');op=clean.index('{',begin);end=op+1;depth=1
 while depth:
  if clean[end]=='{':depth+=1
  elif clean[end]=='}':depth-=1
  end+=1
 with zipfile.ZipFile(a.aar) as z:(a.out/'classes.jar').write_bytes(z.read('classes.jar'))
 files=dict(STUBS);files['androidx/media3/exoplayer/InternalExtract.java']=WRAPPER.replace('@METHODS@','\n\n'.join(extracts.values())).replace('@TERMINAL@',body[begin:end]);files['androidx/media3/exoplayer/AuditHost.java']=HOST
 for n,b in files.items():f=a.out/'src'/n;f.parent.mkdir(parents=True,exist_ok=True);f.write_text(b)
 r=subprocess.run(['javac','-encoding','UTF-8','-cp',str(a.out/'classes.jar'),'-d',str(a.out/'compiled')]+[str(a.out/'src'/n) for n in files],text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT);(a.out/'compile.log').write_text(r.stdout)
 if r.returncode:print(r.stdout);raise SystemExit(r.returncode)
 r=subprocess.run(['java','-cp',str(a.out/'compiled')+':'+str(a.out/'classes.jar'),'androidx.media3.exoplayer.AuditHost'],text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT);(a.out/'tests.log').write_text(r.stdout);print(r.stdout)
 (a.out/'provenance.json').write_text(json.dumps({'aarSha256':hashlib.sha256(a.aar.read_bytes()).hexdigest(),'sourceSha256':hashlib.sha256(a.source.read_bytes()).hexdigest(),'extractedMethods':list(extracts),'scope':'Full source methods + patched AAR fade/clock bytecode; fake Android/renderers/queue.'},indent=2))
 raise SystemExit(r.returncode)
if __name__=='__main__':main()
