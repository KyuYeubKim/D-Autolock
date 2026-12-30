package com.dautolock.app.core;

/**
 * Whether the phone has just come to the car from away, as opposed to being in it. An automatic
 * unlock of a car that is already ON (started remotely or on a schedule, waiting locked) needs this:
 * the same readings — locked, stopped, ON — also describe a car waiting at a red light with the
 * phone inside.
 *
 * <ul>
 *   <li>{@link #close}: the car or its beacon was heard above the far threshold. After at least
 *       {@link #AWAY_MS} without one, it starts an arrival, good for {@link #ARRIVAL_MS}.
 *   <li>{@link #inside}: proof that the phone is with the car (its audio connected, the Bridge
 *       reporting a gear other than P). It ends any arrival and restarts the time away, so a drive
 *       during which the car's advertisements were silent never counts as being away.
 *   <li>{@link #restart}: nothing is known from before (scan start, phone Bluetooth switched).
 * </ul>
 *
 * Times are monotonic (SystemClock.elapsedRealtime). Thread-safe.
 */
public final class ArrivalWatch {
  public static final long AWAY_MS = 3 * 60 * 1000, ARRIVAL_MS = 5 * 60 * 1000;
  private long lastHere = -1, arrivedAt = -1, away;

  public synchronized void restart(long now) {
    lastHere = now;
    arrivedAt = -1;
  }

  public synchronized void close(long now) {
    if (lastHere >= 0 && now - lastHere >= AWAY_MS) {
      arrivedAt = now;
      away = now - lastHere;
    }
    if (lastHere >= 0) lastHere = Math.max(lastHere, now);
  }

  public synchronized void inside(long now) {
    lastHere = Math.max(lastHere, now);
    arrivedAt = -1;
  }

  public synchronized boolean arrived(long now) {
    return arrivedAt >= 0 && now >= arrivedAt && now - arrivedAt <= ARRIVAL_MS;
  }

  /** How long the phone was away before the latest arrival, for the log. */
  public synchronized long awayMs() {
    return away;
  }
}
