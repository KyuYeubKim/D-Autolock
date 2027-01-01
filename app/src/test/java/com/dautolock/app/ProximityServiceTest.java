package com.dautolock.app;

import static org.junit.Assert.*;

import android.Manifest;
import android.bluetooth.*;
import android.content.*;
import android.os.Looper;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ProximityServiceTest {
  @Test
  public void fourthBleResultStartsUnlockBeforeNextTimerOrUiHeartbeat() throws Exception {
    DApplication app = (DApplication) RuntimeEnvironment.getApplication();
    Controller c = app.controller();
    AccountPersistenceTest.await(c);
    Shadows.shadowOf(app)
        .grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
    BluetoothAdapter adapter = app.getSystemService(BluetoothManager.class).getAdapter();
    Shadows.shadowOf(adapter).setState(BluetoothAdapter.STATE_ON);
    c.settings
        .edit()
        .putString("address", "AA:BB:CC:DD:EE:FF")
        .putInt("nearWaitSeconds", 0)
        .commit();
    org.robolectric.android.controller.ServiceController<ProximityService> lifecycle =
        Robolectric.buildService(ProximityService.class).create();
    ProximityService service = lifecycle.get();
    service.onStartCommand(new Intent(app, ProximityService.class), 0, 1);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    CommandFlowTest.Protocol protocol = new CommandFlowTest.Protocol();
    protocol.locked = true;
    c.cloud = new com.dautolock.app.api.CloudClient(protocol);
    c.vin = "test-car";
    c.pinHash = "test-pin";
    c.capabilities = new org.json.JSONObject().put("functionNo", "1006");
    c.autoEnabled = true;
    java.lang.reflect.Field callbackField = ProximityService.class.getDeclaredField("callback");
    callbackField.setAccessible(true);
    android.bluetooth.le.ScanCallback callback =
        (android.bluetooth.le.ScanCallback) callbackField.get(service);
    for (int i = 0; i < 4; i++) {
      org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10));
      callback.onScanResult(
          1,
          new android.bluetooth.le.ScanResult(
              adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF"),
              null,
              -60, // Near, but not "right at the car" (two readings).
              android.os.SystemClock.elapsedRealtimeNanos()));
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      if (i < 3) assertFalse(c.busy());
    }
    assertTrue(c.busy()); // Only 40 ms elapsed, before the 250 ms or 1 s timers.
    AccountPersistenceTest.await(c);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), protocol.commands);
    // More samples in the same near zone must not create another unlock.
    org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(10));
    callback.onScanResult(
        1,
        new android.bluetooth.le.ScanResult(
            adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF"),
            null,
            -50,
            android.os.SystemClock.elapsedRealtimeNanos()));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertFalse(c.busy());
    lifecycle.destroy();
  }

  @Test
  public void aRestartBySystemResumesWatchingWithTheSavedAutomation() throws Exception {
    // Real log 11-11 11:59: a low-memory kill mid-drive left the app off for 15 minutes, until it
    // was opened. A sticky service is re-created by the system with no intent.
    DApplication app = (DApplication) RuntimeEnvironment.getApplication();
    Controller c = app.controller();
    AccountPersistenceTest.await(c);
    Shadows.shadowOf(app)
        .grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
    Shadows.shadowOf(app.getSystemService(BluetoothManager.class).getAdapter())
        .setState(BluetoothAdapter.STATE_ON);
    c.settings
        .edit()
        .putBoolean("setupRequired", false)
        .putBoolean("autoStart", true)
        .putString("address", "AA:BB:CC:DD:EE:FF")
        .commit();
    com.dautolock.app.api.CloudProtocol p =
        new com.dautolock.app.api.CloudProtocol(com.dautolock.app.api.BydConfig.fromRegion("KR")) {
          @Override
          public void postTokenSecure(
              String endpoint,
              java.util.Map<String, Object> data,
              String vin,
              com.dautolock.app.api.BydApiCallback<org.json.JSONObject> callback) {
            callback.onSuccess(new org.json.JSONObject());
          }
        };
    p.setSignToken("test-session");
    c.cloud = new com.dautolock.app.api.CloudClient(p);
    c.vin = "test-car";
    c.pinHash = "test-pin";
    c.monitoring = c.autoEnabled = false;
    org.robolectric.android.controller.ServiceController<ProximityService> lifecycle =
        Robolectric.buildService(ProximityService.class).create();
    ProximityService service = lifecycle.get();
    assertEquals(android.app.Service.START_STICKY, service.onStartCommand(null, 0, 1));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertTrue(c.monitoring);
    assertTrue(c.autoEnabled); // As the user had it, not observe-only.
    // Re-entries keep it sticky; only the user's stop ends it for good.
    assertEquals(
        android.app.Service.START_STICKY,
        service.onStartCommand(
            new Intent(app, ProximityService.class).putExtra("automatic", true), 0, 2));
    assertEquals(
        android.app.Service.START_NOT_STICKY,
        service.onStartCommand(new Intent(app, ProximityService.class).setAction("STOP"), 0, 3));
    lifecycle.destroy();
  }

  @Test
  public void serviceReconfiguresWithoutTurningOffRequestedAutomaticMode() throws Exception {
    DApplication app = (DApplication) RuntimeEnvironment.getApplication();
    Controller c = app.controller();
    AccountPersistenceTest.await(c);
    Shadows.shadowOf(app)
        .grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
    Shadows.shadowOf(app.getSystemService(BluetoothManager.class).getAdapter())
        .setState(BluetoothAdapter.STATE_ON);
    c.settings
        .edit()
        .putBoolean("setupRequired", false)
        .putString("address", "AA:BB:CC:DD:EE:FF")
        .commit();
    com.dautolock.app.api.CloudProtocol p =
        new com.dautolock.app.api.CloudProtocol(com.dautolock.app.api.BydConfig.fromRegion("KR")) {
          @Override
          public void postTokenSecure(
              String endpoint,
              java.util.Map<String, Object> data,
              String vin,
              com.dautolock.app.api.BydApiCallback<org.json.JSONObject> callback) {
            callback.onSuccess(new org.json.JSONObject());
          }
        };
    p.setSignToken("test-session");
    c.cloud = new com.dautolock.app.api.CloudClient(p);
    c.vin = "test-car";
    c.pinHash = "test-pin";
    org.robolectric.android.controller.ServiceController<ProximityService> lifecycle =
        Robolectric.buildService(ProximityService.class).create();
    ProximityService service = lifecycle.get();
    service.onStartCommand(
        new Intent(app, ProximityService.class).putExtra("automatic", true), 0, 1);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertTrue(c.monitoring);
    assertTrue(c.autoEnabled);
    java.lang.reflect.Field field = ProximityService.class.getDeclaredField("engine");
    field.setAccessible(true);
    Object first = field.get(service);
    c.thresholds(-60, -75, 1, 4, 10);
    Intent reload = Shadows.shadowOf(app).getNextStartedService();
    service.onStartCommand(reload, 0, 2);
    assertTrue(c.monitoring);
    assertTrue(c.autoEnabled);
    assertNotSame(first, field.get(service));
    assertEquals(0, ((com.dautolock.app.core.ProximityEngine) field.get(service)).count());
    lifecycle.destroy();
  }

  @Test
  public void cloudBackoffKeepsBleObservationAndPendingUnlockWithoutSending() throws Exception {
    DApplication app = (DApplication) RuntimeEnvironment.getApplication();
    Controller c = app.controller();
    AccountPersistenceTest.await(c);
    Shadows.shadowOf(app)
        .grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
    Shadows.shadowOf(app.getSystemService(BluetoothManager.class).getAdapter())
        .setState(BluetoothAdapter.STATE_ON);
    c.settings
        .edit()
        .putBoolean("setupRequired", false)
        .putString("address", "AA:BB:CC:DD:EE:FF")
        .commit();
    java.util.concurrent.atomic.AtomicInteger requests =
        new java.util.concurrent.atomic.AtomicInteger();
    com.dautolock.app.api.CloudProtocol protocol =
        new com.dautolock.app.api.CloudProtocol(com.dautolock.app.api.BydConfig.fromRegion("KR")) {
          @Override
          public void postTokenSecure(
              String endpoint,
              java.util.Map<String, Object> data,
              String vin,
              com.dautolock.app.api.BydApiCallback<org.json.JSONObject> callback) {
            requests.incrementAndGet();
            callback.onError("1008", new ServiceBusyException());
          }
        };
    protocol.setSignToken("test-session");
    c.cloud = new com.dautolock.app.api.CloudClient(protocol);
    assertThrows(Exception.class, c.cloud::vehicles);
    org.robolectric.android.controller.ServiceController<ProximityService> lifecycle =
        Robolectric.buildService(ProximityService.class).create();
    ProximityService service = lifecycle.get();
    service.onStartCommand(new Intent(app, ProximityService.class), 0, 1);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    c.autoEnabled = true;
    c.vin = "test-car";
    java.lang.reflect.Field field = ProximityService.class.getDeclaredField("engine");
    field.setAccessible(true);
    com.dautolock.app.core.ProximityEngine engine =
        (com.dautolock.app.core.ProximityEngine) field.get(service);
    for (int i = 0; i < 4; i++) {
      engine.sample(-50, android.os.SystemClock.elapsedRealtime());
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
    }
    assertTrue(c.autoDetail.contains("BYD 1008"));
    assertEquals(-50, c.averageRssi, 0.01);
    assertEquals(
        com.dautolock.app.core.ProximityEngine.Action.UNLOCK,
        engine.pending(android.os.SystemClock.elapsedRealtime()));
    assertEquals(1, requests.get());
    assertTrue(c.monitoring);
    lifecycle.destroy();
    assertTrue(Double.isNaN(c.averageRssi));
  }

  /** A scanning service with automatic mode on and a fake cloud; samples go through the callback. */
  private static final class Rig {
    final DApplication app = (DApplication) RuntimeEnvironment.getApplication();
    final Controller c = app.controller();
    final BluetoothAdapter adapter;
    final CommandFlowTest.Protocol protocol = new CommandFlowTest.Protocol();
    final org.robolectric.android.controller.ServiceController<ProximityService> lifecycle;
    final ProximityService service;
    final android.bluetooth.le.ScanCallback callback;

    Rig(java.util.function.Consumer<SharedPreferences.Editor> settings) throws Exception {
      AccountPersistenceTest.await(c);
      Shadows.shadowOf(app)
          .grantPermissions(
              Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
      adapter = app.getSystemService(BluetoothManager.class).getAdapter();
      Shadows.shadowOf(adapter).setState(BluetoothAdapter.STATE_ON);
      SharedPreferences.Editor edit =
          c.settings
              .edit()
              .putBoolean("setupRequired", false)
              .putString("address", "AA:BB:CC:DD:EE:FF")
              .putInt("nearWaitSeconds", 0);
      settings.accept(edit);
      edit.commit();
      lifecycle = Robolectric.buildService(ProximityService.class).create();
      service = lifecycle.get();
      service.onStartCommand(
          new Intent(app, ProximityService.class).putExtra("automatic", true), 0, 1);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      protocol.locked = true;
      c.cloud = new com.dautolock.app.api.CloudClient(protocol);
      c.vin = "test-car";
      c.pinHash = "test-pin";
      c.capabilities = new org.json.JSONObject().put("functionNo", "1006");
      c.autoEnabled = true;
      java.lang.reflect.Field field = ProximityService.class.getDeclaredField("callback");
      field.setAccessible(true);
      callback = (android.bluetooth.le.ScanCallback) field.get(service);
    }

    void sample(String address, int rssi) {
      callback.onScanResult(
          1,
          new android.bluetooth.le.ScanResult(
              adapter.getRemoteDevice(address),
              null,
              rssi,
              android.os.SystemClock.elapsedRealtimeNanos()));
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    /** One car sample per second (a phone standing by the car), letting the timers run. */
    void standNear(int seconds) throws Exception {
      for (int i = 0; i < seconds; i++) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
        sample("AA:BB:CC:DD:EE:FF", -50);
        AccountPersistenceTest.await(c);
      }
    }

    void idle(int seconds) throws Exception {
      for (int i = 0; i < seconds; i++) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
        AccountPersistenceTest.await(c);
      }
    }

    Object field(String name) throws Exception {
      java.lang.reflect.Field f = ProximityService.class.getDeclaredField(name);
      f.setAccessible(true);
      return f.get(service);
    }

    void reconfigure() {
      Intent reload = Shadows.shadowOf(app).getNextStartedService();
      while (reload != null && !"RECONFIGURE".equals(reload.getAction()))
        reload = Shadows.shadowOf(app).getNextStartedService(); // Skip unrelated service starts.
      assertNotNull(reload);
      service.onStartCommand(reload, 0, 2);
      Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
  }

  @Test
  public void savingThresholdsWhileStandingAtTheCarDoesNotReopenIt() throws Exception {
    // Real log 11-08 17:47–17:48: auto-unlocked, the car re-locked itself ~30 s later (no door
    // opened), the user saved thresholds at the car and the rebuilt engine unlocked it again.
    Rig r = new Rig(e -> {});
    r.standNear(4);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.standNear(30); // Past the command cooldown, still at the car.
    r.protocol.locked = true; // The car's own relock.
    r.c.thresholds(-70, -85, 0, 5, 10);
    r.reconfigure();
    r.standNear(6);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    assertEquals(
        "NEAR", ((com.dautolock.app.core.ProximityEngine) r.field("engine")).handled());
    r.lifecycle.destroy();
  }

  @Test
  public void savedBeaconThresholdsApplyWithoutRestartingTheScan() throws Exception {
    Rig r =
        new Rig(
            e ->
                e.putString("beaconAddress", "DA:20:E8:F2:77:25")
                    .putInt("beaconNear", -78)
                    .putInt("beaconFar", -85));
    Object before = r.field("beaconEngine");
    assertNotNull(before);
    r.c.beaconThresholds(-75, -88);
    r.reconfigure();
    com.dautolock.app.core.ProximityEngine after =
        (com.dautolock.app.core.ProximityEngine) r.field("beaconEngine");
    assertNotSame(before, after);
    // −86 was "far" under the old −85 and is in between under the saved −88.
    long now = android.os.SystemClock.elapsedRealtime();
    after.sample(-86, now);
    assertEquals("중간 거리", after.zone(now));
    r.lifecycle.destroy();
  }

  @Test
  public void ownBleKeySessionGapDoesNotLockTheCarButARealLossStillDoes() throws Exception {
    // Real log 11-08: the car's advertiser (= the BLE-key module) goes quiet ~5 s during every
    // BLE-key connection; with a 5 s loss-lock that read as "signal lost" next to the car.
    com.dautolock.app.watchble.BleAirtime.reset();
    try {
      Rig r = new Rig(e -> e.putInt("lossLockSeconds", 5));
      r.standNear(4);
      assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
      r.standNear(11); // Past the command cooldown.
      long session = android.os.SystemClock.elapsedRealtime();
      com.dautolock.app.watchble.BleAirtime.begin(session); // e.g. a manual BLE-key command.
      r.idle(2);
      com.dautolock.app.watchble.BleAirtime.end(android.os.SystemClock.elapsedRealtime());
      r.idle(6); // 8 s without a car sample: past the 5 s loss-lock, inside the BLE grace.
      assertFalse(r.protocol.commands.contains("LOCKDOOR"));
      r.idle(6); // Grace over and the signal never came back: a real loss still locks.
      assertTrue(r.protocol.commands.contains("LOCKDOOR"));
      r.lifecycle.destroy();
    } finally {
      com.dautolock.app.watchble.BleAirtime.reset();
    }
  }

  /** Approach at -72 (near -66, far -78) until the state read is stored, then one weak reading. */
  private static Rig preparedApproach() throws Exception {
    Rig r = new Rig(e -> e.putInt("near", -66).putInt("far", -78));
    r.c.ble = new CommandFlowTest.FakeBle();
    for (int i = 0; i < 6; i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
      r.sample("AA:BB:CC:DD:EE:FF", -72);
      AccountPersistenceTest.await(r.c);
    }
    assertTrue(CommandFlowTest.log(r.c).contains("reusable=true"));
    return r;
  }

  @Test
  public void aMomentaryDipOnTheWayKeepsThePreparedStateRead() throws Exception {
    // Real log 12-30 22:04, 22:13: the finished read was dropped on a dip and asked again (2.5 s).
    Rig r = preparedApproach();
    Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300));
    r.sample("AA:BB:CC:DD:EE:FF", -90);
    for (int i = 0; i < 8; i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300));
      r.sample("AA:BB:CC:DD:EE:FF", -58);
      AccountPersistenceTest.await(r.c);
    }
    String log = CommandFlowTest.log(r.c);
    assertTrue(log, log.contains("UNLOCK source=approach_prefetch"));
    assertFalse(log, log.contains("UNLOCK source=fresh_query"));
    r.lifecycle.destroy();
  }

  @Test
  public void leavingAgainDropsThePreparedStateRead() throws Exception {
    Rig r = preparedApproach();
    for (int i = 0; i < 6; i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
      r.sample("AA:BB:CC:DD:EE:FF", -95);
    }
    for (int i = 0; i < 12; i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300));
      r.sample("AA:BB:CC:DD:EE:FF", -40);
      AccountPersistenceTest.await(r.c);
    }
    assertFalse(CommandFlowTest.log(r.c).contains("UNLOCK source=approach_prefetch"));
    r.lifecycle.destroy();
  }

  @Test
  public void failedBleKeyUnlockFallsBackToTheCloudInsteadOfCancelling() throws Exception {
    // Real log 11-08 19:31: BLE key status=133, then the cloud fallback was cancelled; the car
    // opened only 40 s later when the beacon triggered a second attempt.
    Rig r = new Rig(e -> {});
    CommandFlowTest.FakeBle fake = new CommandFlowTest.FakeBle();
    fake.succeed = false;
    r.c.ble = fake;
    r.standNear(4);
    assertEquals(1, fake.calls);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.lifecycle.destroy();
  }

  @Test
  public void failedBleKeyLockOnDepartureStillLocksThroughTheCloud() throws Exception {
    // Real log 11-08 22:20: walking away the key was out of range and the car stayed open.
    Rig r = new Rig(e -> e.putInt("lossLockSeconds", 5));
    r.standNear(4);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.standNear(11); // Past the command cooldown.
    CommandFlowTest.FakeBle fake = new CommandFlowTest.FakeBle();
    fake.succeed = false;
    r.c.ble = fake;
    r.idle(8); // The phone is gone.
    assertEquals(1, fake.calls);
    assertTrue(r.protocol.commands.contains("LOCKDOOR"));
    assertTrue(r.protocol.locked);
    r.lifecycle.destroy();
  }

  @Test
  public void lossLockWhosePreflightFirstShowsThePowerOffIsCancelled() throws Exception {
    // Real log 11-09 10:52: sitting in the car (−53) with the power on, then key off. The car signal
    // and the beacon went quiet together, the 5 s loss-lock started, and only its own state read
    // showed the power OFF — so the ignition-off grace came too late and the car locked.
    Rig r = new Rig(e -> e.putInt("lossLockSeconds", 5));
    r.standNear(4);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.protocol.power = 3;
    r.standNear(130); // In the car: past the entry watch, the cooldowns and the anti-flap window.
    r.c.refreshNow();
    r.standNear(3);
    assertEquals(Integer.valueOf(3), r.c.snapshot.power);
    r.protocol.power = 1; // Key off; the app has not read it yet.
    r.idle(12); // Both signals quiet: the loss-lock's preflight is where the power-off shows up.
    assertFalse(r.protocol.commands.contains("LOCKDOOR"));
    // Still sitting there: the signal comes back near and nothing happens.
    r.standNear(5);
    assertFalse(r.protocol.commands.contains("LOCKDOOR"));
    // Walking away afterwards still locks on the weak readings.
    for (int i = 0; i < 25 && !r.protocol.commands.contains("LOCKDOOR"); i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
      r.sample("AA:BB:CC:DD:EE:FF", -95);
      AccountPersistenceTest.await(r.c);
    }
    assertTrue(r.protocol.commands.contains("LOCKDOOR"));
    r.lifecycle.destroy();
  }

  /** The car's head-unit audio connects (car on) and drops (car switched off). */
  private static void carAudio(Controller c, boolean connected) throws Exception {
    String headUnit = "00:11:22:33:44:55";
    // Paired with the 차량 보조 앱 for this car: that pairing names the head unit.
    java.lang.reflect.Field pairing = VehicleLink.class.getDeclaredField("pairing");
    pairing.setAccessible(true);
    pairing.set(c.vehicleLink, com.dautolock.link.Pairing.create());
    java.lang.reflect.Field vehicle = VehicleLink.class.getDeclaredField("vehicle");
    vehicle.setAccessible(true);
    vehicle.set(c.vehicleLink, c.vin);
    java.lang.reflect.Field field = VehicleLink.class.getDeclaredField("address");
    field.setAccessible(true);
    field.set(c.vehicleLink, headUnit);
    c.carAudio.onBroadcast(
        new Intent(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            .putExtra(
                android.bluetooth.BluetoothDevice.EXTRA_DEVICE,
                BluetoothAdapter.getDefaultAdapter().getRemoteDevice(headUnit))
            .putExtra(
                android.bluetooth.BluetoothProfile.EXTRA_STATE,
                connected
                    ? android.bluetooth.BluetoothProfile.STATE_CONNECTED
                    : android.bluetooth.BluetoothProfile.STATE_DISCONNECTED));
  }

  /** Overnight-style absence, then an approach to a car that was meanwhile switched on, locked. */
  private static Rig awayThenPoweredCar(boolean audioKnown, int awaySeconds) throws Exception {
    Rig r = new Rig(e -> e.putBoolean("carAudioHold", true));
    if (audioKnown) {
      carAudio(r.c, true);
      carAudio(r.c, false);
    }
    r.protocol.power = 3;
    r.idle(awaySeconds);
    return r;
  }

  @Test
  public void aPhoneArrivingFromAwayOpensALockedCarThatIsAlreadyOn() throws Exception {
    // Real log 12-30 05:38: seven hours away, the car locked and ON (remote or scheduled start). The
    // automatic unlock was refused until the user opened the app and unlocked by hand.
    Rig r = awayThenPoweredCar(true, 200);
    r.standNear(6);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.lifecycle.destroy();
  }

  @Test
  public void aPoweredCarStaysLockedWithoutProofThatThePhoneCameFromAway() throws Exception {
    Rig r = awayThenPoweredCar(true, 100); // Not away long enough.
    r.standNear(6);
    assertTrue(r.protocol.commands.isEmpty());
    r.lifecycle.destroy();
  }

  @Test
  public void aPoweredCarStaysLockedForAPhoneThatNeverUsedTheCarAudio() throws Exception {
    Rig r = awayThenPoweredCar(false, 200); // A silent drive could not be told from being away.
    r.standNear(6);
    assertTrue(r.protocol.commands.isEmpty());
    r.lifecycle.destroy();
  }

  @Test
  public void aSilentDriveWithTheCarAudioConnectedIsNotTimeAway() throws Exception {
    // Real log 11-10 21:29: the car's advertisements were silent for a whole drive. At a red light the
    // car reads locked, stopped and ON; the signal coming back there must not open the doors.
    Rig r = awayThenPoweredCar(true, 5);
    carAudio(r.c, true);
    r.idle(200);
    carAudio(r.c, false); // Even if the audio drops just then.
    r.standNear(6);
    assertTrue(r.protocol.commands.isEmpty());
    r.lifecycle.destroy();
  }

  @Test
  public void phoneBluetoothBeingOffIsNotTimeAway() throws Exception {
    Rig r = awayThenPoweredCar(true, 200);
    r.app.sendBroadcast(
        new Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    r.standNear(6);
    assertTrue(r.protocol.commands.isEmpty());
    r.lifecycle.destroy();
  }

  @Test
  public void switchingOffWithNoReadStillHoldsTheLostSignalLock() throws Exception {
    // Real log 11-10 21:29–21:34: the whole drive had no status read, so the power-off was never seen
    // and the lost-signal lock started 5 s after switching off (an open door held it). The car's
    // audio dropping now starts the grace by itself.
    Rig r = new Rig(e -> e.putInt("lossLockSeconds", 5));
    r.standNear(4);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.standNear(130); // In and around the car, past every cooldown; the app never reads the power.
    carAudio(r.c, true);
    carAudio(r.c, false); // Switched off.
    r.idle(12); // The car signal went quiet with the power-off.
    assertFalse(r.protocol.commands.contains("LOCKDOOR"));
    // Walking away afterwards still locks on the weak readings.
    for (int i = 0; i < 25 && !r.protocol.commands.contains("LOCKDOOR"); i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
      r.sample("AA:BB:CC:DD:EE:FF", -95);
      AccountPersistenceTest.await(r.c);
    }
    assertTrue(r.protocol.commands.contains("LOCKDOOR"));
    r.lifecycle.destroy();
  }

  private static void carAt(Rig r, int rssi, int seconds) throws Exception {
    for (int i = 0; i < seconds; i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
      r.sample("AA:BB:CC:DD:EE:FF", rssi);
      AccountPersistenceTest.await(r.c);
    }
  }

  @Test
  public void withoutABeaconTheCarSignalAloneTellsGettingInFromStandingBeside() throws Exception {
    // Real log 12-30 17:38–17:42 (no beacon heard): beside the car −61 at best, in it −44.
    com.dautolock.app.watchble.BleAirtime.reset();
    Rig r =
        new Rig(
            e ->
                e.putInt("near", -66)
                    .putInt("far", -78)
                    .putString("beaconAddress", "DA:20:E8:F2:77:25"));
    CommandFlowTest.FakeBle fake = new CommandFlowTest.FakeBle();
    r.c.ble = fake;
    r.protocol.locked = false; // BYD opened it at switch-off.
    r.c.powerOffAt = System.currentTimeMillis();
    carAt(r, -61, 30);
    r.c.powerOffAt = System.currentTimeMillis() - 270000;
    carAt(r, -61, 30);
    assertEquals(0, fake.calls);
    assertTrue(r.c.boardingArmed());
    carAt(r, -44, 15);
    assertEquals(1, fake.calls);
    assertEquals(Controller.START_AUTH_HOLD_MS, fake.holdMs);
    assertTrue(r.protocol.commands.isEmpty());
    r.lifecycle.destroy();
  }

  @Test
  public void aBeaconSettledFarEndsThePowerOffGraceEarly() throws Exception {
    // Same switch-off, but the trunk beacon reads far for 8 s: the user has walked away, so the lock
    // does not wait out the grace (real log 11-10 21:34: beacon −84 while the car signal was silent).
    Rig r =
        new Rig(
            e ->
                e.putInt("lossLockSeconds", 5)
                    .putString("beaconAddress", "DA:20:E8:F2:77:25")
                    .putInt("beaconNear", -60)
                    .putInt("beaconFar", -78));
    r.standNear(4);
    assertEquals(java.util.Collections.singletonList("OPENDOOR"), r.protocol.commands);
    r.standNear(130);
    carAudio(r.c, true);
    carAudio(r.c, false);
    for (int i = 0; i < 6; i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
      r.sample("DA:20:E8:F2:77:25", -92);
      AccountPersistenceTest.await(r.c);
    }
    assertFalse(r.protocol.commands.contains("LOCKDOOR")); // Far only briefly: still the grace.
    for (int i = 0; i < 8 && !r.protocol.commands.contains("LOCKDOOR"); i++) {
      Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
      r.sample("DA:20:E8:F2:77:25", -92);
      AccountPersistenceTest.await(r.c);
    }
    assertTrue(r.protocol.commands.contains("LOCKDOOR"));
    r.lifecycle.destroy();
  }

  @Test
  public void observationPublishesDiagnosticsEvenWithoutAnySignal() throws Exception {
    DApplication app = (DApplication) RuntimeEnvironment.getApplication();
    Controller c = app.controller();
    Shadows.shadowOf(app)
        .grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT);
    BluetoothAdapter adapter = app.getSystemService(BluetoothManager.class).getAdapter();
    Shadows.shadowOf(adapter).setState(BluetoothAdapter.STATE_ON);
    c.settings
        .edit()
        .putBoolean("setupRequired", false)
        .putString("address", "AA:BB:CC:DD:EE:FF")
        .commit();
    org.robolectric.android.controller.ServiceController<ProximityService> lifecycle =
        Robolectric.buildService(ProximityService.class).create();
    ProximityService service = lifecycle.get();
    service.onStartCommand(new Intent(app, ProximityService.class), 0, 1);
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertTrue(c.monitoring);
    assertTrue(c.signalDetail.contains("수신 0회"));
    assertEquals(0, c.signalStrength);
    app.sendBroadcast(
        new Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF));
    Shadows.shadowOf(Looper.getMainLooper()).idle();
    assertTrue(c.monitoring);
    lifecycle.destroy();
    assertFalse(c.monitoring);
  }

  @Test
  public void awayFromTheCarTheScanStatusIsLoggedEveryFiveMinutesOnly() throws Exception {
    // Real log 12-23: a night away filled 96% of the log with "no signal" lines every 15 s.
    Rig r = new Rig(e -> {});
    r.idle(300);
    int before = scanStatusLines(r.c);
    r.idle(1200);
    int away = scanStatusLines(r.c) - before;
    assertTrue("away lines in 20 minutes: " + away, away >= 3 && away <= 6);
    // The car is heard again: logged at once, and every 15 s from then on.
    before = scanStatusLines(r.c);
    r.standNear(2);
    assertTrue(scanStatusLines(r.c) > before);
    before = scanStatusLines(r.c);
    r.standNear(60);
    assertTrue(scanStatusLines(r.c) - before >= 3);
    r.lifecycle.destroy();
  }

  @Test
  public void theLogStaysDetailedWhileEitherSignalOrTheCarAudioIsThere() {
    long day = 86400000;
    assertEquals(300000, ProximityService.diagnosticIntervalMs(day, -1, day, false));
    assertEquals(300000, ProximityService.diagnosticIntervalMs(-1, day, day, false));
    assertEquals(15000, ProximityService.diagnosticIntervalMs(299999, -1, day, false));
    assertEquals(15000, ProximityService.diagnosticIntervalMs(day, 1000, day, false));
    assertEquals(15000, ProximityService.diagnosticIntervalMs(day, day, day, true));
    assertEquals(15000, ProximityService.diagnosticIntervalMs(-1, -1, 60000, false));
  }

  private static int scanStatusLines(Controller c) throws Exception {
    java.util.concurrent.CompletableFuture<String> log =
        new java.util.concurrent.CompletableFuture<>();
    c.diagnostics.snapshot(log::complete);
    return log.get(10, java.util.concurrent.TimeUnit.SECONDS).split("SCAN_STATUS", -1).length - 1;
  }
}
