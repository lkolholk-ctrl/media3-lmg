/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.exoplayer;

import static androidx.media3.common.util.Util.castNonNull;
import static androidx.media3.common.util.Util.constrainValue;
import static androidx.media3.common.util.Util.msToUs;
import static androidx.media3.exoplayer.MediaPeriodQueue.UPDATE_PERIOD_QUEUE_ALTERED_PREWARMING_PERIOD;
import static androidx.media3.exoplayer.MediaPeriodQueue.UPDATE_PERIOD_QUEUE_ALTERED_READING_PERIOD;
import static androidx.media3.exoplayer.RendererHolder.REPLACE_STREAMS_DISABLE_RENDERERS_COMPLETED;
import static androidx.media3.exoplayer.RendererHolder.REPLACE_STREAMS_DISABLE_RENDERERS_DISABLE_OFFLOAD_SCHEDULING;
import static androidx.media3.exoplayer.audio.AudioSink.OFFLOAD_MODE_DISABLED;
import static androidx.media3.exoplayer.source.SampleStream.FLAG_HAS_PREROLL;
import static androidx.media3.exoplayer.source.SampleStream.FLAG_MAYBE_HAS_PREROLL;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;
import static java.lang.Math.max;
import static java.lang.Math.min;

import android.content.Context;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Pair;
import androidx.annotation.CheckResult;
import androidx.annotation.Nullable;
import androidx.media3.common.AdPlaybackState;
import androidx.media3.common.AdPlaybackState.AdGroup;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.IllegalSeekPositionException;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Metadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.ParserException;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackException.ErrorCode;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.Player.DiscontinuityReason;
import androidx.media3.common.Player.PlaybackSuppressionReason;
import androidx.media3.common.Player.RepeatMode;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.audio.AudioFocusManager;
import androidx.media3.common.util.Clock;
import androidx.media3.common.util.ConditionVariable;
import androidx.media3.common.util.HandlerWrapper;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.StuckPlayerException;
import androidx.media3.common.util.TraceUtil;
import androidx.media3.common.util.Util;
import androidx.media3.datasource.DataSourceException;
import androidx.media3.exoplayer.DefaultMediaClock.PlaybackParametersListener;
import androidx.media3.exoplayer.ExoPlayer.PreloadConfiguration;
import androidx.media3.exoplayer.analytics.AnalyticsCollector;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.drm.DrmSession;
import androidx.media3.exoplayer.image.ImageMetadataListener;
import androidx.media3.exoplayer.source.BehindLiveWindowException;
import androidx.media3.exoplayer.source.MediaPeriod;
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId;
import androidx.media3.exoplayer.source.SampleStream;
import androidx.media3.exoplayer.source.ShuffleOrder;
import androidx.media3.exoplayer.source.TrackGroupArray;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.trackselection.TrackSelector;
import androidx.media3.exoplayer.trackselection.TrackSelectorResult;
import androidx.media3.exoplayer.upstream.BandwidthMeter;
import androidx.media3.exoplayer.video.VideoFrameMetadataListener;
import com.google.common.collect.ImmutableList;
import com.google.common.math.DoubleMath;
import java.io.IOException;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Implements the internal behavior of {@link ExoPlayerImpl}. */
@SuppressWarnings("nullness") // TODO: b/78934030 - Add missing nullness checks to this class.
/* package */ final class ExoPlayerImplInternal
    implements Handler.Callback,
        MediaPeriod.Callback,
        TrackSelector.InvalidationListener,
        MediaSourceList.MediaSourceListInfoRefreshListener,
        PlaybackParametersListener,
        PlayerMessage.Sender,
        AudioFocusManager.PlayerControl,
        VideoFrameMetadataListener {

  private static final String TAG = "ExoPlayerImplInternal";

  public static final class PlaybackInfoUpdate {

    private boolean hasPendingChange;

    public PlaybackInfo playbackInfo;
    public int operationAcks;
    public boolean positionDiscontinuity;
    public @DiscontinuityReason int discontinuityReason;

    public PlaybackInfoUpdate(PlaybackInfo playbackInfo) {
      this.playbackInfo = playbackInfo;
    }

    public void incrementPendingOperationAcks(int operationAcks) {
      hasPendingChange |= operationAcks > 0;
      this.operationAcks += operationAcks;
    }

    public void setPlaybackInfo(PlaybackInfo playbackInfo) {
      hasPendingChange |= this.playbackInfo != playbackInfo;
      this.playbackInfo = playbackInfo;
    }

    public void setPositionDiscontinuity(@DiscontinuityReason int discontinuityReason) {
      if (positionDiscontinuity
          && this.discontinuityReason != Player.DISCONTINUITY_REASON_INTERNAL) {
        // We always prefer non-internal discontinuity reasons. We also assume that we won't report
        // more than one non-internal discontinuity per message iteration.
        checkArgument(discontinuityReason == Player.DISCONTINUITY_REASON_INTERNAL);
        return;
      }
      hasPendingChange = true;
      positionDiscontinuity = true;
      this.discontinuityReason = discontinuityReason;
    }
  }

  public interface PlaybackInfoUpdateListener {
    void onPlaybackInfoUpdate(ExoPlayerImplInternal.PlaybackInfoUpdate playbackInfo);
  }

  // Internal messages
  private static final int MSG_SET_PLAY_WHEN_READY = 1;
  private static final int MSG_DO_SOME_WORK = 2;
  private static final int MSG_SEEK_TO = 3;
  private static final int MSG_SET_PLAYBACK_PARAMETERS = 4;
  private static final int MSG_SET_SEEK_PARAMETERS = 5;
  private static final int MSG_STOP = 6;
  private static final int MSG_RELEASE = 7;
  private static final int MSG_PERIOD_PREPARED = 8;
  private static final int MSG_SOURCE_CONTINUE_LOADING_REQUESTED = 9;
  private static final int MSG_TRACK_SELECTION_INVALIDATED = 10;
  private static final int MSG_SET_REPEAT_MODE = 11;
  private static final int MSG_SET_SHUFFLE_ENABLED = 12;
  private static final int MSG_SET_FOREGROUND_MODE = 13;
  private static final int MSG_SEND_MESSAGE = 14;
  private static final int MSG_SEND_MESSAGE_TO_TARGET_THREAD = 15;
  private static final int MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL = 16;
  private static final int MSG_SET_MEDIA_SOURCES = 17;
  private static final int MSG_ADD_MEDIA_SOURCES = 18;
  private static final int MSG_MOVE_MEDIA_SOURCES = 19;
  private static final int MSG_REMOVE_MEDIA_SOURCES = 20;
  private static final int MSG_SET_SHUFFLE_ORDER = 21;
  private static final int MSG_PLAYLIST_UPDATE_REQUESTED = 22;
  private static final int MSG_SET_PAUSE_AT_END_OF_WINDOW = 23;
  private static final int MSG_SET_ENFORCE_AD_PLAYBACK_ON_TIMELINE_REFRESH = 24;
  private static final int MSG_ATTEMPT_RENDERER_ERROR_RECOVERY = 25;
  private static final int MSG_RENDERER_CAPABILITIES_CHANGED = 26;
  private static final int MSG_UPDATE_MEDIA_SOURCES_WITH_MEDIA_ITEMS = 27;
  private static final int MSG_SET_PRELOAD_CONFIGURATION = 28;
  private static final int MSG_PREPARE = 29;
  private static final int MSG_SET_VIDEO_OUTPUT = 30;
  private static final int MSG_SET_AUDIO_ATTRIBUTES = 31;
  private static final int MSG_SET_VOLUME = 32;
  private static final int MSG_AUDIO_FOCUS_PLAYER_COMMAND = 33;
  private static final int MSG_AUDIO_FOCUS_VOLUME_MULTIPLIER = 34;
  private static final int MSG_SET_VIDEO_FRAME_METADATA_LISTENER = 35;
  private static final int MSG_SET_SCRUBBING_MODE_ENABLED = 36;
  private static final int MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE = 37;
  private static final int MSG_SET_SCRUBBING_MODE_PARAMETERS = 38;
  private static final int MSG_SET_IMAGE_METADATA_LISTENER = 39;
  private static final int MSG_SET_AUDIO_SESSION_ID = 40;
  private static final int MSG_SET_CROSSFADE_CONFIGURATION = 41;
  private static final int MSG_SET_SMOOTH_SKIP_ENABLED = 42;

  private static final long BUFFERING_MAXIMUM_INTERVAL_MS =
      Util.usToMs(Renderer.DEFAULT_DURATION_TO_PROGRESS_US);
  private static final long READY_MAXIMUM_INTERVAL_MS = 1000;

  /**
   * Duration for which the player needs to appear stuck before the playback is failed on the
   * assumption that no further progress will be made. To appear stuck, the player's renderers must
   * not be ready, there must be more media available to load, and the LoadControl must be refusing
   * to load it.
   */
  private static final int PLAYBACK_STUCK_AFTER_MS = 4000;

  /**
   * Threshold under which a buffered duration is assumed to be empty. We cannot use zero to account
   * for buffers currently hold but not played by the renderer.
   */
  private static final long PLAYBACK_BUFFER_EMPTY_THRESHOLD_US = 500_000;

  /**
   * If the playback duration to the next media item is under this threshold then the reading period
   * may advance.
   */
  private static final long DURATION_TO_ADVANCE_READING_THRESHOLD_US = 10 * C.MICROS_PER_SECOND;

  // LMG LIVE: explicit two-period debug scope. No new player or output device.
  @Nullable private LmgLivePlaybackClient lmgLiveClient;
  @Nullable private LmgLivePlaybackLease lmgLiveLease;
  @Nullable private MediaPeriodHolder lmgLiveOutgoing;
  @Nullable private MediaPeriodHolder lmgLiveIncoming;
  @Nullable private SampleStream lmgLiveOutgoingStream;
  @Nullable private SampleStream lmgLiveIncomingStream;
  private int lmgLiveOutIndex = C.INDEX_UNSET;
  private int lmgLiveInIndex = C.INDEX_UNSET;
  private boolean lmgLiveMetadataSwitched;
  @Nullable private Timeline lmgLiveTimeline;
  @Nullable private MediaPeriodHolder lmgRetiredOutgoing;
  private long lmgLastClockUs;
  private boolean lmgHadMappedPosition;

  private static boolean isRendererEnabled(Renderer renderer) {
    return renderer.getState() != Renderer.STATE_DISABLED;
  }

  private boolean lmgLivePeriodsCurrent() {
    MediaPeriodHolder a = lmgLiveOutgoing, b = lmgLiveIncoming;
    if (a == null || b == null || lmgLiveClient == null || !shouldPlayWhenReady()
        || repeatMode != Player.REPEAT_MODE_OFF || shuffleModeEnabled
        || !PlaybackParameters.DEFAULT.equals(playbackInfo.playbackParameters)
        || offloadSchedulingEnabled || !playbackInfo.timeline.equals(lmgLiveTimeline)) return false;
    MediaPeriodHolder p = queue.getPlayingPeriod();
    boolean links = lmgLiveMetadataSwitched ? p == b && b.getPrevious() == a : p == a && a.getNext() == b;
    return links && b.getNext() == null && b.info.isFinal && a.prepared && b.prepared
        && lmgLiveClient.matches(playbackInfo.timeline, a.info.id, 0)
        && lmgLiveClient.matches(playbackInfo.timeline, b.info.id, 1)
        && isRendererEnabled(crossfadeRenderers[lmgLiveOutIndex])
        && isRendererEnabled(crossfadeRenderers[lmgLiveInIndex])
        && crossfadeRenderers[lmgLiveOutIndex].getStream() == lmgLiveOutgoingStream
        && crossfadeRenderers[lmgLiveInIndex].getStream() == lmgLiveIncomingStream;
  }

  private long lmgReadExistingOutputClockUs() {
    LmgLivePlaybackClient client = checkNotNull(lmgLiveClient);
    int side = lmgLiveMetadataSwitched ? 1 : 0;
    long source = client.sourcePositionUs(side);
    if (source != C.TIME_UNSET) {
      long offset = side == 0 ? checkNotNull(lmgLiveOutgoing).getRendererOffset()
          : checkNotNull(lmgLiveIncoming).getRendererOffset();
      long mapped = Math.addExact(source, offset);
      if (mapped < lmgLastClockUs) throw new IllegalStateException("Live sink clock regressed");
      lmgLastClockUs = mapped; lmgHadMappedPosition = true;
    } else if (!lmgHadMappedPosition && !lmgLiveMetadataSwitched) {
      // Existing queued prefix is still playing. Only the REAL outgoing renderer clock
      // may advance here; never the StandaloneMediaClock / elapsed realtime.
      MediaClock sourceClock = crossfadeRenderers[lmgLiveOutIndex].getMediaClock();
      if (sourceClock != null) lmgLastClockUs = Math.max(lmgLastClockUs, sourceClock.getPositionUs());
    }
    return lmgLastClockUs;
  }

  private void lmgPinExistingClock() {
    if (!lmgLivePeriodsCurrent()) throw new IllegalStateException("Periods changed before clock pin");
    lmgLastClockUs = rendererPositionUs;
    lmgHadMappedPosition = false;
    mediaClock.setLmgOwnedClock(new MediaClock() {
      @Override public long getPositionUs() { return lmgReadExistingOutputClockUs(); }
      @Override public boolean hasSkippedSilenceSinceLastCall() { return false; }
      @Override public PlaybackParameters getPlaybackParameters() { return PlaybackParameters.DEFAULT; }
      @Override public void setPlaybackParameters(PlaybackParameters p) {
        if (!PlaybackParameters.DEFAULT.equals(p)) throw new IllegalStateException("Live speed mutation");
      }
    });
  }

  private void lmgMaybeAcquireLive() throws ExoPlaybackException {
    if (lmgLiveLease != null || secondaryAudioRendererIndex == C.INDEX_UNSET
        || !shouldPlayWhenReady() || playbackInfo.playbackState != Player.STATE_READY
        || repeatMode != Player.REPEAT_MODE_OFF || shuffleModeEnabled || offloadSchedulingEnabled
        || !PlaybackParameters.DEFAULT.equals(playbackInfo.playbackParameters)
        || audioFadeControl.isCrossFadeInProgress()) return;
    MediaPeriodHolder a = queue.getPlayingPeriod();
    if (a == null || !a.prepared || a.info.id.isAd()) return;
    MediaPeriodHolder b = a.getNext();
    if (b == null || !b.prepared || b.getNext() != null || !b.info.isFinal || b.info.id.isAd()) return;
    int outIndex = a.getRendererIdx();
    if (outIndex == C.INDEX_UNSET || !isRendererEnabled(crossfadeRenderers[outIndex])
        || !(crossfadeRenderers[outIndex] instanceof LmgLivePlaybackRenderer)) return;
    for (int i = 0; i < crossfadeRenderers.length; ++i) {
      if (isRendererEnabled(crossfadeRenderers[i]) && crossfadeRenderers[i].getTrackType() != C.TRACK_TYPE_AUDIO) return;
    }
    LmgLivePlaybackClient client = ((LmgLivePlaybackRenderer) crossfadeRenderers[outIndex]).getLmgLivePlaybackClient();
    if (client == null) return;
    LmgLivePlaybackClient.Request request = client.pendingRequest();
    if (request == null || !client.matches(playbackInfo.timeline, a.info.id, 0)
        || !client.matches(playbackInfo.timeline, b.info.id, 1)) return;
    long untilCue = request.outgoingCueUs - playbackInfo.positionUs;
    if (untilCue < 0) { client.onCancelled(); return; }
    if (untilCue > 2_000_000L) return;
    int inIndex = outIndex == primaryAudioRendererIndex ? secondaryAudioRendererIndex : primaryAudioRendererIndex;
    Renderer incoming = crossfadeRenderers[inIndex];
    if (isRendererEnabled(incoming) || queue.getEarliestReadingPeriod() != a
        || !(incoming instanceof LmgLivePlaybackRenderer)
        || ((LmgLivePlaybackRenderer) incoming).getLmgLivePlaybackClient() != client) return;
    int sourceIndex = b.getSelectedAudioRendererIndex();
    if (sourceIndex == C.INDEX_UNSET || renderers[inIndex].hasSecondary()) return;
    TrackSelectorResult tracks = b.getTrackSelectorResult();
    SampleStream stream = b.sampleStreams[sourceIndex];
    RendererConfiguration configuration = tracks.rendererConfigurations[sourceIndex];
    ExoTrackSelection selection = tracks.selections[sourceIndex];
    if (stream == null || configuration == null || selection == null
        || configuration.offloadModePreferred != OFFLOAD_MODE_DISABLED) return;
    if (a.info.durationUs == C.TIME_UNSET || b.info.durationUs == C.TIME_UNSET
        || request.outgoingCueUs >= a.info.durationUs || request.incomingCueUs >= b.info.durationUs) return;
    // Keep a finite decoder preroll before cue. App client discards ONLY incoming preroll,
    // never writes it to the companion sink. This is host decode policy, not Apple timing.
    long seekStartUs = Math.max(0L, request.incomingCueUs - 250_000L);
    long actualStartUs = b.mediaPeriod.seekToUs(seekStartUs);
    if (actualStartUs < 0 || actualStartUs > request.incomingCueUs) {
      throw new IllegalStateException("Incoming seek skipped cue");
    }
    lmgLiveOutgoing = a; lmgLiveIncoming = b; lmgLiveClient = client;
    lmgLiveOutIndex = outIndex; lmgLiveInIndex = inIndex;
    lmgLiveOutgoingStream = crossfadeRenderers[outIndex].getStream(); lmgLiveIncomingStream = stream;
    lmgLiveMetadataSwitched = false; lmgLiveTimeline = playbackInfo.timeline;
    renderers[inIndex].reset();
    b.routeAudioForCrossfade(inIndex);
    enabledRendererCount++;
    renderers[inIndex].enable(configuration, selection, stream,
        b.toRendererTime(actualStartUs), false, true, b.toRendererTime(actualStartUs),
        b.getRendererOffset(), b.info.id, mediaClock);
    renderers[inIndex].start();
    // Actual fresh split messages, including master/ducking, after renderer startup.
    // Sink reset invalidates its old gain proof. Do not forge that proof in app code.
    if (!audioFadeControl.prepareLmgLiveUnityGains(outIndex, inIndex)) {
      throw new IllegalStateException("Legacy fade does not permit live output reservation");
    }
    lmgLiveLease = new LmgLivePlaybackLease(request.generation, request.revision,
        a.getRendererOffset(), b.getRendererOffset(), this::lmgLivePeriodsCurrent, this::lmgPinExistingClock);
    client.onLease(lmgLiveLease);
  }

  private void lmgWorkLive() throws ExoPlaybackException {
    if (lmgLiveLease == null) return;
    if (!lmgLiveLease.isCurrent(lmgLiveLease.generation, lmgLiveLease.revision)) {
      throw new IllegalStateException("Live playback lease revoked; reset required");
    }
    LmgLivePlaybackClient client = checkNotNull(lmgLiveClient);
    // BaseRenderer withholds EOS until a stream is marked final. The normal reading
    // transition is held during ownership, so perform this end-of-input duty explicitly.
    for (int side = 0; side < 2; ++side) {
      int index = side == 0 ? lmgLiveOutIndex : lmgLiveInIndex;
      MediaPeriodHolder holder = checkNotNull(side == 0 ? lmgLiveOutgoing : lmgLiveIncoming);
      if (!crossfadeRenderers[index].isCurrentStreamFinal() && crossfadeRenderers[index].hasReadStreamToEnd()) {
        renderers[index].setCurrentStreamFinal(holder, holder.toRendererTime(holder.info.durationUs));
      }
    }
    client.onWork();
    if (!lmgLiveMetadataSwitched && client.transitionReachedOutput()) {
      MediaPeriodHolder a = checkNotNull(lmgLiveOutgoing), b = checkNotNull(lmgLiveIncoming);
      long position = client.sourcePositionUs(1);
      if (position == C.TIME_UNSET) throw new IllegalStateException("Missing incoming clock at handoff");
      client.beforeMetadataSwitch();
      if (queue.advancePlayingPeriodWithoutReleasing() != b) throw new IllegalStateException("Changed live pair");
      lmgLiveMetadataSwitched = true;
      // Old output remains the physical owner. Do NOT call updatePlayingPeriodRenderers:
      // that would switch the clock to the intentionally silent companion AudioSink.
      playbackInfo = handlePositionDiscontinuity(b.info.id, position, b.info.requestedContentPositionUs,
          position, true, Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
      updatePlaybackPositions(); maybeNotifyPlaybackInfoChanged(/* messageNumber= */ -1);
    }
    if (client.outputFullyEnded()) {
      if (!lmgLiveMetadataSwitched) throw new IllegalStateException("Live output ended before handoff");
      MediaPeriodHolder b = checkNotNull(lmgLiveIncoming);
      long finalPosition = client.sourcePositionUs(1);
      if (finalPosition == C.TIME_UNSET) throw new IllegalStateException("Missing final sink clock");
      // Scope requires B final. Drain B to its true EOF before giving back renderer ownership;
      // arbitrary A->B->C chaining is deliberately not activated by this implementation.
      lmgLiveLease.revoke();
      mediaClock.clearLmgOwnedClock(b.toRendererTime(finalPosition));
      lmgLiveLease = null;
      client.onCompleted();
      playbackInfo.updatePositionUs(Math.min(finalPosition, b.info.durationUs));
      setState(Player.STATE_ENDED);
      stopRenderers();
      if (isRendererEnabled(crossfadeRenderers[lmgLiveOutIndex])) disableRenderer(lmgLiveOutIndex);
      if (isRendererEnabled(crossfadeRenderers[lmgLiveInIndex])) disableRenderer(lmgLiveInIndex);
      MediaPeriodHolder old = checkNotNull(lmgLiveOutgoing);
      if (b.getPrevious() == old) { old.release(); b.setPrevious(null); }
      audioFadeControl.reset();
      audioFadeControl.restoreFullGain("LIVE_DRAINED");
      lmgClearLiveFields();
    }
  }

  private void lmgClearLiveFields() {
    lmgLiveClient = null; lmgLiveOutgoing = null; lmgLiveIncoming = null; lmgLiveTimeline = null;
    lmgLiveOutgoingStream = null; lmgLiveIncomingStream = null;
    lmgLiveOutIndex = C.INDEX_UNSET; lmgLiveInIndex = C.INDEX_UNSET;
  }
  private void lmgCancelLive() {
    if (lmgLiveLease == null && lmgLiveClient == null) return;
    if (lmgLiveLease != null) lmgLiveLease.revoke();
    if (lmgLiveMetadataSwitched) lmgRetiredOutgoing = lmgLiveOutgoing;
    try {
      if (lmgLiveClient != null) lmgLiveClient.onCancelled();
    } finally {
      mediaClock.clearLmgOwnedClock(rendererPositionUs);
      lmgLiveLease = null;
      lmgClearLiveFields();
    }
  }
  private void lmgReleaseForUserControl() throws ExoPlaybackException {
    if (lmgLiveLease == null) return;
    MediaPeriodHolder playing = checkNotNull(queue.getPlayingPeriod());
    long position = playbackInfo.positionUs;
    try {
      long actual = checkNotNull(lmgLiveClient).sourcePositionUs(lmgLiveMetadataSwitched ? 1 : 0);
      if (actual != C.TIME_UNSET) position = actual;
    } catch (RuntimeException ignored) {
      // On already revoked pause/route use the last real published media position,
      // not a wall-clock extrapolation or a queued-write cursor.
    }
    lmgCancelLive();
    long resolved = seekToPeriodPosition(playing.info.id, position,
        /* forceDisableRenderers= */ true, /* forceBufferingState= */ false);
    lmgReleaseRetiredPeriod();
    playbackInfo = handlePositionDiscontinuity(playing.info.id, resolved,
        playing.info.requestedContentPositionUs, resolved, true, Player.DISCONTINUITY_REASON_INTERNAL);
  }

  // Only after the real renderer disable/reset: the retained outgoing holder was removed
  // from the forward queue at metadata handoff and is not released by seek removeAfter(B).
  private void lmgReleaseRetiredPeriod() {
    MediaPeriodHolder old = lmgRetiredOutgoing;
    lmgRetiredOutgoing = null;
    if (old == null) return;
    MediaPeriodHolder playing = queue.getPlayingPeriod();
    if (playing != null && playing.getPrevious() == old) {
      old.release(); playing.setPrevious(null);
    }
  }

  private void lmgBeforeControlMessage(int what) throws ExoPlaybackException {
    if (lmgLiveLease == null) return;
    switch (what) {
      case MSG_SET_PLAY_WHEN_READY:
      case MSG_SEEK_TO:
      case MSG_SET_PLAYBACK_PARAMETERS:
      case MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL:
      case MSG_SET_REPEAT_MODE:
      case MSG_SET_SHUFFLE_ENABLED:
      case MSG_SET_PAUSE_AT_END_OF_WINDOW:
      case MSG_SET_MEDIA_SOURCES:
      case MSG_ADD_MEDIA_SOURCES:
      case MSG_MOVE_MEDIA_SOURCES:
      case MSG_REMOVE_MEDIA_SOURCES:
      case MSG_SET_SHUFFLE_ORDER:
      case MSG_SET_CROSSFADE_CONFIGURATION:
      case MSG_UPDATE_MEDIA_SOURCES_WITH_MEDIA_ITEMS:
      case MSG_PLAYLIST_UPDATE_REQUESTED:
      case MSG_TRACK_SELECTION_INVALIDATED:
      case MSG_RENDERER_CAPABILITIES_CHANGED:
      case MSG_ATTEMPT_RENDERER_ERROR_RECOVERY:
        lmgReleaseForUserControl();
        break;
      default:
        break; // loading/codec work and gain-only messages do not manufacture cancellation
    }
  }


  private final RendererHolder[] renderers;
  private final Renderer[] crossfadeRenderers;
  // LMG-fork (crossfade). Два аудио-рендерера + фейд-контроль. Индексы вычисляются
  // в конструкторе; C.INDEX_UNSET, если второго аудио-рендерера нет (кроссфейд off).
  private final PlayerAudioFadeControl audioFadeControl;
  private final int primaryAudioRendererIndex;
  private final int secondaryAudioRendererIndex;
  private long lastFadeDiagLogMs;
  private long fadeStartedAtMs = C.TIME_UNSET;
  private long fadePausedAtMs = C.TIME_UNSET;
  @Nullable private MediaPeriodHolder rejectedFadeOutPeriod;
  private boolean fadeInOffsetShifted;
  // LMG-fork (crossfade): флаги машины состояний Apple. Порт ExoPlayerImplInternal.
  private boolean shouldStartCrossFade;
  private boolean shouldDisplayFadeInMetadata;
  private final RendererCapabilities[] rendererCapabilities;
  private final boolean[] rendererReportedReady;
  private final TrackSelector trackSelector;
  private final TrackSelectorResult emptyTrackSelectorResult;
  private final LoadControl loadControl;
  private final HandlerWrapper handler;
  private final PlaybackLooperProvider playbackLooperProvider;
  private final Looper playbackLooper;
  private final Timeline.Window window;
  private final Timeline.Period period;
  private final long backBufferDurationUs;
  private final boolean retainBackBufferFromKeyframe;
  private final DefaultMediaClock mediaClock;
  private final ArrayList<PendingMessageInfo> pendingMessages;
  private final Clock clock;
  private final PlaybackInfoUpdateListener playbackInfoUpdateListener;
  private final MediaPeriodQueue queue;
  private final MediaSourceList mediaSourceList;
  private final LivePlaybackSpeedControl livePlaybackSpeedControl;
  private final long releaseTimeoutMs;
  private final PlayerId playerId;
  private final boolean dynamicSchedulingEnabled;
  private final boolean perStreamMediaProgressionEnabled;
  private final AnalyticsCollector analyticsCollector;
  private final HandlerWrapper applicationLooperHandler;
  private final boolean hasSecondaryRenderers;
  private final AudioFocusManager audioFocusManager;
  private boolean enforceAdPlaybackOnTimelineRefresh;
  private SeekParameters seekParameters;
  private ScrubbingModeParameters scrubbingModeParameters;
  @Nullable private SeekParameters scrubbingModeSeekParameters;
  private boolean scrubbingModeEnabled;
  private boolean seekIsPendingWhileScrubbing;
  @Nullable private SeekPosition queuedSeekWhileScrubbing;
  private int droppedSeeksWhileScrubbing;
  private PlaybackInfo playbackInfo;
  private PlaybackInfoUpdate playbackInfoUpdate;
  private boolean releasedOnApplicationThread;
  private boolean pauseAtEndOfWindow;
  private boolean pendingPauseAtEndOfPeriod;
  private boolean isRebuffering;
  private long lastRebufferRealtimeMs;
  private boolean shouldContinueLoading;
  private @Player.RepeatMode int repeatMode;
  private boolean shuffleModeEnabled;
  private boolean foregroundMode;
  private boolean requestForRendererSleep;
  private boolean offloadSchedulingEnabled;
  private int enabledRendererCount;
  @Nullable private SeekPosition pendingInitialSeekPosition;
  private long rendererPositionUs;
  private long rendererPositionElapsedRealtimeUs;
  private int nextPendingMessageIndexHint;
  private boolean deliverPendingMessageAtStartPositionRequired;
  @Nullable private ExoPlaybackException pendingRecoverableRendererError;
  private long setForegroundModeTimeoutMs;
  private long playbackMaybeBecameStuckAtMs;
  private PreloadConfiguration preloadConfiguration;
  private Timeline lastPreloadPoolInvalidationTimeline;
  private long prewarmingMediaPeriodDiscontinuity = C.TIME_UNSET;
  private boolean isPrewarmingDisabledUntilNextTransition;
  private float volume;

  public ExoPlayerImplInternal(
      Context context,
      Renderer[] renderers,
      Renderer[] secondaryRenderers,
      TrackSelector trackSelector,
      TrackSelectorResult emptyTrackSelectorResult,
      LoadControl loadControl,
      BandwidthMeter bandwidthMeter,
      @Player.RepeatMode int repeatMode,
      boolean shuffleModeEnabled,
      AnalyticsCollector analyticsCollector,
      SeekParameters seekParameters,
      LivePlaybackSpeedControl livePlaybackSpeedControl,
      long releaseTimeoutMs,
      boolean pauseAtEndOfWindow,
      boolean dynamicSchedulingEnabled,
      boolean perStreamMediaProgressionEnabled,
      Looper applicationLooper,
      Clock clock,
      PlaybackInfoUpdateListener playbackInfoUpdateListener,
      PlayerId playerId,
      @Nullable PlaybackLooperProvider playbackLooperProvider,
      PreloadConfiguration preloadConfiguration,
      VideoFrameMetadataListener videoFrameMetadataListener,
      boolean enforceAdPlaybackOnTimelineRefresh) {
    this.playbackInfoUpdateListener = playbackInfoUpdateListener;
    this.trackSelector = trackSelector;
    this.emptyTrackSelectorResult = emptyTrackSelectorResult;
    this.loadControl = loadControl;
    this.repeatMode = repeatMode;
    this.shuffleModeEnabled = shuffleModeEnabled;
    this.seekParameters = seekParameters;
    this.livePlaybackSpeedControl = livePlaybackSpeedControl;
    this.releaseTimeoutMs = releaseTimeoutMs;
    this.setForegroundModeTimeoutMs = releaseTimeoutMs;
    this.pauseAtEndOfWindow = pauseAtEndOfWindow;
    this.dynamicSchedulingEnabled = dynamicSchedulingEnabled;
    this.perStreamMediaProgressionEnabled = perStreamMediaProgressionEnabled;
    this.clock = clock;
    this.playerId = playerId;
    this.preloadConfiguration = preloadConfiguration;
    this.analyticsCollector = analyticsCollector;
    this.volume = 1f;
    this.scrubbingModeParameters = ScrubbingModeParameters.DEFAULT;
    this.enforceAdPlaybackOnTimelineRefresh = enforceAdPlaybackOnTimelineRefresh;

    playbackMaybeBecameStuckAtMs = C.TIME_UNSET;
    lastRebufferRealtimeMs = C.TIME_UNSET;
    backBufferDurationUs = loadControl.getBackBufferDurationUs(playerId);
    retainBackBufferFromKeyframe = loadControl.retainBackBufferFromKeyframe(playerId);
    lastPreloadPoolInvalidationTimeline = Timeline.EMPTY;

    playbackInfo = PlaybackInfo.createDummy(emptyTrackSelectorResult);
    playbackInfoUpdate = new PlaybackInfoUpdate(playbackInfo);
    rendererCapabilities = new RendererCapabilities[renderers.length];
    rendererReportedReady = new boolean[renderers.length];
    @Nullable
    RendererCapabilities.Listener rendererCapabilitiesListener =
        trackSelector.getRendererCapabilitiesListener();

    boolean hasSecondaryRenderers = false;
    this.renderers = new RendererHolder[renderers.length];
    for (int i = 0; i < renderers.length; i++) {
      renderers[i].init(/* index= */ i, playerId, clock);
      rendererCapabilities[i] = renderers[i].getCapabilities();
      if (rendererCapabilitiesListener != null) {
        rendererCapabilities[i].setListener(rendererCapabilitiesListener);
      }
      if (secondaryRenderers[i] != null) {
        secondaryRenderers[i].init(/* index= */ i, playerId, clock);
        hasSecondaryRenderers = true;
      }
      this.renderers[i] = new RendererHolder(renderers[i], secondaryRenderers[i], /* index= */ i);
    }
    this.hasSecondaryRenderers = hasSecondaryRenderers;

    this.crossfadeRenderers = renderers;
    // LMG-fork (crossfade): находим два первых аудио-рендерера.
    int firstAudio = C.INDEX_UNSET;
    int secondAudio = C.INDEX_UNSET;
    for (int i = 0; i < renderers.length; i++) {
      if (renderers[i].getTrackType() == C.TRACK_TYPE_AUDIO) {
        if (firstAudio == C.INDEX_UNSET) {
          firstAudio = i;
        } else if (secondAudio == C.INDEX_UNSET) {
          secondAudio = i;
          break;
        }
      }
    }
    this.primaryAudioRendererIndex = firstAudio;
    this.secondaryAudioRendererIndex = secondAudio;
    this.audioFadeControl = new PlayerAudioFadeControl(crossfadeRenderers, clock);
    this.audioFadeControl.setRepeatMode(repeatMode);
    // Длительность задаёт приложение через setCrossfadeConfiguration; сверху она не
    // ограничивается, но свод не сработает на треке короче двух длительностей
    // (см. isMediaPeriodReady). Здесь только стартовое значение: при durationUs = 0
    // свод не армится вообще.
    this.audioFadeControl.setCrossFadeDurationUs(crossfadeConfiguration.durationUs);
    this.shouldStartCrossFade = false;
    this.shouldDisplayFadeInMetadata = false;
    // LMG manual overlap is available with two audio renderers; duration zero disables it.
    if (secondaryAudioRendererIndex != C.INDEX_UNSET) {
      this.audioFadeControl.setCrossFadeState(/* MANUAL= */ 1);
    }
    // Диагностика состава рендереров: печатается при включённом
    // CrossfadeConfig.setDebugLogging(true). Если строки нет в логе с включённым
    // флагом — значит играет НЕ наш форкнутый ExoPlayer.
    StringBuilder rendererTypes = new StringBuilder();
    for (int i = 0; i < renderers.length; i++) {
      rendererTypes.append(i).append(':').append(renderers[i].getTrackType()).append(' ');
    }
    logXfade(
        "xfade INIT: renderers="
            + renderers.length
            + " types=["
            + rendererTypes
            + "] primAudio="
            + primaryAudioRendererIndex
            + " secAudio="
            + secondaryAudioRendererIndex
            + " state="
            + audioFadeControl.getCrossFadeState()
            + " enabled="
            + audioFadeControl.isCrossFadeEnabled());
    mediaClock = new DefaultMediaClock(this, clock);
    pendingMessages = new ArrayList<>();
    window = new Timeline.Window();
    period = new Timeline.Period();
    trackSelector.init(/* listener= */ this, bandwidthMeter);

    deliverPendingMessageAtStartPositionRequired = true;

    applicationLooperHandler = clock.createHandler(applicationLooper, /* callback= */ null);
    queue =
        new MediaPeriodQueue(
            analyticsCollector,
            applicationLooperHandler,
            this::createMediaPeriodHolder,
            preloadConfiguration,
            renderers.length);
    mediaSourceList =
        new MediaSourceList(
            /* listener= */ this,
            analyticsCollector,
            applicationLooperHandler,
            playerId,
            bandwidthMeter);

    this.playbackLooperProvider =
        (playbackLooperProvider == null) ? new PlaybackLooperProvider() : playbackLooperProvider;
    this.playbackLooper = this.playbackLooperProvider.obtainLooper();
    handler = clock.createHandler(this.playbackLooper, this);

    audioFocusManager = new AudioFocusManager(context, playbackLooper, /* playerControl= */ this);
    VideoFrameMetadataListener internalVideoFrameMetadataListener =
        (presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
          videoFrameMetadataListener.onVideoFrameAboutToBeRendered(
              presentationTimeUs, releaseTimeNs, format, mediaFormat);
          onVideoFrameAboutToBeRendered(presentationTimeUs, releaseTimeNs, format, mediaFormat);
        };
    handler
        .obtainMessage(MSG_SET_VIDEO_FRAME_METADATA_LISTENER, internalVideoFrameMetadataListener)
        .sendToTarget();

    ImageMetadataListener internalOnImageAvailableListener =
        (presentationTimeUs, format) -> {
          if (seekIsPendingWhileScrubbing) {
            handler.obtainMessage(MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE).sendToTarget();
          }
        };
    handler
        .obtainMessage(MSG_SET_IMAGE_METADATA_LISTENER, internalOnImageAvailableListener)
        .sendToTarget();
  }

  private MediaPeriodHolder createMediaPeriodHolder(
      MediaPeriodInfo mediaPeriodInfo, long rendererPositionOffsetUs) {
    return new MediaPeriodHolder(
        rendererCapabilities,
        rendererPositionOffsetUs,
        trackSelector,
        loadControl.getAllocator(playerId),
        mediaSourceList,
        mediaPeriodInfo,
        emptyTrackSelectorResult,
        preloadConfiguration.targetPreloadDurationUs,
        /* usesStreamPrerollFlags= */ perStreamMediaProgressionEnabled);
  }

  public void experimentalSetForegroundModeTimeoutMs(long setForegroundModeTimeoutMs) {
    this.setForegroundModeTimeoutMs = setForegroundModeTimeoutMs;
  }

  public void prepare() {
    handler.obtainMessage(MSG_PREPARE).sendToTarget();
  }

  public void setPlayWhenReady(
      boolean playWhenReady,
      @Player.PlayWhenReadyChangeReason int playWhenReadyChangeReason,
      @PlaybackSuppressionReason int playbackSuppressionReason) {
    int combinedReasons = playbackSuppressionReason << 4 | playWhenReadyChangeReason;
    handler
        .obtainMessage(MSG_SET_PLAY_WHEN_READY, playWhenReady ? 1 : 0, combinedReasons)
        .sendToTarget();
  }

  public void setPauseAtEndOfWindow(boolean pauseAtEndOfWindow) {
    handler
        .obtainMessage(MSG_SET_PAUSE_AT_END_OF_WINDOW, pauseAtEndOfWindow ? 1 : 0, /* ignored */ 0)
        .sendToTarget();
  }

  public void setEnforceAdPlaybackOnTimelineRefresh(boolean enforceAdPlaybackOnTimelineRefresh) {
    handler
        .obtainMessage(
            MSG_SET_ENFORCE_AD_PLAYBACK_ON_TIMELINE_REFRESH,
            enforceAdPlaybackOnTimelineRefresh ? 1 : 0,
            /* ignored */ 0)
        .sendToTarget();
  }

  public void setRepeatMode(@Player.RepeatMode int repeatMode) {
    handler.obtainMessage(MSG_SET_REPEAT_MODE, repeatMode, 0).sendToTarget();
  }

  public void setShuffleModeEnabled(boolean shuffleModeEnabled) {
    handler.obtainMessage(MSG_SET_SHUFFLE_ENABLED, shuffleModeEnabled ? 1 : 0, 0).sendToTarget();
  }

  public void setPreloadConfiguration(PreloadConfiguration preloadConfiguration) {
    handler.obtainMessage(MSG_SET_PRELOAD_CONFIGURATION, preloadConfiguration).sendToTarget();
  }

  public void setCrossfadeConfiguration(ExoPlayer.CrossfadeConfiguration crossfadeConfiguration) {
    handler.obtainMessage(MSG_SET_CROSSFADE_CONFIGURATION, crossfadeConfiguration).sendToTarget();
  }

  public void setSmoothSkipEnabled(boolean enabled) {
    handler.obtainMessage(MSG_SET_SMOOTH_SKIP_ENABLED, enabled ? 1 : 0, 0).sendToTarget();
  }

  public void seekTo(Timeline timeline, int windowIndex, long positionUs) {
    handler
        .obtainMessage(MSG_SEEK_TO, new SeekPosition(timeline, windowIndex, positionUs))
        .sendToTarget();
  }

  public void setPlaybackParameters(PlaybackParameters playbackParameters) {
    handler.obtainMessage(MSG_SET_PLAYBACK_PARAMETERS, playbackParameters).sendToTarget();
  }

  public void setSeekParameters(SeekParameters seekParameters) {
    handler.obtainMessage(MSG_SET_SEEK_PARAMETERS, seekParameters).sendToTarget();
  }

  public void setScrubbingModeEnabled(boolean scrubbingModeEnabled) {
    handler.obtainMessage(MSG_SET_SCRUBBING_MODE_ENABLED, scrubbingModeEnabled).sendToTarget();
  }

  public void setScrubbingModeParameters(ScrubbingModeParameters scrubbingModeParameters) {
    handler
        .obtainMessage(MSG_SET_SCRUBBING_MODE_PARAMETERS, scrubbingModeParameters)
        .sendToTarget();
  }

  public void stop() {
    handler.obtainMessage(MSG_STOP).sendToTarget();
  }

  public void setMediaSources(
      List<MediaSourceList.MediaSourceHolder> mediaSources,
      int windowIndex,
      long positionUs,
      ShuffleOrder shuffleOrder) {
    handler
        .obtainMessage(
            MSG_SET_MEDIA_SOURCES,
            new MediaSourceListUpdateMessage(mediaSources, shuffleOrder, windowIndex, positionUs))
        .sendToTarget();
  }

  public void addMediaSources(
      int index, List<MediaSourceList.MediaSourceHolder> mediaSources, ShuffleOrder shuffleOrder) {
    handler
        .obtainMessage(
            MSG_ADD_MEDIA_SOURCES,
            index,
            /* ignored */ 0,
            new MediaSourceListUpdateMessage(
                mediaSources,
                shuffleOrder,
                /* windowIndex= */ C.INDEX_UNSET,
                /* positionUs= */ C.TIME_UNSET))
        .sendToTarget();
  }

  public void removeMediaSources(int fromIndex, int toIndex, ShuffleOrder shuffleOrder) {
    handler
        .obtainMessage(MSG_REMOVE_MEDIA_SOURCES, fromIndex, toIndex, shuffleOrder)
        .sendToTarget();
  }

  public void moveMediaSources(
      int fromIndex, int toIndex, int newFromIndex, ShuffleOrder shuffleOrder) {
    MoveMediaItemsMessage moveMediaItemsMessage =
        new MoveMediaItemsMessage(fromIndex, toIndex, newFromIndex, shuffleOrder);
    handler.obtainMessage(MSG_MOVE_MEDIA_SOURCES, moveMediaItemsMessage).sendToTarget();
  }

  public void setShuffleOrder(ShuffleOrder shuffleOrder) {
    handler.obtainMessage(MSG_SET_SHUFFLE_ORDER, shuffleOrder).sendToTarget();
  }

  public void updateMediaSourcesWithMediaItems(
      int fromIndex, int toIndex, List<MediaItem> mediaItems) {
    handler
        .obtainMessage(MSG_UPDATE_MEDIA_SOURCES_WITH_MEDIA_ITEMS, fromIndex, toIndex, mediaItems)
        .sendToTarget();
  }

  public void setAudioAttributes(AudioAttributes audioAttributes, boolean handleAudioFocus) {
    handler
        .obtainMessage(MSG_SET_AUDIO_ATTRIBUTES, handleAudioFocus ? 1 : 0, 0, audioAttributes)
        .sendToTarget();
  }

  public void setVolume(float volume) {
    handler.obtainMessage(MSG_SET_VOLUME, volume).sendToTarget();
  }

  public void setAudioSessionId(int audioSessionId, boolean isInitialAudioSessionId) {
    HandlerWrapper.Message message =
        handler.obtainMessage(MSG_SET_AUDIO_SESSION_ID, audioSessionId, 0);
    if (isInitialAudioSessionId) {
      // The auto-generated audio session id must be processed prior to any potential manually-set
      // audio session ids to ensure correct assignment.
      handler.sendMessageAtFrontOfQueue(message);
    } else {
      message.sendToTarget();
    }
  }

  private void handleAudioFocusPlayerCommandInternal(
      @AudioFocusManager.PlayerCommand int playerCommand) throws ExoPlaybackException {
    updatePlayWhenReadyWithAudioFocus(
        playbackInfo.playWhenReady,
        playerCommand,
        playbackInfo.playbackSuppressionReason,
        playbackInfo.playWhenReadyChangeReason);
  }

  private void handleAudioFocusVolumeMultiplierChange() throws ExoPlaybackException {
    setVolumeInternal(volume);
  }

  private void setVideoFrameMetadataListenerInternal(
      VideoFrameMetadataListener videoFrameMetadataListener) throws ExoPlaybackException {
    for (RendererHolder renderer : renderers) {
      renderer.setVideoFrameMetadataListener(videoFrameMetadataListener);
    }
  }

  private void setImageMetadataListenerInternal(ImageMetadataListener imageMetadataListener)
      throws ExoPlaybackException {
    for (RendererHolder renderer : renderers) {
      renderer.setImageMetadataListener(imageMetadataListener);
    }
  }

  @Override
  public void sendMessage(PlayerMessage message) {
    if (releasedOnApplicationThread || !playbackLooper.getThread().isAlive()) {
      Log.w(TAG, "Ignoring messages sent after release.");
      message.markAsProcessed(/* isDelivered= */ false);
      return;
    }
    handler.obtainMessage(MSG_SEND_MESSAGE, message).sendToTarget();
  }

  /**
   * Sets the foreground mode.
   *
   * @param foregroundMode Whether foreground mode should be enabled.
   * @return Whether the operations succeeded. If false, the operation timed out.
   */
  public boolean setForegroundMode(boolean foregroundMode) {
    if (releasedOnApplicationThread || !playbackLooper.getThread().isAlive()) {
      return true;
    }
    if (foregroundMode) {
      handler.obtainMessage(MSG_SET_FOREGROUND_MODE, /* foregroundMode */ 1, 0).sendToTarget();
      return true;
    } else {
      ConditionVariable processedCondition = new ConditionVariable(clock);
      handler
          .obtainMessage(MSG_SET_FOREGROUND_MODE, /* foregroundMode */ 0, 0, processedCondition)
          .sendToTarget();
      return processedCondition.blockUninterruptible(setForegroundModeTimeoutMs);
    }
  }

  /**
   * Sets the video output.
   *
   * <p>If the provided {@code timeoutMs} is {@link C#TIME_UNSET} then this method will not wait on
   * the message delivery.
   *
   * @param videoOutput Surface onto which which video will be rendered.
   * @param timeoutMs Timeout duration to wait for successful message delivery. If {@link
   *     C#TIME_UNSET} then the method will not block on the message delivery.
   * @return Whether the operation succeeded. If false, the operation timed out.
   */
  public boolean setVideoOutput(@Nullable Object videoOutput, long timeoutMs) {
    if (releasedOnApplicationThread || !playbackLooper.getThread().isAlive()) {
      return true;
    }
    ConditionVariable processedCondition = new ConditionVariable(clock);
    handler
        .obtainMessage(MSG_SET_VIDEO_OUTPUT, new Pair<>(videoOutput, processedCondition))
        .sendToTarget();
    if (timeoutMs != C.TIME_UNSET) {
      return processedCondition.blockUninterruptible(timeoutMs);
    }
    return true;
  }

  /**
   * Releases the player.
   *
   * @return Whether the release succeeded. If false, the release timed out.
   */
  public boolean release() {
    if (releasedOnApplicationThread || !playbackLooper.getThread().isAlive()) {
      return true;
    }
    releasedOnApplicationThread = true;
    ConditionVariable processedCondition = new ConditionVariable(clock);
    handler.obtainMessage(MSG_RELEASE, processedCondition).sendToTarget();
    return processedCondition.blockUninterruptible(releaseTimeoutMs);
  }

  public Looper getPlaybackLooper() {
    return playbackLooper;
  }

  // Playlist.PlaylistInfoRefreshListener implementation.

  @Override
  public void onPlaylistUpdateRequested() {
    handler.removeMessages(MSG_DO_SOME_WORK);
    handler.sendEmptyMessage(MSG_PLAYLIST_UPDATE_REQUESTED);
  }

  // MediaPeriod.Callback implementation.

  @Override
  public void onPrepared(MediaPeriod source) {
    handler.obtainMessage(MSG_PERIOD_PREPARED, source).sendToTarget();
  }

  @Override
  public void onContinueLoadingRequested(MediaPeriod source) {
    handler.obtainMessage(MSG_SOURCE_CONTINUE_LOADING_REQUESTED, source).sendToTarget();
  }

  // TrackSelector.InvalidationListener implementation.

  @Override
  public void onTrackSelectionsInvalidated(@Nullable TrackSelectionParameters parameters) {
    handler.obtainMessage(MSG_TRACK_SELECTION_INVALIDATED, parameters).sendToTarget();
  }

  @Override
  public void onRendererCapabilitiesChanged(Renderer renderer) {
    handler.sendEmptyMessage(MSG_RENDERER_CAPABILITIES_CHANGED);
  }

  // DefaultMediaClock.PlaybackParametersListener implementation.

  @Override
  public void onPlaybackParametersChanged(PlaybackParameters newPlaybackParameters) {
    handler
        .obtainMessage(MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL, newPlaybackParameters)
        .sendToTarget();
  }

  // AudioFocusManager.PlayerControl implementation

  @Override
  public void setVolumeMultiplier(float volumeMultiplier) {
    handler.sendEmptyMessage(MSG_AUDIO_FOCUS_VOLUME_MULTIPLIER);
  }

  @Override
  public void executePlayerCommand(@AudioFocusManager.PlayerCommand int playerCommand) {
    handler.obtainMessage(MSG_AUDIO_FOCUS_PLAYER_COMMAND, playerCommand, 0).sendToTarget();
  }

  // VideoFrameMetadataListener implementation

  @Override
  public void onVideoFrameAboutToBeRendered(
      long presentationTimeUs,
      long releaseTimeNs,
      Format format,
      @Nullable MediaFormat mediaFormat) {
    if (seekIsPendingWhileScrubbing) {
      handler.obtainMessage(MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE).sendToTarget();
    }
  }

  // Handler.Callback implementation.

  @SuppressWarnings({"unchecked", "WrongConstant"}) // Casting message payload types and IntDef.
  @Override
  public boolean handleMessage(Message msg) {
    try {
      lmgBeforeControlMessage(msg.what);
      switch (msg.what) {
        case MSG_PREPARE:
          prepareInternal();
          break;
        case MSG_SET_PLAY_WHEN_READY:
          setPlayWhenReadyInternal(
              /* playWhenReady= */ msg.arg1 != 0,
              /* playbackSuppressionReason= */ msg.arg2 >> 4,
              /* operationAck= */ true,
              /* reason= */ msg.arg2 & 0x0F);
          break;
        case MSG_SET_REPEAT_MODE:
          setRepeatModeInternal(msg.arg1);
          break;
        case MSG_SET_SHUFFLE_ENABLED:
          setShuffleModeEnabledInternal(msg.arg1 != 0);
          break;
        case MSG_SET_PRELOAD_CONFIGURATION:
          setPreloadConfigurationInternal((PreloadConfiguration) msg.obj);
          break;
        case MSG_SET_CROSSFADE_CONFIGURATION:
          setCrossfadeConfigurationInternal((ExoPlayer.CrossfadeConfiguration) msg.obj);
          break;
        case MSG_SET_SMOOTH_SKIP_ENABLED:
          smoothSkipEnabled = msg.arg1 != 0;
          if (!smoothSkipEnabled) finishSmoothSkipLoading();
          break;
        case MSG_DO_SOME_WORK:
          doSomeWork();
          break;
        case MSG_SEEK_TO:
          seekToInternal((SeekPosition) msg.obj);
          break;
        case MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE:
          seekIsPendingWhileScrubbing = false;
          if (queuedSeekWhileScrubbing != null) {
            seekToInternal(queuedSeekWhileScrubbing);
            queuedSeekWhileScrubbing = null;
          }
          break;
        case MSG_SET_PLAYBACK_PARAMETERS:
          setPlaybackParametersInternal((PlaybackParameters) msg.obj);
          break;
        case MSG_SET_SEEK_PARAMETERS:
          setSeekParametersInternal((SeekParameters) msg.obj);
          break;
        case MSG_SET_SCRUBBING_MODE_ENABLED:
          setScrubbingModeEnabledInternal((Boolean) msg.obj);
          break;
        case MSG_SET_SCRUBBING_MODE_PARAMETERS:
          setScrubbingModeParametersInternal((ScrubbingModeParameters) msg.obj);
          break;
        case MSG_SET_FOREGROUND_MODE:
          setForegroundModeInternal(
              /* foregroundMode= */ msg.arg1 != 0,
              /* processedCondition= */ (ConditionVariable) msg.obj);
          break;
        case MSG_SET_VIDEO_OUTPUT:
          Pair<Object, ConditionVariable> setVideoOutputPayload =
              (Pair<Object, ConditionVariable>) msg.obj;
          setVideoOutputInternal(
              /* videoOutput= */ setVideoOutputPayload.first,
              /* processedCondition= */ setVideoOutputPayload.second);
          break;
        case MSG_STOP:
          stopInternal(/* forceResetRenderers= */ false, /* acknowledgeStop= */ true);
          break;
        case MSG_PERIOD_PREPARED:
          handlePeriodPrepared((MediaPeriod) msg.obj);
          break;
        case MSG_SOURCE_CONTINUE_LOADING_REQUESTED:
          handleContinueLoadingRequested((MediaPeriod) msg.obj);
          break;
        case MSG_TRACK_SELECTION_INVALIDATED:
          @Nullable TrackSelectionParameters parameters = (TrackSelectionParameters) msg.obj;
          trackSelector.onParametersActivated(parameters);
          reselectTracksInternal();
          break;
        case MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL:
          handlePlaybackParameters((PlaybackParameters) msg.obj, /* acknowledgeCommand= */ false);
          break;
        case MSG_SEND_MESSAGE:
          sendMessageInternal((PlayerMessage) msg.obj);
          break;
        case MSG_SEND_MESSAGE_TO_TARGET_THREAD:
          sendMessageToTargetThread((PlayerMessage) msg.obj);
          break;
        case MSG_SET_MEDIA_SOURCES:
          setMediaItemsInternal((MediaSourceListUpdateMessage) msg.obj);
          break;
        case MSG_ADD_MEDIA_SOURCES:
          addMediaItemsInternal((MediaSourceListUpdateMessage) msg.obj, msg.arg1);
          break;
        case MSG_MOVE_MEDIA_SOURCES:
          moveMediaItemsInternal((MoveMediaItemsMessage) msg.obj);
          break;
        case MSG_REMOVE_MEDIA_SOURCES:
          removeMediaItemsInternal(msg.arg1, msg.arg2, (ShuffleOrder) msg.obj);
          break;
        case MSG_SET_SHUFFLE_ORDER:
          setShuffleOrderInternal((ShuffleOrder) msg.obj);
          break;
        case MSG_PLAYLIST_UPDATE_REQUESTED:
          mediaSourceListUpdateRequestedInternal();
          break;
        case MSG_SET_PAUSE_AT_END_OF_WINDOW:
          setPauseAtEndOfWindowInternal(msg.arg1 != 0);
          break;
        case MSG_SET_ENFORCE_AD_PLAYBACK_ON_TIMELINE_REFRESH:
          setEnforceAdPlaybackOnTimelineRefreshInternal(msg.arg1 != 0);
          break;
        case MSG_ATTEMPT_RENDERER_ERROR_RECOVERY:
          attemptRendererErrorRecovery();
          break;
        case MSG_RENDERER_CAPABILITIES_CHANGED:
          reselectTracksInternalAndSeek();
          break;
        case MSG_UPDATE_MEDIA_SOURCES_WITH_MEDIA_ITEMS:
          updateMediaSourcesWithMediaItemsInternal(msg.arg1, msg.arg2, (List<MediaItem>) msg.obj);
          break;
        case MSG_SET_AUDIO_ATTRIBUTES:
          setAudioAttributesInternal(
              (AudioAttributes) msg.obj, /* handleAudioFocus= */ msg.arg1 != 0);
          break;
        case MSG_SET_VOLUME:
          setVolumeInternal((Float) msg.obj);
          break;
        case MSG_SET_AUDIO_SESSION_ID:
          setAudioSessionIdInternal(msg.arg1);
          break;
        case MSG_AUDIO_FOCUS_PLAYER_COMMAND:
          handleAudioFocusPlayerCommandInternal(/* playerCommand= */ msg.arg1);
          break;
        case MSG_AUDIO_FOCUS_VOLUME_MULTIPLIER:
          handleAudioFocusVolumeMultiplierChange();
          break;
        case MSG_SET_VIDEO_FRAME_METADATA_LISTENER:
          setVideoFrameMetadataListenerInternal((VideoFrameMetadataListener) msg.obj);
          break;
        case MSG_SET_IMAGE_METADATA_LISTENER:
          setImageMetadataListenerInternal((ImageMetadataListener) msg.obj);
          break;
        case MSG_RELEASE:
          releaseInternal(/* processedCondition= */ (ConditionVariable) msg.obj);
          // Return immediately to not send playback info updates after release.
          return true;
        default:
          return false;
      }
    } catch (ExoPlaybackException e) {
      if (e.type == ExoPlaybackException.TYPE_RENDERER && e.mediaPeriodId == null) {
        RendererHolder renderer = renderers[e.rendererIndex];
        @Nullable MediaPeriodHolder backupErrorPeriod = queue.getPlayingPeriod();
        while (backupErrorPeriod != null && !renderer.isReadingFromPeriod(backupErrorPeriod)) {
          backupErrorPeriod = backupErrorPeriod.getNext();
        }
        if (backupErrorPeriod == null) {
          backupErrorPeriod = queue.getEarliestReadingPeriod();
        }

        if (backupErrorPeriod != null) {
          // We can assume that all renderer errors happen in the context of the reading period. See
          // [internal: b/150584930#comment4] for exceptions that aren't covered by this assumption.
          e = e.copyWithMediaPeriodId(backupErrorPeriod.info.id);
        }
      }
      if (e.type == ExoPlaybackException.TYPE_RENDERER
          && e.mediaPeriodId != null
          && isRendererPrewarmingMediaPeriod(e.rendererIndex, e.mediaPeriodId)) {
        // TODO(b/380273486): Investigate recovery for pre-warming renderer errors
        isPrewarmingDisabledUntilNextTransition = true;
        disableAndResetPrewarmingRenderers();
        // Remove periods from the queue starting at the pre-warming period.
        MediaPeriodHolder prewarmingPeriod = queue.getPrewarmingPeriod(e.rendererIndex);
        MediaPeriodHolder periodToRemoveAfter = queue.getPlayingPeriod();
        if (queue.getPlayingPeriod() != prewarmingPeriod) {
          while (periodToRemoveAfter != null && periodToRemoveAfter.getNext() != prewarmingPeriod) {
            periodToRemoveAfter = periodToRemoveAfter.getNext();
          }
        }
        queue.removeAfter(periodToRemoveAfter);
        if (playbackInfo.playbackState != Player.STATE_ENDED) {
          maybeContinueLoading();
          handler.sendEmptyMessage(MSG_DO_SOME_WORK);
        }
      } else {
        if (pendingRecoverableRendererError != null) {
          pendingRecoverableRendererError.addSuppressed(e);
          e = pendingRecoverableRendererError;
        }

        if (e.type == ExoPlaybackException.TYPE_RENDERER
            && queue.getPlayingPeriod() != queue.getLatestReadingPeriod()) {
          // We encountered a renderer error while reading ahead. Force-update the playback position
          // to the failing item to ensure correct retry or that the user-visible error is reported
          // after the transition.
          MediaPeriodHolder period = queue.getPlayingPeriod();
          while (period != null && !Objects.equals(period.info.id, e.mediaPeriodId)) {
            period = period.getNext();
          }
          if (period == null) {
            period = queue.getEarliestReadingPeriod();
          }
          while (!Objects.equals(queue.getPlayingPeriod(), period)) {
            queue.advancePlayingPeriod();
          }
          MediaPeriodHolder newPlayingPeriodHolder = checkNotNull(queue.getPlayingPeriod());
          // Send already pending updates if needed before making further changes to PlaybackInfo.
          maybeNotifyPlaybackInfoChanged(msg.what);
          playbackInfo =
              handlePositionDiscontinuity(
                  newPlayingPeriodHolder.info.id,
                  newPlayingPeriodHolder.info.startPositionUs,
                  newPlayingPeriodHolder.info.requestedContentPositionUs,
                  /* discontinuityStartPositionUs= */ newPlayingPeriodHolder.info.startPositionUs,
                  /* reportDiscontinuity= */ true,
                  Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
        }

        if (e.isRecoverable
            && (pendingRecoverableRendererError == null
                || e.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED
                || e.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED)) {
          // Given that the player is now in an unhandled exception state, the error needs to be
          // recovered or the player stopped before any other message is handled.
          Log.w(TAG, "Recoverable renderer error", e);
          if (pendingRecoverableRendererError == null) {
            pendingRecoverableRendererError = e;
          }
          handler.sendMessageAtFrontOfQueue(
              handler.obtainMessage(MSG_ATTEMPT_RENDERER_ERROR_RECOVERY, e));
        } else {
          Log.e(TAG, "Playback error", e);
          stopInternal(/* forceResetRenderers= */ true, /* acknowledgeStop= */ false);
          playbackInfo = playbackInfo.copyWithPlaybackError(e);
        }
      }
    } catch (DrmSession.DrmSessionException e) {
      handleIoException(e, e.errorCode);
    } catch (ParserException e) {
      @ErrorCode int errorCode;
      if (e.dataType == C.DATA_TYPE_MEDIA) {
        errorCode =
            e.contentIsMalformed
                ? PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                : PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED;
      } else if (e.dataType == C.DATA_TYPE_MANIFEST) {
        errorCode =
            e.contentIsMalformed
                ? PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                : PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED;
      } else {
        errorCode = PlaybackException.ERROR_CODE_UNSPECIFIED;
      }
      handleIoException(e, errorCode);
    } catch (DataSourceException e) {
      handleIoException(e, e.reason);
    } catch (BehindLiveWindowException e) {
      handleIoException(e, PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW);
    } catch (IOException e) {
      handleIoException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED);
    } catch (RuntimeException e) {
      @ErrorCode int errorCode;
      if (e instanceof IllegalStateException || e instanceof IllegalArgumentException) {
        errorCode = PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK;
      } else {
        errorCode = PlaybackException.ERROR_CODE_UNSPECIFIED;
      }
      ExoPlaybackException error = ExoPlaybackException.createForUnexpected(e, errorCode);
      Log.e(TAG, "Playback error", error);
      stopInternal(/* forceResetRenderers= */ true, /* acknowledgeStop= */ false);
      playbackInfo = playbackInfo.copyWithPlaybackError(error);
    }
    maybeNotifyPlaybackInfoChanged(msg.what);
    return true;
  }

  // Private methods.

  private void handleIoException(IOException e, @ErrorCode int errorCode) {
    ExoPlaybackException error = ExoPlaybackException.createForSource(e, errorCode);
    @Nullable MediaPeriodHolder playingPeriod = queue.getPlayingPeriod();
    if (playingPeriod != null) {
      // We ensure that all IOException throwing methods are only executed for the playing period.
      error = error.copyWithMediaPeriodId(playingPeriod.info.id);
    }
    Log.e(TAG, "Playback error", error);
    stopInternal(/* forceResetRenderers= */ false, /* acknowledgeStop= */ false);
    playbackInfo = playbackInfo.copyWithPlaybackError(error);
  }

  private void setState(int state) {
    if (playbackInfo.playbackState != state) {
      if (state != Player.STATE_BUFFERING) {
        playbackMaybeBecameStuckAtMs = C.TIME_UNSET;
      }
      if (state != Player.STATE_READY && playbackInfo.sleepingForOffload) {
        playbackInfo = playbackInfo.copyWithSleepingForOffload(false);
      }
      playbackInfo = playbackInfo.copyWithPlaybackState(state);
    }
  }

  private void maybeNotifyPlaybackInfoChanged(int messageNumber) {
    playbackInfoUpdate.setPlaybackInfo(playbackInfo);
    if (playbackInfoUpdate.hasPendingChange) {
      // TODO (b/494325148): Remove assertion.
      if (!playbackInfo.timeline.isEmpty()) {
        checkState(
            playbackInfo.timeline.getIndexOfPeriod(playbackInfo.periodId.periodUid)
                != C.INDEX_UNSET,
            String.format(
                Locale.US,
                "periodUid %s not found in timeline %s with size %d triggered by msg %d",
                playbackInfo.periodId.periodUid,
                playbackInfo.timeline.getClass().getName(),
                playbackInfo.timeline.getWindowCount(),
                messageNumber));
      }
      playbackInfoUpdateListener.onPlaybackInfoUpdate(playbackInfoUpdate);
      playbackInfoUpdate = new PlaybackInfoUpdate(playbackInfo);
    }
  }

  private void prepareInternal() throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    resetInternal(
        /* resetRenderers= */ false,
        /* resetPosition= */ false,
        /* releaseMediaSourceList= */ false,
        /* resetError= */ true);
    loadControl.onPrepared(playerId);
    setState(playbackInfo.timeline.isEmpty() ? Player.STATE_ENDED : Player.STATE_BUFFERING);
    updatePlayWhenReadyWithAudioFocus();
    mediaSourceList.prepare();
    handler.sendEmptyMessage(MSG_DO_SOME_WORK);
  }

  private void setMediaItemsInternal(MediaSourceListUpdateMessage mediaSourceListUpdateMessage)
      throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    if (mediaSourceListUpdateMessage.windowIndex != C.INDEX_UNSET) {
      pendingInitialSeekPosition =
          new SeekPosition(
              new PlaylistTimeline(
                  mediaSourceListUpdateMessage.mediaSourceHolders,
                  mediaSourceListUpdateMessage.shuffleOrder),
              mediaSourceListUpdateMessage.windowIndex,
              mediaSourceListUpdateMessage.positionUs);
    }
    Timeline timeline =
        mediaSourceList.setMediaSources(
            mediaSourceListUpdateMessage.mediaSourceHolders,
            mediaSourceListUpdateMessage.shuffleOrder);
    handleMediaSourceListInfoRefreshed(timeline, /* isSourceRefresh= */ false);
  }

  private void addMediaItemsInternal(MediaSourceListUpdateMessage addMessage, int insertionIndex)
      throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    Timeline timeline =
        mediaSourceList.addMediaSources(
            insertionIndex == C.INDEX_UNSET ? mediaSourceList.getSize() : insertionIndex,
            addMessage.mediaSourceHolders,
            addMessage.shuffleOrder);
    handleMediaSourceListInfoRefreshed(timeline, /* isSourceRefresh= */ false);
  }

  private void moveMediaItemsInternal(MoveMediaItemsMessage moveMediaItemsMessage)
      throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    Timeline timeline =
        mediaSourceList.moveMediaSourceRange(
            moveMediaItemsMessage.fromIndex,
            moveMediaItemsMessage.toIndex,
            moveMediaItemsMessage.newFromIndex,
            moveMediaItemsMessage.shuffleOrder);
    handleMediaSourceListInfoRefreshed(timeline, /* isSourceRefresh= */ false);
  }

  private void removeMediaItemsInternal(int fromIndex, int toIndex, ShuffleOrder shuffleOrder)
      throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    Timeline timeline = mediaSourceList.removeMediaSourceRange(fromIndex, toIndex, shuffleOrder);
    handleMediaSourceListInfoRefreshed(timeline, /* isSourceRefresh= */ false);
  }

  private void mediaSourceListUpdateRequestedInternal() throws ExoPlaybackException {
    handleMediaSourceListInfoRefreshed(
        mediaSourceList.createTimeline(), /* isSourceRefresh= */ true);
  }

  private void setShuffleOrderInternal(ShuffleOrder shuffleOrder) throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    Timeline timeline = mediaSourceList.setShuffleOrder(shuffleOrder);
    handleMediaSourceListInfoRefreshed(timeline, /* isSourceRefresh= */ false);
  }

  private void updateMediaSourcesWithMediaItemsInternal(
      int fromIndex, int toIndex, List<MediaItem> mediaItems) throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    Timeline timeline =
        mediaSourceList.updateMediaSourcesWithMediaItems(fromIndex, toIndex, mediaItems);
    handleMediaSourceListInfoRefreshed(timeline, /* isSourceRefresh= */ false);
  }

  private void setAudioAttributesInternal(AudioAttributes audioAttributes, boolean handleAudioFocus)
      throws ExoPlaybackException {
    trackSelector.setAudioAttributes(audioAttributes);
    audioFocusManager.setAudioAttributes(handleAudioFocus ? audioAttributes : null);
    updatePlayWhenReadyWithAudioFocus();
  }

  private void setVolumeInternal(float volume) throws ExoPlaybackException {
    this.volume = volume;
    float scaledVolume = volume * audioFocusManager.getVolumeMultiplier();
    for (RendererHolder renderer : renderers) {
      renderer.setVolume(scaledVolume);
    }
    // LMG: forward Google 1.11 playback-thread volume/focus to the original controller.
    audioFadeControl.setPlayerVolume(scaledVolume);
  }

  private void setAudioSessionIdInternal(int audioSessionId) throws ExoPlaybackException {
    for (RendererHolder renderer : renderers) {
      renderer.setAudioSessionId(audioSessionId);
    }
  }

  private void notifyTrackSelectionPlayWhenReadyChanged(boolean playWhenReady) {
    MediaPeriodHolder periodHolder = queue.getPlayingPeriod();
    while (periodHolder != null) {
      for (ExoTrackSelection trackSelection : periodHolder.getTrackSelectorResult().selections) {
        if (trackSelection != null) {
          trackSelection.onPlayWhenReadyChanged(playWhenReady);
        }
      }
      periodHolder = periodHolder.getNext();
    }
  }

  private void setPlayWhenReadyInternal(
      boolean playWhenReady,
      @PlaybackSuppressionReason int playbackSuppressionReason,
      boolean operationAck,
      @Player.PlayWhenReadyChangeReason int reason)
      throws ExoPlaybackException {
    playbackInfoUpdate.incrementPendingOperationAcks(operationAck ? 1 : 0);
    updatePlayWhenReadyWithAudioFocus(playWhenReady, playbackSuppressionReason, reason);
  }

  private void updatePlayWhenReadyWithAudioFocus() throws ExoPlaybackException {
    updatePlayWhenReadyWithAudioFocus(
        playbackInfo.playWhenReady,
        playbackInfo.playbackSuppressionReason,
        playbackInfo.playWhenReadyChangeReason);
  }

  private void updatePlayWhenReadyWithAudioFocus(
      boolean playWhenReady,
      @PlaybackSuppressionReason int playbackSuppressionReason,
      @Player.PlayWhenReadyChangeReason int playWhenReadyChangeReason)
      throws ExoPlaybackException {
    @AudioFocusManager.PlayerCommand
    int playerCommand =
        audioFocusManager.updateAudioFocus(playWhenReady, playbackInfo.playbackState);
    updatePlayWhenReadyWithAudioFocus(
        playWhenReady, playerCommand, playbackSuppressionReason, playWhenReadyChangeReason);
  }

  private void updatePlayWhenReadyWithAudioFocus(
      boolean playWhenReady,
      @AudioFocusManager.PlayerCommand int playerCommand,
      @PlaybackSuppressionReason int playbackSuppressionReason,
      @Player.PlayWhenReadyChangeReason int playWhenReadyChangeReason)
      throws ExoPlaybackException {
    playWhenReady = playWhenReady && playerCommand != AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY;
    playWhenReadyChangeReason =
        updatePlayWhenReadyChangeReason(playerCommand, playWhenReadyChangeReason);
    playbackSuppressionReason =
        updatePlaybackSuppressionReason(
            playerCommand, playbackSuppressionReason, scrubbingModeEnabled);
    if (playbackInfo.playWhenReady == playWhenReady
        && playbackInfo.playbackSuppressionReason == playbackSuppressionReason
        && playbackInfo.playWhenReadyChangeReason == playWhenReadyChangeReason) {
      return;
    }
    playbackInfo =
        playbackInfo.copyWithPlayWhenReady(
            playWhenReady, playWhenReadyChangeReason, playbackSuppressionReason);
    updateRebufferingState(/* isRebuffering= */ false, /* resetLastRebufferRealtimeMs= */ false);
    notifyTrackSelectionPlayWhenReadyChanged(playWhenReady);
    if (!shouldPlayWhenReady()) {
      stopRenderers();
      updatePlaybackPositions();
      finishSmoothSkipLoading();
      if (playbackInfo.sleepingForOffload) {
        playbackInfo = playbackInfo.copyWithSleepingForOffload(false);
      }
      queue.reevaluateBuffer(rendererPositionUs);
    } else {
      if (playbackInfo.playbackState == Player.STATE_READY) {
        mediaClock.start();
        startRenderers();
        handler.sendEmptyMessage(MSG_DO_SOME_WORK);
      } else if (playbackInfo.playbackState == Player.STATE_BUFFERING) {
        handler.sendEmptyMessage(MSG_DO_SOME_WORK);
      }
    }
  }

  private void setPauseAtEndOfWindowInternal(boolean pauseAtEndOfWindow)
      throws ExoPlaybackException {
    this.pauseAtEndOfWindow = pauseAtEndOfWindow;
    resetPendingPauseAtEndOfPeriod();
    if (pendingPauseAtEndOfPeriod && isReadingAhead()) {
      // When pausing is required, we need to set the streams of the playing period final. If we
      // already started reading the next period, we need to flush the renderers.
      seekToCurrentPosition(/* sendDiscontinuity= */ true);
      handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
    }
  }

  private void setEnforceAdPlaybackOnTimelineRefreshInternal(
      boolean enforceAdPlaybackOnTimelineRefresh) {
    this.enforceAdPlaybackOnTimelineRefresh = enforceAdPlaybackOnTimelineRefresh;
  }

  private void setOffloadSchedulingEnabled(boolean offloadSchedulingEnabled) {
    if (offloadSchedulingEnabled == this.offloadSchedulingEnabled) {
      return;
    }
    this.offloadSchedulingEnabled = offloadSchedulingEnabled;
    if (!offloadSchedulingEnabled && playbackInfo.sleepingForOffload) {
      // We need to wake the player up if offload scheduling is disabled and we are sleeping.
      handler.sendEmptyMessage(MSG_DO_SOME_WORK);
    }
  }

  private void setRepeatModeInternal(@Player.RepeatMode int repeatMode)
      throws ExoPlaybackException {
    this.repeatMode = repeatMode;
    audioFadeControl.setRepeatMode(repeatMode);
    @MediaPeriodQueue.UpdatePeriodQueueResult
    int result = queue.updateRepeatMode(playbackInfo.timeline, repeatMode);
    if ((result & UPDATE_PERIOD_QUEUE_ALTERED_READING_PERIOD) != 0) {
      seekToCurrentPosition(/* sendDiscontinuity= */ true);
    } else if ((result & UPDATE_PERIOD_QUEUE_ALTERED_PREWARMING_PERIOD) != 0) {
      disableAndResetPrewarmingRenderers();
    }
    handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
  }

  private void setShuffleModeEnabledInternal(boolean shuffleModeEnabled)
      throws ExoPlaybackException {
    this.shuffleModeEnabled = shuffleModeEnabled;
    @MediaPeriodQueue.UpdatePeriodQueueResult
    int result = queue.updateShuffleModeEnabled(playbackInfo.timeline, shuffleModeEnabled);
    if ((result & UPDATE_PERIOD_QUEUE_ALTERED_READING_PERIOD) != 0) {
      seekToCurrentPosition(/* sendDiscontinuity= */ true);
    } else if ((result & UPDATE_PERIOD_QUEUE_ALTERED_PREWARMING_PERIOD) != 0) {
      disableAndResetPrewarmingRenderers();
    }
    handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
  }

  private void setPreloadConfigurationInternal(PreloadConfiguration preloadConfiguration) {
    this.preloadConfiguration = preloadConfiguration;
    queue.updatePreloadConfiguration(playbackInfo.timeline, preloadConfiguration);
  }

  private void seekToCurrentPosition(boolean sendDiscontinuity) throws ExoPlaybackException {
    // Renderers may have read from a period that's been removed. Seek back to the current
    // position of the playing period to make sure none of the removed period is played.
    MediaPeriodId periodId = queue.getPlayingPeriod().info.id;
    long newPositionUs =
        seekToPeriodPosition(
            periodId,
            playbackInfo.positionUs,
            /* forceDisableRenderers= */ true,
            /* forceBufferingState= */ false);
    if (newPositionUs != playbackInfo.positionUs) {
      playbackInfo =
          handlePositionDiscontinuity(
              periodId,
              newPositionUs,
              playbackInfo.requestedContentPositionUs,
              playbackInfo.discontinuityStartPositionUs,
              sendDiscontinuity,
              Player.DISCONTINUITY_REASON_INTERNAL);
    }
  }

  private void startRenderers() throws ExoPlaybackException {
    MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    if (playingPeriodHolder == null) {
      return;
    }
    // LMG-fork (crossfade): fade-рендерер (включённый вручную) НЕ входит в TSR
    // играющего периода, поэтому штатный гейт его бы не поднял — после любого
    // ребуфера входящий трек остался бы немым. Стартуем его отдельно.
    int fadeInIdx = audioFadeControl.getFadeInRendererIndex();
    int fadeOutIdx = audioFadeControl.getFadeOutRendererIndex();
    // КРИТИЧНО: после свода играющий трек сидит на ВТОРОМ аудио-рендерере, а его
    // TrackSelectorResult по-прежнему указывает на первый. Поэтому штатный гейт
    // (isRendererEnabled по TSR) его не поднимал — после паузы/перемотки звук
    // пропадал совсем. Поднимаем ещё и фактический рендерер playing-периода.
    int playingIdx = playingPeriodHolder.getRendererIdx();
    TrackSelectorResult trackSelectorResult = playingPeriodHolder.getTrackSelectorResult();
    for (int i = 0; i < renderers.length; i++) {
      if (prebufferedAutoMixIncoming != null
          && i == prebufferedAutoMixIncoming.getRendererIdx()) continue;
      if (!trackSelectorResult.isRendererEnabled(i)
          && i != fadeInIdx && i != fadeOutIdx && i != playingIdx) {
        continue;
      }
      renderers[i].start();
    }
    if (fadePausedAtMs != C.TIME_UNSET) {
      if (fadeStartedAtMs != C.TIME_UNSET) {
        fadeStartedAtMs += Math.max(0L, clock.elapsedRealtime() - fadePausedAtMs);
      }
      fadePausedAtMs = C.TIME_UNSET;
    }
    // Resume the envelope after all renderers have resumed.
    if (audioFadeControl.isCrossFadeInProgress()) {
      audioFadeControl.resumeFadeOut();
    }
  }

  private void stopRenderers() throws ExoPlaybackException {
    lmgReleaseForUserControl();
    mediaClock.stop();
    for (RendererHolder rendererHolder : renderers) {
      rendererHolder.stop();
    }
    if (audioFadeControl.isCrossFadeInProgress()) {
      if (fadePausedAtMs == C.TIME_UNSET) fadePausedAtMs = clock.elapsedRealtime();
      audioFadeControl.pauseFadeOut();
    }
  }

  private void attemptRendererErrorRecovery() throws ExoPlaybackException {
    reselectTracksInternalAndSeek();
  }

  private void updatePlaybackPositions() throws ExoPlaybackException {
    MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    if (playingPeriodHolder == null) {
      return;
    }

    // Update the playback position.
    long discontinuityPositionUs =
        playingPeriodHolder.prepared
            ? playingPeriodHolder.mediaPeriod.readDiscontinuity()
            : C.TIME_UNSET;
    if (discontinuityPositionUs != C.TIME_UNSET) {
      if (!playingPeriodHolder.isFullyBuffered()) {
        // The discontinuity caused the period to not be fully buffered. Continue loading from this
        // period again and discard all other periods we already started loading.
        queue.removeAfter(playingPeriodHolder);
        // Since subsequent periods are discarded, prewarming must also be reset.
        disableAndResetPrewarmingRenderers();
        handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
        maybeContinueLoading();
      }
      resetRendererPosition(discontinuityPositionUs, /* sampleStreamIsResetToKeyFrame= */ true);
      // A MediaPeriod may report a discontinuity at the current playback position to ensure the
      // renderers are flushed. Only report the discontinuity externally if the position changed.
      if (discontinuityPositionUs != playbackInfo.positionUs) {
        playbackInfo =
            handlePositionDiscontinuity(
                playbackInfo.periodId,
                /* positionUs= */ discontinuityPositionUs,
                playbackInfo.requestedContentPositionUs,
                /* discontinuityStartPositionUs= */ discontinuityPositionUs,
                /* reportDiscontinuity= */ true,
                Player.DISCONTINUITY_REASON_INTERNAL);
      }
    } else {
      rendererPositionUs = mediaClock.syncAndGetPositionUs(isReadingAhead());
      long periodPositionUs = playingPeriodHolder.toPeriodTime(rendererPositionUs);
      maybeTriggerPendingMessages(playbackInfo.positionUs, periodPositionUs);
      if (mediaClock.hasSkippedSilenceSinceLastCall()) {
        // Only report silence skipping if there isn't already another discontinuity.
        boolean reportSilenceSkip = !playbackInfoUpdate.positionDiscontinuity;
        playbackInfo =
            handlePositionDiscontinuity(
                playbackInfo.periodId,
                /* positionUs= */ periodPositionUs,
                playbackInfo.requestedContentPositionUs,
                /* discontinuityStartPositionUs= */ periodPositionUs,
                /* reportDiscontinuity= */ reportSilenceSkip,
                Player.DISCONTINUITY_REASON_SILENCE_SKIP);
      } else {
        playbackInfo.updatePositionUs(periodPositionUs);
      }
    }

    // Update the buffered position and total buffered duration.
    MediaPeriodHolder loadingPeriod = queue.getLoadingPeriod();
    playbackInfo.bufferedPositionUs = loadingPeriod.getBufferedPositionUs();
    playbackInfo.totalBufferedDurationUs = getTotalBufferedDurationUs();

    // Adjust live playback speed to new position.
    if (playbackInfo.playWhenReady
        && playbackInfo.playbackState == Player.STATE_READY
        && shouldUseLivePlaybackSpeedControl(playbackInfo.timeline, playbackInfo.periodId)
        && playbackInfo.playbackParameters.speed == 1f) {
      float adjustedSpeed =
          livePlaybackSpeedControl.getAdjustedPlaybackSpeed(
              getCurrentLiveOffsetUs(), playbackInfo.totalBufferedDurationUs);
      if (mediaClock.getPlaybackParameters().speed != adjustedSpeed) {
        setMediaClockPlaybackParameters(playbackInfo.playbackParameters.withSpeed(adjustedSpeed));
        handlePlaybackParameters(
            playbackInfo.playbackParameters,
            /* currentPlaybackSpeed= */ mediaClock.getPlaybackParameters().speed,
            /* updatePlaybackInfo= */ false,
            /* acknowledgeCommand= */ false);
      }
    }
  }

  private void setMediaClockPlaybackParameters(PlaybackParameters playbackParameters) {
    // Previously sent speed updates from the media clock now become stale.
    handler.removeMessages(MSG_PLAYBACK_PARAMETERS_CHANGED_INTERNAL);
    mediaClock.setPlaybackParameters(playbackParameters);
  }

  private void notifyTrackSelectionRebuffer() {
    MediaPeriodHolder periodHolder = queue.getPlayingPeriod();
    while (periodHolder != null) {
      for (ExoTrackSelection trackSelection : periodHolder.getTrackSelectorResult().selections) {
        if (trackSelection != null) {
          trackSelection.onRebuffer();
        }
      }
      periodHolder = periodHolder.getNext();
    }
  }

  private void doSomeWork() throws ExoPlaybackException, IOException {
    long operationStartTimeMs = clock.uptimeMillis();
    // Remove other pending DO_SOME_WORK requests that are handled by this invocation.
    handler.removeMessages(MSG_DO_SOME_WORK);

    if (playbackInfo.playbackState == Player.STATE_IDLE
        || playbackInfo.playbackState == Player.STATE_ENDED) {
      // Nothing to do. Prepare (in case of IDLE) or seek (in case of ENDED) will resume.
      return;
    }

    lmgMaybeAcquireLive();
    updatePeriods();

    @Nullable MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    if (playingPeriodHolder == null) {
      // We're still waiting until the playing period is available.
      scheduleNextWork(operationStartTimeMs);
      return;
    }

    TraceUtil.beginSection("doSomeWork");

    updatePlaybackPositions();
    if (lmgLiveLease != null) {
      lmgWorkLive();
      if (playbackInfo.playbackState == Player.STATE_ENDED) {
        TraceUtil.endSection(); return;
      }
    }

    // LMG-fork (crossfade): драйвер фейда перенесён 1:1 в updatePeriods() по модели Apple
    // (maybeUpdateFadeInPeriod/FadeOutPeriod/ReleaseFadeOutPeriod). Здесь ничего не вызываем.

    boolean renderersEnded = true;
    boolean renderersAllowPlayback = true;
    boolean hasActiveVideoOrImageRenderer = false;
    if (playingPeriodHolder.prepared) {
      rendererPositionElapsedRealtimeUs = msToUs(clock.elapsedRealtime());
      playingPeriodHolder.mediaPeriod.discardBuffer(
          playbackInfo.positionUs - backBufferDurationUs, retainBackBufferFromKeyframe);
      for (int i = 0; i < renderers.length; i++) {
        RendererHolder renderer = renderers[i];
        if (renderer.getEnabledRendererCount() == 0) {
          maybeTriggerOnRendererReadyChanged(/* rendererIndex= */ i, /* allowsPlayback= */ false);
          continue;
        }
        renderer.render(rendererPositionUs, rendererPositionElapsedRealtimeUs);
        // Determine whether the renderer allows playback to continue. Playback can
        // continue if the renderer is ready or ended. Also continue playback if the renderer is
        // reading ahead into the next stream or is waiting for the next stream. This is to avoid
        // getting stuck if tracks in the current period have uneven durations and are still being
        // read by another renderer. See: https://github.com/google/ExoPlayer/issues/1874.
        renderersEnded = renderersEnded && renderer.isEnded();
        if (seekIsPendingWhileScrubbing
            && renderer.isRendererEnabled()
            && (renderer.getTrackType() == C.TRACK_TYPE_VIDEO
                || renderer.getTrackType() == C.TRACK_TYPE_IMAGE)
            && !renderer.isEnded()) {
          hasActiveVideoOrImageRenderer = true;
        }
        boolean allowsPlayback = renderer.allowsPlayback(playingPeriodHolder);
        maybeTriggerOnRendererReadyChanged(/* rendererIndex= */ i, allowsPlayback);
        renderersAllowPlayback = renderersAllowPlayback && allowsPlayback;
        if (!allowsPlayback) {
          maybeThrowRendererStreamError(/* rendererIndex= */ i);
        }
      }
      if (seekIsPendingWhileScrubbing
          && !hasActiveVideoOrImageRenderer
          && !handler.hasMessages(MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE)) {
        handler.obtainMessage(MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE).sendToTarget();
      }
    } else {
      playingPeriodHolder.mediaPeriod.maybeThrowPrepareError();
    }

    if (lmgLiveLease != null) {
      lmgWorkLive();
      if (playbackInfo.playbackState != Player.STATE_ENDED) scheduleNextWork(operationStartTimeMs);
      TraceUtil.endSection();
      return; // no legacy EOS/rebuffer/clock ownership while the actual output owner runs
    }

    long playingPeriodDurationUs = playingPeriodHolder.info.durationUs;
    boolean finishedRendering =
        renderersEnded
            && playingPeriodHolder.prepared
            && (playingPeriodDurationUs == C.TIME_UNSET
                || playingPeriodDurationUs <= playbackInfo.positionUs);
    if (finishedRendering && pendingPauseAtEndOfPeriod) {
      pendingPauseAtEndOfPeriod = false;
      setPlayWhenReadyInternal(
          /* playWhenReady= */ false,
          playbackInfo.playbackSuppressionReason,
          /* operationAck= */ false,
          Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM);
    }
    if (finishedRendering && playingPeriodHolder.info.isFinal) {
      setState(Player.STATE_ENDED);
      stopRenderers();
    } else if (playbackInfo.playbackState == Player.STATE_BUFFERING
        && shouldTransitionToReadyState(renderersAllowPlayback)) {
      setState(Player.STATE_READY);
      pendingRecoverableRendererError = null; // Any pending error was successfully recovered from.
      if (shouldPlayWhenReady()) {
        updateRebufferingState(
            /* isRebuffering= */ false, /* resetLastRebufferRealtimeMs= */ false);
        mediaClock.start();
        startRenderers();
      }
    } else if (playbackInfo.playbackState == Player.STATE_READY
        && !(enabledRendererCount == 0 ? isTimelineReady() : renderersAllowPlayback)) {
      updateRebufferingState(
          /* isRebuffering= */ shouldPlayWhenReady(), /* resetLastRebufferRealtimeMs= */ false);
      setState(Player.STATE_BUFFERING);
      if (isRebuffering) {
        notifyTrackSelectionRebuffer();
        livePlaybackSpeedControl.notifyRebuffer();
      }
      stopRenderers();
    }

    boolean playbackMaybeStuck = false;
    if (playbackInfo.playbackState == Player.STATE_BUFFERING) {
      for (int i = 0; i < renderers.length; i++) {
        if (renderers[i].isReadingFromPeriod(playingPeriodHolder)) {
          maybeThrowRendererStreamError(/* rendererIndex= */ i);
        }
      }
      if (!playbackInfo.isLoading
          && playbackInfo.totalBufferedDurationUs < PLAYBACK_BUFFER_EMPTY_THRESHOLD_US
          && isLoadingPossible(queue.getLoadingPeriod())
          && shouldPlayWhenReady()) {
        // The renderers are not ready, there is more media available to load, and the LoadControl
        // is refusing to load it (indicated by !playbackInfo.isLoading). This could be because the
        // renderers are still transitioning to their ready states, but it could also indicate a
        // stuck playback. The playbackInfo.totalBufferedDurationUs check further isolates the
        // cause to a lack of media for the renderers to consume, to avoid classifying playbacks as
        // stuck when they're waiting for other reasons (in particular, loading DRM keys).
        playbackMaybeStuck = true;
      }
    }

    if (!playbackMaybeStuck) {
      playbackMaybeBecameStuckAtMs = C.TIME_UNSET;
    } else if (playbackMaybeBecameStuckAtMs == C.TIME_UNSET) {
      playbackMaybeBecameStuckAtMs = clock.elapsedRealtime();
    } else if (clock.elapsedRealtime() - playbackMaybeBecameStuckAtMs >= PLAYBACK_STUCK_AFTER_MS) {
      throw new StuckPlayerException(
          StuckPlayerException.STUCK_BUFFERING_NOT_LOADING, PLAYBACK_STUCK_AFTER_MS);
    }

    boolean isPlaying = shouldPlayWhenReady() && playbackInfo.playbackState == Player.STATE_READY;
    boolean sleepingForOffload = offloadSchedulingEnabled && requestForRendererSleep && isPlaying;
    if (playbackInfo.sleepingForOffload != sleepingForOffload) {
      playbackInfo = playbackInfo.copyWithSleepingForOffload(sleepingForOffload);
    }
    requestForRendererSleep = false; // A sleep request is only valid for the current doSomeWork.

    if (sleepingForOffload || playbackInfo.playbackState == Player.STATE_ENDED) {
      // No need to schedule next work.
    } else if ((isPlaying || playbackInfo.playbackState == Player.STATE_BUFFERING)
        || (playbackInfo.playbackState == Player.STATE_READY && enabledRendererCount != 0)) {
      // Schedule next work as either we are actively playing, buffering, or we
      // are ready but not playing.
      scheduleNextWork(operationStartTimeMs);
    }

    TraceUtil.endSection();
  }

  private void maybeTriggerOnRendererReadyChanged(int rendererIndex, boolean allowsPlayback) {
    if (rendererReportedReady[rendererIndex] != allowsPlayback) {
      rendererReportedReady[rendererIndex] = allowsPlayback;
      applicationLooperHandler.post(
          () ->
              analyticsCollector.onRendererReadyChanged(
                  rendererIndex, renderers[rendererIndex].getTrackType(), allowsPlayback));
    }
  }

  private long getCurrentLiveOffsetUs() {
    return getLiveOffsetUs(
        playbackInfo.timeline, playbackInfo.periodId.periodUid, playbackInfo.positionUs);
  }

  private long getLiveOffsetUs(Timeline timeline, Object periodUid, long periodPositionUs) {
    int windowIndex = timeline.getPeriodByUid(periodUid, period).windowIndex;
    timeline.getWindow(windowIndex, window);
    if (window.windowStartTimeMs == C.TIME_UNSET || !window.isLive() || !window.isDynamic) {
      return C.TIME_UNSET;
    }
    return Util.msToUs(window.getCurrentUnixTimeMs() - window.windowStartTimeMs)
        - (periodPositionUs + period.getPositionInWindowUs());
  }

  private boolean shouldUseLivePlaybackSpeedControl(
      Timeline timeline, MediaPeriodId mediaPeriodId) {
    if (mediaPeriodId.isAd() || timeline.isEmpty()) {
      return false;
    }
    int windowIndex = timeline.getPeriodByUid(mediaPeriodId.periodUid, period).windowIndex;
    timeline.getWindow(windowIndex, window);
    return window.isLive() && window.isDynamic && window.windowStartTimeMs != C.TIME_UNSET;
  }

  private void scheduleNextWork(long thisOperationStartTimeMs) {
    if (lmgLiveLease != null) {
      handler.sendEmptyMessageAtTime(MSG_DO_SOME_WORK, thisOperationStartTimeMs + 10L);
      return;
    }
    long wakeUpTimeIntervalMs =
        isDynamicSchedulingEnabled()
            ? getDynamicSchedulingWakeUpIntervalMs()
            : getStaticSchedulingWakeUpIntervalMs();
    handler.sendEmptyMessageAtTime(
        MSG_DO_SOME_WORK, thisOperationStartTimeMs + wakeUpTimeIntervalMs);
  }

  private long getDynamicSchedulingWakeUpIntervalMs() {
    long wakeUpTimeIntervalMs =
        playbackInfo.playbackState == Player.STATE_READY
            ? READY_MAXIMUM_INTERVAL_MS
            : BUFFERING_MAXIMUM_INTERVAL_MS;
    for (RendererHolder rendererHolder : renderers) {
      wakeUpTimeIntervalMs =
          min(
              wakeUpTimeIntervalMs,
              Util.usToMs(
                  rendererHolder.getMinDurationToProgressUs(
                      rendererPositionUs, rendererPositionElapsedRealtimeUs)));
    }
    // Do not schedule next doSomeWork past the playing period transition point.
    if (playbackInfo.isPlaying()) {
      MediaPeriodHolder nextPlayingPeriodHolder =
          queue.getPlayingPeriod() != null ? queue.getPlayingPeriod().getNext() : null;
      if (nextPlayingPeriodHolder != null
          && rendererPositionUs
                  + msToUs(wakeUpTimeIntervalMs) * playbackInfo.playbackParameters.speed
              >= nextPlayingPeriodHolder.getStartPositionRendererTime()) {
        wakeUpTimeIntervalMs = min(wakeUpTimeIntervalMs, BUFFERING_MAXIMUM_INTERVAL_MS);
      }
    }
    return wakeUpTimeIntervalMs;
  }

  private long getStaticSchedulingWakeUpIntervalMs() {
    return playbackInfo.playbackState == Player.STATE_READY && !shouldPlayWhenReady()
        ? READY_MAXIMUM_INTERVAL_MS
        : BUFFERING_MAXIMUM_INTERVAL_MS;
  }

  private void seekToInternal(SeekPosition seekPosition) throws ExoPlaybackException {
    lmgReleaseForUserControl();
    if (seekIsPendingWhileScrubbing) {
      if (queuedSeekWhileScrubbing != null) {
        droppedSeeksWhileScrubbing++;
        playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
      }
      queuedSeekWhileScrubbing = seekPosition;
      return;
    }
    // LMG-fork (crossfade), §8а: сброс фейда в начале seek (порт Apple seekToInternal —
    // maybeReleaseFadeOutPeriod(true) + reset + флаги на всех exit-путях; семантически один раз здесь).
    Object fadingIncomingUid = smoothSkipActive && smoothSkipIncoming != null
        ? smoothSkipIncoming.uid : null;
    acknowledgeSmoothSkip();
    cancelLegacyCrossfade("SEEK");
    rejectedAutoMixPlan = null;
    rejectedFadeOutPeriod = null;
    audioFadeControl.reset();
    audioFadeControl.restoreFullGain("SEEK"); // §6: seek/skip посреди свода не оставляет немую деку
    shouldStartCrossFade = false;
    shouldDisplayFadeInMetadata = false;

    MediaPeriodId periodId;
    long periodPositionUs;
    long requestedContentPositionUs;
    boolean seekPositionAdjusted;
    @Nullable
    Pair<Object, Long> resolvedSeekPosition =
        resolveSeekPositionUs(
            playbackInfo.timeline,
            seekPosition,
            /* trySubsequentPeriods= */ true,
            repeatMode,
            shuffleModeEnabled,
            window,
            period);
    if (resolvedSeekPosition == null) {
      // The seek position was valid for the timeline that it was performed into, but the
      // timeline has changed or is not ready and a suitable seek position could not be resolved.
      Pair<MediaPeriodId, Long> firstPeriodAndPositionUs =
          getPlaceholderFirstMediaPeriodPositionUs(playbackInfo.timeline);
      periodId = firstPeriodAndPositionUs.first;
      periodPositionUs = firstPeriodAndPositionUs.second;
      requestedContentPositionUs = C.TIME_UNSET;
      seekPositionAdjusted = !playbackInfo.timeline.isEmpty();
    } else {
      // Update the resolved seek position to take ads into account.
      Object periodUid = resolvedSeekPosition.first;
      long resolvedContentPositionUs = resolvedSeekPosition.second;
      requestedContentPositionUs =
          seekPosition.windowPositionUs == C.TIME_UNSET ? C.TIME_UNSET : resolvedContentPositionUs;
      periodId =
          queue.resolveMediaPeriodIdForAdsAfterPeriodPositionChange(
              playbackInfo,
              playbackInfo.timeline,
              periodUid,
              resolvedContentPositionUs,
              /* enforceAdPlayback= */ true,
              /* transitionsFromPlaceholderPeriod= */ false);
      if (periodId.isAd()) {
        playbackInfo.timeline.getPeriodByUid(periodId.periodUid, period);
        periodPositionUs =
            period.getFirstAdIndexToPlay(periodId.adGroupIndex) == periodId.adIndexInAdGroup
                ? period.getAdResumePositionUs()
                : 0;
        seekPositionAdjusted = true;
        AdGroup adGroup = period.adPlaybackState.getAdGroup(periodId.adGroupIndex);
        requestedContentPositionUs =
            max(requestedContentPositionUs, adGroup.timeUs + adGroup.contentResumeOffsetUs);
      } else {
        periodPositionUs = resolvedContentPositionUs;
        seekPositionAdjusted = seekPosition.windowPositionUs == C.TIME_UNSET;
      }
    }

    if (resolvedSeekPosition != null
        && !periodId.periodUid.equals(fadingIncomingUid)
        && prepareSmoothSkip(seekPosition, periodId, periodPositionUs)) return;
    playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
    try {
      if (playbackInfo.timeline.isEmpty()) {
        // Save seek position for later, as we are still waiting for a prepared source.
        pendingInitialSeekPosition = seekPosition;
      } else if (resolvedSeekPosition == null) {
        // End playback, as we didn't manage to find a valid seek position.
        if (playbackInfo.playbackState != Player.STATE_IDLE) {
          setState(Player.STATE_ENDED);
        }
        resetInternal(
            /* resetRenderers= */ false,
            /* resetPosition= */ true,
            /* releaseMediaSourceList= */ false,
            /* resetError= */ true);
      } else {
        // Execute the seek in the current media periods.
        long newPeriodPositionUs = periodPositionUs;
        if (periodId.equals(playbackInfo.periodId)) {
          MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
          if (playingPeriodHolder != null
              && playingPeriodHolder.prepared
              && newPeriodPositionUs != 0) {
            newPeriodPositionUs =
                playingPeriodHolder.mediaPeriod.getAdjustedSeekPositionUs(
                    newPeriodPositionUs, getSeekParameters(window.durationUs));
          }
          if (Util.usToMs(newPeriodPositionUs) == Util.usToMs(playbackInfo.positionUs)
              && (playbackInfo.playbackState == Player.STATE_BUFFERING
                  || playbackInfo.playbackState == Player.STATE_READY)) {
            // Seek will be performed to the current position. Do nothing.
            periodPositionUs = playbackInfo.positionUs;
            return;
          }
        }

        newPeriodPositionUs =
            seekToPeriodPosition(
                periodId,
                newPeriodPositionUs,
                /* forceBufferingState= */ playbackInfo.playbackState == Player.STATE_ENDED);
        seekPositionAdjusted |= periodPositionUs != newPeriodPositionUs;
        periodPositionUs = newPeriodPositionUs;
        updatePlaybackSpeedSettingsForNewPeriod(
            /* newTimeline= */ playbackInfo.timeline,
            /* newPeriodId= */ periodId,
            /* oldTimeline= */ playbackInfo.timeline,
            /* oldPeriodId= */ playbackInfo.periodId,
            /* positionForTargetOffsetOverrideUs= */ requestedContentPositionUs,
            /* forceSetTargetOffsetOverride= */ true);
      }
    } finally {
      playbackInfo =
          handlePositionDiscontinuity(
              periodId,
              periodPositionUs,
              requestedContentPositionUs,
              /* discontinuityStartPositionUs= */ periodPositionUs,
              /* reportDiscontinuity= */ seekPositionAdjusted,
              Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT);
    }
  }

  private SeekParameters getSeekParameters(long durationUs) {
    if (!scrubbingModeEnabled
        || durationUs == C.TIME_UNSET
        || scrubbingModeParameters.fractionalSeekToleranceBefore == null
        || scrubbingModeParameters.fractionalSeekToleranceAfter == null) {
      return seekParameters;
    }
    long toleranceBeforeUs =
        DoubleMath.roundToLong(
            scrubbingModeParameters.fractionalSeekToleranceBefore * durationUs, RoundingMode.FLOOR);
    long toleranceAfterUs =
        DoubleMath.roundToLong(
            scrubbingModeParameters.fractionalSeekToleranceAfter * durationUs, RoundingMode.FLOOR);
    if (scrubbingModeSeekParameters == null
        || scrubbingModeSeekParameters.toleranceBeforeUs != toleranceBeforeUs
        || scrubbingModeSeekParameters.toleranceAfterUs != toleranceAfterUs) {
      scrubbingModeSeekParameters = new SeekParameters(toleranceBeforeUs, toleranceAfterUs);
    }
    return scrubbingModeSeekParameters;
  }

  private long seekToPeriodPosition(
      MediaPeriodId periodId, long periodPositionUs, boolean forceBufferingState)
      throws ExoPlaybackException {
    // Force disable renderers if they are reading from a period other than the one being played.
    return seekToPeriodPosition(periodId, periodPositionUs, isReadingAhead(), forceBufferingState);
  }

  private long seekToPeriodPosition(
      MediaPeriodId periodId,
      long periodPositionUs,
      boolean forceDisableRenderers,
      boolean forceBufferingState)
      throws ExoPlaybackException {
    stopRenderers();
    updateRebufferingState(/* isRebuffering= */ false, /* resetLastRebufferRealtimeMs= */ true);
    if (forceBufferingState || playbackInfo.playbackState == Player.STATE_READY) {
      setState(Player.STATE_BUFFERING);
    }

    // Find the requested period if it already exists.
    @Nullable MediaPeriodHolder oldPlayingPeriodHolder = queue.getPlayingPeriod();
    @Nullable MediaPeriodHolder newPlayingPeriodHolder = oldPlayingPeriodHolder;
    while (newPlayingPeriodHolder != null) {
      if (periodId.equals(newPlayingPeriodHolder.info.id)) {
        break;
      }
      newPlayingPeriodHolder = newPlayingPeriodHolder.getNext();
    }

    // Disable all renderers if the period being played is changing, if the seek results in negative
    // renderer timestamps, or if forced.
    if (forceDisableRenderers
        || oldPlayingPeriodHolder != newPlayingPeriodHolder
        || (newPlayingPeriodHolder != null
            && newPlayingPeriodHolder.toRendererTime(periodPositionUs) < 0)) {
      disableRenderers();
      if (newPlayingPeriodHolder != null) {
        // Update the queue and reenable renderers if the requested media period already exists.
        while (queue.getPlayingPeriod() != newPlayingPeriodHolder) {
          queue.advancePlayingPeriod();
        }
        queue.removeAfter(newPlayingPeriodHolder);
        newPlayingPeriodHolder.setRendererOffset(
            MediaPeriodQueue.INITIAL_RENDERER_POSITION_OFFSET_US);
        enableRenderers();
        setAllRenderersToCorrectState(newPlayingPeriodHolder);
      }
    }

    // Disable pre-warming as following logic will reset any pre-warming media periods.
    disableAndResetPrewarmingRenderers();

    if (scrubbingModeEnabled) {
      for (RendererHolder renderer : renderers) {
        if (renderer.isRendererEnabled()
            && (renderer.getTrackType() == C.TRACK_TYPE_VIDEO
                || renderer.getTrackType() == C.TRACK_TYPE_IMAGE)) {
          seekIsPendingWhileScrubbing = true;
          break;
        }
      }
    }

    // Do the actual seeking.
    if (newPlayingPeriodHolder != null) {
      queue.removeAfter(newPlayingPeriodHolder);
      boolean hasResetToKeyFrame = true;
      if (!newPlayingPeriodHolder.prepared) {
        newPlayingPeriodHolder.info =
            newPlayingPeriodHolder.info.copyWithStartPositionUs(
                periodPositionUs, /* liveStreamStartPositionProjectionUs= */ C.TIME_UNSET);
      } else if (newPlayingPeriodHolder.hasEnabledTracks) {
        if (scrubbingModeEnabled
            && scrubbingModeParameters.allowSkippingKeyFrameReset
            && shouldSkipKeyFrameReset(newPlayingPeriodHolder, periodPositionUs)) {
          hasResetToKeyFrame = false;
        } else {
          periodPositionUs = newPlayingPeriodHolder.mediaPeriod.seekToUs(periodPositionUs);
          newPlayingPeriodHolder.mediaPeriod.discardBuffer(
              periodPositionUs - backBufferDurationUs, retainBackBufferFromKeyframe);
        }
      }
      resetRendererPosition(
          periodPositionUs, /* sampleStreamIsResetToKeyFrame= */ hasResetToKeyFrame);
      maybeContinueLoading();
    } else {
      // New period has not been prepared.
      queue.clear();
      resetRendererPosition(periodPositionUs, /* sampleStreamIsResetToKeyFrame= */ true);
    }

    handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
    handler.sendEmptyMessage(MSG_DO_SOME_WORK);
    return periodPositionUs;
  }

  private boolean shouldSkipKeyFrameReset(MediaPeriodHolder playingPeriod, long periodPositionUs) {
    if (playbackInfo.timeline.isEmpty() || !playingPeriod.info.id.equals(playbackInfo.periodId)) {
      return false;
    }
    long rendererPositionUs = playingPeriod.toRendererTime(periodPositionUs);
    boolean renderersSupportSkipKeyFrameReset = true;
    for (RendererHolder renderer : renderers) {
      if (renderer.isRendererEnabled()) {
        renderersSupportSkipKeyFrameReset &=
            renderer.supportsResetPositionWithoutKeyFrameReset(playingPeriod, rendererPositionUs);
      }
    }
    if (!renderersSupportSkipKeyFrameReset) {
      return false;
    }
    long adjustedCurrentPositionSyncUs =
        playingPeriod.mediaPeriod.getAdjustedSeekPositionUs(
            playbackInfo.positionUs, SeekParameters.PREVIOUS_SYNC);
    long adjustedSeekPositionSyncUs =
        playingPeriod.mediaPeriod.getAdjustedSeekPositionUs(
            periodPositionUs, SeekParameters.PREVIOUS_SYNC);
    return adjustedCurrentPositionSyncUs == adjustedSeekPositionSyncUs;
  }

  private void resetRendererPosition(long periodPositionUs, boolean sampleStreamIsResetToKeyFrame)
      throws ExoPlaybackException {
    MediaPeriodHolder playingMediaPeriod = queue.getPlayingPeriod();
    rendererPositionUs =
        playingMediaPeriod == null
            ? MediaPeriodQueue.INITIAL_RENDERER_POSITION_OFFSET_US + periodPositionUs
            : playingMediaPeriod.toRendererTime(periodPositionUs);
    mediaClock.resetPosition(rendererPositionUs);
    for (RendererHolder rendererHolder : renderers) {
      rendererHolder.resetPosition(
          playingMediaPeriod, rendererPositionUs, sampleStreamIsResetToKeyFrame);
    }
    notifyTrackSelectionDiscontinuity();
  }

  private void setPlaybackParametersInternal(PlaybackParameters playbackParameters)
      throws ExoPlaybackException {
    lmgReleaseForUserControl();
    setMediaClockPlaybackParameters(playbackParameters);
    handlePlaybackParameters(mediaClock.getPlaybackParameters(), /* acknowledgeCommand= */ true);
  }

  private void setSeekParametersInternal(SeekParameters seekParameters) {
    this.seekParameters = seekParameters;
  }

  private void setScrubbingModeEnabledInternal(boolean scrubbingModeEnabled)
      throws ExoPlaybackException {
    if (!scrubbingModeEnabled) {
      if (queuedSeekWhileScrubbing != null
          && seekIsPendingWhileScrubbing
          && !handler.hasMessages(MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE)) {
        droppedSeeksWhileScrubbing++;
      }
      if (droppedSeeksWhileScrubbing > 0) {
        int localDroppedSeeksCount = droppedSeeksWhileScrubbing;
        applicationLooperHandler.post(
            () -> analyticsCollector.onDroppedSeeksWhileScrubbing(localDroppedSeeksCount));
      }
      droppedSeeksWhileScrubbing = 0;
      seekIsPendingWhileScrubbing = false;
      handler.removeMessages(MSG_SEEK_COMPLETED_IN_SCRUBBING_MODE);
      if (queuedSeekWhileScrubbing != null) {
        // Immediately seek to the latest received scrub position (interrupting a pending seek).
        seekToInternal(queuedSeekWhileScrubbing);
        queuedSeekWhileScrubbing = null;
        // Set value to false as subsequent seeks should pre-empt the newly-queued seek.
        seekIsPendingWhileScrubbing = false;
      }
    }
    this.scrubbingModeEnabled = scrubbingModeEnabled;
    applyScrubbingModeParameters();
    // TODO: b/351775500 - Work out how to keep the boosted op rate until the final seek completes.
  }

  private void setScrubbingModeParametersInternal(ScrubbingModeParameters scrubbingModeParameters)
      throws ExoPlaybackException {
    this.scrubbingModeParameters = scrubbingModeParameters;
    applyScrubbingModeParameters();
  }

  private void applyScrubbingModeParameters() throws ExoPlaybackException {
    for (RendererHolder renderer : renderers) {
      renderer.setScrubbingMode(scrubbingModeEnabled ? scrubbingModeParameters : null);
    }
  }

  private void setForegroundModeInternal(
      boolean foregroundMode, @Nullable ConditionVariable processedCondition) {
    if (this.foregroundMode != foregroundMode) {
      this.foregroundMode = foregroundMode;
      if (!foregroundMode) {
        for (RendererHolder rendererHolder : renderers) {
          rendererHolder.reset();
        }
      }
    }
    if (processedCondition != null) {
      processedCondition.open();
    }
  }

  private void setVideoOutputInternal(
      @Nullable Object videoOutput, @Nullable ConditionVariable processedCondition)
      throws ExoPlaybackException {
    for (RendererHolder renderer : renderers) {
      renderer.setVideoOutput(videoOutput);
    }
    if (playbackInfo.playbackState == Player.STATE_READY
        || playbackInfo.playbackState == Player.STATE_BUFFERING) {
      handler.sendEmptyMessage(MSG_DO_SOME_WORK);
    }
    if (processedCondition != null) {
      processedCondition.open();
    }
  }

  private void stopInternal(boolean forceResetRenderers, boolean acknowledgeStop) {
    resetInternal(
        /* resetRenderers= */ forceResetRenderers || !foregroundMode,
        /* resetPosition= */ false,
        /* releaseMediaSourceList= */ true,
        /* resetError= */ false);
    playbackInfoUpdate.incrementPendingOperationAcks(acknowledgeStop ? 1 : 0);
    loadControl.onStopped(playerId);
    int unused = audioFocusManager.updateAudioFocus(playbackInfo.playWhenReady, Player.STATE_IDLE);
    setState(Player.STATE_IDLE);
  }

  private void releaseInternal(ConditionVariable processedCondition) {
    try {
      resetInternal(
          /* resetRenderers= */ true,
          /* resetPosition= */ false,
          /* releaseMediaSourceList= */ true,
          /* resetError= */ false);
      releaseRenderers();
      loadControl.onReleased(playerId);
      audioFocusManager.release();
      trackSelector.release();
      setState(Player.STATE_IDLE);
    } finally {
      handler.removeCallbacksAndMessages(null);
      playbackLooperProvider.releaseLooper();
      processedCondition.open();
    }
  }

  private void resetInternal(
      boolean resetRenderers,
      boolean resetPosition,
      boolean releaseMediaSourceList,
      boolean resetError) {
    try { lmgCancelLive(); } catch (RuntimeException e) { Log.e(TAG, "Live owner cleanup failed", e); }
    handler.removeMessages(MSG_DO_SOME_WORK);
    seekIsPendingWhileScrubbing = false;
    acknowledgeSmoothSkip();
    smoothSkipActive = false;
    if (queuedSeekWhileScrubbing != null) {
      playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
      queuedSeekWhileScrubbing = null;
    }
    pendingRecoverableRendererError = null;
    updateRebufferingState(/* isRebuffering= */ false, /* resetLastRebufferRealtimeMs= */ true);
    mediaClock.stop();
    rendererPositionUs = MediaPeriodQueue.INITIAL_RENDERER_POSITION_OFFSET_US;
    try {
      disableRenderers();
    } catch (RuntimeException | ExoPlaybackException e) {
      // There's nothing we can do.
      Log.e(TAG, "Disable failed.", e);
    }
    if (resetRenderers) {
      for (RendererHolder rendererHolder : renderers) {
        try {
          rendererHolder.reset();
        } catch (RuntimeException e) {
          // There's nothing we can do.
          Log.e(TAG, "Reset failed.", e);
        }
      }
    }
    enabledRendererCount = 0;
    lmgReleaseRetiredPeriod();

    // LMG-fork (crossfade), §8а: сброс фейда (порт Apple resetInternal — audioFadeControl.reset()
    // после disable всех рендереров). resetInternal без throws → оборачиваем в try/catch.
    try {
      clearPreparedAutoMix(false);
      rejectedAutoMixPlan = null;
      audioFadeControl.reset();
      audioFadeControl.restoreFullGain("RESET");
    } catch (ExoPlaybackException e) {
      Log.e(TAG, "Fade reset failed.", e);
    }
    shouldStartCrossFade = false;
    shouldDisplayFadeInMetadata = false;

    MediaPeriodId mediaPeriodId = playbackInfo.periodId;
    long startPositionUs = playbackInfo.positionUs;
    long requestedContentPositionUs =
        playbackInfo.periodId.isAd() || isUsingPlaceholderPeriod(playbackInfo, period)
            ? playbackInfo.requestedContentPositionUs
            : playbackInfo.positionUs;
    boolean resetTrackInfo = false;
    if (resetPosition) {
      pendingInitialSeekPosition = null;
      Pair<MediaPeriodId, Long> firstPeriodAndPositionUs =
          getPlaceholderFirstMediaPeriodPositionUs(playbackInfo.timeline);
      mediaPeriodId = firstPeriodAndPositionUs.first;
      startPositionUs = firstPeriodAndPositionUs.second;
      requestedContentPositionUs = C.TIME_UNSET;
      if (!mediaPeriodId.equals(playbackInfo.periodId)) {
        resetTrackInfo = true;
      }
    }

    fadeStartedAtMs = C.TIME_UNSET;
    fadePausedAtMs = C.TIME_UNSET;
    rejectedFadeOutPeriod = null;
    queue.clear();
    shouldContinueLoading = false;

    Timeline timeline = playbackInfo.timeline;
    if (releaseMediaSourceList && timeline instanceof PlaylistTimeline) {
      // Wrap the current timeline to make sure the current period is marked as a placeholder to
      // force resolving the default start position with the next timeline refresh.
      timeline =
          ((PlaylistTimeline) playbackInfo.timeline)
              .copyWithPlaceholderTimeline(mediaSourceList.getShuffleOrder());
      if (mediaPeriodId.adGroupIndex != C.INDEX_UNSET) {
        timeline.getPeriodByUid(mediaPeriodId.periodUid, period);
        if (timeline.getWindow(period.windowIndex, window).isLive()) {
          // Drop ad metadata to allow live streams to reset the ad playback state. In case the ad
          // playback state is not reset by the source, the first timeline refresh after
          // re-preparation will add the ad metadata to the period again.
          mediaPeriodId =
              new MediaPeriodId(mediaPeriodId.periodUid, mediaPeriodId.windowSequenceNumber);
        }
      }
    }
    playbackInfo =
        new PlaybackInfo(
            timeline,
            mediaPeriodId,
            requestedContentPositionUs,
            /* discontinuityStartPositionUs= */ startPositionUs,
            playbackInfo.playbackState,
            resetError ? null : playbackInfo.playbackError,
            /* isLoading= */ false,
            resetTrackInfo ? TrackGroupArray.EMPTY : playbackInfo.trackGroups,
            resetTrackInfo ? emptyTrackSelectorResult : playbackInfo.trackSelectorResult,
            resetTrackInfo ? ImmutableList.of() : playbackInfo.staticMetadata,
            mediaPeriodId,
            playbackInfo.playWhenReady,
            playbackInfo.playWhenReadyChangeReason,
            playbackInfo.playbackSuppressionReason,
            playbackInfo.playbackParameters,
            /* bufferedPositionUs= */ startPositionUs,
            /* totalBufferedDurationUs= */ 0,
            /* positionUs= */ startPositionUs,
            /* positionUpdateTimeMs= */ 0,
            /* sleepingForOffload= */ false);
    if (releaseMediaSourceList) {
      queue.releasePreloadPool();
      mediaSourceList.release();
    }
  }

  private Pair<MediaPeriodId, Long> getPlaceholderFirstMediaPeriodPositionUs(Timeline timeline) {
    if (timeline.isEmpty()) {
      return Pair.create(PlaybackInfo.getDummyPeriodForEmptyTimeline(), 0L);
    }
    int firstWindowIndex = timeline.getFirstWindowIndex(shuffleModeEnabled);
    Pair<Object, Long> firstPeriodAndPositionUs =
        timeline.getPeriodPositionUs(
            window, period, firstWindowIndex, /* windowPositionUs= */ C.TIME_UNSET);
    // Add ad metadata if any and propagate the window sequence number to new period id.
    MediaPeriodId firstPeriodId =
        queue.resolveMediaPeriodIdForAdsAfterPeriodPositionChange(
            playbackInfo,
            timeline,
            firstPeriodAndPositionUs.first,
            /* positionUs= */ 0,
            /* enforceAdPlayback= */ true,
            /* transitionsFromPlaceholderPeriod= */ false);
    long positionUs = firstPeriodAndPositionUs.second;
    if (firstPeriodId.isAd()) {
      timeline.getPeriodByUid(firstPeriodId.periodUid, period);
      positionUs =
          firstPeriodId.adIndexInAdGroup == period.getFirstAdIndexToPlay(firstPeriodId.adGroupIndex)
              ? period.getAdResumePositionUs()
              : 0;
    }
    return Pair.create(firstPeriodId, positionUs);
  }

  private void sendMessageInternal(PlayerMessage message) throws ExoPlaybackException {
    if (message.getPositionMs() == C.TIME_UNSET) {
      // If no delivery time is specified, trigger immediate message delivery.
      sendMessageToTarget(message);
    } else if (playbackInfo.timeline.isEmpty()) {
      // Still waiting for initial timeline to resolve position.
      pendingMessages.add(new PendingMessageInfo(message));
    } else {
      PendingMessageInfo pendingMessageInfo = new PendingMessageInfo(message);
      if (resolvePendingMessagePosition(
          pendingMessageInfo,
          /* newTimeline= */ playbackInfo.timeline,
          /* previousTimeline= */ playbackInfo.timeline,
          repeatMode,
          shuffleModeEnabled,
          window,
          period)) {
        pendingMessages.add(pendingMessageInfo);
        // Ensure new message is inserted according to playback order.
        Collections.sort(pendingMessages);
      } else {
        message.markAsProcessed(/* isDelivered= */ false);
      }
    }
  }

  private void sendMessageToTarget(PlayerMessage message) throws ExoPlaybackException {
    if (message.getLooper() == playbackLooper) {
      deliverMessage(message);
      if (playbackInfo.playbackState == Player.STATE_READY
          || playbackInfo.playbackState == Player.STATE_BUFFERING) {
        // The message may have caused something to change that now requires us to do work.
        handler.sendEmptyMessage(MSG_DO_SOME_WORK);
      }
    } else {
      handler.obtainMessage(MSG_SEND_MESSAGE_TO_TARGET_THREAD, message).sendToTarget();
    }
  }

  private void sendMessageToTargetThread(final PlayerMessage message) {
    Looper looper = message.getLooper();
    if (!looper.getThread().isAlive()) {
      Log.w("TAG", "Trying to send message on a dead thread.");
      message.markAsProcessed(/* isDelivered= */ false);
      return;
    }
    clock
        .createHandler(looper, /* callback= */ null)
        .post(
            () -> {
              try {
                deliverMessage(message);
              } catch (ExoPlaybackException e) {
                Log.e(TAG, "Unexpected error delivering message on external thread.", e);
                throw new RuntimeException(e);
              }
            });
  }

  private void deliverMessage(PlayerMessage message) throws ExoPlaybackException {
    if (message.isCanceled()) {
      return;
    }
    try {
      message.getTarget().handleMessage(message.getType(), message.getPayload());
    } finally {
      message.markAsProcessed(/* isDelivered= */ true);
    }
  }

  private void resolvePendingMessagePositions(Timeline newTimeline, Timeline previousTimeline) {
    if (newTimeline.isEmpty() && previousTimeline.isEmpty()) {
      // Keep all messages unresolved until we have a non-empty timeline.
      return;
    }
    for (int i = pendingMessages.size() - 1; i >= 0; i--) {
      if (!resolvePendingMessagePosition(
          pendingMessages.get(i),
          newTimeline,
          previousTimeline,
          repeatMode,
          shuffleModeEnabled,
          window,
          period)) {
        // Unable to resolve a new position for the message. Remove it.
        pendingMessages.get(i).message.markAsProcessed(/* isDelivered= */ false);
        pendingMessages.remove(i);
      }
    }
    // Re-sort messages by playback order.
    Collections.sort(pendingMessages);
  }

  private void maybeTriggerPendingMessages(long oldPeriodPositionUs, long newPeriodPositionUs)
      throws ExoPlaybackException {
    if (pendingMessages.isEmpty() || playbackInfo.periodId.isAd()) {
      return;
    }
    // If this is the first call after resetting the renderer position, include oldPeriodPositionUs
    // in potential trigger positions, but make sure we deliver it only once.
    if (deliverPendingMessageAtStartPositionRequired) {
      oldPeriodPositionUs--;
      deliverPendingMessageAtStartPositionRequired = false;
    }

    // Correct next index if necessary (e.g. after seeking, timeline changes, or new messages)
    int currentPeriodIndex =
        playbackInfo.timeline.getIndexOfPeriod(playbackInfo.periodId.periodUid);
    int nextPendingMessageIndex = min(nextPendingMessageIndexHint, pendingMessages.size());
    PendingMessageInfo previousInfo =
        nextPendingMessageIndex > 0 ? pendingMessages.get(nextPendingMessageIndex - 1) : null;
    while (previousInfo != null
        && (previousInfo.resolvedPeriodIndex > currentPeriodIndex
            || (previousInfo.resolvedPeriodIndex == currentPeriodIndex
                && previousInfo.resolvedPeriodTimeUs > oldPeriodPositionUs))) {
      nextPendingMessageIndex--;
      previousInfo =
          nextPendingMessageIndex > 0 ? pendingMessages.get(nextPendingMessageIndex - 1) : null;
    }
    PendingMessageInfo nextInfo =
        nextPendingMessageIndex < pendingMessages.size()
            ? pendingMessages.get(nextPendingMessageIndex)
            : null;
    while (nextInfo != null
        && nextInfo.resolvedPeriodUid != null
        && (nextInfo.resolvedPeriodIndex < currentPeriodIndex
            || (nextInfo.resolvedPeriodIndex == currentPeriodIndex
                && nextInfo.resolvedPeriodTimeUs <= oldPeriodPositionUs))) {
      nextPendingMessageIndex++;
      nextInfo =
          nextPendingMessageIndex < pendingMessages.size()
              ? pendingMessages.get(nextPendingMessageIndex)
              : null;
    }
    // Check if any message falls within the covered time span.
    while (nextInfo != null
        && nextInfo.resolvedPeriodUid != null
        && nextInfo.resolvedPeriodIndex == currentPeriodIndex
        && nextInfo.resolvedPeriodTimeUs > oldPeriodPositionUs
        && nextInfo.resolvedPeriodTimeUs <= newPeriodPositionUs) {
      try {
        sendMessageToTarget(nextInfo.message);
      } finally {
        if (nextInfo.message.getDeleteAfterDelivery() || nextInfo.message.isCanceled()) {
          pendingMessages.remove(nextPendingMessageIndex);
        } else {
          nextPendingMessageIndex++;
        }
      }
      nextInfo =
          nextPendingMessageIndex < pendingMessages.size()
              ? pendingMessages.get(nextPendingMessageIndex)
              : null;
    }
    nextPendingMessageIndexHint = nextPendingMessageIndex;
  }

  private void disableRenderers() throws ExoPlaybackException {
    for (int i = 0; i < renderers.length; i++) {
      disableRenderer(/* rendererIndex= */ i);
    }
    prewarmingMediaPeriodDiscontinuity = C.TIME_UNSET;
  }

  private void disableRenderer(int rendererIndex) throws ExoPlaybackException {
    int enabledRendererCountBeforeDisabling = renderers[rendererIndex].getEnabledRendererCount();
    renderers[rendererIndex].disable(mediaClock);
    maybeTriggerOnRendererReadyChanged(rendererIndex, /* allowsPlayback= */ false);
    enabledRendererCount -= enabledRendererCountBeforeDisabling;
  }

  private void disableAndResetPrewarmingRenderers() {
    if (!hasSecondaryRenderers || !areRenderersPrewarming()) {
      return;
    }
    for (RendererHolder renderer : renderers) {
      int enabledRendererCountBeforeDisabling = renderer.getEnabledRendererCount();
      renderer.disablePrewarming(mediaClock);
      enabledRendererCount -=
          enabledRendererCountBeforeDisabling - renderer.getEnabledRendererCount();
    }
    prewarmingMediaPeriodDiscontinuity = C.TIME_UNSET;
  }

  private boolean isRendererPrewarmingMediaPeriod(int rendererIndex, MediaPeriodId mediaPeriodId) {
    if (queue.getPrewarmingPeriod(rendererIndex) == null
        || !queue.getPrewarmingPeriod(rendererIndex).info.id.equals(mediaPeriodId)) {
      return false;
    }
    return renderers[rendererIndex].isPrewarmingPeriod(queue.getPrewarmingPeriod(rendererIndex));
  }

  private void reselectTracksInternalAndSeek() throws ExoPlaybackException {
    reselectTracksInternal();
    seekToCurrentPosition(/* sendDiscontinuity= */ true);
  }

  private void reselectTracksInternal() throws ExoPlaybackException {
    cancelLegacyCrossfade("RESELECT");
    float playbackSpeed = mediaClock.getPlaybackParameters().speed;
    // Reselect tracks on each period in turn, until the selection changes.
    MediaPeriodHolder periodHolder = queue.getPlayingPeriod();
    MediaPeriodHolder readingPeriodHolder = queue.getLatestReadingPeriod();
    boolean selectionsChangedForReadPeriod = true;
    TrackSelectorResult newTrackSelectorResult;
    // Keep playing period result in case of track selection change for reading period only.
    TrackSelectorResult newPlayingPeriodTrackSelectorResult = null;
    while (true) {
      if (periodHolder == null || !periodHolder.prepared) {
        // The reselection did not change any prepared periods.
        return;
      }
      newTrackSelectorResult =
          periodHolder.selectTracks(
              playbackSpeed, playbackInfo.timeline, playbackInfo.playWhenReady);
      if (periodHolder == queue.getPlayingPeriod()) {
        newPlayingPeriodTrackSelectorResult = newTrackSelectorResult;
      }
      if (!newTrackSelectorResult.isEquivalent(periodHolder.getTrackSelectorResult())) {
        // Selected tracks have changed for this period.
        break;
      }
      if (periodHolder == readingPeriodHolder) {
        // The track reselection didn't affect any period that has been read.
        selectionsChangedForReadPeriod = false;
      }
      periodHolder = periodHolder.getNext();
    }

    if (selectionsChangedForReadPeriod) {
      // Update streams and rebuffer for the new selection, recreating all streams if reading ahead.
      MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
      @MediaPeriodQueue.UpdatePeriodQueueResult
      int removeAfterResult = queue.removeAfter(playingPeriodHolder);
      boolean recreateStreams =
          (removeAfterResult & UPDATE_PERIOD_QUEUE_ALTERED_READING_PERIOD) != 0;

      boolean[] streamResetFlags = new boolean[renderers.length];
      long periodPositionUs =
          playingPeriodHolder.applyTrackSelection(
              checkNotNull(newPlayingPeriodTrackSelectorResult),
              playbackInfo.positionUs,
              recreateStreams,
              streamResetFlags);
      boolean hasDiscontinuity =
          playbackInfo.playbackState != Player.STATE_ENDED
              && periodPositionUs != playbackInfo.positionUs;
      playbackInfo =
          handlePositionDiscontinuity(
              playbackInfo.periodId,
              periodPositionUs,
              playbackInfo.requestedContentPositionUs,
              playbackInfo.discontinuityStartPositionUs,
              hasDiscontinuity,
              Player.DISCONTINUITY_REASON_INTERNAL);
      if (hasDiscontinuity) {
        resetRendererPosition(periodPositionUs, /* sampleStreamIsResetToKeyFrame= */ true);
      }

      // Disable pre-warming renderers.
      disableAndResetPrewarmingRenderers();

      boolean[] rendererWasEnabledFlags = new boolean[renderers.length];
      for (int i = 0; i < renderers.length; i++) {
        int enabledRendererCountBeforeDisabling = renderers[i].getEnabledRendererCount();
        rendererWasEnabledFlags[i] = renderers[i].isRendererEnabled();

        renderers[i].maybeDisableOrResetPosition(
            playingPeriodHolder.sampleStreams[i],
            mediaClock,
            rendererPositionUs,
            streamResetFlags[i]);
        if (enabledRendererCountBeforeDisabling - renderers[i].getEnabledRendererCount() > 0) {
          maybeTriggerOnRendererReadyChanged(i, /* allowsPlayback= */ false);
        }
        enabledRendererCount -=
            enabledRendererCountBeforeDisabling - renderers[i].getEnabledRendererCount();
      }
      enableRenderers(rendererWasEnabledFlags, /* startPositionUs= */ rendererPositionUs);
      setAllRenderersToCorrectState(playingPeriodHolder);
    } else {
      // Release and re-prepare/buffer periods after the one whose selection changed.
      queue.removeAfter(periodHolder);
      if (periodHolder.prepared) {
        long loadingPeriodPositionUs =
            max(periodHolder.info.startPositionUs, periodHolder.toPeriodTime(rendererPositionUs));
        if (hasSecondaryRenderers) {
          for (int i = 0; i < renderers.length; i++) {
            if (Objects.equals(queue.getPrewarmingPeriod(i), periodHolder)
                && renderers[i].isPrewarmingPeriod(periodHolder)) {
              // If renderers are enabled early and track reselection is on the enabled-early period
              // then there is a need to disable those renderers. Must be done prior to call to
              // applyTrackSelection.
              // TODO: Only disable pre-warming renderers for those whose streams will be changed by
              // track reselection. Will require allowing partial
              // maybePrewarmRenderersForNextPeriod.
              disableAndResetPrewarmingRenderers();
              break;
            }
          }
        }
        periodHolder.applyTrackSelection(newTrackSelectorResult, loadingPeriodPositionUs, false);
      }
    }
    handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ true);
    if (playbackInfo.playbackState != Player.STATE_ENDED) {
      maybeContinueLoading();
      updatePlaybackPositions();
      handler.sendEmptyMessage(MSG_DO_SOME_WORK);
    }
  }

  private void updateTrackSelectionPlaybackSpeed(float playbackSpeed) {
    MediaPeriodHolder periodHolder = queue.getPlayingPeriod();
    while (periodHolder != null) {
      for (ExoTrackSelection trackSelection : periodHolder.getTrackSelectorResult().selections) {
        if (trackSelection != null) {
          trackSelection.onPlaybackSpeed(playbackSpeed);
        }
      }
      periodHolder = periodHolder.getNext();
    }
  }

  private void notifyTrackSelectionDiscontinuity() {
    MediaPeriodHolder periodHolder = queue.getPlayingPeriod();
    while (periodHolder != null) {
      for (ExoTrackSelection trackSelection : periodHolder.getTrackSelectorResult().selections) {
        if (trackSelection != null) {
          trackSelection.onDiscontinuity();
        }
      }
      periodHolder = periodHolder.getNext();
    }
  }

  private boolean shouldTransitionToReadyState(boolean renderersReadyOrEnded) {
    if (enabledRendererCount == 0) {
      // If there are no enabled renderers, determine whether we're ready based on the timeline.
      return isTimelineReady();
    }
    if (!renderersReadyOrEnded) {
      return false;
    }
    if (!playbackInfo.isLoading) {
      // Renderers are ready and we're not loading. Transition to ready, since the alternative is
      // getting stuck waiting for additional media that's not being loaded.
      return true;
    }
    // Renderers are ready and we're loading. Ask the LoadControl whether to transition.
    MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    long targetLiveOffsetUs =
        shouldUseLivePlaybackSpeedControl(playbackInfo.timeline, playingPeriodHolder.info.id)
            ? livePlaybackSpeedControl.getTargetLiveOffsetUs()
            : C.TIME_UNSET;
    MediaPeriodHolder loadingHolder = queue.getLoadingPeriod();
    boolean isBufferedToEnd = loadingHolder.isFullyBuffered() && loadingHolder.info.isFinal;
    // Ad loader implementations may only load ad media once playback has nearly reached the ad, but
    // it is possible for playback to be stuck buffering waiting for this. Therefore, we start
    // playback regardless of buffered duration if we are waiting for an ad media period to prepare.
    boolean isAdPendingPreparation = loadingHolder.info.id.isAd() && !loadingHolder.prepared;
    if (isBufferedToEnd || isAdPendingPreparation) {
      return true;
    }
    // Get updated buffered duration as it may have changed since the start of the renderer loop.
    long bufferedDurationUs = getTotalBufferedDurationUs(loadingHolder.getBufferedPositionUs());
    return loadControl.shouldStartPlayback(
        new LoadControl.Parameters(
            playerId,
            playbackInfo.timeline,
            playingPeriodHolder.info.id,
            playingPeriodHolder.toPeriodTime(rendererPositionUs),
            bufferedDurationUs,
            mediaClock.getPlaybackParameters().speed,
            playbackInfo.playWhenReady,
            isRebuffering,
            targetLiveOffsetUs,
            lastRebufferRealtimeMs));
  }

  private boolean isTimelineReady() {
    MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    long playingPeriodDurationUs = playingPeriodHolder.info.durationUs;
    return playingPeriodHolder.prepared
        && (playingPeriodDurationUs == C.TIME_UNSET
            || playbackInfo.positionUs < playingPeriodDurationUs
            || !shouldPlayWhenReady());
  }

  private void handleMediaSourceListInfoRefreshed(Timeline timeline, boolean isSourceRefresh)
      throws ExoPlaybackException {
    PositionUpdateForPlaylistChange positionUpdate =
        resolvePositionForPlaylistChange(
            timeline,
            playbackInfo,
            pendingInitialSeekPosition,
            queue,
            repeatMode,
            shuffleModeEnabled,
            isSourceRefresh,
            window,
            period,
            enforceAdPlaybackOnTimelineRefresh);
    MediaPeriodId newPeriodId = positionUpdate.periodId;
    long newPositionUs = positionUpdate.periodPositionUs;
    try {
      if (positionUpdate.endPlayback) {
        if (playbackInfo.playbackState != Player.STATE_IDLE) {
          setState(Player.STATE_ENDED);
        }
        resetInternal(
            /* resetRenderers= */ false,
            /* resetPosition= */ false,
            /* releaseMediaSourceList= */ false,
            /* resetError= */ true);
      }
      for (RendererHolder rendererHolder : renderers) {
        rendererHolder.setTimeline(timeline);
      }
      if (!positionUpdate.periodPositionChanged) {
        // We can keep the current playing period. Update the rest of the queued periods.
        long[] rendererReadingPositionsUs = new long[renderers.length];
        for (int i = 0; i < renderers.length; i++) {
          rendererReadingPositionsUs[i] =
              getRendererReadingPositionUs(queue.getReadingPeriod(i), /* rendererIndex= */ i);
        }
        long[] rendererPrewarmingPositionsUs = new long[renderers.length];
        for (int i = 0; i < renderers.length; i++) {
          rendererPrewarmingPositionsUs[i] =
              getRendererReadingPositionUs(queue.getPrewarmingPeriod(i), /* rendererIndex= */ i);
        }
        boolean keepManualTarget = pendingSmoothSkip != null && smoothSkipIncoming != null
            && timeline.getIndexOfPeriod(smoothSkipIncoming.uid) != C.INDEX_UNSET;
        if (keepManualTarget) {
          for (MediaPeriodHolder holder = queue.getPlayingPeriod(); holder != null; holder = holder.getNext()) {
            holder.info = queue.getUpdatedMediaPeriodInfo(timeline, holder.info);
          }
        }
        @MediaPeriodQueue.UpdatePeriodQueueResult
        int updateQueuedPeriodsResult = keepManualTarget ? 0 :
            queue.updateQueuedPeriods(
                timeline,
                rendererPositionUs,
                rendererReadingPositionsUs,
                rendererPrewarmingPositionsUs);
        if ((updateQueuedPeriodsResult & UPDATE_PERIOD_QUEUE_ALTERED_READING_PERIOD) != 0) {
          seekToCurrentPosition(/* sendDiscontinuity= */ false);
        } else if ((updateQueuedPeriodsResult & UPDATE_PERIOD_QUEUE_ALTERED_PREWARMING_PERIOD)
            != 0) {
          disableAndResetPrewarmingRenderers();
        }
      } else if (!timeline.isEmpty()) {
        // Something changed. Seek to new start position.
        @Nullable MediaPeriodHolder periodHolder = queue.getPlayingPeriod();
        while (periodHolder != null) {
          // Update the new playing media period info if it already exists.
          if (periodHolder.info.id.equals(newPeriodId)) {
            periodHolder.info = queue.getUpdatedMediaPeriodInfo(timeline, periodHolder.info);
          }
          periodHolder = periodHolder.getNext();
        }
        newPositionUs =
            seekToPeriodPosition(newPeriodId, newPositionUs, positionUpdate.forceBufferingState);
      }
    } finally {
      updatePlaybackSpeedSettingsForNewPeriod(
          /* newTimeline= */ timeline,
          newPeriodId,
          /* oldTimeline= */ playbackInfo.timeline,
          /* oldPeriodId= */ playbackInfo.periodId,
          /* positionForTargetOffsetOverrideUs */ positionUpdate.setTargetLiveOffset
              ? newPositionUs
              : C.TIME_UNSET,
          /* forceSetTargetOffsetOverride= */ false);
      if (positionUpdate.periodPositionChanged
          || positionUpdate.requestedContentPositionUs != playbackInfo.requestedContentPositionUs) {
        playbackInfo =
            handlePositionDiscontinuity(
                newPeriodId,
                newPositionUs,
                positionUpdate.requestedContentPositionUs,
                positionUpdate.reportDiscontinuity
                    ? newPositionUs
                    : playbackInfo.discontinuityStartPositionUs,
                positionUpdate.reportDiscontinuity,
                positionUpdate.discontinuityReason);
      }
      resetPendingPauseAtEndOfPeriod();
      resolvePendingMessagePositions(
          /* newTimeline= */ timeline, /* previousTimeline= */ playbackInfo.timeline);
      playbackInfo = playbackInfo.copyWithTimeline(timeline);
      if (!timeline.isEmpty()) {
        // Retain pending seek position only while the timeline is still empty.
        pendingInitialSeekPosition = null;
      }
      handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
      handler.sendEmptyMessage(MSG_DO_SOME_WORK);
    }
  }

  private void updatePlaybackSpeedSettingsForNewPeriod(
      Timeline newTimeline,
      MediaPeriodId newPeriodId,
      Timeline oldTimeline,
      MediaPeriodId oldPeriodId,
      long positionForTargetOffsetOverrideUs,
      boolean forceSetTargetOffsetOverride)
      throws ExoPlaybackException {
    if (!shouldUseLivePlaybackSpeedControl(newTimeline, newPeriodId)) {
      // Live playback speed control is unused for the current period, reset speed to user-defined
      // playback parameters or 1.0 for ad playback.
      PlaybackParameters targetPlaybackParameters =
          newPeriodId.isAd() ? PlaybackParameters.DEFAULT : playbackInfo.playbackParameters;
      if (!mediaClock.getPlaybackParameters().equals(targetPlaybackParameters)) {
        setMediaClockPlaybackParameters(targetPlaybackParameters);
        handlePlaybackParameters(
            playbackInfo.playbackParameters,
            targetPlaybackParameters.speed,
            /* updatePlaybackInfo= */ false,
            /* acknowledgeCommand= */ false);
      }
      return;
    }
    int windowIndex = newTimeline.getPeriodByUid(newPeriodId.periodUid, period).windowIndex;
    newTimeline.getWindow(windowIndex, window);
    livePlaybackSpeedControl.setLiveConfiguration(castNonNull(window.liveConfiguration));
    if (positionForTargetOffsetOverrideUs != C.TIME_UNSET) {
      livePlaybackSpeedControl.setTargetLiveOffsetOverrideUs(
          getLiveOffsetUs(newTimeline, newPeriodId.periodUid, positionForTargetOffsetOverrideUs));
    } else {
      Object windowUid = window.uid;
      @Nullable Object oldWindowUid = null;
      if (!oldTimeline.isEmpty()) {
        int oldWindowIndex = oldTimeline.getPeriodByUid(oldPeriodId.periodUid, period).windowIndex;
        oldWindowUid = oldTimeline.getWindow(oldWindowIndex, window).uid;
      }
      if (!Objects.equals(oldWindowUid, windowUid) || forceSetTargetOffsetOverride) {
        // Reset overridden target live offset to media values if window changes or if seekTo
        // default live position.
        livePlaybackSpeedControl.setTargetLiveOffsetOverrideUs(C.TIME_UNSET);
      }
    }
  }

  private long getRendererReadingPositionUs(
      @Nullable MediaPeriodHolder periodHolder, int rendererIndex) {
    if (periodHolder == null) {
      return 0;
    }
    if (!periodHolder.prepared || !renderers[rendererIndex].isReadingFromPeriod(periodHolder)) {
      return periodHolder.getRendererOffset();
    }
    return renderers[rendererIndex].getReadingPositionUs(periodHolder);
  }

  private void updatePeriods() throws ExoPlaybackException {
    if (playbackInfo.timeline.isEmpty() || !mediaSourceList.isPrepared()) {
      // No periods available.
      return;
    }
    boolean loadingPeriodChanged = maybeUpdateLoadingPeriod();
    if (pendingSmoothSkip != null && !smoothSkipActive) {
      maybeStartSmoothSkip();
      if (pendingSmoothSkip != null && !smoothSkipActive) return;
    }
    if (lmgLiveLease == null && !audioFadeControl.isCrossFadeInProgress()) {
      if (!perStreamMediaProgressionEnabled) {
        maybeUpdatePrewarmingPeriod();
        maybeUpdateReadingPeriod();
        maybeUpdateReadingRenderers();
      } else {
        maybeUpdatePrewarmingPeriods();
        // TODO: b/510217604 - Combine per stream media progression with renderer advancement.
        maybeUpdateReadingPeriods();
        maybeUpdateReadingRenderersPerStream();
      }
    }
    // LMG: original lmg30 order — reading, fade tick, handoff, release, playing.
    maybeUpdateFadeInPeriod();
    maybeUpdateFadeOutPeriod();
    maybeReleaseFadeOutPeriod(/* force= */ false);
    maybeUpdatePlayingPeriod();
    maybeUpdatePreloadPeriods(loadingPeriodChanged);
  }

  private boolean maybeUpdateLoadingPeriod() throws ExoPlaybackException {
    boolean loadingPeriodChanged = false;
    queue.reevaluateBuffer(rendererPositionUs);
    // LMG-fork (crossfade): не грузить новый период во время фейда; до старта — только если в очереди < 2.
    if (pendingSmoothSkip == null && queue.shouldLoadNextMediaPeriod()
        && shouldLoadNextMediaPeriodWithCrossFade()) {
      @Nullable
      MediaPeriodInfo info = queue.getNextMediaPeriodInfo(rendererPositionUs, playbackInfo);
      if (info != null) {
        MediaPeriodHolder mediaPeriodHolder = queue.enqueueNextMediaPeriodHolder(info);
        if (!mediaPeriodHolder.prepareCalled) {
          mediaPeriodHolder.prepare(this, info.startPositionUs);
        } else if (mediaPeriodHolder.prepared) {
          handler.obtainMessage(MSG_PERIOD_PREPARED, mediaPeriodHolder.mediaPeriod).sendToTarget();
        }
        if (queue.getPlayingPeriod() == mediaPeriodHolder) {
          resetRendererPosition(info.startPositionUs, /* sampleStreamIsResetToKeyFrame= */ true);
        }
        handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
        loadingPeriodChanged = true;
      }
    }
    if (shouldContinueLoading) {
      // We should still be loading, except when there is nothing to load or we have fully loaded
      // the current period.
      shouldContinueLoading = isLoadingPossible(queue.getLoadingPeriod());
      updateIsLoading();
    } else {
      maybeContinueLoading();
    }
    return loadingPeriodChanged;
  }

  // =========================================================================================
  // LMG-fork (crossfade): машина состояний Apple, порт 1:1 из ExoPlayerImplInternal.
  // Вызываются из updatePeriods() в порядке Apple. Вариант B (без PlayerTrackSelector):
  // второй аудио-рендерер включаем вручную, свободный индекс выбираем по playing.getRendererIdx().
  // =========================================================================================

  /** ДРАЙВЕР: взвод + тик фейда. Порт Apple maybeUpdateFadeInPeriod. */
  /**
   * Соседние треки одного альбома сводить нельзя: они смонтированы встык (живые
   * записи, сюиты, DJ-миксы), и кроссфейд рвёт задуманный переход. В оригинале эту
   * роль играет areSequentialItems, которому доступны метаданные трека; здесь
   * берём их из MediaItem окна по periodUid.
   */
  /**
   * Параметры свода этого плеера. Раньше жили в статическом холдере, то есть были
   * общими на весь процесс — два плеера в одном приложении делили одни настройки.
   */
  private ExoPlayer.CrossfadeConfiguration crossfadeConfiguration =
      ExoPlayer.CrossfadeConfiguration.DEFAULT;
  @Nullable private LmgAutoMixPlan preparedAutoMixPlan;
  @Nullable private MediaPeriodHolder preparedAutoMixIncoming;
  @Nullable private MediaPeriodHolder prebufferedAutoMixIncoming;
  // Incoming deck is enabled this early: its DRM keys are requested only when it reads the format.
  private static final long AUTOMIX_PREBUFFER_US = 6_000_000L;
  // Outgoing program is armed only after the incoming deck has decoded PCM.
  private boolean autoMixOutgoingArmed;
  @Nullable private LmgAutoMixPlan rejectedAutoMixPlan;
  private long autoMixOriginalEntryUs;
  private long autoMixOriginalOffsetUs;
  private boolean smoothSkipEnabled;
  private boolean smoothSkipActive;
  @Nullable private SeekPosition pendingSmoothSkip;
  @Nullable private MediaPeriodHolder smoothSkipIncoming;
  private long smoothSkipDeadlineMs;

  private void acknowledgeSmoothSkip() {
    if (pendingSmoothSkip != null) {
      playbackInfoUpdate.incrementPendingOperationAcks(/* operationAcks= */ 1);
      pendingSmoothSkip = null;
    }
    smoothSkipIncoming = null;
  }

  private boolean prepareSmoothSkip(SeekPosition seek, MediaPeriodId id, long positionUs)
      throws ExoPlaybackException {
    MediaPeriodHolder playing = queue.getPlayingPeriod();
    if (!smoothSkipEnabled || scrubbingModeEnabled || playing == null || !playing.prepared
        || !shouldPlayWhenReady() || playbackInfo.playbackState != Player.STATE_READY
        || id.isAd() || playing.info.id.isAd() || id.periodUid.equals(playing.uid)
        || playbackInfo.playbackParameters.speed != 1f
        || playbackInfo.playbackParameters.pitch != 1f
        || queue.getLatestReadingPeriod() != playing || !autoMixPcmSupported(playing)
        || !isFadeableMediaType(playing)
        || playing.info.durationUs - playbackInfo.positionUs < 2_000_000L) return false;
    for (int index : new int[] {primaryAudioRendererIndex, secondaryAudioRendererIndex}) {
      if (index < 0 || !(crossfadeRenderers[index] instanceof androidx.media3.exoplayer.audio.LmgAutoMixSink)
          || !((androidx.media3.exoplayer.audio.LmgAutoMixSink) crossfadeRenderers[index]).supportsLmgAutoMix()) return false;
    }
    Timeline timeline = playbackInfo.timeline;
    timeline.getPeriodByUid(playing.uid, period);
    Object outUid = timeline.getWindow(period.windowIndex, window).uid;
    if (window.isLive() || window.isDynamic || window.firstPeriodIndex != window.lastPeriodIndex
        || period.positionInWindowUs != 0) return false;
    timeline.getPeriodByUid(id.periodUid, period);
    Object inUid = timeline.getWindow(period.windowIndex, window).uid;
    LmgAutoMixPlan geometry = new LmgAutoMixPlan(outUid, inUid,
        new double[] {7, 1, positionUs / 1000d, playbackInfo.positionUs / 1000d, 2000, 1,
            playbackInfo.positionUs / 1000d, 0, 0, 0});
    if (!window.isPlaceholder && !geometry.matches(timeline, playing.uid, id.periodUid)) return false;
    pendingSmoothSkip = seek;
    smoothSkipDeadlineMs = clock.elapsedRealtime() + 5000;
    MediaPeriodHolder incoming = playing.getNext();
    if (incoming == null || !incoming.uid.equals(id.periodUid)
        || incoming.info.startPositionUs != positionUs) {
      disableAndResetPrewarmingRenderers();
      queue.removeAfter(playing);
      incoming = queue.enqueueNextMediaPeriodHolder(queue.getMediaPeriodInfo(
          timeline, id, positionUs, positionUs, C.TIME_UNSET));
    } else {
      queue.removeAfter(incoming);
    }
    smoothSkipIncoming = incoming;
    incoming.setRendererOffset(rendererPositionUs - incoming.info.startPositionUs);
    if (!incoming.prepareCalled) incoming.prepare(this, positionUs);
    else if (incoming.prepared) handleLoadingPeriodPrepared(incoming);
    handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
    maybeContinueLoading();
    handler.sendEmptyMessage(MSG_DO_SOME_WORK);
    return true;
  }

  /** Settle the latest request normally if overlap is unavailable; never retry an older seek. */
  private void finishSmoothSkipLoading() throws ExoPlaybackException {
    SeekPosition seek = pendingSmoothSkip;
    if (seek == null) return;
    pendingSmoothSkip = null;
    smoothSkipIncoming = null;
    boolean enabled = smoothSkipEnabled;
    smoothSkipEnabled = false;
    try { seekToInternal(seek); }
    finally { smoothSkipEnabled = enabled; }
  }

  private void maybeStartSmoothSkip() throws ExoPlaybackException {
    MediaPeriodHolder playing = queue.getPlayingPeriod();
    MediaPeriodHolder incoming = smoothSkipIncoming;
    if (playing == null || incoming == null || playing.getNext() != incoming
        || !shouldPlayWhenReady() || playbackInfo.playbackState != Player.STATE_READY
        || clock.elapsedRealtime() >= smoothSkipDeadlineMs
        || playing.info.durationUs - playbackInfo.positionUs < 2_000_000L) {
      finishSmoothSkipLoading();
      return;
    }
    if (!incoming.prepared) return;
    if (!autoMixPcmSupported(incoming) || !isFadeableMediaType(incoming)
        || incoming.info.durationUs - incoming.info.startPositionUs < 2_000_000L) {
      finishSmoothSkipLoading();
      return;
    }
    long bufferedUs = incoming.getBufferedPositionUs();
    if (bufferedUs != C.TIME_END_OF_SOURCE && bufferedUs - incoming.info.startPositionUs < 1_000_000L) return;
    long processedUs = ((androidx.media3.exoplayer.audio.LmgAutoMixSink)
        crossfadeRenderers[playing.getRendererIdx()]).getLmgProcessedPositionUs();
    long leadUs = processedUs == C.TIME_UNSET ? 0 : max(0, processedUs - playbackInfo.positionUs);
    if (playing.info.durationUs - playbackInfo.positionUs < 2_000_000L + leadUs) {
      finishSmoothSkipLoading();
      return;
    }
    playbackInfo.timeline.getPeriodByUid(playing.uid, period);
    Object outUid = playbackInfo.timeline.getWindow(period.windowIndex, window).uid;
    playbackInfo.timeline.getPeriodByUid(incoming.uid, period);
    Object inUid = playbackInfo.timeline.getWindow(period.windowIndex, window).uid;
    LmgAutoMixPlan plan = new LmgAutoMixPlan(outUid, inUid,
        new double[] {7, 1, incoming.info.startPositionUs / 1000d, playbackInfo.positionUs / 1000d,
            2000, 1, (playbackInfo.positionUs + leadUs + 1_000_000L) / 1000d, leadUs / 1000d, 0, 0});
    if (!plan.matches(playbackInfo.timeline, playing.uid, incoming.uid)) {
      finishSmoothSkipLoading();
      return;
    }
    incoming.setRendererOffset(rendererPositionUs + leadUs - incoming.info.startPositionUs);
    audioFadeControl.setAutoMixPlan(plan);
    audioFadeControl.setCrossFadeDurationUs(plan.durationUs);
    if (!audioFadeControl.maybeStartCrossFading(playing, incoming, rendererPositionUs)
        || !updateFadeInPeriodRenderers(incoming)) {
      finishSmoothSkipLoading();
      return;
    }
    audioFadeControl.prepareForCrossFade(playing, incoming);
    smoothSkipActive = true;
    shouldStartCrossFade = true;
    fadeStartedAtMs = clock.elapsedRealtime();
    Log.i(TAG, "SmoothSkip started durationMs=2000 leadUs=" + leadUs);
  }

  @Nullable private LmgAutoMixPlan autoMixFor(MediaPeriodHolder outgoing, @Nullable MediaPeriodHolder incoming) {
    LmgAutoMixPlan plan = crossfadeConfiguration.autoMixPlan;
    if (plan == null || plan.equals(rejectedAutoMixPlan) || incoming == null
        || outgoing.info.id.isAd() || incoming.info.id.isAd()
        || !isFadeableMediaType(outgoing) || !isFadeableMediaType(incoming)
        || playbackInfo.playbackParameters.speed != 1f
        || playbackInfo.playbackParameters.pitch != 1f
        || !plan.matches(playbackInfo.timeline, outgoing.uid, incoming.uid)) return null;
    for (int index : new int[] {primaryAudioRendererIndex, secondaryAudioRendererIndex}) {
      if (index < 0 || !(crossfadeRenderers[index] instanceof androidx.media3.exoplayer.audio.LmgAutoMixSink)
          || !((androidx.media3.exoplayer.audio.LmgAutoMixSink) crossfadeRenderers[index]).supportsLmgAutoMix()) return null;
    }
    return plan;
  }

  private boolean autoMixPcmSupported(MediaPeriodHolder holder) {
    if (!holder.prepared) return false;
    int selected = holder.getSelectedAudioRendererIndex();
    if (selected < 0) return false;
    ExoTrackSelection selection = holder.getTrackSelectorResult().selections[selected];
    if (selection == null) return false;
    Format format = selection.getSelectedFormat();
    return (format.sampleRate == 44100 || format.sampleRate == 48000)
        && format.channelCount >= 1 && format.channelCount <= 2;
  }

  private void clearPreparedAutoMix(boolean rewind) throws ExoPlaybackException {
    MediaPeriodHolder playing = queue.getPlayingPeriod();
    MediaPeriodHolder incoming = preparedAutoMixIncoming;
    if (prebufferedAutoMixIncoming != null) {
      disableRenderer(prebufferedAutoMixIncoming.getRendererIdx());
      prebufferedAutoMixIncoming = null;
      autoMixOutgoingArmed = false;
      for (int i : new int[] {primaryAudioRendererIndex, secondaryAudioRendererIndex}) {
        crossfadeRenderers[i].handleMessage(androidx.media3.exoplayer.audio.LmgAutoMixSink.MESSAGE_TYPE,
            new androidx.media3.exoplayer.audio.LmgAutoMixSink.Update(null, false));
      }
      if (playing != null && incoming != null) inheritAudioRenderer(playing, incoming);
    }
    if (rewind && incoming != null && playing != null && playing.getNext() == incoming
        && queue.getEarliestReadingPeriod() == playing && incoming.prepared) {
      long entry = incoming.mediaPeriod.seekToUs(autoMixOriginalEntryUs);
      incoming.setRendererOffset(autoMixOriginalOffsetUs + autoMixOriginalEntryUs - entry);
      incoming.info = incoming.info.copyWithStartPositionUs(entry, incoming.info.liveStreamStartPositionProjectionUs);
      handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
      maybeContinueLoading();
    }
    preparedAutoMixIncoming = null;
    preparedAutoMixPlan = null;
  }

  private boolean prepareAutoMixIncoming(MediaPeriodHolder outgoing, MediaPeriodHolder incoming,
      LmgAutoMixPlan plan) throws ExoPlaybackException {
    if (preparedAutoMixIncoming == incoming && plan.equals(preparedAutoMixPlan)) return true;
    if (!incoming.prepared || queue.getEarliestReadingPeriod() != outgoing
        || playbackInfo.positionUs > plan.startUs + 500_000L
        || incoming.info.durationUs <= plan.entryUs + 1_000_000L) return false;
    if (!autoMixPcmSupported(outgoing) || !autoMixPcmSupported(incoming)) return false;
    clearPreparedAutoMix(true);
    queue.removeAfter(incoming);
    autoMixOriginalEntryUs = incoming.info.startPositionUs;
    autoMixOriginalOffsetUs = incoming.getRendererOffset();
    preparedAutoMixPlan = plan;
    preparedAutoMixIncoming = incoming;
    long entry = incoming.mediaPeriod.seekToUs(plan.entryUs);
    if (Math.abs(entry - plan.entryUs) > 50_000L) {
      rejectedAutoMixPlan = plan;
      clearPreparedAutoMix(true);
      return false;
    }
    incoming.setRendererOffset(incoming.getRendererOffset() + incoming.info.startPositionUs - entry);
    incoming.info = incoming.info.copyWithStartPositionUs(entry, incoming.info.liveStreamStartPositionProjectionUs);
    handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
    maybeContinueLoading();
    return true;
  }

  private void setCrossfadeConfigurationInternal(
      ExoPlayer.CrossfadeConfiguration crossfadeConfiguration) throws ExoPlaybackException {
    if (pendingSmoothSkip != null || smoothSkipActive) {
      this.crossfadeConfiguration = crossfadeConfiguration;
      return;
    }
    if (!crossfadeConfiguration.isEnabled()) cancelLegacyCrossfade("CONFIG_DISABLED");
    if (!audioFadeControl.isCrossFadeInProgress()
        && !Objects.equals(preparedAutoMixPlan, crossfadeConfiguration.autoMixPlan)) clearPreparedAutoMix(true);
    this.crossfadeConfiguration = crossfadeConfiguration;
    if (!audioFadeControl.isCrossFadeInProgress())
      audioFadeControl.setCrossFadeDurationUs(crossfadeConfiguration.durationUs);
    queue.setCrossfadeEntryOffsetUs(crossfadeConfiguration.entryOffsetUs);
  }

  /** Cancels a legacy two-output fade, preserving the actual current playing period. */
  private void cancelLegacyCrossfade(String reason) throws ExoPlaybackException {
    if (lmgLiveLease != null) return;
    smoothSkipActive = false;
    rejectedAutoMixPlan = crossfadeConfiguration.autoMixPlan;
    if (!audioFadeControl.isCrossFadeInProgress()) {
      clearPreparedAutoMix(true);
      for (int i : new int[] {primaryAudioRendererIndex, secondaryAudioRendererIndex}) {
        if (i >= 0 && crossfadeRenderers[i] instanceof androidx.media3.exoplayer.audio.LmgAutoMixSink) {
          crossfadeRenderers[i].handleMessage(androidx.media3.exoplayer.audio.LmgAutoMixSink.MESSAGE_TYPE,
              new androidx.media3.exoplayer.audio.LmgAutoMixSink.Update(null, false));
        }
      }
      return;
    }
    @Nullable MediaPeriodHolder playing = queue.getPlayingPeriod();
    int survivor = playing == null ? C.INDEX_UNSET : playing.getRendererIdx();
    int outgoing = audioFadeControl.getFadeOutRendererIndex();
    int incoming = audioFadeControl.getFadeInRendererIndex();
    // Stop the discarded stream before restoring gains or releasing any period it reads.
    for (int i : new int[] {outgoing, incoming}) {
      if (i >= 0 && i < renderers.length && i != survivor) disableRenderer(i);
    }
    clearPreparedAutoMix(true);
    if (playing != null) {
      @Nullable MediaPeriodHolder previous = playing.getPrevious();
      if (previous != null) {
        playing.setPrevious(null);
        previous.release();
      } else {
        // The incoming decoder may have consumed data already. Rewind it for normal gapless.
        @Nullable MediaPeriodHolder next = playing.getNext();
        if (next != null && next.prepared && next.getRendererIdx() == incoming) {
          long positionUs = next.mediaPeriod.seekToUs(next.info.startPositionUs);
          next.setRendererOffset(next.getRendererOffset() + next.info.startPositionUs - positionUs);
          next.info = next.info.copyWithStartPositionUs(positionUs, next.info.liveStreamStartPositionProjectionUs);
          inheritAudioRenderer(playing, next);
        }
      }
    }
    audioFadeControl.reset();
    audioFadeControl.restoreFullGain(reason);
    fadeStartedAtMs = C.TIME_UNSET;
    fadePausedAtMs = C.TIME_UNSET;
    shouldStartCrossFade = false;
    shouldDisplayFadeInMetadata = false;
    fadeInOffsetShifted = false;
    rejectedFadeOutPeriod = playing; // Don't immediately re-arm the failed/cancelled pair.
    if (playing != null && survivor >= 0 && survivor < renderers.length
        && renderers[survivor].isRendererEnabled()
        && crossfadeRenderers[survivor].getStream() == playing.sampleStreams[survivor]) {
      // Re-establish the playing clock explicitly; never promote a future/prefetched clock.
      for (int i : new int[] {outgoing, incoming}) {
        if (i >= 0 && i < renderers.length) mediaClock.onRendererDisabled(crossfadeRenderers[i]);
      }
      mediaClock.onRendererEnabled(crossfadeRenderers[survivor]);
      if (shouldPlayWhenReady() && playbackInfo.playbackState == Player.STATE_READY
          && crossfadeRenderers[survivor].getState() == Renderer.STATE_ENABLED) renderers[survivor].start();
    }
    logXfade("xfade CANCEL " + reason + " survivor=" + survivor);
  }

  /** Keep a gapless successor on the current physical audio renderer. */
  private void inheritAudioRenderer(MediaPeriodHolder previous, MediaPeriodHolder next) {
    int owner = previous.getRendererIdx();
    if (owner != C.INDEX_UNSET
        && (owner == primaryAudioRendererIndex || owner == secondaryAudioRendererIndex)
        && next.getSelectedAudioRendererIndex() != C.INDEX_UNSET) {
      next.routeAudioForCrossfade(owner);
    }
  }

  /** Отладочный лог свода: молчит, пока не включён CrossfadeConfig.setDebugLogging. */
  private static void logXfade(String message) {
    if (CrossfadeConfig.isDebugLogging()) {
      Log.e(TAG, message);
    }
  }

  /**
   * Сводить осмысленно только музыку. Подкасты и аудиокниги накладывать друг на
   * друга нельзя — речь превращается в кашу; в оригинале для этого есть проверка
   * типа элемента, у нас она была заглушкой «сводим всё».
   */
  private boolean isFadeableMediaType(@Nullable MediaPeriodHolder holder) {
    if (holder == null) {
      return false;
    }
    @Nullable MediaMetadata metadata = mediaMetadataForPeriod(holder.info.id.periodUid);
    if (metadata == null || metadata.mediaType == null) {
      return true; // тип не заявлен — не мешаем своду
    }
    int mediaType = metadata.mediaType;
    return mediaType == MediaMetadata.MEDIA_TYPE_MUSIC
        || mediaType == MediaMetadata.MEDIA_TYPE_MIXED;
  }

  private boolean areSequentialAlbumTracks(
      @Nullable MediaPeriodHolder outHolder, @Nullable MediaPeriodHolder inHolder) {
    if (outHolder == null || inHolder == null) {
      return false;
    }
    @Nullable MediaMetadata outMeta = mediaMetadataForPeriod(outHolder.info.id.periodUid);
    @Nullable MediaMetadata inMeta = mediaMetadataForPeriod(inHolder.info.id.periodUid);
    if (outMeta == null || inMeta == null) {
      return false;
    }
    if (outMeta.albumTitle == null
        || inMeta.albumTitle == null
        || !outMeta.albumTitle.toString().equals(inMeta.albumTitle.toString())) {
      return false;
    }
    if (!Util.areEqual(outMeta.discNumber, inMeta.discNumber)) {
      return false;
    }
    return outMeta.trackNumber != null
        && inMeta.trackNumber != null
        && inMeta.trackNumber == outMeta.trackNumber + 1;
  }

  @Nullable
  private MediaMetadata mediaMetadataForPeriod(Object periodUid) {
    Timeline timeline = playbackInfo.timeline;
    if (timeline.isEmpty()) {
      return null;
    }
    int periodIndex = timeline.getIndexOfPeriod(periodUid);
    if (periodIndex == C.INDEX_UNSET) {
      return null;
    }
    timeline.getPeriod(periodIndex, period);
    timeline.getWindow(period.windowIndex, window);
    return window.mediaItem.mediaMetadata;
  }

  private void maybeUpdateFadeInPeriod() throws ExoPlaybackException {
    if (lmgLiveLease != null) return; // same-output owner retains these periods
    @Nullable MediaPeriodHolder playing = queue.getPlayingPeriod();
    // Диагностика ДО всех early-return (раз в 2 c): видно, почему фейд не армится.
    long nowDiagMs = clock.elapsedRealtime();
    if (nowDiagMs - lastFadeDiagLogMs > 2000) {
      lastFadeDiagLogMs = nowDiagMs;
      logXfade(
          "xfade DIAG: enabled="
              + audioFadeControl.isCrossFadeEnabled()
              + " state="
              + audioFadeControl.getCrossFadeState()
              + " inProgress="
              + audioFadeControl.isCrossFadeInProgress()
              + " playing="
              + (playing != null)
              + " next="
              + (playing != null && playing.getNext() != null)
              + " durUs="
              + (playing != null ? playing.info.durationUs : -1L)
              + " posUs="
              + playbackInfo.positionUs
              + " secAudio="
              + secondaryAudioRendererIndex);
    }
    // Свод делаем ТОЛЬКО по рецепту модели (как оффлайн-движок: нет плана —
    // обычное переключение). Фиксированного фолбэка на N секунд нет.
    if (playing == null
        || !audioFadeControl.isCrossFadeEnabled()
        || (!crossfadeConfiguration.isEnabled() && !smoothSkipActive)) {
      return;
    }
    if (rejectedFadeOutPeriod != playing) rejectedFadeOutPeriod = null;
    // Fade deadlines and envelopes do not run while paused, suppressed or buffering.
    if (!shouldPlayWhenReady() || playbackInfo.playbackState != Player.STATE_READY
        || fadePausedAtMs != C.TIME_UNSET) return;
    // WATCHDOG: страховка от «музыка встала». Если фейд идёт дольше, чем
    // длительность + 3 c, значит что-то пошло не так (B молчит, часы встали и
    // т.п.) — принудительно сбрасываем фейд, снимаем гейты и возвращаем полную
    // громкость. Хуже кроссфейда только тишина.
    if (audioFadeControl.isCrossFadeInProgress()) {
      long fadeLimitMs = audioFadeControl.getCrossFadeDurationUs() / 1000L + 3000L;
      if (fadeStartedAtMs != C.TIME_UNSET && clock.elapsedRealtime() - fadeStartedAtMs > fadeLimitMs) {
        Log.e(TAG, "xfade WATCHDOG: fade stuck > " + fadeLimitMs + "ms → force reset");
        cancelLegacyCrossfade("WATCHDOG");
        return;
      }
    } else {
      fadeStartedAtMs = C.TIME_UNSET;
      // §6: вне свода приглушённых дек быть не может. Если есть — чиним и пишем.
      if (audioFadeControl.hasDuckedRenderer()) {
        audioFadeControl.restoreFullGain("IDLE_DUCKED");
      }
    }
    audioFadeControl.maybeDoFadeOut(playing, rendererPositionUs);
    if (!audioFadeControl.isCrossFadeInProgress()) {
      // next!=null guard добавлен для nullness (canFadeBetweenPeriods(x,null) и так вернёт false —
      // семантика Apple сохранена); prepareForCrossFade принимает @NonNull.
      @Nullable MediaPeriodHolder next = playing.getNext();
      // media3-адаптация (MANUAL без композера): позиционный гейт арма — взводим фейд
      // только когда до конца A осталось <= длительности фейда. У Apple тайминг задаёт
      // нативный композер (окно = последние d секунд); у нас его нет, поэтому арм по
      // позиции, иначе второй рендерер стартует слишком рано (B без перекрытия/раньше).
      // Рецепт модели применяем ДО расчёта окна арма: длительность свода и кривая
      // приходят на каждую пару треков отдельно (AutoMix), поэтому читаем их здесь,
      // а не один раз в конструкторе.
      if (audioFadeControl.getCrossFadeDurationUs() != crossfadeConfiguration.durationUs) {
        audioFadeControl.setCrossFadeDurationUs(crossfadeConfiguration.durationUs);
      }
      applyRecipeCurveIfAny();
      @Nullable LmgAutoMixPlan autoMix = autoMixFor(playing, next);
      if (!Objects.equals(autoMix, preparedAutoMixPlan)) clearPreparedAutoMix(true);
      boolean autoMixPrepared = autoMix != null && next != null
          && prepareAutoMixIncoming(playing, next, autoMix);
      if (autoMixPrepared && prebufferedAutoMixIncoming == null
          && playbackInfo.positionUs >= autoMix.startUs - AUTOMIX_PREBUFFER_US
          && updateFadeInPeriodRenderers(next, /* start= */ false)) {
        prebufferedAutoMixIncoming = next;
        autoMixOutgoingArmed = false;
        crossfadeRenderers[next.getRendererIdx()].handleMessage(
            androidx.media3.exoplayer.audio.LmgAutoMixSink.MESSAGE_TYPE,
            new androidx.media3.exoplayer.audio.LmgAutoMixSink.Update(autoMix, true));
      }
      // Arm A only when B already holds decoded PCM (keys obtained) and A has not processed the cue.
      if (autoMixPrepared && !autoMixOutgoingArmed && prebufferedAutoMixIncoming == next
          && crossfadeRenderers[next.getRendererIdx()].isReady()) {
        Renderer out = crossfadeRenderers[playing.getRendererIdx()];
        long processedUs = ((androidx.media3.exoplayer.audio.LmgAutoMixSink) out).getLmgProcessedPositionUs();
        if (processedUs != C.TIME_UNSET && processedUs < autoMix.startUs) {
          out.handleMessage(androidx.media3.exoplayer.audio.LmgAutoMixSink.MESSAGE_TYPE,
              new androidx.media3.exoplayer.audio.LmgAutoMixSink.Update(autoMix, false));
          autoMixOutgoingArmed = true;
        }
      }
      if (autoMix != null && (autoMix.equals(rejectedAutoMixPlan)
          || (!autoMixOutgoingArmed && playbackInfo.positionUs > autoMix.startUs + 500_000L))) {
        rejectedAutoMixPlan = autoMix;
        clearPreparedAutoMix(true);
        Log.i(TAG, "AutoMix fallback: entry not ready before cue");
        autoMix = null;
      }
      long durationUs = playing.info.durationUs;
      long fadeUs = audioFadeControl.getCrossFadeDurationUs();
      boolean nearEnd =
          fadeUs > 0 && durationUs != C.TIME_UNSET && (durationUs - playbackInfo.positionUs) <= fadeUs;
      if (autoMix != null) {
        long buffered = next.mediaPeriod.getBufferedPositionUs();
        nearEnd = autoMixOutgoingArmed && playbackInfo.positionUs >= autoMix.startUs
            && (buffered == C.TIME_END_OF_SOURCE || buffered >= autoMix.entryUs + 1_000_000L);
      }
      if (nearEnd && autoMix == null && next != null && areSequentialAlbumTracks(playing, next)) {
        logXfade("xfade SKIP: соседние треки альбома — переход встык");
      }
      if (nearEnd && next != null && (!isFadeableMediaType(playing) || !isFadeableMediaType(next))) {
        logXfade("xfade SKIP: не музыка (подкаст/аудиокнига) — свод не делаем");
      }
      audioFadeControl.setAutoMixPlan(nearEnd ? autoMix : null);
      if (nearEnd && autoMix != null) audioFadeControl.setCrossFadeDurationUs(autoMix.durationUs);
      if (nearEnd
          && playing != rejectedFadeOutPeriod
          && next != null
          && (autoMix != null || !areSequentialAlbumTracks(playing, next))
          && isFadeableMediaType(playing)
          && isFadeableMediaType(next)
          && audioFadeControl.canFadeBetweenPeriods(playing, next)
          && audioFadeControl.maybeStartCrossFading(playing, next, rendererPositionUs)) {
        logXfade(
            "xfade ARM: remainingUs="
                + (durationUs - playbackInfo.positionUs)
                + " playingIdx="
                + playing.getRendererIdx()
                + " nextPrepared="
                + next.prepared);
        // Взводим фейд ТОЛЬКО если второй рендерер реально включился на аудио B.
        // Иначе (B не renderable — sampleStreams пусты и т.п.) откат: reset →
        // isCrossFadeInProgress=false → плеер продолжит обычный gapless, НЕ виснет.
        if (updateFadeInPeriodRenderers(next)) {
          shouldStartCrossFade = true;
          fadeStartedAtMs = clock.elapsedRealtime(); // watchdog
          audioFadeControl.setAutoMixPlan(autoMix);
          audioFadeControl.prepareForCrossFade(playing, next, prebufferedAutoMixIncoming == next);
          prebufferedAutoMixIncoming = null;
          autoMixOutgoingArmed = false;
        } else {
          logXfade("xfade ARM ROLLBACK: fadeIn renderer not enabled → gapless");
          rejectedFadeOutPeriod = playing;
          audioFadeControl.reset();
          clearPreparedAutoMix(true);
          audioFadeControl.restoreFullGain("ARM_ROLLBACK");
        }
      }
      return;
    }
    // ВАЖНО: после точки пересечения playing УЖЕ переключён на входящий трек.
    // В MANUAL фаза считается по уровням и может откатиться в FADE_OUT — тогда
    // ветка ниже вызвала бы doCrossFade(playing=B, next=C), то есть глушила бы
    // ТОЛЬКО ЧТО НАЧАВШИЙСЯ трек B (симптом: «в начале песни всё затихает,
    // музыка немая»). shouldDisplayFadeInMetadata взводится ровно в момент
    // продвижения, поэтому после него всегда идём по ветке FADE_IN.
    if (audioFadeControl.getCrossFadePhase() == AudioFadeControl.FadePhase.FADE_OUT
        && !shouldDisplayFadeInMetadata) {
      @Nullable MediaPeriodHolder next = playing.getNext();
      if (next != null) {
        audioFadeControl.doCrossFade(playing, next, rendererPositionUs);
      }
    } else if (shouldDisplayFadeInMetadata
        || audioFadeControl.getCrossFadePhase() == AudioFadeControl.FadePhase.FADE_IN) {
      @Nullable MediaPeriodHolder prev = playing.getPrevious(); // защитный null-check
      if (prev != null) {
        audioFadeControl.doCrossFade(prev, playing, rendererPositionUs);
      }
    }
  }

  /** Продвижение playing в точке пересечения (без release уходящего). Порт Apple maybeUpdateFadeOutPeriod. */
  private void maybeUpdateFadeOutPeriod() throws ExoPlaybackException {
    if (lmgLiveLease != null) return; // same-output owner retains these periods
    if (!shouldAdvanceFadeInPeriod()) {
      return;
    }
    if (smoothSkipActive) acknowledgeSmoothSkip();
    MediaPeriodHolder oldPlaying = checkNotNull(queue.getPlayingPeriod()); // A
    MediaPeriodHolder newPlaying =
        checkNotNull(queue.advancePlayingPeriodWithoutReleasing()); // B (A остаётся как B.previous)
    // Google 1.11 tracks stream ownership per renderer. Only the two audio decks
    // overlap; metadata/text and other renderers must follow the new playing item.
    TrackSelectorResult newTracks = newPlaying.getTrackSelectorResult();
    for (int i = 0; i < renderers.length; i++) {
      if (i == oldPlaying.getRendererIdx() || i == newPlaying.getRendererIdx()) {
        continue;
      }
      boolean wasEnabled = renderers[i].isRendererEnabled();
      disableRenderer(i);
      if (newTracks.isRendererEnabled(i)) {
        enableRenderer(newPlaying, i, wasEnabled, newPlaying.getStartPositionRendererTime());
      }
    }
    setAllRenderersToCorrectState(newPlaying);
    updatePlayingPeriodRenderers(oldPlaying, /* disableOldRenderers= */ false);
    resetPendingPauseAtEndOfPeriod();
    updatePlaybackSpeedSettingsForNewPeriod(
        playbackInfo.timeline, newPlaying.info.id, playbackInfo.timeline, oldPlaying.info.id,
        C.TIME_UNSET, /* forceSetTargetOffsetOverride= */ false);
    // playbackInfo/позиция/метадата → B. handlePositionDiscontinuity сам обновляет track info
    // из нового playing (media3-эквивалент Apple copyWithNewPosition + copyWithTrackInfo).
    playbackInfo =
        handlePositionDiscontinuity(
            newPlaying.info.id,
            newPlaying.info.startPositionUs,
            newPlaying.info.requestedContentPositionUs,
            /* discontinuityStartPositionUs= */ newPlaying.info.startPositionUs,
            // ВСЕГДА true: смена media item обязана сопровождаться discontinuity, иначе
            // ExoPlayerImpl.evaluateMediaItemTransitionReason бросает IllegalStateException
            // («A change in window uid must be justified») — краш на хендоффе фейда.
            // Apple тоже репортит discontinuity всегда (менялся лишь код причины).
            /* reportDiscontinuity= */ !smoothSkipActive,
            smoothSkipActive ? Player.DISCONTINUITY_REASON_SEEK : Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
    updatePlaybackPositions();
    maybeNotifyPlaybackInfoChanged(/* messageNumber= */ -1);
  }

  /**
   * LMG-fork: применяет кривую свода из рецепта модели (transitionType). Вне
   * диапазона — оставляем дефолт Apple (fade-in LOGARITHMIC / fade-out EXPONENTIAL).
   */
  private void applyRecipeCurveIfAny() {
    int type = crossfadeConfiguration.curveType;
    // ВАЖНО: transitionType модели — это СЕМАНТИКА перехода (0=smooth, 1=energy,
    // 2=beat_match, 3=hard_cut, 4=filter_sweep, 5=echo_out), а НЕ индекс кривой
    // громкости. Поэтому мапим осмысленно, а не values()[type]:
    //   smooth      → CONSTANT_POWER (equal-power, самый ровный свод)
    //   energy      → EXPONENTIAL (уходящий держится дольше, входящий врывается)
    //   beat_match  → LINEAR (ровный, чтобы не плыл ритм)
    //   hard_cut / filter_sweep / echo_out — это не кривые громкости
    //     (резкий стык / эффекты), их отрабатывает не фейд → оставляем дефолт Apple.
    @Nullable AudioFadeControl.FadeEffectType curve;
    switch (type) {
      case 0:
        curve = AudioFadeControl.FadeEffectType.CONSTANT_POWER;
        break;
      case 1:
        curve = AudioFadeControl.FadeEffectType.EXPONENTIAL;
        break;
      case 2:
        curve = AudioFadeControl.FadeEffectType.LINEAR;
        break;
      default:
        curve = null;
        break;
    }
    if (curve == null) {
      return; // дефолт: логарифм на вход, экспонента на выход (см. PlayerAudioFadeControl)
    }
    long durationUs = audioFadeControl.getCrossFadeDurationUs();
    // Метод зовётся на каждом тике doSomeWork до арма свода. Пересобираем транзишены
    // только при фактическом расхождении, иначе это две аллокации плюс перерасчёт
    // троттлинга несколько раз в секунду на playback-потоке. Сверяемся с реальным
    // состоянием фейд-контроля, а не с кэшем: reset() возвращает кривые к дефолту,
    // и кэш бы рассинхронился.
    if (audioFadeControl.getFadeEffectType(AudioFadeControl.FadeType.FADE_IN) == curve
        && audioFadeControl.getFadeEffectType(AudioFadeControl.FadeType.FADE_OUT) == curve
        && audioFadeControl.getFadeDurationUs(AudioFadeControl.FadeType.FADE_IN) == durationUs) {
      return;
    }
    audioFadeControl.setFadeAudioEffect(
        AudioFadeControl.FadeType.FADE_IN,
        new AudioFadeControl.AudioFadeTransition(curve, 0L, durationUs));
    audioFadeControl.setFadeAudioEffect(
        AudioFadeControl.FadeType.FADE_OUT,
        new AudioFadeControl.AudioFadeTransition(curve, 0L, durationUs));
  }

  /** Release the outgoing deck only after overlap completes. */
  private void maybeReleaseFadeOutPeriod(boolean force) throws ExoPlaybackException {
    if (lmgLiveLease != null) return; // same-output owner retains these periods
    if (!shouldReleaseFadeOutPeriod(force)) {
      return;
    }
    shouldDisplayFadeInMetadata = false;
    shouldStartCrossFade = false;
    MediaPeriodHolder playing = checkNotNull(queue.getPlayingPeriod()); // B
    MediaPeriodHolder previous = checkNotNull(playing.getPrevious()); // A (fade-out)
    // [Вариант B — адаптация против спеки §5.5] Apple глушит рендерер по playing.trackSel
    // (там PlayerTrackSelector включает secondary для B). У нас trackSel B включает primary,
    // поэтому глушим ЯВНО рендерер уходящего периода previous.getRendererIdx(), а B доигрывает
    // на своём playing.getRendererIdx().
    int outgoingIdx = previous.getRendererIdx();
    int playingIdx = playing.getRendererIdx();
    // LMG-fork (crossfade): уходящий период освобождён — рвём back-link, иначе
    // ветка doCrossFade(playing.getPrevious(), ...) могла бы выставить уровни на
    // released-период, а живой holder держал бы его буферы.
    if (outgoingIdx != C.INDEX_UNSET
        && outgoingIdx != playingIdx
        && (crossfadeRenderers[outgoingIdx].getState() != Renderer.STATE_DISABLED)) {
      disableRenderer(outgoingIdx);
    }
    playing.setPrevious(null);
    previous.release();
    smoothSkipActive = false;
    clearPreparedAutoMix(false);
    audioFadeControl.reset();
    audioFadeControl.restoreFullGain("DONE"); // §6: выживший рендерер всегда на 1.0
    fadeStartedAtMs = C.TIME_UNSET;
    fadePausedAtMs = C.TIME_UNSET;
    fadeInOffsetShifted = false;
  }

  /**
   * Включает второй аудио-рендерер под аудио входящего периода. Порт Apple
   * updateFadeInPeriodRenderers (Вариант B — ручное включение, свободный индекс детерминированно).
   */
  private boolean updateFadeInPeriodRenderers(@Nullable MediaPeriodHolder fadeInHolder)
      throws ExoPlaybackException {
    return updateFadeInPeriodRenderers(fadeInHolder, /* start= */ true);
  }

  private boolean updateFadeInPeriodRenderers(@Nullable MediaPeriodHolder fadeInHolder, boolean start)
      throws ExoPlaybackException {
    @Nullable MediaPeriodHolder playing = queue.getPlayingPeriod();
    if (playing == null || fadeInHolder == null || fadeInHolder == playing) {
      logXfade("xfade: updateFadeInPeriodRenderers FAIL playing/fadeIn null/same");
      return false;
    }
    if (primaryAudioRendererIndex == C.INDEX_UNSET
        || secondaryAudioRendererIndex == C.INDEX_UNSET) {
      logXfade("xfade: FAIL no two audio renderers");
      return false;
    }
    // Свободный аудио-рендерер = не тот, на котором играет уходящий playing (чередование).
    int currentIdx = playing.getRendererIdx();
    if (currentIdx != primaryAudioRendererIndex && currentIdx != secondaryAudioRendererIndex) {
      return false;
    }
    int freeIdx =
        (currentIdx == primaryAudioRendererIndex)
            ? secondaryAudioRendererIndex
            : primaryAudioRendererIndex;
    // Аудио fadeIn-периода лежит на его primaryAudioRendererIndex в его же TrackSelectorResult.
    int sourceAudioIdx = fadeInHolder.getSelectedAudioRendererIndex();
    if (sourceAudioIdx == C.INDEX_UNSET) {
      return false;
    }
    TrackSelectorResult tsr = fadeInHolder.getTrackSelectorResult();
    @Nullable SampleStream audioStream = fadeInHolder.sampleStreams[sourceAudioIdx];
    @Nullable RendererConfiguration config = tsr.rendererConfigurations[sourceAudioIdx];
    @Nullable ExoTrackSelection selection = tsr.selections[sourceAudioIdx];
    if (audioStream == null || config == null || selection == null) {
      logXfade(
          "xfade: FAIL fadeIn not renderable — stream="
              + (audioStream != null)
              + " config="
              + (config != null)
              + " sel="
              + (selection != null)
              + " prepared="
              + fadeInHolder.prepared
              + " freeIdx="
              + freeIdx);
      return false;
    }
    // NB: rendererOffset периода B НЕ трогаем (Apple тоже не трогает — проверено
    // по декомпиляции). Звук идёт не от офсета: у каждого аудио-рендерера свой
    // AudioSink/AudioTrack, аудио-тракт не гейтит буферы по renderer-позиции, а
    // doSomeWork рендерит все включённые рендереры. Ручной сдвиг офсета ломал бы
    // расчёт следующих периодов и bufferedDuration.
    // Never attach an incoming stream already consumed by normal gapless reading.
    if (queue.getEarliestReadingPeriod() != playing
        || crossfadeRenderers[currentIdx].getStream() != playing.sampleStreams[currentIdx]
        || crossfadeRenderers[currentIdx].getStream() == audioStream) {
      return false;
    }
    RendererHolder free = renderers[freeIdx];
    if (prebufferedAutoMixIncoming == fadeInHolder
        && crossfadeRenderers[freeIdx].getStream() == audioStream) {
      if (start && shouldPlayWhenReady() && playbackInfo.playbackState == Player.STATE_READY) free.start();
      return true;
    }
    if (free.getEnabledRendererCount() != 0 || free.hasSecondary()) {
      return false;
    }
    free.reset();
    fadeInHolder.routeAudioForCrossfade(freeIdx);
    enabledRendererCount++;
    free.enable(
        config,
        selection,
        audioStream,
        rendererPositionUs,
        /* joining= */ false,
        /* mayRenderStartOfStream= */ true,
        fadeInHolder.getStartPositionRendererTime(),
        fadeInHolder.getRendererOffset(),
        fadeInHolder.info.id,
        mediaClock);
    free.handleMessage(
        Renderer.MSG_SET_WAKEUP_LISTENER,
        new Renderer.WakeupListener() {
          @Override
          public void onSleep() {
            requestForRendererSleep = true;
          }

          @Override
          public void onWakeup() {
            if (isDynamicSchedulingEnabled() || offloadSchedulingEnabled) {
              handler.sendEmptyMessage(MSG_DO_SOME_WORK);
            }
          }
        },
        fadeInHolder);
    if (start && shouldPlayWhenReady() && playbackInfo.playbackState == Player.STATE_READY) {
      free.start();
    }
    logXfade(
        "xfade: fadeIn renderer ENABLED freeIdx="
            + freeIdx
            + " state="
            + crossfadeRenderers[freeIdx].getState());
    return true;
  }

  /**
   * Переключает master audio-clock со старого playing-рендерера на новый. Порт Apple
   * updatePlayingPeriodRenderers (Вариант B — по getRendererIdx(), без trackSel-роутинга).
   */
  private void updatePlayingPeriodRenderers(
      @Nullable MediaPeriodHolder oldPlayingHolder, boolean disableOldRenderers)
      throws ExoPlaybackException {
    @Nullable MediaPeriodHolder newPlaying = queue.getPlayingPeriod();
    if (newPlaying == null || oldPlayingHolder == newPlaying) {
      return;
    }
    int oldIdx = oldPlayingHolder == null ? C.INDEX_UNSET : oldPlayingHolder.getRendererIdx();
    int newIdx = newPlaying.getRendererIdx();
    // 1) отцепить master-clock от старого playing-рендерера (A).
    if (oldIdx != C.INDEX_UNSET && oldIdx != newIdx && (crossfadeRenderers[oldIdx].getState() != Renderer.STATE_DISABLED)) {
      if (disableOldRenderers) {
        disableRenderer(oldIdx);
      } else {
        mediaClock.onRendererDisabled(crossfadeRenderers[oldIdx]); // A играет дальше, часы уходят на B
      }
    }
    // 2) прицепить master-clock к новому playing-рендереру (B); B уже включён в updateFadeInPeriodRenderers.
    if (newIdx != C.INDEX_UNSET && (crossfadeRenderers[newIdx].getState() != Renderer.STATE_DISABLED)) {
      mediaClock.onRendererEnabled(crossfadeRenderers[newIdx]);
    }
    // NB: Apple copyWithTrackInfo здесь опущен — track info нового playing обновит
    // handlePositionDiscontinuity в maybeUpdateFadeOutPeriod (media3-адаптация).
  }

  /** Порт Apple shouldAdvanceFadeInPeriod (одноразовый триггер продвижения playing). */
  private boolean shouldAdvanceFadeInPeriod() {
    if (!shouldPlayWhenReady()
        || !audioFadeControl.isCrossFadeEnabled()
        || !audioFadeControl.isCrossFadeInProgress()) {
      return false;
    }
    @Nullable MediaPeriodHolder playing = queue.getPlayingPeriod();
    if (playing == null || playing.getNext() == null) {
      return false;
    }
    if (shouldDisplayFadeInMetadata) {
      return false;
    }
    AudioFadeControl.FadePhase phase = audioFadeControl.getCrossFadePhase();
    if (phase != AudioFadeControl.FadePhase.FADE_IN && phase != AudioFadeControl.FadePhase.COMPLETED) {
      return false;
    }
    shouldDisplayFadeInMetadata = true; // взвод флага в «should»-методе — by design (Apple 1:1)
    return true;
  }

  /** Порт Apple shouldReleaseFadeOutPeriod. */
  private boolean shouldReleaseFadeOutPeriod(boolean force) {
    if (shouldPlayWhenReady()
        && audioFadeControl.isCrossFadeEnabled()
        && audioFadeControl.isCrossFadeInProgress()) {
      @Nullable MediaPeriodHolder playing = queue.getPlayingPeriod();
      if (playing != null && playing.getPrevious() != null && shouldDisplayFadeInMetadata) {
        return force || audioFadeControl.getCrossFadePhase() == AudioFadeControl.FadePhase.COMPLETED;
      }
    }
    return false;
  }

  /** Порт Apple shouldLoadNextMediaPeriodWithCrossFade. */
  private boolean shouldLoadNextMediaPeriodWithCrossFade() {
    if (lmgLiveLease != null) return false;
    if (!audioFadeControl.isCrossFadeEnabled()) {
      return true;
    }
    int length = queue.getLength();
    if (!audioFadeControl.isCrossFadeInProgress()) {
      return length < 2; // до старта фейда грузим, только если в очереди < 2
    }
    return false; // во время фейда новый период не грузим
  }

  private void maybeUpdatePrewarmingPeriods() throws ExoPlaybackException {
    if (pendingPauseAtEndOfPeriod
        || !hasSecondaryRenderers
        || isPrewarmingDisabledUntilNextTransition) {
      return;
    }
    for (int i = 0; i < renderers.length; i++) {
      if (!renderers[i].hasSecondary()) {
        continue;
      }
      maybeUpdatePrewarmingPeriod(i);
    }
  }

  private void maybeUpdatePrewarmingPeriod() throws ExoPlaybackException {
    // TODO: Add limit as to not enable waiting renderer too early
    if (pendingPauseAtEndOfPeriod
        || !hasSecondaryRenderers
        || isPrewarmingDisabledUntilNextTransition
        || areRenderersPrewarming()) {
      return;
    }
    @Nullable MediaPeriodHolder prewarmingPeriodHolder = queue.getEarliestPrewarmingPeriod();
    if (prewarmingPeriodHolder == null
        || !Objects.equals(prewarmingPeriodHolder, queue.getEarliestReadingPeriod())
        || prewarmingPeriodHolder.getNext() == null
        || !prewarmingPeriodHolder.getNext().prepared) {
      return;
    }

    // Only start pre-warming if under the threshold to advance the reading period.
    long durationToNextMediaPeriodUs = getDurationToMediaPeriodUs(prewarmingPeriodHolder.getNext());
    if (durationToNextMediaPeriodUs > DURATION_TO_ADVANCE_READING_THRESHOLD_US) {
      return;
    }

    queue.advancePrewarmingPeriod();
    maybePrewarmRenderers();
  }

  private void maybeUpdatePrewarmingPeriod(int index) throws ExoPlaybackException {
    // TODO: Add limit as to not enable waiting renderer too early
    if (renderers[index].isPrewarming()) {
      return;
    }
    @Nullable MediaPeriodHolder prewarmingPeriodHolder = queue.getPrewarmingPeriod(index);
    if (prewarmingPeriodHolder == null
        || !Objects.equals(prewarmingPeriodHolder, queue.getReadingPeriod(index))
        || prewarmingPeriodHolder.getNext() == null
        || !prewarmingPeriodHolder.getNext().prepared) {
      return;
    }

    // Only start pre-warming if under the threshold to advance the reading period.
    long durationToNextMediaPeriodUs = getDurationToMediaPeriodUs(prewarmingPeriodHolder.getNext());
    if (durationToNextMediaPeriodUs > DURATION_TO_ADVANCE_READING_THRESHOLD_US) {
      return;
    }

    queue.advancePrewarmingPeriod(index);
    maybePrewarmRenderer(index);
  }

  private void maybePrewarmRenderers() throws ExoPlaybackException {
    @Nullable MediaPeriodHolder prewarmingPeriod = queue.getEarliestPrewarmingPeriod();
    if (prewarmingPeriod == null) {
      return;
    }
    TrackSelectorResult trackSelectorResult = prewarmingPeriod.getTrackSelectorResult();
    for (int i = 0; i < renderers.length; i++) {
      if (trackSelectorResult.isRendererEnabled(i)
          && renderers[i].hasSecondary()
          && !renderers[i].isPrewarming()) {
        renderers[i].startPrewarming();
        enableRenderer(
            prewarmingPeriod,
            /* rendererIndex= */ i,
            /* wasRendererEnabled= */ false,
            prewarmingPeriod.getStartPositionRendererTime());
      }
    }
    // Handle any media period discontinuities.
    if (areRenderersPrewarming()) {
      prewarmingMediaPeriodDiscontinuity = prewarmingPeriod.mediaPeriod.readDiscontinuity();
      if (!prewarmingPeriod.isFullyBuffered()) {
        // The discontinuity caused the period to not be fully buffered. Continue loading from
        // this period again and discard all other periods we already started loading.
        queue.removeAfter(prewarmingPeriod);
        handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
        maybeContinueLoading();
      }
    }
  }

  private void maybePrewarmRenderer(int index) throws ExoPlaybackException {
    @Nullable MediaPeriodHolder prewarmingPeriod = queue.getPrewarmingPeriod(index);
    if (prewarmingPeriod == null) {
      return;
    }
    TrackSelectorResult trackSelectorResult = prewarmingPeriod.getTrackSelectorResult();
    if (trackSelectorResult.isRendererEnabled(index)
        && renderers[index].hasSecondary()
        && !renderers[index].isPrewarming()) {
      renderers[index].startPrewarming();
      enableRenderer(
          prewarmingPeriod,
          /* rendererIndex= */ index,
          /* wasRendererEnabled= */ false,
          prewarmingPeriod.getStartPositionRendererTime());
    }
  }

  private void maybeUpdateReadingPeriods() throws ExoPlaybackException {
    for (int i = 0; i < renderers.length; i++) {
      maybeUpdateReadingPeriod(i);
    }
  }

  private void maybeUpdateReadingPeriod(int index) throws ExoPlaybackException {
    @Nullable MediaPeriodHolder readingPeriodHolder = queue.getReadingPeriod(index);
    RendererHolder renderer = renderers[index];
    if (readingPeriodHolder == null || !readingPeriodHolder.prepared) {
      return;
    }

    if (readingPeriodHolder.getNext() == null || pendingPauseAtEndOfPeriod) {
      // We don't have a successor to advance the reading period to or we want to let them end
      // intentionally to pause at the end of the period.
      if (readingPeriodHolder.info.isFinal || pendingPauseAtEndOfPeriod) {
        if (renderer.isReadingFromPeriod(readingPeriodHolder)) {
          // Defer setting the stream as final until the renderer has actually consumed the whole
          // stream in case of playlist changes that cause the stream to be no longer final.
          if (renderer.hasReadPeriodToEnd(readingPeriodHolder)) {
            long streamEndPositionUs =
                readingPeriodHolder.info.durationUs != C.TIME_UNSET
                        && readingPeriodHolder.info.durationUs != C.TIME_END_OF_SOURCE
                    ? readingPeriodHolder.getRendererOffset() + readingPeriodHolder.info.durationUs
                    : C.TIME_UNSET;
            renderer.setCurrentStreamFinal(readingPeriodHolder, streamEndPositionUs);
          }
        }
      }
      return;
    }

    if (!isRendererPrewarming(index)
        && !renderer.isReadingFromPeriod(readingPeriodHolder)
        && !haveAllRenderersFinishedReading(readingPeriodHolder)) {
      // If renderer is not reading from current period nor prewarming then don't advance reading
      // period unless all renderers have finished reading from the current period.
      return;
    }

    if (!renderers[index].hasFinishedReadingFromPeriod(readingPeriodHolder)) {
      return;
    }

    if (isRendererPrewarming(index)
        && Objects.equals(queue.getPrewarmingPeriod(index), queue.getReadingPeriod(index))) {
      // Reading period has already advanced to pre-warming period.
      return;
    }

    if (!readingPeriodHolder.getNext().prepared) {
      if (rendererPositionUs < readingPeriodHolder.getNext().getStartPositionRendererTime()) {
        // The successor is not prepared yet and playback hasn't reached the transition point.
        return;
      }
      if (!haveAllRenderersFinishedReading(readingPeriodHolder)) {
        // If next period is not prepared and not all renderers have finished reading current period
        // then don't progress.
        return;
      }
    }

    if (!haveAllRenderersFinishedReading(readingPeriodHolder)
        && !isSafeToAdvancePerStream(readingPeriodHolder)) {
      return;
    }

    if (readingPeriodHolder.getNext().prepared
        && getDurationToMediaPeriodUs(readingPeriodHolder.getNext())
            > DURATION_TO_ADVANCE_READING_THRESHOLD_US) {
      return;
    }

    boolean wasOldReadingPeriodLatest =
        Objects.equals(readingPeriodHolder, queue.getLatestReadingPeriod());
    MediaPeriodHolder oldReadingPeriodHolder = readingPeriodHolder;
    TrackSelectorResult oldTrackSelectorResult = readingPeriodHolder.getTrackSelectorResult();
    readingPeriodHolder = queue.advanceReadingPeriod(index);
    TrackSelectorResult newTrackSelectorResult = readingPeriodHolder.getTrackSelectorResult();

    if (wasOldReadingPeriodLatest) {
      // Only update the playback speed settings if advancing to reading period for its first time.
      updatePlaybackSpeedSettingsForNewPeriod(
          /* newTimeline= */ playbackInfo.timeline,
          /* newPeriodId= */ readingPeriodHolder.info.id,
          /* oldTimeline= */ playbackInfo.timeline,
          /* oldPeriodId= */ oldReadingPeriodHolder.info.id,
          /* positionForTargetOffsetOverrideUs= */ C.TIME_UNSET,
          /* forceSetTargetOffsetOverride= */ false);
    }

    renderer.maybeSetOldStreamToFinal(
        oldTrackSelectorResult,
        newTrackSelectorResult,
        readingPeriodHolder.getStartPositionRendererTime());
  }

  private void maybeUpdateReadingPeriod() throws ExoPlaybackException {
    @Nullable MediaPeriodHolder readingPeriodHolder = queue.getEarliestReadingPeriod();
    if (readingPeriodHolder == null) {
      return;
    }

    if (readingPeriodHolder.getNext() == null || pendingPauseAtEndOfPeriod) {
      // We don't have a successor to advance the reading period to or we want to let them end
      // intentionally to pause at the end of the period.
      if (readingPeriodHolder.info.isFinal || pendingPauseAtEndOfPeriod) {
        for (RendererHolder renderer : renderers) {
          if (!renderer.isReadingFromPeriod(readingPeriodHolder)) {
            continue;
          }
          // Defer setting the stream as final until the renderer has actually consumed the whole
          // stream in case of playlist changes that cause the stream to be no longer final.
          if (renderer.hasReadPeriodToEnd(readingPeriodHolder)) {
            long streamEndPositionUs =
                readingPeriodHolder.info.durationUs != C.TIME_UNSET
                        && readingPeriodHolder.info.durationUs != C.TIME_END_OF_SOURCE
                    ? readingPeriodHolder.getRendererOffset() + readingPeriodHolder.info.durationUs
                    : C.TIME_UNSET;
            renderer.setCurrentStreamFinal(readingPeriodHolder, streamEndPositionUs);
          }
        }
      }
      return;
    }

    if (!haveAllRenderersFinishedReading(queue.getEarliestReadingPeriod())) {
      return;
    }

    if (areRenderersPrewarming()
        && Objects.equals(queue.getEarliestPrewarmingPeriod(), queue.getEarliestReadingPeriod())) {
      // Reading period has already advanced to pre-warming period.
      return;
    }

    if (!readingPeriodHolder.getNext().prepared
        && rendererPositionUs < readingPeriodHolder.getNext().getStartPositionRendererTime()) {
      // The successor is not prepared yet and playback hasn't reached the transition point.
      return;
    }

    if (readingPeriodHolder.getNext().prepared
        && getDurationToMediaPeriodUs(readingPeriodHolder.getNext())
            > DURATION_TO_ADVANCE_READING_THRESHOLD_US) {
      return;
    }

    MediaPeriodHolder oldReadingPeriodHolder = readingPeriodHolder;
    TrackSelectorResult oldTrackSelectorResult = readingPeriodHolder.getTrackSelectorResult();
    readingPeriodHolder = queue.advanceReadingPeriod();
    inheritAudioRenderer(oldReadingPeriodHolder, readingPeriodHolder);
    TrackSelectorResult newTrackSelectorResult = readingPeriodHolder.getTrackSelectorResult();

    updatePlaybackSpeedSettingsForNewPeriod(
        /* newTimeline= */ playbackInfo.timeline,
        /* newPeriodId= */ readingPeriodHolder.info.id,
        /* oldTimeline= */ playbackInfo.timeline,
        /* oldPeriodId= */ oldReadingPeriodHolder.info.id,
        /* positionForTargetOffsetOverrideUs= */ C.TIME_UNSET,
        /* forceSetTargetOffsetOverride= */ false);

    if (readingPeriodHolder.prepared
        && ((hasSecondaryRenderers && prewarmingMediaPeriodDiscontinuity != C.TIME_UNSET)
            || readingPeriodHolder.mediaPeriod.readDiscontinuity() != C.TIME_UNSET)) {
      prewarmingMediaPeriodDiscontinuity = C.TIME_UNSET;
      // The new period starts with a discontinuity, so unless a pre-warming renderer is handling
      // the discontinuity, the renderers will play out all data, then
      // be disabled and re-enabled when they start playing the next period.
      boolean arePrewarmingRenderersHandlingDiscontinuity =
          hasSecondaryRenderers && !isPrewarmingDisabledUntilNextTransition;
      if (arePrewarmingRenderersHandlingDiscontinuity) {
        for (int i = 0; i < renderers.length; i++) {
          if (!newTrackSelectorResult.isRendererEnabled(i)
              || renderers[i].getTrackType() == C.TRACK_TYPE_NONE) {
            continue;
          }
          // TODO: This check should ideally be replaced by a per-stream discontinuity check
          // done by the MediaPeriod itself.
          if (!MimeTypes.allSamplesAreSyncSamples(
                  newTrackSelectorResult.selections[i].getSelectedFormat().sampleMimeType,
                  newTrackSelectorResult.selections[i].getSelectedFormat().codecs)
              && !renderers[i].isPrewarming()) {
            arePrewarmingRenderersHandlingDiscontinuity = false;
            break;
          }
        }
      }
      if (!arePrewarmingRenderersHandlingDiscontinuity) {
        setAllNonPrewarmingRendererStreamsFinal(
            /* streamEndPositionUs= */ readingPeriodHolder.getStartPositionRendererTime());
        if (!readingPeriodHolder.isFullyBuffered()) {
          // The discontinuity caused the period to not be fully buffered. Continue loading from
          // this period again and discard all other periods we already started loading.
          queue.removeAfter(readingPeriodHolder);
          handleLoadingMediaPeriodChanged(/* loadingTrackSelectionChanged= */ false);
          maybeContinueLoading();
        }
        return;
      }
    }

    for (RendererHolder renderer : renderers) {
      renderer.maybeSetOldStreamToFinal(
          oldTrackSelectorResult,
          newTrackSelectorResult,
          readingPeriodHolder.getStartPositionRendererTime());
    }
  }

  private boolean isSafeToAdvancePerStream(MediaPeriodHolder current) {
    MediaPeriodHolder next = checkNotNull(current.getNext());
    if (current.info.id.isAd() != next.info.id.isAd()) {
      return false;
    }

    // Check for live stream boundaries.
    Timeline.Window window = new Timeline.Window();

    int currentWindowIndex =
        playbackInfo.timeline.getPeriodByUid(current.info.id.periodUid, period).windowIndex;
    playbackInfo.timeline.getWindow(currentWindowIndex, window);
    boolean currentIsLive = window.isLive();

    int nextWindowIndex =
        playbackInfo.timeline.getPeriodByUid(next.info.id.periodUid, period).windowIndex;
    playbackInfo.timeline.getWindow(nextWindowIndex, window);
    boolean nextIsLive = window.isLive();

    // Transition involves a live stream; fallback to synchronized reading.
    return !currentIsLive && !nextIsLive;
  }

  private void maybeUpdateReadingRenderers() throws ExoPlaybackException {
    if (lmgLiveLease != null) return; // same-output owner retains these periods
    // LMG-fork (crossfade): во время фейда reading-рендереры не трогаем — иначе
    // replaceStreamsOrDisableRendererForTransition перебьёт второй рендерер.
    if (audioFadeControl.isCrossFadeInProgress()) {
      return;
    }
    @Nullable MediaPeriodHolder readingPeriod = queue.getEarliestReadingPeriod();
    if (readingPeriod == null
        || queue.getPlayingPeriod() == readingPeriod
        || areAllRenderersInCorrectState(readingPeriod)) {
      // Not reading ahead or all renderers updated.
      return;
    }
    boolean allUpdated = updateRenderersForTransition();
    if (allUpdated) {
      // Only if all streams for reading period has all renderers in correct state then its true
      setAllRenderersToCorrectState(queue.getEarliestReadingPeriod());
    }
  }

  private void maybeUpdateReadingRenderersPerStream() throws ExoPlaybackException {
    for (int i = 0; i < renderers.length; i++) {
      @Nullable MediaPeriodHolder readingPeriod = queue.getReadingPeriod(/* index= */ i);
      if (readingPeriod == null
          || Objects.equals(queue.getPlayingPeriod(), readingPeriod)
          || readingPeriod.isRendererInCorrectState(/* index= */ i)) {
        // Not reading ahead or all renderers updated.
        continue;
      }

      if (updateRendererForTransition(i)) {
        // Only if all streams for reading period has all renderers in correct state then its true
        queue.getReadingPeriod(/* index= */ i).setRendererToCorrectState(/* index= */ i);
      }
    }
  }

  private boolean updateRenderersForTransition() throws ExoPlaybackException {
    MediaPeriodHolder readingMediaPeriod = queue.getEarliestReadingPeriod();
    TrackSelectorResult newTrackSelectorResult = readingMediaPeriod.getTrackSelectorResult();
    boolean allUpdated = true;
    for (RendererHolder renderer : renderers) {
      int enabledRendererCountPreTransition = renderer.getEnabledRendererCount();
      int result =
          renderer.replaceStreamsOrDisableRendererForTransition(
              readingMediaPeriod, newTrackSelectorResult, mediaClock);
      if ((result & REPLACE_STREAMS_DISABLE_RENDERERS_DISABLE_OFFLOAD_SCHEDULING) != 0
          && offloadSchedulingEnabled) {
        // Prevent sleeping across offload track transition else position won't get updated.
        // TODO: (b/183635183) Optimize Offload End-Of-Stream: Sleep to just before end of track
        setOffloadSchedulingEnabled(false);
      }
      enabledRendererCount -=
          enabledRendererCountPreTransition - renderer.getEnabledRendererCount();

      boolean completedUpdate = (result & REPLACE_STREAMS_DISABLE_RENDERERS_COMPLETED) != 0;
      allUpdated &= completedUpdate;
    }
    if (allUpdated) {
      for (int i = 0; i < renderers.length; i++) {
        if (newTrackSelectorResult.isRendererEnabled(i)
            && !renderers[i].isReadingFromPeriod(readingMediaPeriod)) {
          enableRenderer(
              readingMediaPeriod,
              /* rendererIndex= */ i,
              /* wasRendererEnabled= */ false,
              readingMediaPeriod.getStartPositionRendererTime());
        }
      }
    }
    return allUpdated;
  }

  private boolean updateRendererForTransition(int index) throws ExoPlaybackException {
    RendererHolder renderer = renderers[index];
    MediaPeriodHolder readingMediaPeriod = queue.getReadingPeriod(index);
    TrackSelectorResult newTrackSelectorResult = readingMediaPeriod.getTrackSelectorResult();

    if (readingMediaPeriod.prepared
        && newTrackSelectorResult.isRendererEnabled(index)
        && renderer.isRendererEnabled()
        && !isRendererPrewarming(index)
        && !renderer.isReadingFromPeriod(readingMediaPeriod)) {
      @SampleStream.Flags int flags = readingMediaPeriod.sampleStreams[index].getFlags();
      if ((flags & FLAG_MAYBE_HAS_PREROLL) != 0) {
        return false;
      } else if ((flags & FLAG_HAS_PREROLL) != 0) {
        renderer.setCurrentStreamFinal(
            /* streamEndPositionUs= */ readingMediaPeriod.getStartPositionRendererTime());
      }
    }

    int enabledRendererCountPreTransition = renderer.getEnabledRendererCount();
    int result =
        renderer.replaceStreamsOrDisableRendererForTransition(
            readingMediaPeriod, newTrackSelectorResult, mediaClock);
    if ((result & REPLACE_STREAMS_DISABLE_RENDERERS_DISABLE_OFFLOAD_SCHEDULING) != 0
        && offloadSchedulingEnabled) {
      // Prevent sleeping across offload track transition else position won't get updated.
      // TODO: (b/183635183) Optimize Offload End-Of-Stream: Sleep to just before end of track
      setOffloadSchedulingEnabled(false);
    }
    enabledRendererCount -= enabledRendererCountPreTransition - renderer.getEnabledRendererCount();

    boolean replaceAndDisableCompleted =
        (result & REPLACE_STREAMS_DISABLE_RENDERERS_COMPLETED) != 0;
    if (replaceAndDisableCompleted) {
      if (newTrackSelectorResult.isRendererEnabled(index)
          && !renderer.isReadingFromPeriod(readingMediaPeriod)) {
        enableRenderer(
            readingMediaPeriod,
            /* rendererIndex= */ index,
            /* wasRendererEnabled= */ false,
            readingMediaPeriod.getStartPositionRendererTime());
      }
    }
    return replaceAndDisableCompleted;
  }

  private void maybeUpdatePreloadPeriods(boolean loadingPeriodChanged) {
    if (preloadConfiguration.targetPreloadDurationUs == C.TIME_UNSET) {
      // Do nothing if preloading disabled.
      return;
    }
    if (loadingPeriodChanged
        || !playbackInfo.timeline.equals(lastPreloadPoolInvalidationTimeline)) {
      // invalidate the pool when the loading period or the timeline changed.
      lastPreloadPoolInvalidationTimeline = playbackInfo.timeline;
      queue.invalidatePreloadPool(playbackInfo.timeline);
    }
    maybeContinuePreloading();
  }

  private void maybeContinuePreloading() {
    queue.maybeUpdatePreloadMediaPeriodHolder();
    MediaPeriodHolder preloading = queue.getPreloadingPeriod();
    if (preloading == null
        || (preloading.prepareCalled && !preloading.prepared)
        || preloading.mediaPeriod.isLoading()
        || !loadControl.shouldContinuePreloading(
            playerId,
            playbackInfo.timeline,
            preloading.info.id,
            preloading.prepared ? preloading.mediaPeriod.getBufferedPositionUs() : 0L)) {
      return;
    }
    if (!preloading.prepareCalled) {
      preloading.prepare(/* callback= */ this, preloading.info.startPositionUs);
    } else {
      preloading.continueLoading(
          new LoadingInfo.Builder()
              .setPlaybackPositionUs(preloading.toPeriodTime(rendererPositionUs))
              .setPlaybackSpeed(mediaClock.getPlaybackParameters().speed)
              .setLastRebufferRealtimeMs(lastRebufferRealtimeMs)
              .build());
    }
  }

  private void maybeUpdatePlayingPeriod() throws ExoPlaybackException {
    if (lmgLiveLease != null) return; // same-output owner retains these periods
    // LMG-fork (crossfade): гейт «во время фейда не продвигаем» перенесён 1:1 в
    // shouldAdvancePlayingPeriod() (модель Apple) — раннего return здесь больше нет.
    boolean advancedPlayingPeriod = false;
    while (shouldAdvancePlayingPeriod()) {
      if (advancedPlayingPeriod) {
        // If we advance more than one period at a time, notify listeners after each update.
        maybeNotifyPlaybackInfoChanged(/* messageNumber= */ -1);
      }
      isPrewarmingDisabledUntilNextTransition = false;
      MediaPeriodHolder newPlayingPeriodHolder = checkNotNull(queue.advancePlayingPeriod());
      rejectedFadeOutPeriod = null;
      shouldStartCrossFade = false; // Apple: сброс флага при штатном продвижении playing
      boolean isCancelledSSAIAdTransition =
          playbackInfo.periodId.periodUid.equals(newPlayingPeriodHolder.info.id.periodUid)
              && playbackInfo.periodId.adGroupIndex == C.INDEX_UNSET
              && newPlayingPeriodHolder.info.id.adGroupIndex == C.INDEX_UNSET
              && playbackInfo.periodId.nextAdGroupIndex
                  != newPlayingPeriodHolder.info.id.nextAdGroupIndex;
      playbackInfo =
          handlePositionDiscontinuity(
              newPlayingPeriodHolder.info.id,
              newPlayingPeriodHolder.info.startPositionUs,
              newPlayingPeriodHolder.info.requestedContentPositionUs,
              /* discontinuityStartPositionUs= */ newPlayingPeriodHolder.info.startPositionUs,
              /* reportDiscontinuity= */ !isCancelledSSAIAdTransition,
              Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
      resetPendingPauseAtEndOfPeriod();
      updatePlaybackPositions();
      for (int i = 0; i < renderers.length; i++) {
        if (isRendererPrewarming(i)
            && Objects.equals(newPlayingPeriodHolder, queue.getPrewarmingPeriod(i))) {
          renderers[i].maybeHandlePrewarmingTransition();
        }
      }
      if (playbackInfo.playbackState == Player.STATE_READY) {
        startRenderers();
      }
      allowRenderersToRenderStartOfStreams();
      advancedPlayingPeriod = true;
    }
  }

  private boolean isReadingAhead() {
    for (int i = 0; i < renderers.length; i++) {
      if (!Objects.equals(queue.getPlayingPeriod(), queue.getReadingPeriod(i))) {
        return true;
      }
    }
    return false;
  }

  private void maybeUpdateOffloadScheduling() {
    // If playing period is audio-only with offload mode preference to enable, then offload
    // scheduling should be enabled.
    if (isReadingAhead()) {
      // Do not enable offload scheduling when starting to process the next media item.
      return;
    }
    @Nullable MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    if (playingPeriodHolder != null) {
      TrackSelectorResult trackSelectorResult = playingPeriodHolder.getTrackSelectorResult();
      boolean isAudioRendererEnabledAndOffloadPreferred = false;
      boolean isAudioOnly = true;
      for (int i = 0; i < renderers.length; i++) {
        if (trackSelectorResult.isRendererEnabled(i)) {
          if (renderers[i].getTrackType() != C.TRACK_TYPE_AUDIO) {
            isAudioOnly = false;
            break;
          }
          if (trackSelectorResult.rendererConfigurations[i].offloadModePreferred
              != OFFLOAD_MODE_DISABLED) {
            isAudioRendererEnabledAndOffloadPreferred = true;
          }
        }
      }
      setOffloadSchedulingEnabled(isAudioRendererEnabledAndOffloadPreferred && isAudioOnly);
    }
  }

  private void allowRenderersToRenderStartOfStreams() {
    MediaPeriodHolder playingHolder = checkNotNull(queue.getPlayingPeriod());
    TrackSelectorResult playingTracks = playingHolder.getTrackSelectorResult();
    for (int i = 0; i < renderers.length; i++) {
      if (!playingTracks.isRendererEnabled(i)) {
        continue;
      }
      renderers[i].enableMayRenderStartOfStream();
    }
  }

  private void resetPendingPauseAtEndOfPeriod() {
    @Nullable MediaPeriodHolder playingPeriod = queue.getPlayingPeriod();
    pendingPauseAtEndOfPeriod =
        playingPeriod != null && playingPeriod.info.isLastInTimelineWindow && pauseAtEndOfWindow;
  }

  private boolean shouldAdvancePlayingPeriod() {
    if (!shouldPlayWhenReady()) {
      return false;
    }
    if (pendingPauseAtEndOfPeriod) {
      return false;
    }
    MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    if (playingPeriodHolder == null) {
      return false;
    }
    MediaPeriodHolder nextPlayingPeriodHolder = playingPeriodHolder.getNext();
    if (audioFadeControl.isCrossFadeInProgress()) {
      return false;
    }
    return nextPlayingPeriodHolder != null
        && rendererPositionUs >= nextPlayingPeriodHolder.getStartPositionRendererTime()
        && areAllRenderersInCorrectState(nextPlayingPeriodHolder);
  }

  private boolean haveAllRenderersFinishedReading(MediaPeriodHolder readingPeriodHolder) {
    if (!readingPeriodHolder.prepared) {
      return false;
    }
    for (RendererHolder renderer : renderers) {
      if (!renderer.hasFinishedReadingFromPeriod(readingPeriodHolder)) {
        return false;
      }
    }
    return true;
  }

  private void setAllNonPrewarmingRendererStreamsFinal(long streamEndPositionUs) {
    for (RendererHolder renderer : renderers) {
      renderer.setAllNonPrewarmingRendererStreamsFinal(streamEndPositionUs);
    }
  }

  private void handlePeriodPrepared(MediaPeriod mediaPeriod) throws ExoPlaybackException {
    if (queue.isLoading(mediaPeriod)) {
      handleLoadingPeriodPrepared(checkNotNull(queue.getLoadingPeriod()));
    } else {
      @Nullable MediaPeriodHolder preloadHolder = queue.getPreloadHolderByMediaPeriod(mediaPeriod);
      if (preloadHolder != null) {
        checkState(!preloadHolder.prepared);
        preloadHolder.handlePrepared(
            mediaClock.getPlaybackParameters().speed,
            playbackInfo.timeline,
            playbackInfo.playWhenReady);
        if (queue.isPreloading(mediaPeriod)) {
          maybeContinuePreloading();
        }
      }
    }
  }

  private void handleLoadingPeriodPrepared(MediaPeriodHolder loadingPeriodHolder)
      throws ExoPlaybackException {
    if (!loadingPeriodHolder.prepared) {
      loadingPeriodHolder.handlePrepared(
          mediaClock.getPlaybackParameters().speed,
          playbackInfo.timeline,
          playbackInfo.playWhenReady);
    }
    updateLoadControlTrackSelection(
        loadingPeriodHolder.info.id,
        loadingPeriodHolder.getTrackGroups(),
        loadingPeriodHolder.getTrackSelectorResult());
    if (loadingPeriodHolder == queue.getPlayingPeriod()) {
      // This is the first prepared period, so update the position and the renderers.
      resetRendererPosition(
          loadingPeriodHolder.info.startPositionUs, /* sampleStreamIsResetToKeyFrame= */ true);
      enableRenderers();
      setAllRenderersToCorrectState(loadingPeriodHolder);
      playbackInfo =
          handlePositionDiscontinuity(
              playbackInfo.periodId,
              loadingPeriodHolder.info.startPositionUs,
              playbackInfo.requestedContentPositionUs,
              loadingPeriodHolder.info.startPositionUs,
              /* reportDiscontinuity= */ false,
              /* ignored */ Player.DISCONTINUITY_REASON_INTERNAL);
    }
    maybeContinueLoading();
  }

  private void handleContinueLoadingRequested(MediaPeriod mediaPeriod) {
    if (queue.isLoading(mediaPeriod)) {
      queue.reevaluateBuffer(rendererPositionUs);
      maybeContinueLoading();
    } else if (queue.isPreloading(mediaPeriod)) {
      maybeContinuePreloading();
    }
  }

  private void handlePlaybackParameters(
      PlaybackParameters playbackParameters, boolean acknowledgeCommand)
      throws ExoPlaybackException {
    handlePlaybackParameters(
        playbackParameters,
        playbackParameters.speed,
        /* updatePlaybackInfo= */ true,
        acknowledgeCommand);
  }

  private void handlePlaybackParameters(
      PlaybackParameters playbackParameters,
      float currentPlaybackSpeed,
      boolean updatePlaybackInfo,
      boolean acknowledgeCommand)
      throws ExoPlaybackException {
    if (updatePlaybackInfo) {
      if (acknowledgeCommand) {
        playbackInfoUpdate.incrementPendingOperationAcks(1);
      }
      playbackInfo = playbackInfo.copyWithPlaybackParameters(playbackParameters);
    }
    updateTrackSelectionPlaybackSpeed(playbackParameters.speed);
    for (RendererHolder rendererHolder : renderers) {
      rendererHolder.setPlaybackSpeed(
          currentPlaybackSpeed, /* targetPlaybackSpeed= */ playbackParameters.speed);
    }
  }

  private void maybeContinueLoading() {
    shouldContinueLoading = shouldContinueLoading();
    if (shouldContinueLoading) {
      MediaPeriodHolder loadingPeriod = checkNotNull(queue.getLoadingPeriod());
      loadingPeriod.continueLoading(
          new LoadingInfo.Builder()
              .setPlaybackPositionUs(loadingPeriod.toPeriodTime(rendererPositionUs))
              .setPlaybackSpeed(mediaClock.getPlaybackParameters().speed)
              .setLastRebufferRealtimeMs(lastRebufferRealtimeMs)
              .build());
    }
    updateIsLoading();
  }

  private boolean shouldContinueLoading() {
    if (!isLoadingPossible(queue.getLoadingPeriod())) {
      return false;
    }
    MediaPeriodHolder loadingPeriodHolder = queue.getLoadingPeriod();
    long bufferedDurationUs =
        getTotalBufferedDurationUs(loadingPeriodHolder.getNextLoadPositionUs());
    long playbackPositionUs =
        loadingPeriodHolder == queue.getPlayingPeriod()
            ? loadingPeriodHolder.toPeriodTime(rendererPositionUs)
            : loadingPeriodHolder.toPeriodTime(rendererPositionUs)
                - loadingPeriodHolder.info.startPositionUs;
    long targetLiveOffsetUs =
        shouldUseLivePlaybackSpeedControl(playbackInfo.timeline, loadingPeriodHolder.info.id)
            ? livePlaybackSpeedControl.getTargetLiveOffsetUs()
            : C.TIME_UNSET;
    LoadControl.Parameters loadParameters =
        new LoadControl.Parameters(
            playerId,
            playbackInfo.timeline,
            loadingPeriodHolder.info.id,
            playbackPositionUs,
            bufferedDurationUs,
            mediaClock.getPlaybackParameters().speed,
            playbackInfo.playWhenReady,
            isRebuffering,
            targetLiveOffsetUs,
            lastRebufferRealtimeMs);
    boolean shouldContinueLoading = loadControl.shouldContinueLoading(loadParameters);
    MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
    if (!shouldContinueLoading
        && playingPeriodHolder.prepared
        && bufferedDurationUs < PLAYBACK_BUFFER_EMPTY_THRESHOLD_US
        && (backBufferDurationUs > 0 || retainBackBufferFromKeyframe)) {
      // LoadControl doesn't want to continue loading despite no buffered data. Clear back buffer
      // and try again in case it's blocked on memory usage of the back buffer.
      playingPeriodHolder.mediaPeriod.discardBuffer(
          playbackInfo.positionUs, /* toKeyframe= */ false);
      shouldContinueLoading = loadControl.shouldContinueLoading(loadParameters);
    }
    return shouldContinueLoading;
  }

  private boolean isLoadingPossible(@Nullable MediaPeriodHolder mediaPeriodHolder) {
    return mediaPeriodHolder != null
        && !mediaPeriodHolder.hasLoadingError()
        && mediaPeriodHolder.getNextLoadPositionUs() != C.TIME_END_OF_SOURCE;
  }

  private void updateIsLoading() {
    MediaPeriodHolder loadingPeriod = queue.getLoadingPeriod();
    boolean isLoading =
        shouldContinueLoading || (loadingPeriod != null && loadingPeriod.mediaPeriod.isLoading());
    if (isLoading != playbackInfo.isLoading) {
      playbackInfo = playbackInfo.copyWithIsLoading(isLoading);
    }
  }

  @CheckResult
  private PlaybackInfo handlePositionDiscontinuity(
      MediaPeriodId mediaPeriodId,
      long positionUs,
      long requestedContentPositionUs,
      long discontinuityStartPositionUs,
      boolean reportDiscontinuity,
      @DiscontinuityReason int discontinuityReason) {
    deliverPendingMessageAtStartPositionRequired =
        deliverPendingMessageAtStartPositionRequired
            || positionUs != playbackInfo.positionUs
            || !mediaPeriodId.equals(playbackInfo.periodId);
    resetPendingPauseAtEndOfPeriod();
    TrackGroupArray trackGroupArray = playbackInfo.trackGroups;
    TrackSelectorResult trackSelectorResult = playbackInfo.trackSelectorResult;
    List<Metadata> staticMetadata = playbackInfo.staticMetadata;
    if (mediaSourceList.isPrepared()) {
      @Nullable MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
      trackGroupArray =
          playingPeriodHolder == null
              ? TrackGroupArray.EMPTY
              : playingPeriodHolder.getTrackGroups();
      trackSelectorResult =
          playingPeriodHolder == null
              ? emptyTrackSelectorResult
              : playingPeriodHolder.getTrackSelectorResult();
      staticMetadata = extractMetadataFromTrackSelectionArray(trackSelectorResult.selections);
      // Ensure the media period queue requested content position matches the new playback info.
      if (playingPeriodHolder != null
          && playingPeriodHolder.info.requestedContentPositionUs != requestedContentPositionUs) {
        playingPeriodHolder.info =
            playingPeriodHolder.info.copyWithRequestedContentPositionUs(requestedContentPositionUs);
      }
      maybeUpdateOffloadScheduling();
    } else if (!mediaPeriodId.equals(playbackInfo.periodId)) {
      // Reset previously kept track info if unprepared and the period changes.
      trackGroupArray = TrackGroupArray.EMPTY;
      trackSelectorResult = emptyTrackSelectorResult;
      staticMetadata = ImmutableList.of();
    }
    if (reportDiscontinuity) {
      playbackInfoUpdate.setPositionDiscontinuity(discontinuityReason);
    }
    return playbackInfo.copyWithNewPosition(
        mediaPeriodId,
        positionUs,
        requestedContentPositionUs,
        discontinuityStartPositionUs,
        getTotalBufferedDurationUs(),
        trackGroupArray,
        trackSelectorResult,
        staticMetadata);
  }

  private ImmutableList<Metadata> extractMetadataFromTrackSelectionArray(
      ExoTrackSelection[] trackSelections) {
    ImmutableList.Builder<Metadata> result = new ImmutableList.Builder<>();
    boolean seenNonEmptyMetadata = false;
    for (ExoTrackSelection trackSelection : trackSelections) {
      if (trackSelection != null) {
        Format format = trackSelection.getFormat(/* index= */ 0);
        if (format.metadata == null) {
          result.add(new Metadata());
        } else {
          result.add(format.metadata);
          seenNonEmptyMetadata = true;
        }
      }
    }
    return seenNonEmptyMetadata ? result.build() : ImmutableList.of();
  }

  private void enableRenderers() throws ExoPlaybackException {
    checkState(!isReadingAhead());
    enableRenderers(
        /* rendererWasEnabledFlags= */ new boolean[renderers.length],
        queue.getEarliestReadingPeriod().getStartPositionRendererTime());
  }

  private void enableRenderers(boolean[] rendererWasEnabledFlags, long startPositionUs)
      throws ExoPlaybackException {
    checkState(!isReadingAhead());
    MediaPeriodHolder readingMediaPeriod = queue.getEarliestReadingPeriod();
    TrackSelectorResult trackSelectorResult = readingMediaPeriod.getTrackSelectorResult();
    // Reset all disabled renderers before enabling any new ones. This makes sure resources released
    // by the disabled renderers will be available to renderers that are being enabled.
    for (int i = 0; i < renderers.length; i++) {
      if (!trackSelectorResult.isRendererEnabled(i)) {
        renderers[i].reset();
      }
    }
    for (int i = 0; i < renderers.length; i++) {
      if (trackSelectorResult.isRendererEnabled(i)
          && !renderers[i].isReadingFromPeriod(readingMediaPeriod)) {
        enableRenderer(
            readingMediaPeriod,
            /* rendererIndex= */ i,
            rendererWasEnabledFlags[i],
            startPositionUs);
      }
    }
  }

  private void enableRenderer(
      MediaPeriodHolder periodHolder,
      int rendererIndex,
      boolean wasRendererEnabled,
      long startPositionUs)
      throws ExoPlaybackException {
    RendererHolder renderer = renderers[rendererIndex];
    if (renderer.isRendererEnabled()) {
      return;
    }
    boolean arePlayingAndReadingTheSamePeriod = periodHolder == queue.getPlayingPeriod();
    TrackSelectorResult trackSelectorResult = periodHolder.getTrackSelectorResult();
    RendererConfiguration rendererConfiguration =
        trackSelectorResult.rendererConfigurations[rendererIndex];
    ExoTrackSelection newSelection = trackSelectorResult.selections[rendererIndex];
    // The renderer needs enabling with its new track selection.
    boolean playing = shouldPlayWhenReady() && playbackInfo.playbackState == Player.STATE_READY;
    // Consider as joining only if the renderer was previously disabled and being enabled on the
    // playing period.
    boolean joining = !wasRendererEnabled && playing;
    // Enable the renderer.
    enabledRendererCount++;
    renderer.enable(
        rendererConfiguration,
        newSelection,
        periodHolder.sampleStreams[rendererIndex],
        rendererPositionUs,
        joining,
        /* mayRenderStartOfStream= */ arePlayingAndReadingTheSamePeriod,
        startPositionUs,
        periodHolder.getRendererOffset(),
        periodHolder.info.id,
        mediaClock);
    renderer.handleMessage(
        Renderer.MSG_SET_WAKEUP_LISTENER,
        new Renderer.WakeupListener() {
          @Override
          public void onSleep() {
            requestForRendererSleep = true;
          }

          @Override
          public void onWakeup() {
            if (isDynamicSchedulingEnabled() || offloadSchedulingEnabled) {
              handler.sendEmptyMessage(MSG_DO_SOME_WORK);
            }
          }
        },
        /* mediaPeriod= */ periodHolder);
    // Start the renderer if playing and the Playing and Reading periods are the same.
    if (playing && arePlayingAndReadingTheSamePeriod) {
      renderer.start();
    }
    // LMG-fork (crossfade), §8в: инициализируем crossFadeRendererIndex playing-периода индексом
    // его аудио-рендерера при штатном enable (reading==playing). Иначе первый freeIdx в
    // updateFadeInPeriodRenderers будет неверным (getRendererIdx() по умолчанию C.INDEX_UNSET).
    if (arePlayingAndReadingTheSamePeriod
        && renderer.getTrackType() == C.TRACK_TYPE_AUDIO) {
      periodHolder.setRendererIdx(rendererIndex);
    }
  }

  private void releaseRenderers() {
    for (int i = 0; i < renderers.length; i++) {
      rendererCapabilities[i].clearListener();
      renderers[i].release();
    }
  }

  private void setAllRenderersToCorrectState(MediaPeriodHolder mediaPeriod) {
    for (int i = 0; i < renderers.length; i++) {
      mediaPeriod.setRendererToCorrectState(i);
    }
  }

  private boolean areAllRenderersInCorrectState(MediaPeriodHolder mediaPeriod) {
    for (int i = 0; i < renderers.length; i++) {
      if (!mediaPeriod.isRendererInCorrectState(i)) {
        return false;
      }
    }
    return true;
  }

  private void handleLoadingMediaPeriodChanged(boolean loadingTrackSelectionChanged) {
    MediaPeriodHolder loadingMediaPeriodHolder = queue.getLoadingPeriod();
    MediaPeriodId loadingMediaPeriodId =
        loadingMediaPeriodHolder == null ? playbackInfo.periodId : loadingMediaPeriodHolder.info.id;
    boolean loadingMediaPeriodChanged =
        !playbackInfo.loadingMediaPeriodId.equals(loadingMediaPeriodId);
    if (loadingMediaPeriodChanged) {
      playbackInfo = playbackInfo.copyWithLoadingMediaPeriodId(loadingMediaPeriodId);
    }
    playbackInfo.bufferedPositionUs =
        loadingMediaPeriodHolder == null
            ? playbackInfo.positionUs
            : loadingMediaPeriodHolder.getBufferedPositionUs();
    playbackInfo.totalBufferedDurationUs = getTotalBufferedDurationUs();
    if ((loadingMediaPeriodChanged || loadingTrackSelectionChanged)
        && loadingMediaPeriodHolder != null
        && loadingMediaPeriodHolder.prepared) {
      updateLoadControlTrackSelection(
          loadingMediaPeriodHolder.info.id,
          loadingMediaPeriodHolder.getTrackGroups(),
          loadingMediaPeriodHolder.getTrackSelectorResult());
    }
  }

  private long getTotalBufferedDurationUs() {
    return getTotalBufferedDurationUs(playbackInfo.bufferedPositionUs);
  }

  private long getTotalBufferedDurationUs(long bufferedPositionInLoadingPeriodUs) {
    MediaPeriodHolder loadingPeriodHolder = queue.getLoadingPeriod();
    if (loadingPeriodHolder == null) {
      return 0;
    }
    long totalBufferedDurationUs =
        bufferedPositionInLoadingPeriodUs - loadingPeriodHolder.toPeriodTime(rendererPositionUs);
    return max(0, totalBufferedDurationUs);
  }

  private long getDurationToMediaPeriodUs(MediaPeriodHolder mediaPeriodHolder) {
    checkState(mediaPeriodHolder.prepared);
    return (long)
        ((mediaPeriodHolder.getStartPositionRendererTime() - rendererPositionUs)
            / mediaClock.getPlaybackParameters().speed);
  }

  private void updateLoadControlTrackSelection(
      MediaPeriodId mediaPeriodId,
      TrackGroupArray trackGroups,
      TrackSelectorResult trackSelectorResult) {
    MediaPeriodHolder loadingPeriodHolder = checkNotNull(queue.getLoadingPeriod());
    long playbackPositionUs =
        loadingPeriodHolder == queue.getPlayingPeriod()
            ? loadingPeriodHolder.toPeriodTime(rendererPositionUs)
            : loadingPeriodHolder.toPeriodTime(rendererPositionUs)
                - loadingPeriodHolder.info.startPositionUs;
    long bufferedDurationUs =
        getTotalBufferedDurationUs(loadingPeriodHolder.getBufferedPositionUs());
    long targetLiveOffsetUs =
        shouldUseLivePlaybackSpeedControl(playbackInfo.timeline, loadingPeriodHolder.info.id)
            ? livePlaybackSpeedControl.getTargetLiveOffsetUs()
            : C.TIME_UNSET;
    loadControl.onTracksSelected(
        new LoadControl.Parameters(
            playerId,
            playbackInfo.timeline,
            mediaPeriodId,
            playbackPositionUs,
            bufferedDurationUs,
            mediaClock.getPlaybackParameters().speed,
            playbackInfo.playWhenReady,
            isRebuffering,
            targetLiveOffsetUs,
            lastRebufferRealtimeMs),
        trackGroups,
        trackSelectorResult.selections);
  }

  private boolean shouldPlayWhenReady() {
    return playbackInfo.playWhenReady
        && playbackInfo.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE;
  }

  private void maybeThrowRendererStreamError(int rendererIndex)
      throws IOException, ExoPlaybackException {
    RendererHolder renderer = renderers[rendererIndex];
    try {
      renderer.maybeThrowStreamError(checkNotNull(queue.getPlayingPeriod()));
    } catch (IOException | RuntimeException e) {
      switch (renderer.getTrackType()) {
        case C.TRACK_TYPE_TEXT:
        case C.TRACK_TYPE_METADATA:
          TrackSelectorResult currentTrackSelectorResult =
              queue.getPlayingPeriod().getTrackSelectorResult();
          Log.e(
              TAG,
              "Disabling track due to error: "
                  + Format.toLogString(
                      currentTrackSelectorResult.selections[rendererIndex].getSelectedFormat()),
              e);

          TrackSelectorResult newTrackSelectorResult =
              new TrackSelectorResult(
                  currentTrackSelectorResult.rendererConfigurations.clone(),
                  currentTrackSelectorResult.selections.clone(),
                  currentTrackSelectorResult.tracks,
                  currentTrackSelectorResult.info);
          newTrackSelectorResult.rendererConfigurations[rendererIndex] = null;
          newTrackSelectorResult.selections[rendererIndex] = null;
          disableRenderer(rendererIndex);
          queue
              .getPlayingPeriod()
              .applyTrackSelection(
                  newTrackSelectorResult,
                  playbackInfo.positionUs,
                  /* forceRecreateStreams= */ false);
          break;
        default:
          throw e;
      }
    }
  }

  private boolean areRenderersPrewarming() {
    if (!hasSecondaryRenderers) {
      return false;
    }
    for (RendererHolder renderer : renderers) {
      if (renderer.isPrewarming()) {
        return true;
      }
    }
    return false;
  }

  private boolean isRendererPrewarming(int index) {
    if (!hasSecondaryRenderers) {
      return false;
    }
    return renderers[index].isPrewarming();
  }

  private boolean isDynamicSchedulingEnabled() {
    return dynamicSchedulingEnabled
        || (scrubbingModeEnabled && scrubbingModeParameters.shouldEnableDynamicScheduling);
  }

  private static PositionUpdateForPlaylistChange resolvePositionForPlaylistChange(
      Timeline timeline,
      PlaybackInfo playbackInfo,
      @Nullable SeekPosition pendingInitialSeekPosition,
      MediaPeriodQueue queue,
      @RepeatMode int repeatMode,
      boolean shuffleModeEnabled,
      boolean isSourceRefresh,
      Timeline.Window window,
      Timeline.Period period,
      boolean enforceAdPlaybackOnTimelineRefresh) {
    if (timeline.isEmpty()) {
      MediaPeriodId newPeriodId = PlaybackInfo.getDummyPeriodForEmptyTimeline();
      boolean periodPositionChanged =
          !newPeriodId.equals(playbackInfo.periodId) || playbackInfo.positionUs != 0;
      boolean reportDiscontinuity =
          periodPositionChanged
              && isSourceRefresh
              && !playbackInfo.timeline.isEmpty()
              && !playbackInfo.timeline.getPeriodByUid(playbackInfo.periodId.periodUid, period)
                  .isPlaceholder;
      return new PositionUpdateForPlaylistChange(
          newPeriodId,
          /* periodPositionUs= */ 0,
          /* requestedContentPositionUs= */ C.TIME_UNSET,
          /* forceBufferingState= */ false,
          /* endPlayback= */ true,
          /* setTargetLiveOffset= */ false,
          /* periodPositionChanged= */ periodPositionChanged,
          /* reportDiscontinuity= */ reportDiscontinuity,
          /* discontinuityReason= */ Player.DISCONTINUITY_REASON_REMOVE);
    }
    MediaPeriodId oldPeriodId = playbackInfo.periodId;
    Object newPeriodUid = oldPeriodId.periodUid;
    boolean isUsingPlaceholderPeriod = isUsingPlaceholderPeriod(playbackInfo, period);
    long oldContentPositionUs =
        playbackInfo.periodId.isAd() || isUsingPlaceholderPeriod
            ? playbackInfo.requestedContentPositionUs
            : playbackInfo.positionUs;
    long newContentPositionUs = oldContentPositionUs;
    int startAtDefaultPositionWindowIndex = C.INDEX_UNSET;
    boolean forceBufferingState = false;
    boolean endPlayback = false;
    boolean setTargetLiveOffset = false;
    if (pendingInitialSeekPosition != null) {
      // Resolve initial seek position.
      @Nullable
      Pair<Object, Long> periodPosition =
          resolveSeekPositionUs(
              timeline,
              pendingInitialSeekPosition,
              /* trySubsequentPeriods= */ true,
              repeatMode,
              shuffleModeEnabled,
              window,
              period);
      if (periodPosition == null) {
        // The initial seek in the empty old timeline is invalid in the new timeline.
        endPlayback = true;
        startAtDefaultPositionWindowIndex = timeline.getFirstWindowIndex(shuffleModeEnabled);
      } else {
        // The pending seek has been resolved successfully in the new timeline.
        if (pendingInitialSeekPosition.windowPositionUs == C.TIME_UNSET) {
          startAtDefaultPositionWindowIndex =
              timeline.getPeriodByUid(periodPosition.first, period).windowIndex;
        } else {
          newPeriodUid = periodPosition.first;
          newContentPositionUs = periodPosition.second;
          // Use explicit initial seek as new target live offset.
          setTargetLiveOffset = true;
        }
        forceBufferingState = playbackInfo.playbackState == Player.STATE_ENDED;
      }
    } else if (playbackInfo.timeline.isEmpty()) {
      // Resolve to default position if the old timeline is empty and no seek is requested above.
      startAtDefaultPositionWindowIndex = timeline.getFirstWindowIndex(shuffleModeEnabled);
    } else if (timeline.getIndexOfPeriod(newPeriodUid) == C.INDEX_UNSET) {
      // The current period isn't in the new timeline. Attempt to resolve a subsequent period whose
      // window we can restart from.
      int newWindowIndex =
          resolveSubsequentPeriod(
              window,
              period,
              repeatMode,
              shuffleModeEnabled,
              newPeriodUid,
              playbackInfo.timeline,
              timeline);
      if (newWindowIndex == C.INDEX_UNSET) {
        // We failed to resolve a suitable restart position but the timeline is not empty.
        endPlayback = true;
        startAtDefaultPositionWindowIndex = timeline.getFirstWindowIndex(shuffleModeEnabled);
      } else {
        // We resolved a subsequent period. Start at the default position in the corresponding
        // window.
        startAtDefaultPositionWindowIndex = newWindowIndex;
      }
    } else if (oldContentPositionUs == C.TIME_UNSET) {
      // The content was requested to start from its default position and we haven't used the
      // resolved position yet. Re-resolve in case the default position changed.
      startAtDefaultPositionWindowIndex = timeline.getPeriodByUid(newPeriodUid, period).windowIndex;
    } else if (isUsingPlaceholderPeriod) {
      // We previously requested a content position for a placeholder period, but haven't used it
      // yet. Re-resolve the requested window position to the period position in case it changed.
      playbackInfo.timeline.getPeriodByUid(oldPeriodId.periodUid, period);
      if (playbackInfo.timeline.getWindow(period.windowIndex, window).firstPeriodIndex
          == playbackInfo.timeline.getIndexOfPeriod(oldPeriodId.periodUid)) {
        // Only need to resolve the first period in a window because subsequent periods must start
        // at position 0 and don't need to be resolved.
        long windowPositionUs = oldContentPositionUs + period.getPositionInWindowUs();
        int windowIndex = timeline.getPeriodByUid(newPeriodUid, period).windowIndex;
        Pair<Object, Long> periodPositionUs =
            timeline.getPeriodPositionUs(window, period, windowIndex, windowPositionUs);
        newPeriodUid = periodPositionUs.first;
        newContentPositionUs = periodPositionUs.second;
      } else {
        // For all other periods, we may need to clip the duration again.
        long newPeriodDurationUs = timeline.getPeriodByUid(newPeriodUid, period).durationUs;
        if (newPeriodDurationUs != C.TIME_UNSET) {
          newContentPositionUs =
              constrainValue(newContentPositionUs, /* min= */ 0, /* max= */ period.durationUs - 1);
        }
      }
      // Use an explicitly requested content position as new target live offset.
      setTargetLiveOffset = true;
    }

    // Set period uid for default positions and resolve position for ad resolution.
    long contentPositionForAdResolutionUs = newContentPositionUs;
    if (startAtDefaultPositionWindowIndex != C.INDEX_UNSET) {
      Pair<Object, Long> defaultPositionUs =
          timeline.getPeriodPositionUs(
              window,
              period,
              startAtDefaultPositionWindowIndex,
              /* windowPositionUs= */ C.TIME_UNSET);
      newPeriodUid = defaultPositionUs.first;
      contentPositionForAdResolutionUs = defaultPositionUs.second;
      newContentPositionUs = C.TIME_UNSET;
    }

    // Ensure ad insertion metadata is up to date.
    MediaPeriodId periodIdWithAds =
        queue.resolveMediaPeriodIdForAdsAfterPeriodPositionChange(
            playbackInfo,
            timeline,
            newPeriodUid,
            contentPositionForAdResolutionUs,
            enforceAdPlaybackOnTimelineRefresh,
            /* transitionsFromPlaceholderPeriod= */ isUsingPlaceholderPeriod);
    boolean earliestCuePointIsUnchangedOrLater =
        periodIdWithAds.nextAdGroupIndex == C.INDEX_UNSET
            || (oldPeriodId.nextAdGroupIndex != C.INDEX_UNSET
                && periodIdWithAds.nextAdGroupIndex >= oldPeriodId.nextAdGroupIndex);
    // Drop update if we keep playing the same content (MediaPeriod.periodUid are identical) and
    // the only change is that MediaPeriodId.nextAdGroupIndex increased. This postpones a potential
    // discontinuity until we reach the former next ad group position.
    boolean sameOldAndNewPeriodUid = oldPeriodId.periodUid.equals(newPeriodUid);
    boolean onlyNextAdGroupIndexIncreased =
        sameOldAndNewPeriodUid
            && !oldPeriodId.isAd()
            && !periodIdWithAds.isAd()
            && earliestCuePointIsUnchangedOrLater;
    // Drop update if the change is from/to server-side inserted ads at the same content position to
    // avoid any unintentional renderer reset.
    boolean isInStreamAdChange =
        isIgnorableServerSideAdInsertionPeriodChange(
            timeline,
            isUsingPlaceholderPeriod,
            oldPeriodId,
            oldContentPositionUs,
            periodIdWithAds,
            newContentPositionUs,
            period);
    MediaPeriodId newPeriodId =
        onlyNextAdGroupIndexIncreased || isInStreamAdChange ? oldPeriodId : periodIdWithAds;

    long periodPositionUs = contentPositionForAdResolutionUs;
    if (newPeriodId.isAd()) {
      if (newPeriodId.equals(oldPeriodId)) {
        periodPositionUs = playbackInfo.positionUs;
      } else {
        timeline.getPeriodByUid(newPeriodId.periodUid, period);
        periodPositionUs =
            newPeriodId.adIndexInAdGroup == period.getFirstAdIndexToPlay(newPeriodId.adGroupIndex)
                ? period.getAdResumePositionUs()
                : 0;
      }
    } else if (sameOldAndNewPeriodUid && oldPeriodId.isAd()) {
      // Transition to content after ad.
      AdPlaybackState adPlaybackState =
          timeline.getPeriodByUid(newPeriodUid, period).adPlaybackState;
      AdGroup adGroup = adPlaybackState.getAdGroup(oldPeriodId.adGroupIndex);
      long contentResumeOffsetUs = adGroup.contentResumeOffsetUs;
      boolean useRequestedContentPosition =
          playbackInfo.requestedContentPositionUs != C.TIME_UNSET
              && adGroup.timeUs != C.TIME_END_OF_SOURCE
              && adGroup.timeUs + contentResumeOffsetUs <= playbackInfo.requestedContentPositionUs;
      if (!useRequestedContentPosition
          && adGroup.count > oldPeriodId.adIndexInAdGroup
          && adGroup.states[oldPeriodId.adIndexInAdGroup] == AdPlaybackState.AD_STATE_SKIPPED) {
        // An ad period was skipped and playback continues on content. Apply resume offset.
        long durationUs = timeline.getPeriodByUid(newPeriodUid, period).durationUs;
        periodPositionUs =
            durationUs != C.TIME_UNSET
                ? min(durationUs - 1, periodPositionUs + contentResumeOffsetUs)
                : periodPositionUs + contentResumeOffsetUs;
        newContentPositionUs = periodPositionUs;
      }
    }
    boolean periodPositionChanged =
        !newPeriodId.equals(playbackInfo.periodId) || periodPositionUs != playbackInfo.positionUs;
    @DiscontinuityReason
    int discontinuityReason =
        timeline.getIndexOfPeriod(playbackInfo.periodId.periodUid) == C.INDEX_UNSET
            ? Player.DISCONTINUITY_REASON_REMOVE
            : Player.DISCONTINUITY_REASON_SKIP;
    if (newPeriodId.periodUid.equals(playbackInfo.periodId.periodUid)
        && newPeriodId.adGroupIndex != C.INDEX_UNSET) {
      AdPlaybackState adPlaybackState =
          timeline.getPeriodByUid(newPeriodId.periodUid, period).adPlaybackState;
      AdGroup adGroup = adPlaybackState.getAdGroup(newPeriodId.adGroupIndex);
      if (newPeriodId.adIndexInAdGroup >= adGroup.states.length
          || adGroup.states[newPeriodId.adIndexInAdGroup] != AdPlaybackState.AD_STATE_SKIPPED) {
        // An ad inserted into the timeline causes a sudden change of the playing period.
        discontinuityReason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION;
      }
    }
    boolean reportDiscontinuity =
        periodPositionChanged
            && isSourceRefresh
            && !playbackInfo.timeline.isEmpty()
            && !playbackInfo.timeline.getPeriodByUid(playbackInfo.periodId.periodUid, period)
                .isPlaceholder;
    return new PositionUpdateForPlaylistChange(
        newPeriodId,
        periodPositionUs,
        newContentPositionUs,
        forceBufferingState,
        endPlayback,
        setTargetLiveOffset,
        periodPositionChanged,
        reportDiscontinuity,
        discontinuityReason);
  }

  private static boolean isIgnorableServerSideAdInsertionPeriodChange(
      Timeline timeline,
      boolean isUsingPlaceholderPeriod,
      MediaPeriodId oldPeriodId,
      long oldContentPositionUs,
      MediaPeriodId newPeriodId,
      long newContentPositionUs,
      Timeline.Period period) {
    if (isUsingPlaceholderPeriod
        || oldContentPositionUs != newContentPositionUs
        || !oldPeriodId.periodUid.equals(newPeriodId.periodUid)) {
      // The period position changed.
      return false;
    }
    timeline.getPeriodByUid(newPeriodId.periodUid, period);
    if (oldPeriodId.isAd() && period.isServerSideInsertedAdGroup(oldPeriodId.adGroupIndex)) {
      // Whether the old period was a server side ad that doesn't need skipping to the content.
      return period.getAdState(oldPeriodId.adGroupIndex, oldPeriodId.adIndexInAdGroup)
              != AdPlaybackState.AD_STATE_ERROR
          && period.getAdState(oldPeriodId.adGroupIndex, oldPeriodId.adIndexInAdGroup)
              != AdPlaybackState.AD_STATE_SKIPPED;
    }
    // If the new period is a server side inserted ad, we can just continue playing.
    return newPeriodId.isAd() && period.isServerSideInsertedAdGroup(newPeriodId.adGroupIndex);
  }

  private static boolean isUsingPlaceholderPeriod(
      PlaybackInfo playbackInfo, Timeline.Period period) {
    MediaPeriodId periodId = playbackInfo.periodId;
    Timeline timeline = playbackInfo.timeline;
    return timeline.isEmpty() || timeline.getPeriodByUid(periodId.periodUid, period).isPlaceholder;
  }

  /**
   * Updates the {@link #isRebuffering} state and the timestamp of the last rebuffering event.
   *
   * @param isRebuffering A boolean indicating whether the media playback is currently rebuffering.
   * @param resetLastRebufferRealtimeMs A boolean indicating whether {@link #lastRebufferRealtimeMs}
   *     should be reset.<br>
   *     If set to {@code true}, the method resets the {@link #lastRebufferRealtimeMs} to {@link
   *     C#TIME_UNSET}.<br>
   *     If set to {@code false}, the method updates the {@link #lastRebufferRealtimeMs} with the
   *     current value of {@link Clock#elapsedRealtime()}.
   */
  private void updateRebufferingState(boolean isRebuffering, boolean resetLastRebufferRealtimeMs) {
    this.isRebuffering = isRebuffering;
    this.lastRebufferRealtimeMs =
        isRebuffering && !resetLastRebufferRealtimeMs ? clock.elapsedRealtime() : C.TIME_UNSET;
  }

  /**
   * Updates pending message to a new timeline.
   *
   * @param pendingMessageInfo The pending message.
   * @param newTimeline The new timeline.
   * @param previousTimeline The previous timeline used to set the message positions.
   * @param repeatMode The current repeat mode.
   * @param shuffleModeEnabled The current shuffle mode.
   * @param window A scratch window.
   * @param period A scratch period.
   * @return Whether the message position could be resolved to the current timeline.
   */
  private static boolean resolvePendingMessagePosition(
      PendingMessageInfo pendingMessageInfo,
      Timeline newTimeline,
      Timeline previousTimeline,
      @Player.RepeatMode int repeatMode,
      boolean shuffleModeEnabled,
      Timeline.Window window,
      Timeline.Period period) {
    if (pendingMessageInfo.resolvedPeriodUid == null) {
      // Position is still unresolved. Try to find window in new timeline.
      long requestPositionUs =
          pendingMessageInfo.message.getPositionMs() == C.TIME_END_OF_SOURCE
              ? C.TIME_UNSET
              : Util.msToUs(pendingMessageInfo.message.getPositionMs());
      @Nullable
      Pair<Object, Long> periodPosition =
          resolveSeekPositionUs(
              newTimeline,
              new SeekPosition(
                  pendingMessageInfo.message.getTimeline(),
                  pendingMessageInfo.message.getMediaItemIndex(),
                  requestPositionUs),
              /* trySubsequentPeriods= */ false,
              repeatMode,
              shuffleModeEnabled,
              window,
              period);
      if (periodPosition == null) {
        return false;
      }
      pendingMessageInfo.setResolvedPosition(
          /* periodIndex= */ newTimeline.getIndexOfPeriod(periodPosition.first),
          /* periodTimeUs= */ periodPosition.second,
          /* periodUid= */ periodPosition.first);
      if (pendingMessageInfo.message.getPositionMs() == C.TIME_END_OF_SOURCE) {
        resolvePendingMessageEndOfStreamPosition(newTimeline, pendingMessageInfo, window, period);
      }
      return true;
    }
    // Position has been resolved for a previous timeline. Try to find the updated period index.
    int index = newTimeline.getIndexOfPeriod(pendingMessageInfo.resolvedPeriodUid);
    if (index == C.INDEX_UNSET) {
      return false;
    }
    if (pendingMessageInfo.message.getPositionMs() == C.TIME_END_OF_SOURCE) {
      // Re-resolve end of stream in case the duration changed.
      resolvePendingMessageEndOfStreamPosition(newTimeline, pendingMessageInfo, window, period);
      return true;
    }
    pendingMessageInfo.resolvedPeriodIndex = index;
    previousTimeline.getPeriodByUid(pendingMessageInfo.resolvedPeriodUid, period);
    if (period.isPlaceholder
        && previousTimeline.getWindow(period.windowIndex, window).firstPeriodIndex
            == previousTimeline.getIndexOfPeriod(pendingMessageInfo.resolvedPeriodUid)) {
      // The position needs to be re-resolved because the window in the previous timeline wasn't
      // fully prepared. Only resolve the first period in a window because subsequent periods must
      // start at position 0 and don't need to be resolved.
      long windowPositionUs =
          pendingMessageInfo.resolvedPeriodTimeUs + period.getPositionInWindowUs();
      int windowIndex =
          newTimeline.getPeriodByUid(pendingMessageInfo.resolvedPeriodUid, period).windowIndex;
      Pair<Object, Long> periodPositionUs =
          newTimeline.getPeriodPositionUs(window, period, windowIndex, windowPositionUs);
      pendingMessageInfo.setResolvedPosition(
          /* periodIndex= */ newTimeline.getIndexOfPeriod(periodPositionUs.first),
          /* periodTimeUs= */ periodPositionUs.second,
          /* periodUid= */ periodPositionUs.first);
    }
    return true;
  }

  private static void resolvePendingMessageEndOfStreamPosition(
      Timeline timeline,
      PendingMessageInfo messageInfo,
      Timeline.Window window,
      Timeline.Period period) {
    int windowIndex = timeline.getPeriodByUid(messageInfo.resolvedPeriodUid, period).windowIndex;
    int lastPeriodIndex = timeline.getWindow(windowIndex, window).lastPeriodIndex;
    Object lastPeriodUid = timeline.getPeriod(lastPeriodIndex, period, /* setIds= */ true).uid;
    long positionUs = period.durationUs != C.TIME_UNSET ? period.durationUs - 1 : Long.MAX_VALUE;
    messageInfo.setResolvedPosition(lastPeriodIndex, positionUs, lastPeriodUid);
  }

  /**
   * Converts a {@link SeekPosition} into the corresponding (periodUid, periodPositionUs) for the
   * internal timeline.
   *
   * @param seekPosition The position to resolve.
   * @param trySubsequentPeriods Whether the position can be resolved to a subsequent matching
   *     period if the original period is no longer available.
   * @return The resolved position, or null if resolution was not successful.
   * @throws IllegalSeekPositionException If the window index of the seek position is outside the
   *     bounds of the timeline.
   */
  @Nullable
  private static Pair<Object, Long> resolveSeekPositionUs(
      Timeline timeline,
      SeekPosition seekPosition,
      boolean trySubsequentPeriods,
      @RepeatMode int repeatMode,
      boolean shuffleModeEnabled,
      Timeline.Window window,
      Timeline.Period period) {
    Timeline seekTimeline = seekPosition.timeline;
    if (timeline.isEmpty()) {
      // We don't have a valid timeline yet, so we can't resolve the position.
      return null;
    }
    if (seekTimeline.isEmpty()) {
      // The application performed a blind seek with an empty timeline (most likely based on
      // knowledge of what the future timeline will be). Use the internal timeline.
      seekTimeline = timeline;
    }
    // Map the SeekPosition to a position in the corresponding timeline.
    Pair<Object, Long> periodPositionUs;
    try {
      periodPositionUs =
          seekTimeline.getPeriodPositionUs(
              window, period, seekPosition.windowIndex, seekPosition.windowPositionUs);
    } catch (IndexOutOfBoundsException e) {
      // The window index of the seek position was outside the bounds of the timeline.
      return null;
    }
    if (timeline.equals(seekTimeline)) {
      // Our internal timeline is the seek timeline, so the mapped position is correct.
      return periodPositionUs;
    }
    // Attempt to find the mapped period in the internal timeline.
    int periodIndex = timeline.getIndexOfPeriod(periodPositionUs.first);
    if (periodIndex != C.INDEX_UNSET) {
      // We successfully located the period in the internal timeline.
      if (seekTimeline.getPeriodByUid(periodPositionUs.first, period).isPlaceholder
          && seekTimeline.getWindow(period.windowIndex, window).firstPeriodIndex
              == seekTimeline.getIndexOfPeriod(periodPositionUs.first)) {
        // The seek timeline was using a placeholder, so we need to re-resolve using the updated
        // timeline in case the resolved position changed. Only resolve the first period in a window
        // because subsequent periods must start at position 0 and don't need to be resolved.
        int newWindowIndex = timeline.getPeriodByUid(periodPositionUs.first, period).windowIndex;
        periodPositionUs =
            timeline.getPeriodPositionUs(
                window, period, newWindowIndex, seekPosition.windowPositionUs);
      }
      return periodPositionUs;
    }
    if (trySubsequentPeriods) {
      // Try and find a subsequent period from the seek timeline in the internal timeline.
      int newWindowIndex =
          resolveSubsequentPeriod(
              window,
              period,
              repeatMode,
              shuffleModeEnabled,
              periodPositionUs.first,
              seekTimeline,
              timeline);
      if (newWindowIndex != C.INDEX_UNSET) {
        // We found one. Use the default position of the corresponding window.
        return timeline.getPeriodPositionUs(
            window, period, newWindowIndex, /* windowPositionUs= */ C.TIME_UNSET);
      }
    }
    // We didn't find one. Give up.
    return null;
  }

  /**
   * Given a period index into an old timeline, searches for suitable subsequent periods in the new
   * timeline and returns their window index if found.
   *
   * @param window A {@link Timeline.Window} to be used internally.
   * @param period A {@link Timeline.Period} to be used internally.
   * @param repeatMode The repeat mode to use.
   * @param shuffleModeEnabled Whether the shuffle mode is enabled.
   * @param oldPeriodUid The index of the period in the old timeline.
   * @param oldTimeline The old timeline.
   * @param newTimeline The new timeline.
   * @return The most suitable window index in the new timeline to continue playing from, or {@link
   *     C#INDEX_UNSET} if none was found.
   */
  /* package */ static int resolveSubsequentPeriod(
      Timeline.Window window,
      Timeline.Period period,
      @Player.RepeatMode int repeatMode,
      boolean shuffleModeEnabled,
      Object oldPeriodUid,
      Timeline oldTimeline,
      Timeline newTimeline) {
    int oldWindowIndex = oldTimeline.getPeriodByUid(oldPeriodUid, period).windowIndex;
    Object oldWindowUid = oldTimeline.getWindow(oldWindowIndex, window).uid;
    // TODO: b/341049911 - Use more efficient UID based access rather than a full search.
    for (int i = 0; i < newTimeline.getWindowCount(); i++) {
      if (newTimeline.getWindow(/* windowIndex= */ i, window).uid.equals(oldWindowUid)) {
        // Window still exists, resume from there.
        return i;
      }
    }
    int oldPeriodIndex = oldTimeline.getIndexOfPeriod(oldPeriodUid);
    int newPeriodIndex = C.INDEX_UNSET;
    int maxIterations = oldTimeline.getPeriodCount();
    for (int i = 0; i < maxIterations && newPeriodIndex == C.INDEX_UNSET; i++) {
      oldPeriodIndex =
          oldTimeline.getNextPeriodIndex(
              oldPeriodIndex, period, window, repeatMode, shuffleModeEnabled);
      if (oldPeriodIndex == C.INDEX_UNSET) {
        // We've reached the end of the old timeline.
        break;
      }
      newPeriodIndex = newTimeline.getIndexOfPeriod(oldTimeline.getUidOfPeriod(oldPeriodIndex));
    }
    return newPeriodIndex == C.INDEX_UNSET
        ? C.INDEX_UNSET
        : newTimeline.getPeriod(newPeriodIndex, period).windowIndex;
  }

  private static @Player.PlayWhenReadyChangeReason int updatePlayWhenReadyChangeReason(
      @AudioFocusManager.PlayerCommand int playerCommand,
      @Player.PlayWhenReadyChangeReason int playWhenReadyChangeReason) {
    if (playerCommand == AudioFocusManager.PLAYER_COMMAND_DO_NOT_PLAY) {
      return Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS;
    }
    if (playWhenReadyChangeReason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
      return Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST;
    }
    return playWhenReadyChangeReason;
  }

  private static @Player.PlaybackSuppressionReason int updatePlaybackSuppressionReason(
      @AudioFocusManager.PlayerCommand int playerCommand,
      @Player.PlaybackSuppressionReason int playbackSuppressionReason,
      boolean isScrubbingModeEnabled) {
    if (playerCommand == AudioFocusManager.PLAYER_COMMAND_WAIT_FOR_CALLBACK) {
      return Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS;
    }
    if (playbackSuppressionReason
        == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
      return isScrubbingModeEnabled
          ? Player.PLAYBACK_SUPPRESSION_REASON_SCRUBBING
          : Player.PLAYBACK_SUPPRESSION_REASON_NONE;
    }
    return playbackSuppressionReason;
  }

  private static final class SeekPosition {

    public final Timeline timeline;
    public final int windowIndex;
    public final long windowPositionUs;

    public SeekPosition(Timeline timeline, int windowIndex, long windowPositionUs) {
      this.timeline = timeline;
      this.windowIndex = windowIndex;
      this.windowPositionUs = windowPositionUs;
    }
  }

  private static final class PositionUpdateForPlaylistChange {
    public final MediaPeriodId periodId;
    public final long periodPositionUs;
    public final long requestedContentPositionUs;
    public final boolean forceBufferingState;
    public final boolean endPlayback;
    public final boolean setTargetLiveOffset;
    private final boolean periodPositionChanged;
    private final boolean reportDiscontinuity;
    private final @DiscontinuityReason int discontinuityReason;

    public PositionUpdateForPlaylistChange(
        MediaPeriodId periodId,
        long periodPositionUs,
        long requestedContentPositionUs,
        boolean forceBufferingState,
        boolean endPlayback,
        boolean setTargetLiveOffset,
        boolean periodPositionChanged,
        boolean reportDiscontinuity,
        int discontinuityReason) {
      this.periodId = periodId;
      this.periodPositionUs = periodPositionUs;
      this.requestedContentPositionUs = requestedContentPositionUs;
      this.forceBufferingState = forceBufferingState;
      this.endPlayback = endPlayback;
      this.setTargetLiveOffset = setTargetLiveOffset;
      this.periodPositionChanged = periodPositionChanged;
      this.reportDiscontinuity = reportDiscontinuity;
      this.discontinuityReason = discontinuityReason;
    }
  }

  private static final class PendingMessageInfo implements Comparable<PendingMessageInfo> {

    public final PlayerMessage message;

    public int resolvedPeriodIndex;
    public long resolvedPeriodTimeUs;
    @Nullable public Object resolvedPeriodUid;

    public PendingMessageInfo(PlayerMessage message) {
      this.message = message;
    }

    public void setResolvedPosition(int periodIndex, long periodTimeUs, Object periodUid) {
      resolvedPeriodIndex = periodIndex;
      resolvedPeriodTimeUs = periodTimeUs;
      resolvedPeriodUid = periodUid;
    }

    @Override
    public int compareTo(PendingMessageInfo other) {
      if ((resolvedPeriodUid == null) != (other.resolvedPeriodUid == null)) {
        // PendingMessageInfos with a resolved period position are always smaller.
        return resolvedPeriodUid != null ? -1 : 1;
      }
      if (resolvedPeriodUid == null) {
        // Don't sort message with unresolved positions.
        return 0;
      }
      // Sort resolved media times by period index and then by period position.
      int comparePeriodIndex = resolvedPeriodIndex - other.resolvedPeriodIndex;
      if (comparePeriodIndex != 0) {
        return comparePeriodIndex;
      }
      return Long.compare(resolvedPeriodTimeUs, other.resolvedPeriodTimeUs);
    }
  }

  private static final class MediaSourceListUpdateMessage {

    private final List<MediaSourceList.MediaSourceHolder> mediaSourceHolders;
    private final ShuffleOrder shuffleOrder;
    private final int windowIndex;
    private final long positionUs;

    private MediaSourceListUpdateMessage(
        List<MediaSourceList.MediaSourceHolder> mediaSourceHolders,
        ShuffleOrder shuffleOrder,
        int windowIndex,
        long positionUs) {
      this.mediaSourceHolders = mediaSourceHolders;
      this.shuffleOrder = shuffleOrder;
      this.windowIndex = windowIndex;
      this.positionUs = positionUs;
    }
  }

  private static class MoveMediaItemsMessage {

    public final int fromIndex;
    public final int toIndex;
    public final int newFromIndex;
    public final ShuffleOrder shuffleOrder;

    public MoveMediaItemsMessage(
        int fromIndex, int toIndex, int newFromIndex, ShuffleOrder shuffleOrder) {
      this.fromIndex = fromIndex;
      this.toIndex = toIndex;
      this.newFromIndex = newFromIndex;
      this.shuffleOrder = shuffleOrder;
    }
  }
}
