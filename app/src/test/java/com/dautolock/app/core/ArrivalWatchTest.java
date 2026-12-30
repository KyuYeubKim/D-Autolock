package com.dautolock.app.core;

import static org.junit.Assert.*;

import org.junit.Test;

public class ArrivalWatchTest {
  private static final long MIN = 60000;

  @Test
  public void comingCloseAfterThreeMinutesAwayIsAnArrivalForFiveMinutes() {
    ArrivalWatch w = new ArrivalWatch();
    w.close(MIN); // Nothing is known before the scan started.
    assertFalse(w.arrived(MIN));
    w.restart(MIN);
    w.close(MIN + ArrivalWatch.AWAY_MS - 1); // Not away long enough.
    assertFalse(w.arrived(MIN + ArrivalWatch.AWAY_MS));
    long back = 20 * MIN;
    w.close(back);
    w.close(back + 5000); // Staying close keeps the same arrival.
    assertTrue(w.arrived(back + 5000));
    assertTrue(w.arrived(back + ArrivalWatch.ARRIVAL_MS));
    assertFalse(w.arrived(back + ArrivalWatch.ARRIVAL_MS + 1));
    assertEquals(20 * MIN - (MIN + ArrivalWatch.AWAY_MS - 1), w.awayMs());
  }

  @Test
  public void proofOfBeingInTheCarEndsTheArrivalAndRestartsTheTimeAway() {
    ArrivalWatch w = new ArrivalWatch();
    w.restart(0);
    w.close(10 * MIN);
    w.inside(11 * MIN);
    assertFalse(w.arrived(11 * MIN));
    w.inside(40 * MIN); // A silent drive, known only from the car audio or the gear.
    w.close(41 * MIN);
    assertFalse(w.arrived(41 * MIN));
    w.restart(60 * MIN); // Phone Bluetooth switched.
    w.close(61 * MIN);
    assertFalse(w.arrived(61 * MIN));
  }
}
