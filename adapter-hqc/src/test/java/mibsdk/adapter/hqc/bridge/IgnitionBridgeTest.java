package mibsdk.adapter.hqc.bridge;

import static mibsdk.adapter.hqc.Fakes.eventually;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import mibsdk.adapter.hqc.Fakes.Recorder;
import mibsdk.adapter.hqc.Fakes.RecordingHost;
import mibsdk.adapter.hqc.Fakes;
import mibsdk.adapter.hqc.boot.SdkGlobals;
import mibsdk.adapter.hqc.dsi.DsiConstants;
import mibsdk.adapter.hqc.dsi.EventPump;
import mibsdk.adapter.hqc.dsi.RawServices;
import mibsdk.api.vehicle.IgnitionChanged;
import org.dsi.ifc.powermanagement.ClampSignal;
import org.dsi.ifc.powermanagement.DSIPowerManagement;
import org.dsi.ifc.powermanagement.DSIPowerManagementListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IgnitionBridgeTest {

    private static final int VALID = DsiConstants.get("org.dsi.ifc.base.DSIListener", "ATTRVALIDFLAG_VALID");
    private static final int INVALID = VALID + 1;

    private RecordingHost host;
    private EventPump pump;
    private IgnitionBridge bridge;
    private Recorder service;

    @BeforeEach
    void setUp() {
        host = new RecordingHost();
        pump = new EventPump("hqc-events", host, 64);
        pump.start();
        bridge = new IgnitionBridge(pump);
        service = new Recorder();
        bridge.attach(Fakes.fake(DSIPowerManagement.class, service));
    }

    @AfterEach
    void tearDown() {
        pump.stop();
    }

    private void clamp15(boolean on, int flag) {
        ((DSIPowerManagementListener) bridge.listener()).updateClampSignal(new ClampSignal(true, on, true, false),
                flag);
    }

    private List<Boolean> published() throws InterruptedException {
        assertTrue(pump.awaitIdle(2000));
        List<Boolean> out = new ArrayList<>();
        for (Object e : host.snapshot()) {
            if (e instanceof IgnitionChanged) {
                out.add(((IgnitionChanged) e).isOn());
            }
        }
        return out;
    }

    @Test
    void attachRegistersTheListener() {
        assertSame(bridge.listener(), service.named("setNotification").get(0).args[0]);
    }

    @Test
    void clampSignalCtorOrderSanity() {
        // ClampSignal(clampS, clamp15, clampX, clamp50): the bridge reads isClamp15().
        assertTrue(new ClampSignal(false, true, false, false).isClamp15());
    }

    @Test
    void publishesOnlyOnChange() throws Exception {
        clamp15(true, VALID);
        clamp15(true, VALID);
        clamp15(true, VALID);
        clamp15(false, VALID);
        clamp15(false, VALID);
        clamp15(true, VALID);
        assertEquals(Arrays.asList(true, false, true), published());
    }

    @Test
    void initialOffIsPublished() throws Exception {
        clamp15(false, VALID);
        clamp15(false, VALID);
        assertEquals(Arrays.asList(false), published(), "the runtime and the ledger learn KL15 was off at boot");
    }

    @Test
    void initialOffThenOnThenOff() throws Exception {
        clamp15(false, VALID);
        clamp15(true, VALID);
        clamp15(false, VALID);
        assertEquals(Arrays.asList(false, true, false), published());
    }

    @Test
    void onThenOffPublishesTrueThenFalse() throws Exception {
        clamp15(true, VALID);
        clamp15(false, VALID);
        assertEquals(Arrays.asList(true, false), published());
    }

    @Test
    void invalidUpdatesAreIgnored() throws Exception {
        clamp15(true, INVALID);
        clamp15(true, VALID);
        clamp15(false, INVALID);
        assertEquals(Arrays.asList(true), published(), "neither the invalid on nor the invalid off counts");
        clamp15(false, VALID);
        assertEquals(Arrays.asList(true, false), published());
    }

    @Test
    void publishesOnTheSdkThread() throws Exception {
        clamp15(true, VALID);
        assertTrue(eventually(2000, () -> host.threads.size() == 1));
        assertEquals("mibsdk-hqc-events", host.threads.get(0));
    }

    @Test
    void callbacksNeverThrow() throws Exception {
        DSIPowerManagementListener l = (DSIPowerManagementListener) bridge.listener();
        assertDoesNotThrow(() -> {
            l.updateClampSignal(null, VALID);
            l.updateBEMState(1, VALID);
            l.asyncException(1, "x", 2);
            l.toString();
            l.hashCode();
        });
        assertEquals(Arrays.asList(), published());
    }

    @Test
    void detachClearsTheListener() {
        bridge.detach();
        assertSame(bridge.listener(), service.named("clearNotification").get(0).args[0]);
    }

    @Test
    void ignitionOffSurvivesASaturatedQueue() throws Exception {
        clamp15(true, VALID);
        assertEquals(Arrays.asList(true), published());
        CountDownLatch gate = new CountDownLatch(1);
        host.gate = gate;
        pump.publish("blocker"); // the pump thread is now stuck in publish
        assertTrue(eventually(2000, () -> host.threads.size() == 2));
        for (int i = 0; i < 500; i++) {
            pump.publish("flood-" + i); // far over capacity: the oldest are dropped
        }
        clamp15(false, VALID);
        for (int i = 0; i < 500; i++) {
            pump.publish("flood-after-" + i);
        }
        assertTrue(pump.droppedCount() > 0);
        gate.countDown();
        assertEquals(Arrays.asList(true, false), published(), "the off is never dropped");
    }

    @Test
    void anOnOffOnBurstTheSdkSeesOnceStillPublishesTheOff() throws Exception {
        clamp15(true, VALID);
        assertEquals(Arrays.asList(true), published());
        CountDownLatch gate = new CountDownLatch(1);
        host.gate = gate;
        pump.publish("blocker");
        assertTrue(eventually(2000, () -> host.threads.size() == 2));
        clamp15(false, VALID);
        clamp15(true, VALID);
        clamp15(true, VALID);
        gate.countDown();
        assertEquals(Arrays.asList(true, false, true), published(), "coalesced, but the off is replayed");
    }

    @Test
    void attachPrefersTheRecordedRawService() {
        Recorder raw = new Recorder();
        Recorder other = new Recorder();
        IgnitionBridge b = new IgnitionBridge(pump);
        RawServices.record(DSIPowerManagement.class.getName(), Fakes.fake(DSIPowerManagement.class, raw));
        try {
            b.attach(Fakes.fake(DSIPowerManagement.class, other));
        } finally {
            RawServices.clear();
        }
        assertEquals(1, raw.named("setNotification").size());
        assertEquals(0, other.named("setNotification").size());
    }

    @Test
    void aLongBacklogIsCutToItsLastTwoChangesWhichIncludeTheOff() throws Exception {
        clamp15(true, VALID);
        assertEquals(Arrays.asList(true), published());
        CountDownLatch gate = new CountDownLatch(1);
        host.gate = gate;
        pump.publish("blocker");
        assertTrue(eventually(2000, () -> host.threads.size() == 2));
        for (int i = 0; i < 2 * IgnitionBridge.MAX_REPLAY + 8; i++) {
            clamp15(i % 2 != 0, VALID); // off, on, off, on, ... ending on
        }
        gate.countDown();
        assertEquals(Arrays.asList(true, false, true), published());
    }

    // ---- power state: a change into standby/off calls host.powerDown on the pump ----

    private static final int ON_STATE = 1;
    private static final int STANDBY = 2;
    private static final int OFF = 3;

    /** A bridge with real-looking power states (the desktop stubs read 0 for every one). */
    private IgnitionBridge powerBridge() {
        IgnitionBridge b = new IgnitionBridge(pump, new int[] {OFF, STANDBY},
                new String[] {"POWERSTATE_OFF", "POWERSTATE_STANDBY"});
        b.attach(Fakes.fake(DSIPowerManagement.class, new Recorder()));
        return b;
    }

    private static void power(IgnitionBridge b, int state, int flag) {
        ((DSIPowerManagementListener) b.listener()).updatePowerManagementState(state, 0, flag);
    }

    @Test
    void changeIntoStandbyCallsPowerDownOnThePump() throws Exception {
        IgnitionBridge b = powerBridge();
        power(b, ON_STATE, VALID);
        power(b, ON_STATE, VALID); // a repeat
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList(), host.powerDowns);
        power(b, STANDBY, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList("standby(2)"), host.powerDowns);
        assertEquals("mibsdk-hqc-events", host.threads.get(host.threads.size() - 1), "on the pump, not the stock thread");
        power(b, OFF, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals("off(3)", host.powerDowns.get(host.powerDowns.size() - 1), "standby then off: off is a change");
    }

    /** As with the ignition: a run that starts in standby (and may crash-loop there) is not marked clean by it. */
    @Test
    void theFirstPowerStateIsNotAChange() throws Exception {
        IgnitionBridge b = powerBridge();
        power(b, STANDBY, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList(), host.powerDowns);
        power(b, ON_STATE, VALID);
        power(b, STANDBY, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList("standby(2)"), host.powerDowns);
    }

    @Test
    void invalidPowerStatesAndOtherCallbacksAreIgnored() throws Exception {
        IgnitionBridge b = powerBridge();
        power(b, ON_STATE, VALID);
        power(b, STANDBY, INVALID);
        ((DSIPowerManagementListener) b.listener()).updatePowerManagementStateRight(STANDBY, 0, VALID);
        ((DSIPowerManagementListener) b.listener()).updateLastOn(STANDBY, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList(), host.powerDowns);
    }

    /** The desktop stubs read 0 for every POWERSTATE_*: ambiguous, so the production bridge does not watch them. */
    @Test
    void ambiguousPowerStateConstantsTurnTheWatchOff() throws Exception {
        power(bridge, 1, VALID);
        power(bridge, 0, VALID);
        power(bridge, 2, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList(), host.powerDowns);
    }
    private static int logged(String text) {
        int n = 0;
        for (String line : SdkGlobals.LOG.snapshot()) {
            if (line.contains(text)) {
                n++;
            }
        }
        return n;
    }

    /** Observability: the car log must show whether DSIPowerManagement sends the current state on registration. */
    @Test
    void theInitialPowerStateIsLoggedOnceOnThePumpAndIsNotAChange() throws Exception {
        int before = logged("power state initial standby(2)");
        int other = logged("power state initial state(1)");
        IgnitionBridge b = powerBridge();
        power(b, STANDBY, VALID);
        power(b, ON_STATE, VALID); // later states are not "initial"
        power(b, ON_STATE, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(before + 1, logged("power state initial standby(2)"));
        assertEquals(other, logged("power state initial state(1)"));
        assertEquals(Arrays.asList(), host.powerDowns, "an initial standby is not a change");
    }

    /**
     * No initial delivery (the service sends changes only): a first state long after attach is the first real
     * change, so the first standby of the run is not swallowed.
     */
    @Test
    void aFirstPowerStateLongAfterAttachIsTheFirstChange() throws Exception {
        int before = logged("power state first change standby(2)");
        IgnitionBridge b = powerBridge();
        b.attachedAgo(IgnitionBridge.INITIAL_WINDOW_MS + 1000);
        power(b, STANDBY, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList("standby(2)"), host.powerDowns);
        assertEquals(before + 1, logged("power state first change standby(2)"));
    }

    /** A first state inside the window is the initial delivery, however close to the end of it. */
    @Test
    void aFirstPowerStateInsideTheWindowIsInitial() throws Exception {
        IgnitionBridge b = powerBridge();
        b.attachedAgo(IgnitionBridge.INITIAL_WINDOW_MS - 2000);
        power(b, OFF, VALID);
        assertTrue(pump.awaitIdle(2000));
        assertEquals(Arrays.asList(), host.powerDowns);
    }
}
