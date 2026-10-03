package androidx.media3.exoplayer;

import androidx.media3.common.Timeline;
import java.util.Arrays;

/** Immutable native transition plan for two specific timeline occurrences. */
public final class LmgAutoMixPlan {
  public final Object outgoingWindowUid, incomingWindowUid;
  public final long startUs, entryUs, durationUs, pivotUs;
  private final double[] values;

  public LmgAutoMixPlan(Object outgoingWindowUid, Object incomingWindowUid, double[] values) {
    if (values.length < 10 || values.length > 400013) throw new IllegalArgumentException("AutoMix plan size");
    for (double v : values) if (!Double.isFinite(v)) throw new IllegalArgumentException("AutoMix plan value");
    this.outgoingWindowUid = outgoingWindowUid;
    this.incomingWindowUid = incomingWindowUid;
    this.values = values.clone();
    startUs = (long) (values[3] * 1000);
    entryUs = (long) (values[2] * 1000);
    durationUs = (long) ((values[4] + values[7]) * 1000);
    pivotUs = (long) (values[6] * 1000);
    if (startUs < 0 || entryUs < 0 || durationUs <= 0 || values[1] < .92 || values[1] > 1.08)
      throw new IllegalArgumentException("AutoMix plan geometry");
    if (values.length != 10 && (values.length < 13 || values[11] < 9 || values[12] < 9
        || values[11] > 200000 || values[12] > 200000 || values[11] != Math.floor(values[11])
        || values[12] != Math.floor(values[12]) || values.length != 13 + values[11] + values[12]))
      throw new IllegalArgumentException("AutoMix plan grids");
  }

  public double[] copyValues() { return values.clone(); }

  public boolean matches(Timeline timeline, Object outgoingPeriodUid, Object incomingPeriodUid) {
    return matchesWindow(timeline, outgoingPeriodUid, outgoingWindowUid)
        && matchesWindow(timeline, incomingPeriodUid, incomingWindowUid);
  }

  private static boolean matchesWindow(Timeline timeline, Object periodUid, Object windowUid) {
    int index = timeline.getIndexOfPeriod(periodUid);
    if (index < 0) return false;
    Timeline.Period period = timeline.getPeriod(index, new Timeline.Period());
    Timeline.Window window = timeline.getWindow(period.windowIndex, new Timeline.Window());
    return window.uid.equals(windowUid) && window.firstPeriodIndex == window.lastPeriodIndex
        && !window.isLive() && !window.isDynamic && period.positionInWindowUs == 0;
  }

  @Override public boolean equals(Object other) {
    if (!(other instanceof LmgAutoMixPlan)) return false;
    LmgAutoMixPlan p = (LmgAutoMixPlan) other;
    return outgoingWindowUid.equals(p.outgoingWindowUid) && incomingWindowUid.equals(p.incomingWindowUid)
        && Arrays.equals(values, p.values);
  }
  @Override public int hashCode() { return 31 * outgoingWindowUid.hashCode() + Arrays.hashCode(values); }
}
