package androidx.media3.exoplayer.audio;

import androidx.annotation.Nullable;
import androidx.media3.exoplayer.LmgAutoMixPlan;

/** Native per-stream DSP behind the existing sink; called on the playback thread. */
public interface LmgAutoMixSink {
  int MESSAGE_TYPE = 0x4c4d4702;
  int SYNC_MESSAGE_TYPE = 0x4c4d4703;
  default boolean supportsLmgAutoMix() { return true; }
  /** Source position of the first PCM frame not yet processed, or TIME_UNSET. */
  default long getLmgProcessedPositionUs() { return androidx.media3.common.C.TIME_UNSET; }
  void setLmgAutoMix(@Nullable LmgAutoMixPlan plan, boolean incoming);
  default void syncLmgAutoMix(long outgoingUs, long incomingUs, long nowMs) {}
  final class Sync {
    public final long outgoingUs, incomingUs, nowMs;
    public Sync(long outgoingUs, long incomingUs, long nowMs) {
      this.outgoingUs = outgoingUs; this.incomingUs = incomingUs; this.nowMs = nowMs;
    }
  }
  final class Update {
    @Nullable public final LmgAutoMixPlan plan;
    public final boolean incoming;
    public Update(@Nullable LmgAutoMixPlan plan, boolean incoming) {
      this.plan = plan; this.incoming = incoming;
    }
  }
}
