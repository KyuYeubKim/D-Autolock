package com.dautolock.app;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.*;
import com.dautolock.app.api.CloudClient;
import com.dautolock.app.core.BeaconCombine;
import com.dautolock.app.core.ProximityEngine;
import com.dautolock.app.watchble.BleAirtime;
import java.util.*;

public final class ProximityService extends Service {
  private Controller controller;
  private BluetoothLeScanner scanner;
  private volatile ProximityEngine engine;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private volatile boolean scanning;
  private boolean autoAttempt;
  private boolean notificationAutomatic;
  private long lastScanAttempt;
  private long nextUnlockCheck;
  private long watchdogIntervalMs = 120000;
  private String lastDiagnosticReason = "";
  private long nextPreflight, lastDiagnostic = -15000, lastCount = -1, started, lastIgnored = -5000;
  private long lastIgnitionGraceLog = -15000, lastCarAudioLog = -15000, lastBleKeyGapLog = -15000;
  // After a lock was refused for an unconfirmed departure with the car ON: no new cloud check before
  // this time unless the departure is now sure (far for SURE_DEPARTURE_MS, or the signal lost).
  private long lockRetryAt;
  private static final long SURE_DEPARTURE_MS = 8000, DEPARTURE_RETRY_MS = 30000;
  private static final long DEPARTURE_RETRY_MAX_MS = 120000;
  // Phase 2 beacon combine: time of the last lock (flap mute) and when a beacon-held lock started.
  private long lastLockAt = -1, lockHoldSince = -1;
  // Auxiliary beacon engine — fed in parallel and shown/logged, but not yet used in any decision.
  private volatile ProximityEngine beaconEngine;
  private String beaconAddr = "";
  private String beaconName = "";
  private String primaryAddr = "";
  // Watch-key BLE device — scanned only to log its advertisement RSSI (feasibility data for a future
  // BLE-only proximity mode). It never feeds the lock/unlock engine.
  private String watchKeyAddr = "";
  private long lastWatchKeyAdv = -1;
  private int deviceType;
  private volatile String radioStatus = "BLE 검색 중";
  private final Runnable restartScan =
      () -> {
        if (!scanning) return;
        if (Build.VERSION.SDK_INT >= 31
            && (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED)) {
          controller.note("주변 기기 권한이 없어 관찰을 종료합니다");
          stopSelf();
          return;
        }
        try {
          BluetoothManager manager = getSystemService(BluetoothManager.class);
          BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
          if (adapter == null || !adapter.isEnabled()) return;
          lastScanAttempt = SystemClock.elapsedRealtime();
          if (scanner != null)
            try {
              scanner.stopScan(this.callback);
            } catch (SecurityException ignored) {
            }
          scanner = adapter.getBluetoothLeScanner();
          if (scanner == null) throw new IllegalStateException("scanner unavailable");
          List<ScanFilter> filters = new ArrayList<>();
          filters.add(
              new ScanFilter.Builder()
                  .setDeviceAddress(controller.settings.getString("address", ""))
                  .build());
          addBeaconFilters(filters);
          watchKeyAddr = controller.watchKeyMac();
          addWatchKeyFilter(filters);
          scanner.startScan(
              filters,
              new ScanSettings.Builder()
                  .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                  .setReportDelay(0)
                  .build(),
              this.callback);
          // A restart does not end a silent stretch; only a key that appears or vanishes changes it.
          if (watchKeyAddr.isEmpty()) controller.keyWatchStopped();
          else if (controller.keySilentMs(SystemClock.elapsedRealtime()) < 0)
            controller.keyWatchStarted(SystemClock.elapsedRealtime());
          radioStatus = "BLE 검색 중";
          controller.diagnostics.record("SCAN_RESTART", "requested=true");
        } catch (SecurityException e) {
          controller.note("주변 기기 권한이 없어 관찰을 종료합니다");
          controller.diagnostics.record("SCAN_PERMISSION_DENIED", "restart=true");
          stopSelf();
        } catch (Exception e) {
          radioStatus = "BLE 재검색 실패";
          controller.diagnostics.record("SCAN_RESTART_ERROR", e.getClass().getSimpleName());
        }
      };
  private final BroadcastReceiver radio =
      new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
          controller.carAudio.onBroadcast(i);
          if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) {
            int state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            // Silence while the phone's own Bluetooth is off says nothing about being away.
            controller.arrival.restart(SystemClock.elapsedRealtime());
            if (state == BluetoothAdapter.STATE_OFF) {
              radioStatus = "휴대폰 Bluetooth OFF";
              controller.note("블루투스 OFF · 이전 수신 기록이 있으면 신호 끊김 잠금 조건을 계속 확인합니다");
            } else if (state == BluetoothAdapter.STATE_ON) {
              handler.removeCallbacks(restartScan);
              handler.postDelayed(restartScan, 1000);
            }
          }
        }
      };
  private final ScanCallback callback =
      new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult result) {
          accept(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
          for (ScanResult result : results) accept(result);
        }

        @Override
        public void onScanFailed(int code) {
          controller.diagnostics.record("SCAN_FAILED", "code=" + code);
          radioStatus = "BLE 검색 실패 (" + code + ")";
          controller.note(radioStatus + " · 30초 후 재검색. 이전 수신 기록의 신호 끊김 잠금 조건은 유지됩니다");
          handler.removeCallbacks(restartScan);
          handler.postDelayed(restartScan, 30000);
        }
      };
  static final long DIAGNOSTIC_MS = 15000, DIAGNOSTIC_AWAY_MS = 300000, DIAGNOSTIC_AWAY_AFTER_MS = 300000;

  /**
   * How often an unchanged SCAN_STATUS is logged. Real log 12-23: 11 hours away from the car wrote
   * "no signal" every 15 s, 96% of the bounded log, and pushed out the drives of the day before.
   * Ages are -1 when that signal was never heard; a state change is logged at once either way.
   */
  static long diagnosticIntervalMs(
      long carAge, long beaconAge, long sinceStart, boolean carAudioConnected) {
    long car = carAge < 0 ? sinceStart : carAge;
    long beacon = beaconAge < 0 ? sinceStart : beaconAge;
    return !carAudioConnected && Math.min(car, beacon) >= DIAGNOSTIC_AWAY_AFTER_MS
        ? DIAGNOSTIC_AWAY_MS
        : DIAGNOSTIC_MS;
  }

  private final Runnable heartbeat =
      new Runnable() {
        public void run() {
          if (!scanning) return;
          long now = SystemClock.elapsedRealtime();
          if (controller.carAudio.connected()) controller.arrival.inside(now);
          // One line per silent stretch of the key module: is another app holding it (linked=yes),
          // or is it out of range? (11-10 21:29: silent for a whole drive with the phone in the car.)
          // A held start-authorization key connection ends once the beacon has the phone away.
          if (com.dautolock.app.watchble.BleAirtime.holding(now) && beaconSaysAway(now))
            controller.releaseKeyHold("beacon_far");
          // Getting into the open, switched-off car: authorize the start over the key (step 2).
          controller.boarding(now, inCar(now));
          long keySilent = controller.keySilentMs(now);
          if (keySilent >= Controller.KEY_SILENT_SKIP_MS && controller.firstKeySilentReport())
            controller.diagnostics.record(
                "CAR_KEY_SILENT",
                "silentMs="
                    + keySilent
                    + " linked="
                    + controller.keyLinked()
                    + " beacon="
                    + (beaconEngine != null && beaconEngine.fresh(now)
                        ? Math.round(beaconEngine.rssi())
                        : "none")
                    + " carAudio="
                    + controller.carAudio.connected());
          if ((engine.age(now) >= 60000 || (engine.count() == 0 && now - started >= 60000))
              && now - lastScanAttempt >= watchdogIntervalMs) {
            lastScanAttempt = now;
            controller.diagnostics.record(
                "SCAN_WATCHDOG",
                "noSamplesMs=" + engine.age(now) + " restart=true nextMs=" + watchdogIntervalMs);
            restartScan.run();
            // Out of range for long: restarting every 2 minutes only costs battery. Back off to 16 min.
            watchdogIntervalMs = Math.min(960000, watchdogIntervalMs * 2);
          }
          if (notificationAutomatic != controller.autoEnabled) {
            notificationAutomatic = controller.autoEnabled;
            getSystemService(NotificationManager.class)
                .notify(
                    DoorNotifications.ONGOING_ID,
                    DoorNotifications.ongoing(ProximityService.this, notificationAutomatic));
          }
          boolean fresh = engine.fresh(now);
          controller.averageRssi = fresh ? engine.rssi() : Double.NaN;
          long cloudWait = controller.cloud.backoffMillis();
          controller.signal =
              engine.zone(now) + (fresh ? " · " + engine.raw() + " dBm" : " · — dBm");
          controller.signalStrength = fresh ? ProximityEngine.strength(engine.rssi()) : 0;
          controller.signalDetail =
              "평균 "
                  + (fresh ? Math.round(engine.rssi()) + " dBm" : "—")
                  + " · 수신 "
                  + engine.count()
                  + "회 · "
                  + (engine.age(now) < 0 ? "없음" : engine.age(now) / 1000 + "초 전")
                  + "\n접근 ≥ "
                  + controller.settings.getInt("near", Controller.DEFAULT_NEAR)
                  + " / 이탈 ≤ "
                  + controller.settings.getInt("far", Controller.DEFAULT_FAR)
                  + " dBm\n대기 "
                  + controller.settings.getInt("nearWaitSeconds", Controller.DEFAULT_NEAR_WAIT)
                  + "초 / "
                  + controller.settings.getInt("farWaitSeconds", Controller.DEFAULT_FAR_WAIT)
                  + "초 · 신호 끊김 "
                  + controller.settings.getInt("lossLockSeconds", Controller.DEFAULT_LOSS)
                  + "초";
          controller.signalDetail += "\n" + radioStatus;
          if (engine.count() == 0 && now - started >= 10000)
            controller.signalDetail +=
                "\n"
                    + (deviceType == BluetoothDevice.DEVICE_TYPE_CLASSIC
                        ? "선택 기기는 일반 Bluetooth입니다. 차량 BLE 기기를 다시 검색하세요."
                        : "선택 주소에서 BLE 광고를 받지 못했습니다. 차량 기기·권한·전원 OFF 시 광고 여부를 확인하세요.");
          if (beaconEngine != null) {
            boolean beaconFresh = beaconEngine.fresh(now);
            controller.beaconRssi = beaconFresh ? beaconEngine.rssi() : Double.NaN;
            controller.beaconStrength = beaconFresh ? ProximityEngine.strength(beaconEngine.rssi()) : 0;
            controller.beaconSignal =
                beaconEngine.zone(now) + (beaconFresh ? " · " + beaconEngine.raw() + " dBm" : " · — dBm");
            controller.beaconDetail =
                "보조 평균 "
                    + (beaconFresh ? Math.round(beaconEngine.rssi()) + " dBm" : "—")
                    + " · 수신 "
                    + beaconEngine.count()
                    + "회 · "
                    + (beaconEngine.age(now) < 0 ? "없음" : beaconEngine.age(now) / 1000 + "초 전")
                    + "\n보조 접근 ≥ "
                    + controller.settings.getInt("beaconNear", Controller.DEFAULT_BEACON_NEAR)
                    + " / 이탈 ≤ "
                    + controller.settings.getInt("beaconFar", Controller.DEFAULT_BEACON_FAR)
                    + " dBm";
          } else {
            controller.beaconRssi = Double.NaN;
            controller.beaconStrength = 0;
            controller.beaconSignal = "보조 신호 없음";
            controller.beaconDetail = "";
          }
          controller.autoDetail =
              (controller.autoEnabled ? "자동 제어 ON · " : "관찰 모드 · 자동 제어 OFF\n") + engine.reason(now);
          if (controller.autoEnabled) {
            if (autoAttempt) controller.autoDetail += "\n차량 상태 조회 / 명령 결과 확인 중";
            else if (cloudWait > 0)
              controller.autoDetail +=
                  "\nBYD 1008 · 재확인까지 " + ((cloudWait + 999) / 1000) + "초 · 계정 유지";
            else if (nextPreflight > now)
              controller.autoDetail +=
                  "\n미전송 조건 재검토까지 " + ((nextPreflight - now + 999) / 1000) + "초";
            else if (controller.busy()) controller.autoDetail += "\n다른 요청 완료 대기 · 감지 조건 유지";
          }
          // One line per second filled ~90% of the bounded log. Record state changes and a
          // 15-second heartbeat instead (decisions are logged separately as PROXIMITY_READY etc.),
          // and only every 5 minutes while the phone is away from the car.
          String diagnosticReason = engine.zone(now) + "|" + engine.reason(now) + "|" + controller.busy();
          if (now - lastDiagnostic >= 1000
              && (!diagnosticReason.equals(lastDiagnosticReason)
                  || now - lastDiagnostic
                      >= diagnosticIntervalMs(
                          engine.age(now),
                          beaconEngine == null ? -1 : beaconEngine.age(now),
                          now - started,
                          controller.carAudio.connected()))) {
            lastDiagnosticReason = diagnosticReason;
            controller.diagnostics.record(
                "SCAN_STATUS",
                engine.diagnostic(now)
                    + " auto="
                    + controller.autoEnabled
                    + " busy="
                    + controller.busy()
                    + " cloudWaitMs="
                    + cloudWait
                    + (beaconEngine != null ? " | 보조 " + beaconEngine.diagnostic(now) : "")
                    + " "
                    + engine.reason(now));
            lastDiagnostic = now;
            lastCount = engine.count();
          }
          evaluate();
          if (!autoAttempt && !controller.busy())
            controller.pollEntry(
                () ->
                    scanning
                        && engine.fresh(SystemClock.elapsedRealtime())
                        && engine.rssi() > controller.settings.getInt("far", Controller.DEFAULT_FAR));
          controller.changed();
          handler.postDelayed(this, 1000);
        }
      };

  private ProximityEngine.Action readyAction = ProximityEngine.Action.NONE;
  private long readyAt;
  private final Runnable decisionTick =
      new Runnable() {
        @Override
        public void run() {
          if (!scanning) return;
          evaluate();
          handler.postDelayed(this, 250);
        }
      };

  /** Main-thread decisions: each BLE result immediately, with a timer for loss/busy recovery. */
  private void evaluate() {
    if (!scanning || engine == null) return;
    long now = SystemClock.elapsedRealtime();
    if (!controller.autoEnabled) {
      readyAction = ProximityEngine.Action.NONE;
      controller.discardApproachPreflight();
      return;
    }
    if (!engine.mayStillArrive(now)) controller.discardApproachPreflight();
    long cloudWait = controller.cloud.backoffMillis();
    ProximityEngine.Action pending = engine.pending(now);
    if (pending != readyAction) {
      // A departure ends the unlock in-use backoff (signal flicker inside the car must not reset it).
      if (pending == ProximityEngine.Action.LOCK) {
        controller.unlockInUseBlocks = 0;
        nextUnlockCheck = 0;
      }
      // Back near the car: a later departure starts fresh, without the refused-lock wait.
      if (pending == ProximityEngine.Action.UNLOCK) {
        controller.lockDepartureBlocks = 0;
        lockRetryAt = 0;
      }
      readyAction = pending;
      readyAt = now;
      if (pending != ProximityEngine.Action.NONE)
        controller.diagnostics.record("PROXIMITY_READY", pending + " " + engine.diagnostic(now));
    }
    // A lost-signal lock right after the ignition turns off is the car's Bluetooth cycling, not the
    // phone leaving (both the BLE advert and the Bridge drop together). Hold it off during the grace,
    // but only when the phone was still near as the signal dropped — a real departure weakens to far
    // first (real log: left while suppressed, had to lock by hand), and that still locks, as does a
    // genuinely gone signal once the grace ends.
    boolean ignitionGraceSkip = ignitionGraceHolds(engine, pending, now);
    if (ignitionGraceSkip && now - lastIgnitionGraceLog >= 15000) {
      controller.diagnostics.record(
          "LOSS_LOCK_SKIP",
          "reason=ignition_off_grace source="
              + controller.ignitionOffSource()
              + " "
              + engine.diagnostic(now));
      lastIgnitionGraceLog = now;
    }
    // Our own BLE-key connection makes the car's advertiser (the vehicle-BLE distance signal) go
    // quiet for ~5 s, so a signal loss during it or just after is not the phone leaving. Only the
    // lost-signal lock is held off, and only briefly; a far (fresh) reading still locks normally.
    boolean bleKeyGapSkip =
        !ignitionGraceSkip
            && pending == ProximityEngine.Action.LOCK
            && engine.lossLockPending(now)
            && BleAirtime.quiet(now);
    if (bleKeyGapSkip && now - lastBleKeyGapLog >= 15000) {
      controller.diagnostics.record(
          "LOSS_LOCK_SKIP", "reason=ble_key_session " + engine.diagnostic(now));
      lastBleKeyGapLog = now;
    }
    ProximityEngine.Action action =
        ignitionGraceSkip || bleKeyGapSkip ? ProximityEngine.Action.NONE : pending;
    // Combine with the auxiliary beacon — open or lock on EITHER signal, but never lock while the
    // other one still has the phone at the car. A dead beacon neither blocks nor causes a lock, a
    // long hold locks anyway, and a beacon-only re-open is muted briefly after a lock. With no
    // beacon (or combine off) this is the vehicle decision unchanged.
    final ProximityEngine checkedEngine;
    final ProximityEngine.Action commandAction;
    final ProximityEngine primaryEngine = engine;
    if (beaconEngine != null && controller.settings.getBoolean("beaconCombine", true)) {
      boolean beaconFresh = beaconEngine.fresh(now);
      BeaconCombine.Decision decision =
          BeaconCombine.decide(
              action,
              beaconEngine.pending(now),
              beaconFresh,
              beaconFresh && beaconEngine.lastReadingNear(),
              engine.lastReadingNear(),
              now,
              lastLockAt,
              lockHoldSince);
      if (decision == BeaconCombine.Decision.HOLD) {
        if (lockHoldSince < 0) {
          lockHoldSince = now;
          controller.diagnostics.record(
              "BEACON_LOCK_HOLD", "beacon still near · " + beaconEngine.diagnostic(now));
        }
        checkedEngine = engine;
        commandAction = ProximityEngine.Action.NONE;
      } else {
        lockHoldSince = -1;
        checkedEngine =
            decision == BeaconCombine.Decision.UNLOCK_BEACON
                    || decision == BeaconCombine.Decision.LOCK_BEACON
                ? beaconEngine
                : engine;
        commandAction =
            decision == BeaconCombine.Decision.UNLOCK_PRIMARY
                    || decision == BeaconCombine.Decision.UNLOCK_BEACON
                ? ProximityEngine.Action.UNLOCK
                : decision == BeaconCombine.Decision.LOCK
                        || decision == BeaconCombine.Decision.LOCK_BEACON
                    ? ProximityEngine.Action.LOCK
                    : ProximityEngine.Action.NONE;
      }
    } else {
      checkedEngine = engine;
      commandAction = action;
    }
    // This phone's audio/call Bluetooth is on the car's head unit: it is in (or right at) the car.
    // No automatic door command; walking away drops that connection, then the usual rules apply.
    boolean carAudioHold = commandAction != ProximityEngine.Action.NONE && controller.inCarByAudio();
    if (carAudioHold && now - lastCarAudioLog >= 15000) {
      controller.diagnostics.record("CAR_AUDIO_HOLD", commandAction + " " + engine.diagnostic(now));
      lastCarAudioLog = now;
    }
    // A lock refused for an unconfirmed departure (car ON) is not re-checked every 15 s: it waits
    // for a sure departure, or the backoff, so a phone hovering near the car is not polled for.
    boolean lockRetryReady =
        commandAction != ProximityEngine.Action.LOCK
            || now >= lockRetryAt
            || (primaryEngine.departureConfirmed(now)
                && (!primaryEngine.fresh(now)
                    || primaryEngine.farFor(now) >= SURE_DEPARTURE_MS));
    if (controller.autoEnabled
        && !autoAttempt
        && !carAudioHold
        && lockRetryReady
        && cloudWait == 0
        && now >= nextPreflight
        && (commandAction != ProximityEngine.Action.UNLOCK || now >= nextUnlockCheck)
        && commandAction != ProximityEngine.Action.NONE) {
      CloudClient.Command command =
          commandAction == ProximityEngine.Action.UNLOCK
              ? CloudClient.Command.UNLOCK
              : CloudClient.Command.LOCK;
      autoAttempt = true;
      checkedEngine.beginCheck(commandAction, now);
      boolean accepted =
          controller.automaticCommand(
              command,
              // canDispatch, not stillValid: after a failed BLE key attempt the cloud fallback runs
              // with the proposal already claimed (consumed) for this same command.
              // Asked again after the state read: that read is often where the app first sees the
              // power-off, after a lost-signal lock had already started (ignitionGraceHolds).
              () -> {
                long at = SystemClock.elapsedRealtime();
                if (!sameEngine(checkedEngine) || !checkedEngine.canDispatch(commandAction, at))
                  return false;
                if (!ignitionGraceHolds(checkedEngine, commandAction, at)) return true;
                controller.diagnostics.record(
                    "LOSS_LOCK_SKIP",
                    "reason=ignition_off_at_check " + checkedEngine.diagnostic(at));
                return false;
              },
              () ->
                  sameEngine(checkedEngine)
                      && checkedEngine.claim(commandAction, SystemClock.elapsedRealtime()),
              () -> {
                if (sameEngine(checkedEngine))
                  checkedEngine.alreadySatisfied(commandAction, SystemClock.elapsedRealtime());
              },
              () ->
                  handler.post(
                      () -> {
                        autoAttempt = false;
                        checkedEngine.endCheck();
                        long completed = SystemClock.elapsedRealtime();
                        // Unlock-only in-use backoff: a powered car with the phone inside is not
                        // polled every 18 s. LOCK is never delayed so a departure locks promptly.
                        boolean unlockAction = commandAction == ProximityEngine.Action.UNLOCK;
                        long recheck = unlockAction ? controller.automaticRecheckMs(true) : 15000;
                        if (recheck > 15000)
                          controller.diagnostics.record(
                              "AUTO_RECHECK_BACKOFF",
                              commandAction + " delayMs=" + recheck + " reason=vehicle_in_use");
                        nextUnlockCheck = recheck > 15000 ? completed + recheck : 0;
                        int refused = controller.lockDepartureBlocks;
                        if (commandAction == ProximityEngine.Action.LOCK && refused > 0) {
                          long wait =
                              Math.min(
                                  DEPARTURE_RETRY_MAX_MS,
                                  DEPARTURE_RETRY_MS << Math.min(3, refused - 1));
                          lockRetryAt = completed + wait;
                          controller.diagnostics.record(
                              "AUTO_RECHECK_BACKOFF",
                              "LOCK delayMs=" + wait + " reason=departure_unconfirmed_power_on");
                        } else if (commandAction == ProximityEngine.Action.LOCK) lockRetryAt = 0;
                        nextPreflight =
                            sameEngine(checkedEngine)
                                    && checkedEngine.pending(completed) == commandAction
                                ? completed + 15000
                                : 0;
                        evaluate();
                      }),
              // Departure (which may lead to the automatic Stop) is always the vehicle BLE's call,
              // even when the beacon triggered the lock.
              () ->
                  sameEngine(primaryEngine)
                      && primaryEngine.departureConfirmed(SystemClock.elapsedRealtime()),
              readyAt);
      if (!accepted) {
        autoAttempt = false;
        checkedEngine.endCheck();
      } else {
        if (commandAction == ProximityEngine.Action.LOCK) lastLockAt = now;
        controller.diagnostics.record(
            "AUTO_CHECK",
            commandAction
                + " source="
                + (checkedEngine == beaconEngine
                    ? "beacon"
                    : checkedEngine.fresh(now) ? "signal" : "signal_loss")
                + " "
                + checkedEngine.diagnostic(now));
      }
    }
    if (!autoAttempt
        && pending == ProximityEngine.Action.NONE
        && cloudWait == 0
        && now >= nextPreflight
        && now >= nextUnlockCheck
        && !controller.busy()
        && !controller.inCarByAudio()
        && engine.approaching(now)) {
      ProximityEngine preparingEngine = engine;
      controller.prefetchUnlock(
          () ->
              scanning
                  && engine == preparingEngine
                  && preparingEngine.mayStillArrive(SystemClock.elapsedRealtime()),
          () -> handler.post(this::evaluate));
    }
  }

  private void accept(ScanResult result) {
    if (Looper.myLooper() != handler.getLooper()) {
      handler.post(() -> accept(result));
      return;
    }
    if (!scanning || engine == null) return;
    watchdogIntervalMs = 120000; // Advertisements arrive again: restore the normal watchdog.
    long now = SystemClock.elapsedRealtime(), sampleAt = result.getTimestampNanos() / 1000000;
    if (now - sampleAt > 3000 || sampleAt > now) {
      if (now - lastIgnored > 5000) {
        lastIgnored = now;
        controller.diagnostics.record("SAMPLE_IGNORED", "ageMs=" + (now - sampleAt));
      }
      return;
    }
    String addr = result.getDevice().getAddress();
    android.bluetooth.le.ScanRecord record = result.getScanRecord();
    String name = record == null ? null : record.getDeviceName();
    // Observation only (no return): log the watch-key device's advertisement RSSI, throttled. Tells us
    // whether that device advertises a usable distance signal (a future BLE-only proximity mode). It
    // does not steal the sample — the primary/beacon routing below still runs.
    if (!watchKeyAddr.isEmpty() && addr != null && addr.equalsIgnoreCase(watchKeyAddr))
      controller.keyAdvertSeen(now);
    if (!watchKeyAddr.isEmpty()
        && addr != null
        && addr.equalsIgnoreCase(watchKeyAddr)
        && now - lastWatchKeyAdv > 10000) {
      lastWatchKeyAdv = now;
      controller.diagnostics.record(
          "WATCHKEY_ADV", "rssi=" + result.getRssi() + " ageMs=" + (now - sampleAt));
    }
    if (beaconEngine != null
        && ((addr != null && addr.equalsIgnoreCase(beaconAddr))
            || (!beaconName.isEmpty() && beaconName.equals(name)))) {
      // Observe-only: feed the beacon engine for display/logging; it does not drive any decision yet.
      // Routed by address OR advertised name so a static-random / changed beacon MAC still matches.
      beaconEngine.sample(result.getRssi(), sampleAt);
      if (beaconEngine.notFar(now)) controller.arrival.close(now);
      return;
    }
    // Only the chosen vehicle device feeds the lock/unlock engine: the beacon name filter can deliver
    // other devices, which must never be treated as the car.
    if (addr == null || primaryAddr.isEmpty() || !addr.equalsIgnoreCase(primaryAddr)) return;
    engine.sample(result.getRssi(), sampleAt);
    if (engine.notFar(now)) controller.arrival.close(now);
    evaluate();
  }

  @Override
  public void onCreate() {
    super.onCreate();
    controller = ((DApplication) getApplication()).controller();
    DoorNotifications.channels(this);
    IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
    for (String action : CarAudio.ACTIONS) filter.addAction(action);
    if (Build.VERSION.SDK_INT >= 33) registerReceiver(radio, filter, Context.RECEIVER_EXPORTED);
    else registerReceiver(radio, filter);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int id) {
    if (intent == null) return restartedBySystem();
    if (intent != null && "STOP".equals(intent.getAction())) {
      controller.note("거리 관찰을 종료했습니다");
      stopSelf();
      return START_NOT_STICKY;
    }
    boolean automatic =
        intent != null && intent.getBooleanExtra("automatic", false) && controller.setupReady();
    boolean hasAutomatic = intent != null && intent.hasExtra("automatic");
    // Every startForegroundService() delivery must call startForeground() promptly, including the
    // already-scanning re-entries (RESCAN/RECONFIGURE/automatic toggle); otherwise the OS can kill
    // the process (RemoteServiceException) and the whole proximity/lock loop stops. startForeground
    // is idempotent when already in the foreground.
    try {
      promoteForeground(hasAutomatic || !scanning ? automatic : notificationAutomatic);
    } catch (Exception e) {
      controller.note(e.getMessage() == null ? "거리 관찰을 시작하지 못했습니다" : e.getMessage());
      stopSelf();
      return START_NOT_STICKY;
    }
    if (scanning) {
      if (intent != null && "RECONFIGURE".equals(intent.getAction())) {
        controller.discardApproachPreflight();
        readyAction = ProximityEngine.Action.NONE;
        // New thresholds, same visit: keep what was already handled so saving at the car does not
        // reopen it. The beacon engine is rebuilt too — it used to keep its old thresholds/waits
        // until the next full scan start, so a saved beacon value silently did nothing.
        ProximityEngine previous = engine;
        engine = controller.proximityEngine();
        engine.continueFrom(previous);
        if (beaconEngine != null) {
          ProximityEngine previousBeacon = beaconEngine;
          beaconEngine = controller.beaconProximityEngine();
          beaconEngine.continueFrom(previousBeacon);
        }
        nextPreflight = 0;
        started = SystemClock.elapsedRealtime();
        controller.averageRssi = Double.NaN;
        controller.diagnostics.record(
            "SCAN_RECONFIGURE",
            "freshSamplesRequired=true handledKept="
                + engine.handled()
                + (beaconEngine != null ? " beaconHandledKept=" + beaconEngine.handled() : ""));
      }
      if (intent != null && "RESCAN".equals(intent.getAction())) restartScan.run();
      if (intent != null && intent.hasExtra("automatic")) controller.autoEnabled = automatic;
      controller.changed();
      return START_STICKY;
    }
    return beginScan(automatic) ? START_STICKY : START_NOT_STICKY;
  }

  /**
   * Start watching. Sticky once running: if Android kills the process (real log 11-11 11:59: a
   * low-memory kill mid-drive left the app off for 15 minutes, until it was opened — so nothing
   * locked the car on arrival), the system re-creates this service ({@link #restartedBySystem}).
   */
  private boolean beginScan(boolean automatic) {
    try {
      if (Build.VERSION.SDK_INT >= 31
          && (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                  != PackageManager.PERMISSION_GRANTED
              || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                  != PackageManager.PERMISSION_GRANTED)) throw new Exception("주변 기기 권한이 필요합니다");
      String address = controller.settings.getString("address", "");
      if (!BluetoothAdapter.checkBluetoothAddress(address))
        throw new Exception("관찰할 블루투스 기기를 선택하세요");
      BluetoothManager manager = getSystemService(BluetoothManager.class);
      BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
      if (adapter == null || !adapter.isEnabled()) throw new Exception("휴대폰 블루투스를 켜세요");
      deviceType = adapter.getRemoteDevice(address).getType();
      scanner = adapter.getBluetoothLeScanner();
      if (scanner == null) throw new Exception("BLE 관찰을 시작할 수 없습니다");
      engine = controller.proximityEngine();
      beaconAddr =
          controller.beaconConfigured() ? controller.settings.getString("beaconAddress", "") : "";
      beaconName = beaconAddr.isEmpty() ? "" : controller.settings.getString("beaconName", "");
      primaryAddr = address;
      watchKeyAddr = controller.watchKeyMac();
      if (watchKeyAddr.isEmpty()) controller.keyWatchStopped();
      else controller.keyWatchStarted(SystemClock.elapsedRealtime());
      beaconEngine = beaconAddr.isEmpty() ? null : controller.beaconProximityEngine();
      started = SystemClock.elapsedRealtime();
      lastScanAttempt = started;
      controller.arrival.restart(started);
      scanning = true;
      lockRetryAt = 0;
      controller.carAudio.refresh(this);
      List<ScanFilter> filters = new ArrayList<>();
      filters.add(new ScanFilter.Builder().setDeviceAddress(address).build());
      addBeaconFilters(filters);
      addWatchKeyFilter(filters);
      scanner.startScan(
          filters,
          new ScanSettings.Builder()
              .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
              .setReportDelay(0)
              .build(),
          callback);
      controller.monitoring = true;
      controller.autoEnabled = automatic;
      PowerManager pm = getSystemService(PowerManager.class);
      controller.diagnostics.record(
          "SCAN_START",
          "type="
              + deviceType
              + " batteryUnrestricted="
              + (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()))
              + " scanPermission=true lossLockSeconds="
              + controller.settings.getInt("lossLockSeconds", Controller.DEFAULT_LOSS)
              + " nearWaitSeconds="
              + controller.settings.getInt("nearWaitSeconds", Controller.DEFAULT_NEAR_WAIT)
              + " farWaitSeconds="
              + controller.settings.getInt("farWaitSeconds", Controller.DEFAULT_FAR_WAIT));
      controller.diagnostics.record(
          "AUTO_OPTIONS",
          "automatic="
              + automatic
              + " climate="
              + controller.settings.getBoolean("autoReady", false)
              + " windows="
              + controller.settings.getBoolean("closeWindows", true)
              + " stop="
              + controller.settings.getBoolean("autoStop", true));
      controller.note("관찰 시작 · 신호 수신 즉시 판단 / 접근 중 상태 미리 조회 / 화면·로그 1초 갱신");
      controller.prepareMonitoring();
      handler.post(heartbeat);
      handler.post(decisionTick);
      return true;
    } catch (Exception e) {
      controller.note(e.getMessage() == null ? "거리 관찰을 시작하지 못했습니다" : e.getMessage());
      stopSelf();
      return false;
    }
  }

  /** How long a system restart waits for the saved account to be restored before giving up. */
  static final long RESTART_READY_WAIT_MS = 20000;

  /**
   * Re-created by the system after the process was killed (null intent). Watching resumes with the
   * saved automation setting once the account is restored. Android may refuse a foreground start
   * from the background; then this stops as before (allowing the app to ignore battery
   * optimization lifts that limit).
   */
  private int restartedBySystem() {
    try {
      promoteForeground(controller.settings.getBoolean("autoStart", true));
    } catch (Exception e) {
      controller.diagnostics.record(
          "STICKY_RESTART", "foreground=denied error=" + e.getClass().getSimpleName());
      stopSelf();
      return START_NOT_STICKY;
    }
    controller.diagnostics.record("STICKY_RESTART", "foreground=ok scanning=" + scanning);
    if (!scanning) resumeWhenReady(SystemClock.elapsedRealtime() + RESTART_READY_WAIT_MS);
    return START_STICKY;
  }

  private void resumeWhenReady(long deadline) {
    if (scanning) return;
    if (controller.initializing && SystemClock.elapsedRealtime() < deadline) {
      handler.postDelayed(() -> resumeWhenReady(deadline), 250);
      return;
    }
    if (!controller.setupReady()) {
      controller.diagnostics.record("STICKY_RESTART", "resumed=false reason=setup");
      stopSelf();
      return;
    }
    boolean automatic = controller.autoStartWanted();
    // The vehicle-state link runs on its own thread; this foreground service keeps the process.
    controller.vehicleLink.start();
    boolean resumed = beginScan(automatic);
    controller.diagnostics.record(
        "STICKY_RESTART", "resumed=" + resumed + " automatic=" + automatic);
    if (resumed) controller.note("앱이 시스템에 의해 종료됐다가 다시 시작됨 · 거리 관찰 재개");
  }

  /**
   * Sitting in the car: the car BLE and the trunk beacon both read well above their open levels.
   * While no beacon is heard (none set, or its battery is empty) the car BLE decides alone, at a
   * level it does not reach beside the car.
   */
  private boolean inCar(long now) {
    int margin = engine.near() + Controller.IN_CAR_MARGIN_DB;
    boolean beacon =
        beaconEngine != null
            && controller.settings.getBoolean("beaconCombine", true)
            && beaconEngine.fresh(now);
    return beacon
        ? engine.strongerThan(margin, now)
            && beaconEngine.strongerThan(beaconEngine.near() + Controller.IN_CAR_MARGIN_DB, now)
        : engine.strongerThan(Math.max(margin, Controller.IN_CAR_ALONE_DB), now);
  }

  /** The captured decision engine is still one of the live engines (not from a past scan session). */
  /**
   * A lost-signal lock of the vehicle engine within the ignition-off grace, while the phone was
   * still near as the signal dropped: the Bluetooth cycling at power-off, not a departure. Checked in
   * evaluate() and again right before sending, because the power-off is usually first seen in that
   * lock's own state read (real log 11-09 10:52: turned off, both the car signal and the beacon went
   * quiet together for 7–15 s, the lock started at −53 and the read showing power OFF came 4 s later
   * — too late for evaluate(); that user did walk away, but one sitting on in the car would have
   * been locked in). Once a reading comes back weaker than near, or it locks far, normal rules apply.
   */
  private boolean ignitionGraceHolds(ProximityEngine e, ProximityEngine.Action action, long now) {
    return action == ProximityEngine.Action.LOCK
        && e != null
        && e == engine
        && e.lossLockPending(now)
        && e.lastReadingNear()
        && controller.ignitionOffRecently()
        && !beaconSaysAway(now);
  }

  /**
   * The trunk beacon has read far, without a break, for {@link #SURE_DEPARTURE_MS}: the phone has
   * walked away, so the power-off grace has nothing to protect. In the car it reads −38~−71 (one
   * momentary dip, never a settled far). Real log 11-10 21:34: the car signal stayed silent after
   * switching off while the beacon read −84 as the user left — that lock should not wait out the grace.
   */
  private boolean beaconSaysAway(long now) {
    return beaconEngine != null
        && controller.settings.getBoolean("beaconCombine", true)
        && beaconEngine.farFor(now) >= SURE_DEPARTURE_MS;
  }

  private boolean sameEngine(ProximityEngine e) {
    return scanning && (e == engine || e == beaconEngine);
  }

  private void addWatchKeyFilter(List<ScanFilter> filters) {
    if (!watchKeyAddr.isEmpty() && BluetoothAdapter.checkBluetoothAddress(watchKeyAddr))
      filters.add(new ScanFilter.Builder().setDeviceAddress(watchKeyAddr).build());
  }

  private void addBeaconFilters(List<ScanFilter> filters) {
    if (beaconAddr.isEmpty()) return;
    // A Holyiot beacon advertises with a static RANDOM address, which an address-only filter (PUBLIC
    // type by default) never matches on strict phones — the unfiltered device picker still sees it,
    // which is why the beacon was received only right after being picked and then dropped. Match by
    // the stable advertised name as well; one of the two filters catches it in the filtered
    // (screen-off) scan, and the name also survives a changed random address.
    if (!beaconName.isEmpty()) filters.add(new ScanFilter.Builder().setDeviceName(beaconName).build());
    if (BluetoothAdapter.checkBluetoothAddress(beaconAddr))
      filters.add(new ScanFilter.Builder().setDeviceAddress(beaconAddr).build());
  }

  private void promoteForeground(boolean automatic) {
    Notification notification = DoorNotifications.ongoing(this, automatic);
    notificationAutomatic = automatic;
    if (Build.VERSION.SDK_INT >= 31)
      startForeground(
          DoorNotifications.ONGOING_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
    else if (Build.VERSION.SDK_INT >= 29)
      startForeground(
          DoorNotifications.ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
    else startForeground(DoorNotifications.ONGOING_ID, notification);
  }

  @Override
  public void onDestroy() {
    scanning = false;
    controller.keyWatchStopped();
    controller.discardApproachPreflight();
    handler.removeCallbacksAndMessages(null);
    if (scanner != null)
      try {
        scanner.stopScan(callback);
      } catch (SecurityException ignored) {
      }
    try {
      unregisterReceiver(radio);
    } catch (IllegalArgumentException ignored) {
    }
    controller.monitoring = false;
    controller.autoEnabled = false;
    controller.signal = "관찰 중지 · — dBm";
    controller.signalStrength = 0;
    controller.averageRssi = Double.NaN;
    controller.signalDetail = "거리 관찰을 시작하면 신호를 표시합니다";
    controller.beaconStrength = 0;
    controller.beaconRssi = Double.NaN;
    controller.beaconSignal = "보조 신호 대기";
    controller.beaconDetail = "";
    beaconEngine = null;
    controller.autoDetail = "자동 제어 꺼짐";
    controller.diagnostics.record("SCAN_STOP", "monitoring=false auto=false");
    controller.changed();
    stopForeground(STOP_FOREGROUND_REMOVE);
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
