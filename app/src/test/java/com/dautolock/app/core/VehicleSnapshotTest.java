package com.dautolock.app.core;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Test;

public class VehicleSnapshotTest {
  @Test
  public void livePOnlyCoversUnavailableBrakeAndKeepsOtherStopConditions() throws Exception {
    JSONObject d = parked().put("powerGear", 3).put("epb", JSONObject.NULL);
    assertNull(new VehicleSnapshot(d, now).automaticStopBlock(now, true, -1));
    assertNotNull(new VehicleSnapshot(d, now).automaticStopBlock(now, false, -1));
    assertNotNull(new VehicleSnapshot(d, now).automaticStopBlock(now, true, 0));
    for (Object v : new Object[] {0, 2, false})
      assertNotNull(
          new VehicleSnapshot(new JSONObject(d.toString()).put("epb", v), now)
              .automaticStopBlock(now, true, 1));
    for (String key : new String[] {"speed", "leftFrontDoor"})
      assertNotNull(
          new VehicleSnapshot(new JSONObject(d.toString()).put(key, 1), now)
              .automaticStopBlock(now, true, -1));
    assertNotNull(
        new VehicleSnapshot(new JSONObject(d.toString()).put("leftFrontDoorLock", 1), now)
            .automaticStopBlock(now, true, -1));
    assertNotNull(
        new VehicleSnapshot(new JSONObject(d.toString()).put("time", now - 31000), now)
            .automaticStopBlock(now, true, -1));
  }

  @Test
  public void unavailableBrakeSentinelsAllowOffClimateButNeverOnClimateOrStop() throws Exception {
    for (Object value : new Object[] {"", "--", "NaN", -1, "-1", JSONObject.NULL}) {
      JSONObject d = parked().put("epb", value);
      VehicleSnapshot off = new VehicleSnapshot(d, now);
      assertEquals("unavailable", off.epbStatus);
      assertNull(off.climateBlock(now));
      VehicleSnapshot on = new VehicleSnapshot(d.put("powerGear", 3), now);
      assertNotNull(on.climateBlock(now));
      assertNotNull(on.automaticStopBlock(now));
    }
  }

  @Test
  public void automaticStopRequiresFreshStationaryLockedClosedAndEngagedBrake() throws Exception {
    assertNull(new VehicleSnapshot(parked().put("powerGear", 3), now).automaticStopBlock(now));
    assertNotNull(
        new VehicleSnapshot(parked().put("leftFrontDoor", 1), now).automaticStopBlock(now));
    assertNotNull(
        new VehicleSnapshot(parked().put("leftFrontDoorLock", 1), now).automaticStopBlock(now));
    assertNotNull(new VehicleSnapshot(parked().put("speed", 1), now).automaticStopBlock(now));
    assertNotNull(
        new VehicleSnapshot(parked().put("time", now - 31000), now).automaticStopBlock(now));
  }

  @Test
  public void missingEpbAllowsClimateOnlyForFreshOffAndStationaryVehicle() throws Exception {
    JSONObject d = parked();
    d.remove("epb");
    VehicleSnapshot s = new VehicleSnapshot(d, now);
    assertNull(s.epb);
    assertNull(s.climateBlock(now));
    assertNull(s.manualBlock(true, now)); // Already OFF is skipped without a Stop command.
    assertNotNull(new VehicleSnapshot(d.put("powerGear", 3), now).manualBlock(true, now));
    assertNotNull(new VehicleSnapshot(d.put("powerGear", 3), now).climateBlock(now));
  }

  @Test
  public void climateNeverIgnoresExplicitReleasedOrUnrecognizedBrake() throws Exception {
    assertNotNull(new VehicleSnapshot(parked().put("epb", 0), now).climateBlock(now));
    assertNotNull(new VehicleSnapshot(parked().put("epb", 2), now).climateBlock(now));
    assertNotNull(new VehicleSnapshot(parked().put("epb", false), now).climateBlock(now));
    assertNotNull(new VehicleSnapshot(parked().put("epb", "invalid"), now).climateBlock(now));
    assertNull(new VehicleSnapshot(parked().put("powerGear", 3), now).climateBlock(now));
  }

  @Test
  public void climateBlocksMovingUnknownOrStaleState() throws Exception {
    assertNotNull(new VehicleSnapshot(parked().put("speed", 1), now).climateBlock(now));
    assertNotNull(new VehicleSnapshot(parked().put("powerGear", 2), now).climateBlock(now));
    JSONObject d = parked();
    d.remove("speed");
    assertNotNull(new VehicleSnapshot(d, now).climateBlock(now));
    assertNotNull(new VehicleSnapshot(parked().put("time", now - 31000), now).climateBlock(now));
  }

  @Test
  public void partialLockPayloadDoesNotClaimUnlock() throws Exception {
    JSONObject j = new JSONObject().put("leftFrontDoorLock", 1);
    assertNull(new VehicleSnapshot(j, 1800000000000L).locked);
  }

  private final long now = 1800000000000L;

  private JSONObject parked() throws Exception {
    JSONObject j =
        new JSONObject().put("time", now).put("speed", 0).put("powerGear", 1).put("epb", 1);
    for (String p : new String[] {"leftFront", "rightFront", "leftRear", "rightRear"}) {
      j.put(p + "Door", 0);
      j.put(p + "DoorLock", 2);
    }
    return j;
  }

  @Test
  public void completeParkedStatusAllowsDoors() throws Exception {
    assertNull(new VehicleSnapshot(parked(), now).automaticBlock(true, now));
  }

  @Test
  public void onVehicleCanLockOnlyWhenParkBrakeIsSet() throws Exception {
    assertNull(new VehicleSnapshot(parked().put("powerGear", 3), now).automaticBlock(true, now));
    assertNotNull(
        new VehicleSnapshot(parked().put("powerGear", 3).put("epb", 0), now)
            .automaticBlock(true, now));
  }

  @Test
  public void windowReadbackDoesNotGuessMissingFields() throws Exception {
    JSONObject d = parked();
    assertNull(new VehicleSnapshot(d, now).windowsClosed);
    for (String k :
        new String[] {"leftFrontWindow", "rightFrontWindow", "leftRearWindow", "rightRearWindow"})
      d.put(k, 1);
    assertTrue(new VehicleSnapshot(d, now).windowsClosed);
    d.put("leftFrontWindow", 0);
    assertNull(new VehicleSnapshot(d, now).windowsClosed);
  }

  @Test
  public void missingSpeedDoesNotBecomeZero() throws Exception {
    JSONObject j = parked();
    j.remove("speed");
    VehicleSnapshot s = new VehicleSnapshot(j, now);
    assertNull(s.speed);
    assertNotNull(s.automaticBlock(false, now));
    assertNotNull(s.manualBlock(true, now));
  }

  @Test
  public void onIsNotAutomaticDoorPermission() throws Exception {
    assertNotNull(
        new VehicleSnapshot(parked().put("powerGear", 3), now).automaticBlock(false, now));
  }

  @Test
  public void movingVehicleBlocksEveryManualCommand() throws Exception {
    assertNotNull(new VehicleSnapshot(parked().put("speed", 1), now).manualBlock(false, now));
  }

  @Test
  public void openOrUnknownDoorBlocksLock() throws Exception {
    assertNotNull(
        new VehicleSnapshot(parked().put("leftFrontDoor", 1), now).automaticBlock(true, now));
    JSONObject j = parked();
    j.remove("leftFrontDoor");
    assertNotNull(new VehicleSnapshot(j, now).automaticBlock(true, now));
    assertNotNull(
        new VehicleSnapshot(parked().put("leftFrontDoor", 2), now).automaticBlock(true, now));
  }

  @Test
  public void staleAndFutureTimeFailClosed() throws Exception {
    assertFalse(new VehicleSnapshot(parked().put("time", now - 31000), now).fresh(now));
    assertFalse(new VehicleSnapshot(parked().put("time", now + 6000), now).fresh(now));
    JSONObject j = parked();
    j.remove("time");
    assertFalse(new VehicleSnapshot(j, now).fresh(now));
  }

  @Test
  public void stopRequiresParkingBrake() throws Exception {
    assertNotNull(
        new VehicleSnapshot(parked().put("powerGear", 3).put("epb", 0), now)
            .manualBlock(true, now));
  }

  @Test
  public void unavailableBrakeAllowsOnLockOnlyWithDepartureAndNeverAutomaticStop()
      throws Exception {
    JSONObject d = parked().put("powerGear", 3).put("epb", "--");
    VehicleSnapshot s = new VehicleSnapshot(d, now);
    assertNull(s.automaticBlock(true, now, true));
    assertNotNull(s.automaticBlock(true, now, false));
    assertNotNull(s.automaticBlock(false, now, true));
    assertNotNull(s.automaticStopBlock(now));
    for (Object brake : new Object[] {0, 2, false, "invalid"})
      assertNotNull(new VehicleSnapshot(d.put("epb", brake), now).automaticBlock(true, now, true));
  }

  @Test
  public void departureNeverOverridesMissingMovingStaleOrOpenDoorState() throws Exception {
    JSONObject d = parked().put("powerGear", 3).put("epb", "--");
    assertNotNull(new VehicleSnapshot(d.put("speed", 1), now).automaticBlock(true, now, true));
    d.remove("speed");
    assertNotNull(new VehicleSnapshot(d, now).automaticBlock(true, now, true));
    d.put("speed", 0).put("leftFrontDoor", 1);
    assertNotNull(new VehicleSnapshot(d, now).automaticBlock(true, now, true));
    d.put("leftFrontDoor", 0).put("time", now - 31000);
    assertNotNull(new VehicleSnapshot(d, now).automaticBlock(true, now, true));
  }

  @Test
  public void manualConfirmationCoversOnlyUnavailableBrakeNotUnsafeOrUnknownMotion()
      throws Exception {
    JSONObject d = parked().put("powerGear", 3).put("epb", "--");
    assertNull(new VehicleSnapshot(d, now).manualStopBlock(now, true));
    assertNotNull(new VehicleSnapshot(d, now).manualStopBlock(now, false));
    for (Object brake : new Object[] {0, 2, false, "invalid"})
      assertNotNull(new VehicleSnapshot(d.put("epb", brake), now).manualStopBlock(now, true));
    d.put("epb", "--").put("speed", 1);
    assertNotNull(new VehicleSnapshot(d, now).manualStopBlock(now, true));
    d.remove("speed");
    assertNotNull(new VehicleSnapshot(d, now).manualStopBlock(now, true));
    d.put("speed", 0).put("time", now - 31000);
    assertNotNull(new VehicleSnapshot(d, now).manualStopBlock(now, true));
  }

  @Test
  public void alreadyOffCanBeRecognizedWithoutBrakeButStillRequiresFreshStationaryState()
      throws Exception {
    JSONObject d = parked().put("epb", "--");
    assertNull(new VehicleSnapshot(d, now).manualStopBlock(now, false));
    assertNotNull(new VehicleSnapshot(d.put("speed", 1), now).manualStopBlock(now, true));
  }

  @Test
  public void invalidAndBooleanSpeedFailClosed() throws Exception {
    assertNull(new VehicleSnapshot(parked().put("speed", false), now).speed);
    assertNull(new VehicleSnapshot(parked().put("speed", "NaN"), now).speed);
    assertNull(new VehicleSnapshot(parked().put("speed", -1), now).speed);
  }

  @Test
  public void secondsAndMillisAreUnderstood() {
    assertEquals(now, VehicleSnapshot.timestamp(now / 1000));
    assertEquals(now, VehicleSnapshot.timestamp(now));
  }

  @Test
  public void emptyPayloadIsUnknown() {
    VehicleSnapshot s = new VehicleSnapshot(new JSONObject(), now);
    assertNull(s.locked);
    assertNull(s.power);
    assertNull(s.doorsClosed);
    assertNotNull(s.automaticBlock(false, now));
  }

  @Test
  public void anArrivalOpensAPoweredCarOnlyStoppedLockedAndClosed() throws Exception {
    JSONObject on = parked().put("powerGear", 3);
    for (String side : new String[] {"leftFront", "rightFront", "leftRear", "rightRear"})
      on.put(side + "DoorLock", 2);
    assertNull(new VehicleSnapshot(on, now).automaticUnlockBlock(now, true));
    assertNotNull(new VehicleSnapshot(on, now).automaticUnlockBlock(now, false));
    assertNotNull(new VehicleSnapshot(on, now).automaticUnlockBlock(now + 31000, true));
    assertNotNull(
        new VehicleSnapshot(new JSONObject(on.toString()).put("speed", 3), now)
            .automaticUnlockBlock(now, true));
    assertNotNull(
        new VehicleSnapshot(new JSONObject(on.toString()).put("leftFrontDoor", 1), now)
            .automaticUnlockBlock(now, true));
    assertNotNull(
        new VehicleSnapshot(new JSONObject(on.toString()).put("leftFrontDoorLock", 1), now)
            .automaticUnlockBlock(now, true));
  }
}
