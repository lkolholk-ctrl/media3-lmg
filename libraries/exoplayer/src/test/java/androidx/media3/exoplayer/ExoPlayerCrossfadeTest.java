/* LMG-fork. Licensed under the Apache License, Version 2.0. */
package androidx.media3.exoplayer;

import static androidx.media3.test.utils.robolectric.TestPlayerRunHelper.advance;
import static com.google.common.truth.Truth.assertThat;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.exoplayer.audio.LmgAutoMixSink;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.Clock;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId;
import androidx.media3.test.utils.ExoPlayerTestRunner;
import androidx.media3.test.utils.FakeClock;
import androidx.media3.test.utils.FakeMediaPeriod.TrackDataFactory;
import androidx.media3.test.utils.FakeMediaSource;
import androidx.media3.test.utils.FakeRenderer;
import androidx.media3.test.utils.FakeTimeline;
import androidx.media3.test.utils.FakeTimeline.TimelineWindowDefinition;
import androidx.media3.test.utils.TestExoPlayerBuilder;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.Before;
import org.junit.After;
import org.junit.runner.RunWith;
import org.robolectric.shadows.ShadowLog;

/** Playback-thread regression tests with independent audio clocks and generated sample streams. */
@RunWith(AndroidJUnit4.class)
public final class ExoPlayerCrossfadeTest {
  private static final long TRACK_DURATION_US = 20_000_000;
  private final FakeClock clock = new FakeClock(/* isAutoAdvancing= */ true);

  @Before
  public void enableDebugLogs() {
    CrossfadeConfig.setDebugLogging(true);
    ShadowLog.stream = System.out;
  }

  @After
  public void disableDebugLogs() {
    CrossfadeConfig.setDebugLogging(false);
    ShadowLog.stream = null;
  }

  @Test
  public void nativePlans_fourConsecutiveTransitions_keepCurrentOverlapAndFinish() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    player.addListener(new Player.Listener() {
      @Override public void onMediaItemTransition(androidx.media3.common.MediaItem item, int reason) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) publishNativePair(player);
      }
    });
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm),
          source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      publishNativePair(player);
      player.play();
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(8);
      assertThat(first.enabledCount).isAtLeast(3);
      assertThat(second.enabledCount).isAtLeast(2);
      assertThat(first.sawPartialGain).isFalse();
      assertThat(second.sawPartialGain).isFalse();
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_cancelPreparedEntry_successorStartsAtZero() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      publishNativePair(player);
      advance(player).untilPosition(0,5000);
      player.setCrossfadeConfiguration(ExoPlayer.CrossfadeConfiguration.DEFAULT);
      advance(player).untilPositionDiscontinuityWithReason(Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
      assertThat(player.getCurrentPosition()).isLessThan(250L);
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(0);
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  private static void publishNativePair(ExoPlayer player) {
    Timeline timeline = player.getCurrentTimeline();
    int i = player.getCurrentMediaItemIndex();
    LmgAutoMixPlan plan = i+1 >= timeline.getWindowCount() ? null : new LmgAutoMixPlan(
        timeline.getWindow(i,new Timeline.Window()).uid,
        timeline.getWindow(i+1,new Timeline.Window()).uid,
        new double[] {0,1,2000,12000,4000,2,14000,0,0,1});
    player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(0,-1,0,plan,true));
  }

  @Test
  public void nativePlan_prebuffersWithoutPlaying_andKeepsFullFifteenSecondWindow() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(40_000_000,pcm),source(40_000_000,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      Timeline timeline = player.getCurrentTimeline();
      LmgAutoMixPlan plan = new LmgAutoMixPlan(timeline.getWindow(0,new Timeline.Window()).uid,
          timeline.getWindow(1,new Timeline.Window()).uid,
          new double[] {0,1,2000,22000,15000,7.5,29500,0,0,1});
      player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(0,-1,0,plan,true));
      advance(player).untilPosition(0,21000);
      player.pause();
      advance(player).untilPendingCommandsAreFullyHandled();
      assertThat(second.getState()).isEqualTo(Renderer.STATE_ENABLED);
      assertThat(second.audioClock.getPositionUs()).isEqualTo(second.streamStartPositionUs);
      clock.advanceTime(5000);
      player.play();
      advance(player).untilPosition(0,21500);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_ENABLED);
      assertThat(second.audioClock.getPositionUs()).isEqualTo(second.streamStartPositionUs);
      advance(player).untilPosition(0,21950);
      // A delayed work tick must not discard an already prepared transition.
      clock.advanceTime(250);
      advance(player).untilPositionDiscontinuityWithReason(Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      advance(player).untilPosition(1,14500);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      advance(player).untilPosition(1,18000);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_DISABLED);
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
      assertThat(first.sawPartialGain).isFalse();
      assertThat(second.sawPartialGain).isFalse();
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_preparedCue_survivesDelayedPlaybackTick() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(40_000_000,pcm),source(40_000_000,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      Timeline timeline = player.getCurrentTimeline();
      LmgAutoMixPlan plan = new LmgAutoMixPlan(timeline.getWindow(0,new Timeline.Window()).uid,
          timeline.getWindow(1,new Timeline.Window()).uid,
          new double[] {0,1,2000,22000,15000,7.5,29500,0,0,1});
      player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(0,-1,0,plan,true));
      advance(player).untilPosition(0,21950);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_ENABLED);
      clock.advanceTime(1200);
      advance(player).untilPosition(0,23500);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_nextPairGapless_keepsCurrentOverlapUntilComplete() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    player.addListener(new Player.Listener() {
      @Override public void onMediaItemTransition(androidx.media3.common.MediaItem item, int reason) {
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
          player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(0,-1,0,null,true));
        }
      }
    });
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(40_000_000,pcm),source(40_000_000,pcm),source(40_000_000,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      Timeline timeline = player.getCurrentTimeline();
      LmgAutoMixPlan plan = new LmgAutoMixPlan(timeline.getWindow(0,new Timeline.Window()).uid,
          timeline.getWindow(1,new Timeline.Window()).uid,
          new double[] {0,1,2000,22000,15000,7.5,29500,0,0,1});
      player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(0,-1,0,plan,true));
      advance(player).untilPosition(1,14500);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      advance(player).untilPosition(1,18000);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_DISABLED);
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_seekBackBeforeCue_rearmsAndClearsPrebuffer() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      publishNativePair(player);
      advance(player).untilPosition(0,11000);
      player.seekTo(0,5000);
      advance(player).untilPendingCommandsAreFullyHandled();
      assertThat(second.getState()).isEqualTo(Renderer.STATE_DISABLED);
      advance(player).untilPositionDiscontinuityWithReason(Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(4);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_sequentialAlbumTracks_respectsExplicitTransition() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      List<MediaSource> sources = new ArrayList<>();
      for (int track = 1; track <= 2; track++) {
        androidx.media3.common.MediaItem item = new androidx.media3.common.MediaItem.Builder()
            .setMediaId("track-" + track)
            .setMediaMetadata(new androidx.media3.common.MediaMetadata.Builder()
                .setAlbumTitle("Album").setDiscNumber(1).setTrackNumber(track).build()).build();
        sources.add(new FakeMediaSource.Builder()
            .setTimeline(new FakeTimeline(new TimelineWindowDefinition.Builder()
                .setMediaItem(item).setWindowPositionInFirstPeriodUs(0).setDurationUs(TRACK_DURATION_US).build()))
            .setFormats(pcm)
            .setTrackDataFactory(TrackDataFactory.samplesWithRateDurationAndKeyframeInterval(
                0, 20, TRACK_DURATION_US, 1)).build());
      }
      player.setMediaSources(sources);
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      publishNativePair(player);
      player.play();
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_armsOutgoingOnlyAfterIncomingIsReady() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    second.holdNotReady = true;
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      publishNativePair(player);
      advance(player).untilPosition(0,8000);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_ENABLED);
      assertThat(second.nativeStarts).isEqualTo(1);
      assertThat(first.nativeStarts).isEqualTo(0);
      second.holdNotReady = false;
      advance(player).untilPosition(0,10000);
      assertThat(first.nativeStarts).isEqualTo(1);
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
    } finally { player.release(); }
  }

  @Test
  public void nativePlan_incomingNotReadyBeforeCue_fallsBackWithoutArmingOutgoing() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    second.holdNotReady = true;
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilState(Player.STATE_READY);
      publishNativePair(player);
      advance(player).untilPosition(0,13000);
      assertThat(first.nativeStarts).isEqualTo(0);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_DISABLED);
      second.holdNotReady = false;
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.nativeStarts).isEqualTo(0);
    } finally { player.release(); }
  }

  @Test
  public void consecutiveOverlaps_reuseBothDecksAndFinishPlaylist() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    List<Long> transitionPositions = new ArrayList<>();
    player.addListener(new Player.Listener() {
      @Override
      public void onPositionDiscontinuity(
          Player.PositionInfo oldPosition, Player.PositionInfo newPosition, int reason) {
        if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
          // Google reports the old item's duration for AUTO_TRANSITION, even during overlap.
          // Measure the still-running outgoing audio clock to verify an actual early handoff.
          VolumeRenderer outgoing = oldPosition.mediaItemIndex == 0 ? first : second;
          transitionPositions.add(
              (outgoing.audioClock.getPositionUs() - outgoing.streamStartPositionUs) / 1000);
        }
      }
    });
    try {
      player.setMediaSources(ImmutableList.of(source(), source(), source()));
      player.prepare();
      player.play();
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);

      assertThat(player.getPlayerError()).isNull();
      assertThat(transitionPositions).hasSize(2);
      for (long position : transitionPositions) {
        assertThat(position).isLessThan(19_500L);
      }
      assertThat(first.enabledCount).isAtLeast(2);
      assertThat(second.enabledCount).isAtLeast(1);
      assertThat(first.sawPartialGain).isTrue();
      assertThat(second.sawPartialGain).isTrue();
      assertThat(first.volume).isEqualTo(1f);
      assertThat(second.volume).isEqualTo(1f);
    } finally {
      player.release();
    }
  }

  @Test
  public void eighteenSecondOverlap_withMetadataAndRecipeRefresh_keepsOriginalFade() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    FakeRenderer metadataRenderer = new FakeRenderer(C.TRACK_TYPE_METADATA);
    ExoPlayer player = new TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setClock(clock)
        .setRenderers(first, second, metadataRenderer)
        .build();
    ExoPlayer.CrossfadeConfiguration recipe = new ExoPlayer.CrossfadeConfiguration(
        18_000_000, ExoPlayer.CrossfadeConfiguration.CURVE_DEFAULT, 0);
    player.setCrossfadeConfiguration(recipe);
    try {
      Format metadata = new Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_ID3).build();
      player.setMediaSources(ImmutableList.of(
          source(40_000_000, ExoPlayerTestRunner.AUDIO_FORMAT, metadata),
          source(40_000_000, ExoPlayerTestRunner.AUDIO_FORMAT, metadata)));
      player.prepare();
      player.play();
      advance(player).withTimeoutMs(60_000)
          .untilPositionDiscontinuityWithReason(Player.DISCONTINUITY_REASON_AUTO_TRANSITION);
      assertThat(player.getCurrentMediaItemIndex()).isEqualTo(1);
      assertThat(second.sawPartialGain).isTrue();
      assertThat(metadataRenderer.enabledCount).isEqualTo(2);
      assertThat((first.audioClock.getPositionUs() - first.streamStartPositionUs) / 1000)
          .isLessThan(39_500L);

      // lmg30 applies a new pair recipe without cancelling the overlap already in progress.
      player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(
          18_000_000, ExoPlayer.CrossfadeConfiguration.CURVE_DEFAULT, 500_000));
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(first.volume).isEqualTo(1f);
      assertThat(second.volume).isEqualTo(1f);
    } finally {
      player.release();
    }
  }

  @Test
  public void pauseBeforeHandoff_longPause_preservesBothStreams() throws Exception {
    checkPauseDuringOverlap(/* item= */ 0, /* positionMs= */ 17_000);
  }

  @Test
  public void pauseAfterHandoff_longPause_resumesIncomingRenderer() throws Exception {
    checkPauseDuringOverlap(/* item= */ 1, /* positionMs= */ 2_000);
  }

  private void checkPauseDuringOverlap(int item, long positionMs) throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      player.setMediaSources(ImmutableList.of(source(), source(), source()));
      player.prepare();
      advance(player).withTimeoutMs(60_000).untilPosition(item, positionMs);
      player.pause();
      advance(player).untilPendingCommandsAreFullyHandled();
      assertThat(first.getState()).isEqualTo(Renderer.STATE_ENABLED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_ENABLED);
      clock.advanceTime(20_000);
      player.play();
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(second.sawPartialGain).isTrue();
      assertThat(first.volume).isEqualTo(1f);
      assertThat(second.volume).isEqualTo(1f);
    } finally {
      player.release();
    }
  }

  @Test
  public void disableOverlapBeforeHandoff_rewindsIncomingAndFinishesGapless() throws Exception {
    checkDisableDuringOverlap(/* item= */ 0, /* positionMs= */ 17_000);
  }

  @Test
  public void disableOverlapAfterHandoff_keepsIncomingAndFinishesGapless() throws Exception {
    checkDisableDuringOverlap(/* item= */ 1, /* positionMs= */ 2_000);
  }

  private void checkDisableDuringOverlap(int item, long positionMs) throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      player.setMediaSources(ImmutableList.of(source(), source(), source()));
      player.prepare();
      advance(player).withTimeoutMs(60_000).untilPosition(item, positionMs);
      player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(
          0, ExoPlayer.CrossfadeConfiguration.CURVE_DEFAULT, 0));
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
      assertThat(player.getCurrentMediaItemIndex()).isEqualTo(2);
      assertThat(first.volume).isEqualTo(1f);
      assertThat(second.volume).isEqualTo(1f);
    } finally {
      player.release();
    }
  }

  @Test
  public void steadyPlaybackAfterHandoff_pauseAndSeekKeepSecondRendererAudible() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      player.setMediaSources(ImmutableList.of(
          source(80_000_000, ExoPlayerTestRunner.AUDIO_FORMAT),
          source(80_000_000, ExoPlayerTestRunner.AUDIO_FORMAT)));
      player.prepare();
      advance(player).withTimeoutMs(60_000).untilPosition(1, 50_000);
      player.pause();
      advance(player).untilPendingCommandsAreFullyHandled();
      assertThat(first.getState()).isEqualTo(Renderer.STATE_DISABLED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_ENABLED);
      assertThat(second.volume).isEqualTo(1f);
      player.seekTo(1, 60_000);
      player.play();
      advance(player).withTimeoutMs(60_000).untilPosition(1, 65_000);
      assertThat(player.getPlayerError()).isNull();
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.volume).isEqualTo(1f);
      advance(player).withTimeoutMs(60_000).untilState(Player.STATE_ENDED);
    } finally {
      player.release();
    }
  }

  private ExoPlayer createPlayer(VolumeRenderer first, VolumeRenderer second) {
    ExoPlayer player = new TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setClock(clock)
        .setRenderers(first, second)
        .setPreloadConfiguration(new ExoPlayer.PreloadConfiguration(30_000_000))
        .build();
    player.setCrossfadeConfiguration(new ExoPlayer.CrossfadeConfiguration(
        4_000_000, ExoPlayer.CrossfadeConfiguration.CURVE_DEFAULT, 0));
    return player;
  }

  @Test
  public void smoothSkip_arbitraryItem_nativeOverlapWithoutAutomaticCrossfade() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setCrossfadeConfiguration(ExoPlayer.CrossfadeConfiguration.DEFAULT);
      player.setSmoothSkipEnabled(true);
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),
          source(TRACK_DURATION_US,pcm), source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilPosition(0,5000);
      player.seekTo(2,0);
      assertThat(player.getCurrentMediaItemIndex()).isEqualTo(2);
      advance(player).untilPosition(2,500);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
      advance(player).untilPosition(2,3000);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_DISABLED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(first.sawPartialGain || second.sawPartialGain).isFalse();
      advance(player).untilState(Player.STATE_ENDED);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  @Test
  public void smoothSkip_rapidRequestsAndSeekDuringOverlap_latestCommandWins() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(48000).setChannelCount(2).build();
      player.setSmoothSkipEnabled(true);
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm),
          source(TRACK_DURATION_US,pcm), source(TRACK_DURATION_US,pcm), source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilPosition(0,5000);
      player.seekTo(1,0);
      player.seekTo(3,0);
      player.seekTo(2,0);
      advance(player).untilPosition(2,500);
      player.seekTo(0,0);
      advance(player).untilPosition(0,500);
      player.seekTo(0,8000);
      advance(player).untilPosition(0,11000);
      assertThat(player.getCurrentMediaItemIndex()).isEqualTo(0);
      assertThat(first.nativeStarts + second.nativeStarts).isAtLeast(4);
      assertThat(first.volume).isEqualTo(1f);
      assertThat(second.volume).isEqualTo(1f);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  @Test
  public void smoothSkip_pauseWhileLoading_settlesSeekWithoutRestartingPlayback() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    try {
      Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
      player.setSmoothSkipEnabled(true);
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm), source(TRACK_DURATION_US,pcm)));
      player.prepare();
      advance(player).untilPosition(0,5000);
      player.seekTo(1,0);
      player.pause();
      advance(player).untilPendingCommandsAreFullyHandled();
      assertThat(player.getCurrentMediaItemIndex()).isEqualTo(1);
      assertThat(player.getPlayWhenReady()).isFalse();
      assertThat(player.getPlayerError()).isNull();
      player.play();
      advance(player).untilPosition(1,3000);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  private static FakeMediaSource source() {
    return source(TRACK_DURATION_US, ExoPlayerTestRunner.AUDIO_FORMAT);
  }

  @Test
  public void smoothSkip_coldSource_keepsOutgoingUntilTargetIsPrepared() throws Exception {
    VolumeRenderer first = new VolumeRenderer(clock);
    VolumeRenderer second = new VolumeRenderer(clock);
    ExoPlayer player = createPlayer(first, second);
    Format pcm = ExoPlayerTestRunner.AUDIO_FORMAT.buildUpon().setSampleRate(44100).setChannelCount(2).build();
    FakeMediaSource target = source(TRACK_DURATION_US,pcm);
    target.setAllowPreparation(false);
    try {
      player.setSmoothSkipEnabled(true);
      player.setCrossfadeConfiguration(ExoPlayer.CrossfadeConfiguration.DEFAULT);
      player.setMediaSources(ImmutableList.of(source(TRACK_DURATION_US,pcm), source(TRACK_DURATION_US,pcm),target));
      player.prepare();
      advance(player).untilPosition(0,5000);
      player.seekTo(2,0);
      advance(player).untilPendingCommandsAreFullyHandled();
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(0);
      target.setAllowPreparation(true);
      advance(player).untilPosition(2,500);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(second.getState()).isEqualTo(Renderer.STATE_STARTED);
      assertThat(first.nativeStarts + second.nativeStarts).isEqualTo(2);
      advance(player).untilPosition(2,3000);
      assertThat(first.getState()).isEqualTo(Renderer.STATE_DISABLED);
      assertThat(player.getPlayerError()).isNull();
    } finally { player.release(); }
  }

  private static FakeMediaSource source(long durationUs, Format format, Format... formats) {
    return new FakeMediaSource.Builder()
        .setTimeline(new FakeTimeline(new TimelineWindowDefinition.Builder()
            .setWindowPositionInFirstPeriodUs(0)
            .setDurationUs(durationUs).build()))
        .setFormats(format, formats)
        .setTrackDataFactory(TrackDataFactory.samplesWithRateDurationAndKeyframeInterval(
            0, 20, durationUs, 1))
        .build();
  }

  private static final class VolumeRenderer extends FakeRenderer implements LmgAutoMixSink {
    private final StandaloneMediaClock audioClock;
    private long streamStartPositionUs;
    private long streamOffsetUs;
    private boolean streamReady;
    public volatile float volume = 1f;
    public volatile boolean sawPartialGain;
    public volatile int nativeStarts;
    public volatile boolean holdNotReady;

    @Override public void setLmgAutoMix(LmgAutoMixPlan plan, boolean incoming) {
      if (plan != null) nativeStarts++;
    }

    @Override public long getLmgProcessedPositionUs() {
      return streamReady ? audioClock.getPositionUs() - streamOffsetUs : C.TIME_UNSET;
    }

    @Override public boolean isReady() {
      return !holdNotReady && super.isReady();
    }

    public VolumeRenderer(Clock clock) {
      super(C.TRACK_TYPE_AUDIO);
      audioClock = new StandaloneMediaClock(clock);
    }

    @Override
    public MediaClock getMediaClock() {
      return audioClock;
    }

    @Override
    protected void onStreamChanged(
        Format[] formats, long startPositionUs, long offsetUs, MediaPeriodId mediaPeriodId) {
      streamStartPositionUs = startPositionUs;
      streamOffsetUs = offsetUs;
      streamReady = true;
    }

    @Override
    protected void onDisabled() {
      super.onDisabled();
      streamReady = false;
    }

    @Override
    protected void onPositionReset(long positionUs, boolean joining, boolean resetToKeyFrame)
        throws ExoPlaybackException {
      super.onPositionReset(positionUs, joining, resetToKeyFrame);
      // AudioSink starts the incoming stream immediately, ahead of the outgoing master clock.
      audioClock.resetPosition(Math.max(positionUs, streamStartPositionUs));
    }

    @Override
    protected void onStarted() {
      audioClock.start();
    }

    @Override
    protected void onStopped() {
      audioClock.stop();
    }

    @Override
    public void render(long positionUs, long elapsedRealtimeUs) throws ExoPlaybackException {
      // Each sink continues on its own clock when the player's master changes at the handoff.
      super.render(audioClock.getPositionUs(), elapsedRealtimeUs);
    }

    @Override
    public void handleMessage(int messageType, Object message) throws ExoPlaybackException {
      if (messageType == LmgAutoMixSink.SYNC_MESSAGE_TYPE) {
        // This clock-only fake deliberately leaves PCM DSP to the JNI scenarios.
      } else if (messageType == LmgAutoMixSink.MESSAGE_TYPE) {
        LmgAutoMixSink.Update update = (LmgAutoMixSink.Update) message;
        setLmgAutoMix(update.plan,update.incoming);
      } else if (messageType == androidx.media3.exoplayer.audio.LmgTransitionGainSink.MESSAGE_TYPE) {
        androidx.media3.exoplayer.audio.LmgTransitionGainSink.Update gain =
            (androidx.media3.exoplayer.audio.LmgTransitionGainSink.Update) message;
        volume = gain.combined();
        sawPartialGain |= volume > 0f && volume < 1f;
      } else if (messageType == Renderer.MSG_SET_VOLUME) {
        volume = (Float) message;
        sawPartialGain |= volume > 0f && volume < 1f;
      } else {
        super.handleMessage(messageType, message);
      }
    }
  }
}
