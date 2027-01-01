package io.openflux.app;

import java.util.ArrayDeque;

/**
 * Automatic switch between a primary profile and its backup profile.
 *
 * Pure logic without Android imports: the service supplies the time, checks
 * that a profile is complete and does the actual restart through Host.
 * Timers are driven by the health checker's observations:
 * - a connected primary that loses its session for 25 s switches to backup;
 * - a primary that cannot connect for 60 s switches to backup;
 * - on backup, failback probes run first after 30 min, then with a doubling
 *   interval up to 4 h, plus on network change, screen-on and manual start;
 * - a probe stays on the primary only after 120 s of a healthy session,
 *   otherwise returns to backup after 25 s and doubles the interval;
 * - three failed switches in a row pause the automation until a network
 *   change or a manual start, and at most two failover restarts happen per
 *   minute.
 */
final class FailoverController {
    static final int PRIMARY = 0;
    static final int BACKUP = 1;

    static final long SESSION_LOSS_MS = 25_000;
    static final long CONNECT_TIMEOUT_MS = 60_000;
    static final long PROBE_CONNECT_TIMEOUT_MS = 25_000;
    // A healthy session for this long confirms a failback probe; the
    // service uses the same value as SESSION_HEALTHY_MS.
    static final long HEALTHY_MS = 120_000;
    static final long FAILBACK_FIRST_MS = 30 * 60_000L;
    static final long FAILBACK_MAX_MS = 4 * 60 * 60_000L;
    static final int MAX_FAILED_SWITCHES = 3;
    static final long RESTART_WINDOW_MS = 60_000;
    static final int MAX_RESTARTS_PER_WINDOW = 2;

    interface Host {
        // null when the profile is complete enough to start as a tunnel.
        String problem(long profileId);

        // Called once per blocked profile until network change / manual start.
        void warnInvalid(int target, long profileId, String problem);

        // Starts the profile as the tunnel; false when it could not be built.
        boolean switchTo(int target, long profileId, long now);

        void log(String line);
    }

    private final Host host;
    private boolean enabled;
    private long primaryId;
    private long backupId;

    private int mode = PRIMARY;
    private boolean paused;
    private boolean probing;
    // A blocked target (incomplete profile) is warned about once and left
    // alone until a network change or a manual start.
    private boolean backupBlocked;
    private boolean primaryBlocked;
    // Whether the current mode was entered by a failover switch and whether
    // that mode has since proven healthy for HEALTHY_MS.
    private boolean modeEnteredBySwitch;
    private boolean modeHealthy;
    private boolean modeEverConnected;
    private boolean modeFailureCounted;
    private long modeStartedAt;
    private long lostSince;
    private long healthySince;
    private long failbackIntervalMs = FAILBACK_FIRST_MS;
    private long nextProbeAt;
    private int failedSwitches;
    private final ArrayDeque<Long> restarts = new ArrayDeque<>();

    FailoverController(Host host) {
        this.host = host;
    }

    // Starts a new primary episode (a person started the tunnel, or the app
    // picked another profile while disconnected). Everything starts over.
    void reset(long now, boolean enabled, long primaryId, long backupId) {
        this.primaryId = primaryId;
        this.backupId = backupId;
        this.enabled = enabled && primaryId != 0 && backupId != 0 && primaryId != backupId;
        mode = PRIMARY;
        paused = false;
        probing = false;
        backupBlocked = false;
        primaryBlocked = false;
        modeEnteredBySwitch = false;
        modeHealthy = false;
        modeEverConnected = false;
        modeFailureCounted = false;
        modeStartedAt = now;
        lostSince = 0;
        healthySince = 0;
        failbackIntervalMs = FAILBACK_FIRST_MS;
        nextProbeAt = 0;
        failedSwitches = 0;
        restarts.clear();
        // Validate the backup up front so an incomplete one behaves like
        // failover being off (the kill-switch watchdog stays as before) and
        // the warning is shown once, not on every failed connect tick.
        if (this.enabled) validateTarget(BACKUP);
    }

    private void validateTarget(int target) {
        long id = target == BACKUP ? backupId : primaryId;
        if (id == 0) return;
        if (target == BACKUP && backupBlocked) return;
        if (target == PRIMARY && primaryBlocked) return;
        String problem = host.problem(id);
        if (problem == null || problem.isEmpty()) return;
        if (target == BACKUP) backupBlocked = true;
        else primaryBlocked = true;
        host.warnInvalid(target, id, problem);
    }

    void clear() {
        enabled = false;
        primaryId = 0;
        backupId = 0;
        mode = PRIMARY;
        paused = false;
        probing = false;
        backupBlocked = false;
        primaryBlocked = false;
        modeEnteredBySwitch = false;
        modeHealthy = false;
        modeEverConnected = false;
        modeFailureCounted = false;
        lostSince = 0;
        healthySince = 0;
        nextProbeAt = 0;
        failedSwitches = 0;
        restarts.clear();
    }

    boolean isEnabled() {
        return enabled;
    }

    boolean isBackup() {
        return mode == BACKUP;
    }

    // Whether a kill-switch watchdog must leave the tunnel alone: automatic
    // failover is on, not paused, and the other profile can still be tried
    // (its profile has not been found incomplete). Disabled, paused or a
    // blocked target keep the old watchdog behavior.
    boolean holdsKillSwitch() {
        if (!enabled || paused) return false;
        return mode == BACKUP ? !primaryBlocked : !backupBlocked;
    }

    long activeProfileId() {
        return mode == BACKUP ? backupId : primaryId;
    }

    long primaryId() {
        return primaryId;
    }

    long backupId() {
        return backupId;
    }

    // Observes the tunnel health. Returns true when a switch was started;
    // the service then skips its own reconnect handling for this tick.
    boolean tick(long now, boolean connected, boolean suppressed) {
        if (!enabled) return false;
        if (connected) {
            if (!modeEverConnected) modeEverConnected = true;
            lostSince = 0;
            if (healthySince == 0) healthySince = now;
            if (!modeHealthy && now - healthySince >= HEALTHY_MS) {
                modeHealthy = true;
                if (mode == PRIMARY) {
                    // A failback probe succeeded (or the primary stayed
                    // healthy long enough): keep it and forget the failures.
                    probing = false;
                    modeEnteredBySwitch = false;
                    failedSwitches = 0;
                    failbackIntervalMs = FAILBACK_FIRST_MS;
                    nextProbeAt = 0;
                } else {
                    // The backup switch worked; later failures of the backup
                    // are not a failed switch.
                    modeEnteredBySwitch = false;
                }
            }
        } else {
            healthySince = 0;
            if (modeEverConnected && lostSince == 0) lostSince = now;
        }
        if (suppressed || paused) return false;
        return mode == BACKUP ? tickBackup(now, connected) : tickPrimary(now, connected);
    }

    private boolean tickPrimary(long now, boolean connected) {
        if (connected) return false;
        if (probing) {
            // A failback probe: if the primary is not connected within 25 s,
            // or loses its session for 25 s, go back to the backup.
            if (!modeEverConnected) {
                if (now - modeStartedAt >= PROBE_CONNECT_TIMEOUT_MS) {
                    return failPrimary(now, now - modeStartedAt);
                }
            } else if (lostSince != 0 && now - lostSince >= SESSION_LOSS_MS) {
                return failPrimary(now, now - lostSince);
            }
            return false;
        }
        if (modeEverConnected) {
            if (lostSince != 0 && now - lostSince >= SESSION_LOSS_MS) {
                return failPrimary(now, now - lostSince);
            }
        } else if (now - modeStartedAt >= CONNECT_TIMEOUT_MS) {
            return failPrimary(now, now - modeStartedAt);
        }
        return false;
    }

    private boolean failPrimary(long now, long failureMs) {
        if (backupBlocked) return false;
        if (!countFailedSwitch(now)) return false;
        long secs = Math.max(1, failureMs / 1000);
        return attemptSwitch(now, BACKUP, "[FAILOVER] primary→backup " + secs + "s", probing);
    }

    private boolean tickBackup(long now, boolean connected) {
        if (nextProbeAt != 0 && now >= nextProbeAt) {
            if (primaryBlocked) {
                nextProbeAt = now + failbackIntervalMs;
                return false;
            }
            if (attemptSwitch(now, PRIMARY, "[FAILOVER] backup→primary", false)) return true;
            // Rate-limited: retry on the next tick while still due. An
            // invalid primary profile reschedules instead of spamming.
            if (primaryBlocked) nextProbeAt = now + failbackIntervalMs;
            return false;
        }
        if (connected) return false;
        // The backup itself is unhealthy: try the primary, which also keeps
        // two dead profiles from sitting in a silent retry loop.
        if (modeEverConnected) {
            if (lostSince != 0 && now - lostSince >= SESSION_LOSS_MS) {
                return switchFromUnhealthy(now, PRIMARY,
                        "[FAILOVER] backup→primary " + Math.max(1, (now - lostSince) / 1000) + "s");
            }
        } else if (now - modeStartedAt >= CONNECT_TIMEOUT_MS) {
            return switchFromUnhealthy(now, PRIMARY,
                    "[FAILOVER] backup→primary " + Math.max(1, (now - modeStartedAt) / 1000) + "s");
        }
        return false;
    }

    private boolean switchFromUnhealthy(long now, int target, String line) {
        if (target == BACKUP && backupBlocked) return false;
        if (target == PRIMARY && primaryBlocked) return false;
        if (!countFailedSwitch(now)) return false;
        return attemptSwitch(now, target, line, probing);
    }

    // Counts the mode left behind as a failed switch when it was entered by
    // a switch and never became healthy. A mode left only once is counted
    // once, even if the next switch is delayed by the restart rate limit.
    private boolean countFailedSwitch(long now) {
        if (!modeEnteredBySwitch || modeHealthy) return true;
        if (modeFailureCounted) return true;
        modeFailureCounted = true;
        failedSwitches++;
        if (failedSwitches >= MAX_FAILED_SWITCHES) {
            pause(now);
            return false;
        }
        return true;
    }

    private void pause(long now) {
        if (paused) return;
        paused = true;
        host.log("[FAILOVER] paused");
    }

    private boolean attemptSwitch(long now, int target, String line, boolean probeFailed) {
        long profileId = target == BACKUP ? backupId : primaryId;
        if (profileId == 0) return false;
        if (target == BACKUP && backupBlocked) return false;
        if (target == PRIMARY && primaryBlocked) return false;
        while (!restarts.isEmpty() && now - restarts.peekFirst() >= RESTART_WINDOW_MS) {
            restarts.pollFirst();
        }
        if (restarts.size() >= MAX_RESTARTS_PER_WINDOW) return false;
        String problem = host.problem(profileId);
        if (problem != null && !problem.isEmpty()) {
            host.warnInvalid(target, profileId, problem);
            if (target == BACKUP) backupBlocked = true;
            else primaryBlocked = true;
            return false;
        }
        if (!host.switchTo(target, profileId, now)) return false;
        restarts.addLast(now);
        if (line != null) host.log(line);
        mode = target;
        modeStartedAt = now;
        modeEnteredBySwitch = true;
        modeHealthy = false;
        modeEverConnected = false;
        modeFailureCounted = false;
        lostSince = 0;
        healthySince = 0;
        if (target == PRIMARY) {
            probing = true;
        } else {
            probing = false;
            if (probeFailed) {
                failbackIntervalMs = Math.min(failbackIntervalMs * 2, FAILBACK_MAX_MS);
            } else {
                failbackIntervalMs = FAILBACK_FIRST_MS;
            }
            nextProbeAt = now + failbackIntervalMs;
        }
        return true;
    }

    // Network change: clear the pause and failure count, start the failback
    // interval over, and probe the primary at once when on the backup.
    void onNetworkChanged(long now) {
        if (!enabled) return;
        paused = false;
        failedSwitches = 0;
        backupBlocked = false;
        primaryBlocked = false;
        failbackIntervalMs = FAILBACK_FIRST_MS;
        validateTarget(mode == BACKUP ? PRIMARY : BACKUP);
        if (mode == BACKUP) nextProbeAt = now;
    }

    // Screen-on is an extra failback probe while on the backup; it neither
    // resets the interval nor lifts a pause.
    void onScreenOn(long now) {
        if (!enabled || paused) return;
        if (mode == BACKUP) nextProbeAt = now;
    }
}
