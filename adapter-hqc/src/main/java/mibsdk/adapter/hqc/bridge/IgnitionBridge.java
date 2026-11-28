package mibsdk.adapter.hqc.bridge;

import mibsdk.adapter.hqc.boot.SdkGlobals;
import mibsdk.adapter.hqc.dsi.DsiConstants;
import mibsdk.adapter.hqc.dsi.EventPump;
import mibsdk.adapter.hqc.dsi.RawServices;
import mibsdk.api.vehicle.IgnitionChanged;
import org.dsi.ifc.base.DSIListener;
import org.dsi.ifc.powermanagement.ClampSignal;
import org.dsi.ifc.powermanagement.DSIPowerManagement;
import org.dsi.ifc.powermanagement.DSIPowerManagementListener;

/**
 * Ignition (terminal 15) from {@code DSIPowerManagement}, never lost to a full event queue. On the stock callback
 * thread the listener reads {@code updateClampSignal(cs, flag).isClamp15()}; it records the first value and then
 * only counts changes (consecutive distinct values alternate, so first value plus change count is the whole
 * history), in volatile fields, and {@link EventPump#signal signals} the pump: a coalescing slot that is never
 * dropped. The pump thread replays the changes it has not seen yet through the state machine below and publishes
 * {@link IgnitionChanged} on change only. A backlog over {@link #MAX_REPLAY} changes is cut to its last two, which
 * always include an off. The callback side assumes one DSI delivery thread per listener (stock behaviour); no lock.
 *
 * <p>The first valid observation is published as it is, {@code IgnitionChanged(false)} included: the runtime and
 * its override ledger must learn that KL15 was already off at boot (an UNTIL_IGNITION_OFF override taken then
 * ends at the next ignition on). The runtime records a clean shutdown only for an off that follows an on. After
 * that, only changes are published: off, on, off gives {@code false}, {@code true}, {@code false}; a repeated
 * value gives nothing. Updates whose flag is not {@code ATTRVALIDFLAG_VALID} are ignored.
 *
 * <p>Power state, from the same listener's {@code updatePowerManagementState(state, powerEvent, validFlag)}: a valid
 * change into a down state ({@link #DOWN_STATES}: off or one of the standbys) calls
 * {@link mibsdk.platform.PlatformHost#powerDown} on the pump thread, so the runtime marks the run clean whatever the
 * ignition did (an ignition-off wake-up has no on to follow). The first state of the run is not a change, as with
 * the ignition: a unit that starts in standby and crash-loops there must still be counted. That holds only if
 * DSIPowerManagement delivers the current state when the listener registers. The bridge cannot assume it, so the
 * first state is logged once, on the pump thread, at INFO: {@code power state initial <name>(<value>)}, and the car
 * log shows whether it came within about a second of the attach. A first state that arrives later than
 * {@link #INITIAL_WINDOW_MS} after {@link #attach} was not an initial delivery but the first real change (the
 * service sends changes only): it is treated as a change, and logged as {@code power state first change ...}, so
 * the first real standby is never swallowed. The callback thread only
 * compares ints and bumps a counter; back-to-back down changes coalesce into one call naming the latest. The state
 * values are read at run time ({@link DsiConstants}); if they cannot be read, or a down state equals
 * {@code POWERSTATE_ON}, this part is off (logged).
 */
public final class IgnitionBridge {

    private static final String CLAMP = "updateClampSignal";
    private static final int UNKNOWN = 0;
    private static final int ON = 1;
    private static final int OFF = 2;
    static final int MAX_REPLAY = 16;
    private static final String PM = "org.dsi.ifc.powermanagement.DSIPowerManagement";
    private static final String POWER_STATE = "updatePowerManagementState";
    /** Power states that mean the unit is going down. */
    static final String[] DOWN_STATES = {
        "POWERSTATE_OFF", "POWERSTATE_STANDBY", "POWERSTATE_STANDBY_RESTRICTED", "POWERSTATE_STANDBY_PWR_SAVE"
    };
    private static final int UNSET = Integer.MIN_VALUE;
    /** A first power state later than this after attach is a change, not the initial delivery. */
    static final long INITIAL_WINDOW_MS = 5000;
    private static final String LOG_SOURCE = "mibsdk.hqc";

    private final EventPump pump;
    private final int validFlag;
    private final Object listener;
    private final Object lock = new Object(); // attach/detach only, never on a callback
    private boolean closed; // guarded by lock
    private DSIPowerManagement service; // guarded by lock
    private int state = UNKNOWN; // pump thread only
    private int cbLast = UNKNOWN; // callback thread only
    private volatile boolean first; // the first valid value; written once, before changes becomes 0
    private volatile int changes = -1; // callback-written: -1 = nothing yet, else changes after the first value
    private int replayed = -1; // pump thread only: index of the last value run through the state machine
    private final Runnable apply = new Runnable() {
        public void run() {
            drain();
        }
    };
    private final int onValue = DsiConstants.get(PM, "POWERSTATE_ON"); // for the log only
    private final int[] downValues; // parallel to downNames; empty: power state not watched
    private final String[] downNames;
    private int cbPower = UNSET; // callback thread only: the last valid power state
    private volatile int downIndex; // callback-written before downs: the latest down state
    private volatile int downs; // callback-written: changes into a down state so far
    private volatile long attachedAtNanos; // set by attach, before the notification is registered
    private volatile boolean attached;
    private volatile int firstState; // callback-written before firstSeen
    private volatile boolean firstLate; // callback-written before firstSeen: arrived after INITIAL_WINDOW_MS
    private volatile boolean firstSeen; // callback-written once: the first valid power state
    private boolean firstLogged; // pump thread only
    private int downsHandled; // pump thread only
    private final Runnable applyPower = new Runnable() {
        public void run() {
            drainPower();
        }
    };

    public IgnitionBridge(EventPump pump) {
        this(pump, resolveDownStates());
    }

    /** Tests: {@code down[0]} the down-state values, {@code down[1]} their names. */
    IgnitionBridge(EventPump pump, int[] downValues, String[] downNames) {
        this(pump, new Object[] {downValues, downNames});
    }

    private IgnitionBridge(EventPump pump, Object[] down) {
        this.downValues = (int[]) down[0];
        this.downNames = (String[]) down[1];
        this.pump = pump;
        this.validFlag = DsiConstants.get("org.dsi.ifc.base.DSIListener", "ATTRVALIDFLAG_VALID");
        this.listener = new BridgeListener() {
            void onUpdate(String method, Object value, int flag) {
                if (flag == validFlag && value != null && CLAMP.equals(method)) {
                    boolean on = ((ClampSignal) value).isClamp15();
                    int v = on ? ON : OFF;
                    if (cbLast == UNKNOWN) {
                        first = on;
                        changes = 0;
                    } else if (v != cbLast) {
                        changes = changes + 1; // single writer
                    } else {
                        return; // a repeat: nothing to do
                    }
                    cbLast = v;
                    IgnitionBridge.this.pump.signal(apply);
                }
            }

            void onUpdate(String method, int state, int powerEvent, int flag) {
                if (flag != validFlag || !POWER_STATE.equals(method) || state == cbPower) {
                    return;
                }
                int prev = cbPower;
                cbPower = state;
                if (prev == UNSET) {
                    boolean late = attached && (System.nanoTime() - attachedAtNanos) / 1000000L > INITIAL_WINDOW_MS;
                    firstState = state;
                    firstLate = late;
                    firstSeen = true;
                    IgnitionBridge.this.pump.signal(applyPower); // the pump logs it
                    if (!late) {
                        return; // the initial state of the run is not a change
                    }
                    // no initial delivery: this is the first real change
                }
                for (int i = 0; i < downValues.length; i++) {
                    if (downValues[i] == state) {
                        downIndex = i;
                        downs = downs + 1; // single writer; after downIndex
                        IgnitionBridge.this.pump.signal(applyPower);
                        return;
                    }
                }
            }
        }.newProxy(DSIPowerManagementListener.class);
    }

    /** Pump thread: runs value indices replayed+1 .. changes through the state machine. */
    private void drain() {
        int last = changes; // volatile read first: first is visible once changes >= 0
        if (last < 0) {
            return;
        }
        boolean v0 = first;
        int from = replayed + 1;
        if (last - from + 1 > MAX_REPLAY) {
            from = last - 1;
        }
        for (int k = from; k <= last; k++) {
            observe(k % 2 == 0 ? v0 : !v0);
        }
        replayed = last;
    }

    /** Pump thread: one {@code powerDown} per batch of new down changes, naming the latest. */
    private void drainPower() {
        logFirstPowerState();
        int n = downs; // volatile read first: downIndex is visible
        if (n == downsHandled) {
            return;
        }
        downsHandled = n;
        int i = downIndex;
        String name = downNames[i].substring("POWERSTATE_".length()).toLowerCase();
        pump.powerDownFromPump(name + "(" + downValues[i] + ")");
    }

    /** Pump thread: the first valid power state of the run, once, in the log (see the class comment). */
    private void logFirstPowerState() {
        if (firstLogged || !firstSeen) {
            return;
        }
        firstLogged = true;
        String name = stateName(firstState);
        SdkGlobals.LOG.append("INFO", LOG_SOURCE, firstLate
                ? "power state first change " + name + " (no initial state within " + INITIAL_WINDOW_MS
                        + " ms of attach: treated as a change)"
                : "power state initial " + name);
    }

    /** {@code standby(2)}: the lower-case name of a down state, {@code on(<v>)} or {@code state(<v>)}. */
    private String stateName(int v) {
        for (int i = 0; i < downValues.length; i++) {
            if (downValues[i] == v) {
                return downNames[i].substring("POWERSTATE_".length()).toLowerCase() + "(" + v + ")";
            }
        }
        return (v == onValue ? "on(" : "state(") + v + ")";
    }

    /**
     * {int[] values, String[] names} of {@link #DOWN_STATES} read from the loaded class. Empty (logged) if a value is
     * unreadable or two of them, or one and {@code POWERSTATE_ON}, coincide (the desktop stubs read 0 for all).
     */
    private static Object[] resolveDownStates() {
        int on = DsiConstants.get(PM, "POWERSTATE_ON");
        int[] v = new int[DOWN_STATES.length];
        boolean ok = on != -1;
        for (int i = 0; i < v.length && ok; i++) {
            v[i] = DsiConstants.get(PM, DOWN_STATES[i]);
            ok = v[i] != -1 && v[i] != on;
            for (int j = 0; j < i && ok; j++) {
                ok = v[j] != v[i];
            }
        }
        if (!ok) {
            SdkGlobals.LOG.append("WARN", "mibsdk.hqc", "power states unreadable or ambiguous: standby/off is not"
                    + " watched (a clean shutdown needs the ignition to go off after it was on)");
            return new Object[] {new int[0], new String[0]};
        }
        return new Object[] {v, DOWN_STATES.clone()};
    }

    /** Pump thread: the state machine described above. */
    private void observe(boolean on) {
        int next = on ? ON : OFF;
        int prev = state;
        state = next;
        if (prev == next) {
            return;
        }
        pump.publishFromPump(new IgnitionChanged(on));
    }

    /** Called once the service is available (on the waiter thread). Ignored after {@link #detach}. */
    public void attach(Object found) {
        DSIPowerManagement s = (DSIPowerManagement) RawServices.resolve(DSIPowerManagement.class.getName(), found);
        synchronized (lock) {
            if (closed || service != null) {
                return;
            }
            attachedAtNanos = System.nanoTime();
            attached = true;
            s.setNotification((DSIListener) listener);
            service = s;
        }
    }

    /** Unregisters the listener. Never throws. */
    public void detach() {
        DSIPowerManagement s;
        synchronized (lock) {
            closed = true;
            s = service;
            service = null;
        }
        if (s != null) {
            try {
                s.clearNotification((DSIListener) listener);
            } catch (Throwable ignored) {
                // the service may be gone already
            }
        }
    }

    /** Tests: pretends the listener was registered {@code ms} ago. */
    void attachedAgo(long ms) {
        attachedAtNanos = System.nanoTime() - ms * 1000000L;
        attached = true;
    }

    /** The bridge's DSI listener (tests). */
    Object listener() {
        return listener;
    }
}
