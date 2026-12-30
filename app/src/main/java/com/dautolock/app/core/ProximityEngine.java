package com.dautolock.app.core;

/** Fresh signals propose a state; only a handled/sent request consumes it. */
public final class ProximityEngine {
  public enum Action {
    NONE,
    UNLOCK,
    LOCK
  }

  private enum Zone {
    UNKNOWN,
    FAR,
    NEAR
  }

  public static final long STALE_MS = 5000, COOLDOWN_MS = 10000, LOSS_LOCK_MS = 10000;
  private final int near, far;
  private final long nearDwellMs, farDwellMs, lossLockMs;
  private double smoothed = Double.NaN;
  private int raw, samples, freshSamples, strongRun;
  private long lastSample = -1, since = -1, lastDispatch = -COOLDOWN_MS, received;
  private Zone candidate = Zone.UNKNOWN, stable = Zone.UNKNOWN, handled = Zone.UNKNOWN;
  private boolean seenNear;
  /** A stable zone was established at least once; survives the reset after a reception gap. */
  private boolean everStable;
  /** The same, by this engine itself (not carried over): two strong readings may be all it got. */
  private boolean settledHere;
  private Action lastAction = Action.NONE;
  /**
   * When a FAR departure was confirmed. It stays valid if the signal is then lost (a phone walking
   * away goes out of range within seconds) and clears as soon as the phone is clearly back.
   * Signal loss alone never sets it.
   */
  private long departedAt = -1;
  public static final long DEPARTURE_LATCH_MS = 5 * 60 * 1000;
  private long unlockCheckUntil = -1;
  /** The command whose state check is running (beginCheck → endCheck), and since when. */
  private Action checkAction = Action.NONE;
  private long checkSince = -1;
  /**
   * Anti-flap: right after an automatic unlock a phone standing by the car often dips far for a
   * few seconds (body/pocket shadowing). Real logs showed unlock→lock→unlock within 90 s.
   */
  public static final long FLAP_WINDOW_MS = 120000, FLAP_FAR_DWELL_MS = 20000;
  public static final long RELOCK_WINDOW_MS = 60000, RELOCK_NEAR_DWELL_MS = 3000;
  /**
   * How long a claimed proposal still authorizes the same command on a second channel (watch BLE key
   * first, cloud fallback after): the BLE attempt takes ≤ ~9.5 s plus one state read.
   */
  public static final long CLAIM_HOLD_MS = 30000;

  /**
   * Right at the car: this many readings in a row at least STRONG_MARGIN_DB above the near threshold
   * (and never weaker than STRONG_MIN_DB) settle NEAR without waiting for four. Advertisements
   * sometimes arrive only once in 1-4 s (real log 12-30 18:26: -30 at the door, 10 s until the
   * fourth reading). The configured near wait still applies.
   */
  public static final int STRONG_MARGIN_DB = 10, STRONG_MIN_DB = -55, STRONG_SAMPLES = 2;

  /** Weak for this long: a prepared state read no longer belongs to this approach. */
  public static final long APPROACH_LOST_MS = 3000;

  /** Qualify at the configured threshold, then tolerate a small dip during cloud preflight. */
  public synchronized void beginCheck(Action action, long now) {
    unlockCheckUntil = action == Action.UNLOCK && pending(now) == action ? now + 10000 : -1;
    checkAction = action;
    checkSince = now;
  }

  public synchronized void endCheck() {
    unlockCheckUntil = -1;
    checkAction = Action.NONE;
    checkSince = -1;
  }

  public ProximityEngine(int near, int far) {
    this(near, far, 3000, 8000, LOSS_LOCK_MS);
  }

  /**
   * Minimum approach/leave gap. Lowered from 8 to 5 dB so the lock threshold can sit closer (e.g.
   * near −75 / far −80) for earlier locking; the anti-flap dwell windows above guard against the
   * flapping a small gap would otherwise cause.
   */
  public static final int MIN_GAP_DB = 5;

  public ProximityEngine(int near, int far, long nearDwellMs, long farDwellMs, long lossLockMs) {
    if (near > -30 || far < -100 || near - far < MIN_GAP_DB)
      throw new IllegalArgumentException("거리 기준을 확인하세요");
    if (nearDwellMs < 0
        || nearDwellMs > 15000
        || farDwellMs < 0
        || farDwellMs > 30000
        || lossLockMs < 5000
        || lossLockMs > 60000) throw new IllegalArgumentException("대기 시간 범위를 확인하세요");
    this.near = near;
    this.far = far;
    this.nearDwellMs = nearDwellMs;
    this.farDwellMs = farDwellMs;
    this.lossLockMs = lossLockMs;
  }

  public synchronized Action sample(int rssi, long now) {
    if (rssi < -110 || rssi > -20 || now < 0 || now <= lastSample) return Action.NONE;
    if (lastSample >= 0 && now - lastSample > STALE_MS) {
      unlockCheckUntil = -1;
      smoothed = Double.NaN;
      candidate = Zone.UNKNOWN;
      stable = Zone.UNKNOWN;
      since = -1;
      samples = 0;
      freshSamples = 0;
      strongRun = 0;
    }
    lastSample = now;
    raw = rssi;
    strongRun = rssi >= Math.max(near + STRONG_MARGIN_DB, STRONG_MIN_DB) ? strongRun + 1 : 0;
    received++;
    freshSamples++;
    smoothed = Double.isNaN(smoothed) ? rssi : .3 * rssi + .7 * smoothed;
    if (smoothed < near - 4) unlockCheckUntil = -1;
    Zone next = smoothed >= near ? Zone.NEAR : smoothed <= far ? Zone.FAR : Zone.UNKNOWN;
    if (next != candidate) {
      candidate = next;
      since = now;
      samples = 1;
    } else samples++;
    if (next != Zone.UNKNOWN && samples >= 4 && now - since >= dwell(now)) settle(next);
    else settleStrong(now);
    if (seenNear
        && candidate == Zone.FAR
        && stable == Zone.FAR
        && samples >= 4
        && now - since >= dwell(now)) {
      if (departedAt < 0) departedAt = now;
    } else if (next == Zone.NEAR || smoothed >= near - 4) departedAt = -1; // Clearly back near.
    return pending(now);
  }

  private void settle(Zone zone) {
    if (stable != zone) {
      if (handled != zone) handled = Zone.UNKNOWN;
      stable = zone;
    }
    everStable = true;
    settledHere = true;
    if (zone == Zone.NEAR) seenNear = true;
  }

  private boolean strong(long now) {
    return candidate == Zone.NEAR
        && strongRun >= STRONG_SAMPLES
        && fresh(now)
        && now - since >= nearDwellMs;
  }

  private void settleStrong(long now) {
    if (strong(now)) settle(Zone.NEAR);
  }

  private long dwell(long now) {
    boolean recent = lastDispatch >= 0 && now - lastDispatch >= 0;
    if (candidate == Zone.FAR)
      return recent && lastAction == Action.UNLOCK && now - lastDispatch < FLAP_WINDOW_MS
          ? Math.max(farDwellMs, FLAP_FAR_DWELL_MS)
          : farDwellMs;
    return recent && lastAction == Action.LOCK && now - lastDispatch < RELOCK_WINDOW_MS
        ? Math.max(nearDwellMs, RELOCK_NEAR_DWELL_MS)
        : nearDwellMs;
  }

  /** How long the smoothed signal has stayed at/below far (0 when not receiving or not far). */
  public synchronized long farFor(long now) {
    return fresh(now) && candidate == Zone.FAR && since >= 0 ? Math.max(0, now - since) : 0;
  }

  public synchronized long age(long now) {
    return lastSample < 0 ? -1 : Math.max(0, now - lastSample);
  }

  public synchronized boolean fresh(long now) {
    return lastSample >= 0 && now >= lastSample && now - lastSample <= STALE_MS;
  }

  /**
   * The last smoothed signal (held across a reception gap) was at least as strong as the near
   * threshold — the phone was close when the signal dropped. Distinguishes a Bluetooth glitch while
   * sitting in the car from a real departure, where the signal weakens to far before it is lost.
   */
  public synchronized boolean lastReadingNear() {
    return !Double.isNaN(smoothed) && smoothed >= near;
  }

  /** Receiving now, with the smoothed signal at least {@code db} (used for "sitting in the car"). */
  public synchronized boolean strongerThan(int db, long now) {
    return fresh(now) && !Double.isNaN(smoothed) && smoothed >= db;
  }

  /** Receiving now, above the far threshold: the phone is not away from the car. */
  public synchronized boolean notFar(long now) {
    return fresh(now) && !Double.isNaN(smoothed) && smoothed > far;
  }

  public int near() {
    return near;
  }

  /**
   * Still valid after claiming a lock. Loss alone never qualifies; loss right after a confirmed FAR
   * departure does (real log: the phone left range during the 6 s lock command and the departure
   * evidence expired before the Stop check). A returning phone clears it.
   */
  public synchronized boolean departureConfirmed(long now) {
    if (fresh(now)
        && seenNear
        && candidate == Zone.FAR
        && stable == Zone.FAR
        && samples >= 4
        && now - since >= dwell(now)) return true;
    return departedAt >= 0
        && now >= departedAt
        && now - departedAt <= DEPARTURE_LATCH_MS
        && (!fresh(now) || candidate == Zone.FAR);
  }

  public synchronized long cooldown(long now) {
    return Math.max(0, COOLDOWN_MS - (now - lastDispatch));
  }

  /** Start read-only preparation before the unlock threshold, never relax that threshold. */
  public synchronized boolean approaching(long now) {
    return fresh(now)
        && freshSamples >= 4
        && handled != Zone.NEAR
        && cooldown(now) == 0
        && smoothed >= Math.max(near - 8, far + 1);
  }

  /**
   * A state read prepared for this approach is still worth keeping. The signal often dips for a
   * moment on the way to the door (real log 12-30 22:04, 22:13: a finished read was thrown away and
   * asked again, 2.5 s at the door); only a lost signal or a sustained far one ends the approach.
   */
  public synchronized boolean mayStillArrive(long now) {
    return fresh(now)
        && handled != Zone.NEAR
        && cooldown(now) == 0
        && farFor(now) < APPROACH_LOST_MS;
  }

  public synchronized Action pending(long now) {
    settleStrong(now); // The near wait may end between two sparse readings.
    if (lossLockReady(now)) return Action.LOCK;
    if (!fresh(now)
        || candidate == Zone.UNKNOWN
        || stable != candidate
        || (!strong(now) && (samples < 4 || now - since < dwell(now)))
        || handled == candidate
        || cooldown(now) > 0) return Action.NONE;
    if (candidate == Zone.NEAR) return Action.UNLOCK;
    return seenNear ? Action.LOCK : Action.NONE;
  }

  /**
   * The pending LOCK comes from a lost signal, not a far reading. Use this rather than {@code
   * !fresh(now)}: with a 5 s loss-lock the lock is due at exactly 5000 ms, where {@code fresh}
   * (≤ {@link #STALE_MS}) still holds, so a "not fresh" test missed that moment.
   */
  public synchronized boolean lossLockPending(long now) {
    return lossLockReady(now);
  }

  private boolean lossLockReady(long now) {
    return lastSample >= 0
        && now >= lastSample
        && now - lastSample >= lossLockMs
        // Stable reception at some point (not just now): a short gap resets `stable`, and a phone
        // walking away often sends only a few far samples before it is lost (missed lock in logs).
        && everStable
        && (received >= 4 || settledHere)
        && handled != Zone.FAR
        && cooldown(now) == 0;
  }

  public synchronized boolean stillValid(Action action, long now) {
    if (action == Action.UNLOCK
        && unlockCheckUntil >= now
        && fresh(now)
        && smoothed >= near - 4
        && smoothed > far
        && handled != Zone.NEAR
        && cooldown(now) == 0) return true;
    return action != Action.NONE && pending(now) == action;
  }

  /**
   * The command for {@code action} may still be sent: either the engine proposes it now, or it was
   * already claimed for this very command moments ago and nothing has reversed it. claim() consumes
   * the proposal, so the cloud fallback after a failed BLE key attempt would otherwise find it gone
   * and cancel (real log 11-08 22:20: the phone walked away, the BLE key was out of range, the cloud
   * LOCK was cancelled as "거리 상태가 바뀌어" and the car stayed open).
   */
  public synchronized boolean canDispatch(Action action, long now) {
    return stillValid(action, now) || holdsClaim(action, now);
  }

  /**
   * This engine's latest claim was {@code action}, it is recent, and the phone has not turned
   * around since — a fresh reading received after the claim back in the opposite zone (near again
   * after a LOCK, far after an UNLOCK) withdraws it. Readings from before the claim do not count (a
   * 5 s loss lock is claimed while the last, near, reading is still "fresh"), and silence does not
   * either: the BLE key session itself blanks the car's advertisement for a few seconds.
   */
  public synchronized boolean holdsClaim(Action action, long now) {
    if (action == Action.NONE || lastAction != action) return false;
    if (handled != (action == Action.LOCK ? Zone.FAR : Zone.NEAR)) return false;
    if (now < lastDispatch || now - lastDispatch > CLAIM_HOLD_MS) return false;
    Zone opposite = action == Action.LOCK ? Zone.NEAR : Zone.FAR;
    return !(lastSample > lastDispatch && fresh(now) && candidate == opposite);
  }

  public synchronized boolean claim(Action action, long now) {
    if (!stillValid(action, now)) return false;
    handled = action == Action.LOCK ? Zone.FAR : Zone.NEAR;
    lastDispatch = now;
    lastAction = action;
    unlockCheckUntil = -1;
    return true;
  }

  /**
   * Carry the decision memory of the engine this one replaces (saving thresholds rebuilds it). A
   * fresh engine would take a phone that was already handled at the car for a new approach and open
   * the car again right after the save (real log 11-08 17:48: the car re-locked itself, the user
   * saved thresholds, the app unlocked again). What was handled, the anti-flap/cooldown timing and
   * whether the phone was near this session carry over; the signal itself (samples, smoothing,
   * zones) restarts under the new thresholds. The departure latch is NOT carried: an automatic Stop
   * needs departure evidence measured with the new values.
   */
  public void continueFrom(ProximityEngine previous) {
    if (previous == null || previous == this) return;
    Zone handledZone;
    long dispatch;
    Action action;
    boolean near, stableOnce;
    synchronized (previous) {
      handledZone = previous.handled;
      dispatch = previous.lastDispatch;
      action = previous.lastAction;
      near = previous.seenNear;
      stableOnce = previous.everStable;
    }
    synchronized (this) {
      handled = handledZone;
      lastDispatch = dispatch;
      lastAction = action;
      seenNear = near;
      everStable = stableOnce;
    }
  }

  /** The zone whose request was last handled (UNKNOWN, FAR or NEAR), for diagnostics. */
  public synchronized String handled() {
    return handled.name();
  }

  /**
   * The car was already in the requested state: this zone is handled. Also when the signal wobbled
   * out of the zone during the ~2 s state read, as long as the phone has not actually turned around
   * (a fresh reading in the opposite zone since the check began). Otherwise the engine asks again as
   * soon as it is back, and after the car's own 30 s relock that opened the car a second time (real
   * log 11-09 10:40: beacon −84 during the read, back to −71, the car had re-locked, opened again).
   */
  public synchronized void alreadySatisfied(Action action, long now) {
    if (action == Action.NONE) return;
    Zone opposite = action == Action.LOCK ? Zone.NEAR : Zone.FAR;
    boolean checkedNoTurn =
        checkAction == action
            && checkSince >= 0
            && !(lastSample >= checkSince && fresh(now) && candidate == opposite);
    if (stillValid(action, now) || checkedNoTurn) {
      handled = action == Action.LOCK ? Zone.FAR : Zone.NEAR;
      unlockCheckUntil = -1;
    }
  }

  public synchronized double rssi() {
    return smoothed;
  }

  public synchronized int raw() {
    return raw;
  }

  public synchronized long count() {
    return received;
  }

  public synchronized String zone(long now) {
    if (!fresh(now)) return lastSample < 0 ? "신호 미수신" : "신호 끊김";
    return candidate == Zone.NEAR ? "가까움" : candidate == Zone.FAR ? "멀어짐" : "중간 거리";
  }

  public synchronized String reason(long now) {
    if (!fresh(now)) {
      if (lastSample < 0) return "선택 기기의 BLE 광고 수신 대기 · 아직 자동 잠금하지 않음";
      if (handled == Zone.FAR) return "신호 끊김 · 잠금 요청 처리됨";
      if (!everStable) return "신호 안정화 기록 부족 · 잠금 보류";
      if (lossLockReady(now)) return "신호 " + lossLockMs / 1000 + "초 끊김 · 도어 잠금 조건 충족";
      return "신호 끊김 잠금까지 " + ((Math.max(lossLockMs - age(now), cooldown(now)) + 999) / 1000) + "초";
    }
    if (candidate == Zone.UNKNOWN) return "접근·이탈 기준 사이 · 거리 변화 대기";
    if (!strong(now) && (samples < 4 || now - since < dwell(now)))
      return "신호 안정화 중 · "
          + samples
          + "회 / "
          + Math.max(0, (dwell(now) - (now - since) + 999) / 1000)
          + "초 남음";
    if (candidate == Zone.FAR && !seenNear) return "접근 기록 없음 · 처음부터 멀리 있을 때 잠그지 않음";
    if (handled == candidate) return "현재 거리의 요청 처리됨 · 반대 거리 구간 대기";
    if (cooldown(now) > 0) return "명령 간격 대기 · " + ((cooldown(now) + 999) / 1000) + "초";
    return candidate == Zone.NEAR ? "잠금 해제 조건 충족" : "도어 잠금 조건 충족";
  }

  public synchronized String diagnostic(long now) {
    return "raw="
        + (received == 0 ? "unknown" : raw)
        + " avg="
        + (Double.isNaN(smoothed) ? "unknown" : Math.round(smoothed))
        + " ageMs="
        + age(now)
        + " total="
        + received
        + " candidate="
        + candidate
        + " stable="
        + stable
        + " samples="
        + samples
        + " dwellMs="
        + (since < 0 ? 0 : now - since)
        + " handled="
        + handled
        + " seenNear="
        + seenNear
        + " cooldownMs="
        + cooldown(now)
        + " pending="
        + pending(now)
        + " unlockCheckMs="
        + Math.max(0, unlockCheckUntil - now)
        + " nearWaitMs="
        + nearDwellMs
        + " farWaitMs="
        + farDwellMs
        + " lossLockMs="
        + lossLockMs;
  }

  public static int strength(double rssi) {
    return Double.isNaN(rssi)
        ? 0
        : (int) Math.round(Math.max(0, Math.min(100, (rssi + 100) * 100 / 70)));
  }
}
