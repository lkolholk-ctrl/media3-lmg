package androidx.media3.exoplayer;

import androidx.media3.common.Timeline;
import java.util.Arrays;

/** Immutable native transition plan for two specific timeline occurrences. */
public final class LmgAutoMixPlan {
  public final Object outgoingWindowUid, incomingWindowUid;
  public final long startUs, entryUs, durationUs, pivotUs;
  private final double[] values;

  public LmgAutoMixPlan(Object outgoingWindowUid, Object incomingWindowUid, double[] values) {
    if (values.length < 10 || values.length > 410000) throw new IllegalArgumentException("AutoMix plan size");
    for (double v : values) if (!Double.isFinite(v)) throw new IllegalArgumentException("AutoMix plan value");
    this.outgoingWindowUid = outgoingWindowUid;
    this.incomingWindowUid = incomingWindowUid;
    this.values = values.clone();
    startUs = (long) (values[3] * 1000);
    entryUs = (long) (values[2] * 1000);
    durationUs = (long) ((values[4] + values[7]) * 1000);
    pivotUs = (long) (values[6] * 1000);
    if (startUs < 0 || entryUs < 0 || durationUs <= 0 || values[1] < .92 || values[1] > 1.08
        || values[0] < 0 || values[0] > 7 || values[0] != Math.floor(values[0]))
      throw new IllegalArgumentException("AutoMix plan geometry");
    if (values.length != 10) {
      if (values.length < 13) throw new IllegalArgumentException("AutoMix plan grids");
      int out = count(values, 11, 200000), in = count(values, 12, 200000);
      int cursor = 13 + out + in;
      if (cursor > values.length || (out == 0) != (in == 0)
          || (out != 0 && (out < 9 || in < 9))) throw new IllegalArgumentException("AutoMix plan grids");
      if (cursor < values.length) {
        if (values[cursor++] != 1) throw new IllegalArgumentException("AutoMix FX version");
        for (int stream = 0; stream < 2; stream++) {
          cursor += 7;
          for (int lane = 0; lane < 6; lane++) {
            int points = count(values, cursor + 1, 256);
            if (points == 0) throw new IllegalArgumentException("Empty AutoMix lane");
            cursor += 2 + points * 2;
          }
          cursor += 1 + count(values, cursor, 64) * 2;
        }
        if (cursor != values.length) throw new IllegalArgumentException("AutoMix FX size");
      } else if (values[0] >= 3 && values[0] <= 6) throw new IllegalArgumentException("Missing AutoMix FX");
    } else if (values[0] >= 3 && values[0] <= 6) throw new IllegalArgumentException("Missing AutoMix FX");
  }

  private static int count(double[] values, int index, int limit) {
    if (index >= values.length || values[index] < 0 || values[index] > limit
        || values[index] != Math.floor(values[index])) throw new IllegalArgumentException("AutoMix FX count");
    return (int) values[index];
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
