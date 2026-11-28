package mibsdk.runtime.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import mibsdk.runtime.vehicle.OverrideLedgerTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BootGuardTest {

    @TempDir
    File tmp;

    private File state;
    private File marker;

    @BeforeEach
    void setUp() {
        state = new File(tmp, "boot.state");
        marker = new File(tmp, "SAFE_MODE");
    }

    /** A new guard per boot, as each HMI start constructs a fresh runtime. */
    private BootGuard boot() {
        return new BootGuard(state, marker, 3);
    }

    private Properties props() throws IOException {
        Properties p = new Properties();
        FileInputStream in = new FileInputStream(state);
        try {
            p.load(in);
        } finally {
            in.close();
        }
        return p;
    }

    @Test
    void pluginsLoadingClearsTheWrapCountInTheSameWriteWhenAsked() throws Exception {
        BootGuard.countWrapBoot(state, null);
        BootGuard g = boot();
        assertFalse(g.beginBoot());
        g.markPluginsLoading(false);
        assertEquals("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=1\nignitionOn=false\n", text());

        write("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=1\n");
        BootGuard h = boot();
        assertFalse(h.beginBoot());
        h.markPluginsLoading(true);
        assertEquals("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=0\nignitionOn=false\n", text());
    }

    private String text() throws IOException {
        return new String(java.nio.file.Files.readAllBytes(state.toPath()), "ISO-8859-1");
    }

    private void write(String s) throws IOException {
        java.nio.file.Files.write(state.toPath(), s.getBytes("ISO-8859-1"));
    }

    /** A boot that loads plugins and then dies without ignition-off or health: returns beginBoot's verdict. */
    private boolean crashingBoot() {
        BootGuard g = boot();
        boolean safe = g.beginBoot();
        if (!safe) {
            g.markPluginsLoading(false);
        }
        return safe;
    }

    @Test
    void threeUncleanBootsEnterSafeMode() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertFalse(crashingBoot(), "boot " + (i + 1)); // each crashes after loading, before healthy
        }
        assertTrue(boot().beginBoot(), "the boot after three unhealthy ones is in safe mode");
        assertEquals("3", props().getProperty("unhealthyBoots"));
        assertTrue(boot().beginBoot(), "safe mode stays until a reset (it loads no plugins)");
        assertEquals("3", props().getProperty("unhealthyBoots"), "safe-mode boots do not count");
    }

    @Test
    void healthyResetsCounter() throws Exception {
        assertFalse(crashingBoot());
        assertFalse(crashingBoot());
        BootGuard g = boot();
        assertFalse(g.beginBoot());
        g.markPluginsLoading(false);
        assertEquals("2", props().getProperty("unhealthyBoots"));
        g.markHealthy(); // ran healthyAfterMs with plugins enabled, then crashed
        assertEquals("0", props().getProperty("unhealthyBoots"));

        assertFalse(crashingBoot()); // counts the crash of the healthy boot (it never shut down clean): 1
        assertFalse(crashingBoot()); // 2
        assertTrue(boot().beginBoot(), "three in a row since the healthy boot"); // 3
    }

    /** Review Focus 3: three drives under 60 s each (ignition off before healthy) must not trip safe mode. */
    @Test
    void ignitionOffCountsAsCleanShutdown() throws Exception {
        for (int i = 0; i < 3; i++) {
            BootGuard g = boot();
            assertFalse(g.beginBoot(), "boot " + (i + 1));
            g.markPluginsLoading(false);
            assertEquals("false", props().getProperty("lastShutdownClean"));
            g.markCleanShutdown(); // IgnitionChanged(false) before healthyAfterMs
            assertEquals("true", props().getProperty("lastShutdownClean"));
        }
        assertFalse(boot().beginBoot(), "the fourth boot is normal");
        assertEquals("0", props().getProperty("unhealthyBoots"));
    }

    @Test
    void ignitionOffBeforePluginsLoadStillCountsAsClean() throws Exception {
        for (int i = 0; i < 3; i++) {
            BootGuard g = boot();
            assertFalse(g.beginBoot());
            g.markCleanShutdown(); // during the plugin-start delay
            g.markPluginsLoading(false); // the delay ends before power-off
            assertEquals("true", props().getProperty("lastShutdownClean"));
        }
        assertFalse(boot().beginBoot());
        assertEquals("0", props().getProperty("unhealthyBoots"));
    }

    @Test
    void bootsThatNeverLoadPluginsDoNotCount() throws Exception {
        for (int i = 0; i < 5; i++) { // restarts during the start delay, adapter failures, safe-mode boots
            assertFalse(boot().beginBoot(), "boot " + (i + 1));
            assertEquals("true", props().getProperty("lastShutdownClean"));
        }
        assertEquals("0", props().getProperty("unhealthyBoots"));
    }

    @Test
    void cleanShutdownDoesNotResetEarlierUnhealthyBoots() throws Exception {
        assertFalse(crashingBoot());
        BootGuard g = boot();
        assertFalse(g.beginBoot()); // previous crashed: 1
        g.markPluginsLoading(false);
        g.markCleanShutdown();
        assertFalse(crashingBoot()); // clean: still 1
        assertEquals("1", props().getProperty("unhealthyBoots"));
        assertFalse(crashingBoot()); // 2
        assertTrue(boot().beginBoot(), "the previous boot crashed: 3");
    }

    @Test
    void resetLeavesSafeMode() throws Exception {
        for (int i = 0; i < 3; i++) {
            crashingBoot();
        }
        assertTrue(boot().beginBoot());
        boot().reset();
        assertEquals("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=0\nignitionOn=false\n", text(state));
        assertFalse(new File(tmp, "boot.state.tmp").exists());
        assertFalse(BootGuard.wouldEnterSafeMode(state, marker, 3));
        assertFalse(boot().beginBoot());
    }

    @Test
    void wouldEnterSafeModePredictsBeginBootWithoutWriting() throws Exception {
        assertFalse(BootGuard.wouldEnterSafeMode(state, marker, 3), "fresh unit");
        assertFalse(state.exists(), "read-only");
        crashingBoot();
        crashingBoot();
        crashingBoot(); // count 2 on disk, the last boot unclean: the next beginBoot makes it 3
        assertEquals("2", props().getProperty("unhealthyBoots"));
        String before = text(state);
        assertTrue(BootGuard.wouldEnterSafeMode(state, marker, 3));
        assertEquals(before, text(state));
        assertTrue(boot().beginBoot());

        boot().reset();
        assertTrue(marker.createNewFile());
        assertTrue(BootGuard.wouldEnterSafeMode(state, marker, 3), "marker");
    }

    @Test
    void safeModeMarkerForces() throws Exception {
        assertTrue(marker.createNewFile());
        assertTrue(boot().beginBoot(), "marker forces safe mode on a fresh unit");
        assertTrue(marker.delete());
        assertFalse(boot().beginBoot(), "without the marker the counter decides");
    }

    @Test
    void corruptOrPartialStateFileIsTreatedAsFresh() throws Exception {
        FileOutputStream out = new FileOutputStream(state);
        out.write("unhealthyBoots=lots\n\u0000garbage".getBytes("ISO-8859-1"));
        out.close();
        assertFalse(boot().beginBoot());
        assertEquals("0", props().getProperty("unhealthyBoots"));
        assertEquals("true", props().getProperty("lastShutdownClean"));
    }

    @Test
    void stateFileFormatIsExact() throws Exception {
        BootGuard g = boot();
        g.beginBoot();
        g.markPluginsLoading(false);
        assertEquals("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=0\nignitionOn=false\n", text(state));
        g.markCleanShutdown();
        assertEquals("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=0\nignitionOn=false\n", text(state));
        assertFalse(new File(tmp, "boot.state.tmp").exists());
    }

    // ---- wrapBoots: boots the configurator wrapped, counted before the runtime can see anything ----

    /** What the configurator does at init: true means it wraps this boot (and counted it). */
    private boolean configuratorBoot() {
        if (BootGuard.wrapLoopDetected(state, 3)) {
            return false;
        }
        BootGuard.countWrapBoot(state, null);
        return true;
    }

    @Test
    void crashesBeforePluginsLoadEndWrappingAfterThreshold() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertTrue(configuratorBoot(), "boot " + (i + 1) + " wraps");
            if (i == 1) {
                assertFalse(boot().beginBoot(), "a runtime that starts and dies keeps the count"); // no plugins yet
            }
            // the HMI dies here: a proxy, trace or bridge crash, before the runtime marks anything
        }
        assertEquals("3", props().getProperty("wrapBoots"));
        assertEquals("0", props().getProperty("unhealthyBoots"), "the plugin counter never saw these boots");
        assertTrue(BootGuard.wrapLoopDetected(state, 3));
        assertFalse(configuratorBoot(), "the next boot passes everything through");
        assertEquals("3", props().getProperty("wrapBoots"), "a pass-through boot is not counted");
    }

    @Test
    void healthyRunClearsWrapBoots() throws Exception {
        configuratorBoot();
        configuratorBoot();
        BootGuard g = boot();
        assertFalse(g.beginBoot());
        assertEquals("2", props().getProperty("wrapBoots"), "beginBoot keeps the configurator's count");
        g.markHmiHealthy();
        assertEquals("0", props().getProperty("wrapBoots"));
        assertEquals(0, g.wrapBoots());
    }

    @Test
    void cleanShutdownClearsWrapBoots() throws Exception {
        configuratorBoot();
        configuratorBoot();
        BootGuard g = boot();
        assertFalse(g.beginBoot());
        g.markCleanShutdown();
        assertEquals("0", props().getProperty("wrapBoots"));
    }

    @Test
    void wrapLoopLatchesUntilReset() throws Exception {
        for (int i = 0; i < 3; i++) {
            configuratorBoot();
        }
        BootGuard g = boot();
        assertFalse(g.beginBoot(), "the runtime itself is not in safe mode");
        assertTrue(g.wrapLoopLatched());
        g.markHmiHealthy(); // a pass-through boot is healthy: that proves nothing about wrapping
        g.markCleanShutdown();
        assertEquals("3", props().getProperty("wrapBoots"));
        assertTrue(BootGuard.wrapLoopDetected(state, 3));

        boot().reset();
        assertEquals("0", props().getProperty("wrapBoots"));
        assertFalse(BootGuard.wrapLoopDetected(state, 3));
        assertTrue(configuratorBoot());
    }

    @Test
    void wrapBootsSurvivesTheRuntimeWrites() throws Exception {
        configuratorBoot();
        BootGuard g = boot();
        g.beginBoot();
        g.markPluginsLoading(false);
        g.markHealthy();
        assertEquals("1", props().getProperty("wrapBoots"), "only markHmiHealthy/markCleanShutdown/reset clear it");
    }

    @Test
    void oldTwoLineFileAndBadWrapBootsAreTolerated() throws Exception {
        FileOutputStream out = new FileOutputStream(state);
        out.write("unhealthyBoots=1\nlastShutdownClean=true\n".getBytes("ISO-8859-1"));
        out.close();
        assertFalse(BootGuard.wrapLoopDetected(state, 3));
        assertTrue(configuratorBoot());
        assertEquals("unhealthyBoots=1\nlastShutdownClean=true\nwrapBoots=1\nignitionOn=true\n", text(state),
                "a file without the key reads as ignition seen: the configurator keeps that");

        out = new FileOutputStream(state);
        out.write("unhealthyBoots=1\nlastShutdownClean=true\nwrapBoots=x\n".getBytes("ISO-8859-1"));
        out.close();
        assertFalse(BootGuard.wrapLoopDetected(state, 3), "a bad value reads as 0");
        assertFalse(boot().beginBoot());
        assertEquals("1", props().getProperty("unhealthyBoots"));
    }

    // ---- power.session: a power cycle (RAM root wiped) is not a crash; an HMI restart within one session is ----

    private File ram() {
        return new File(new File(tmp, "ramdisk"), "mibsdk");
    }

    private File session() {
        return new File(ram(), "power.session");
    }

    /** A new guard per HMI start, with the power-session marker under the RAM root. */
    private BootGuard sessionBoot(RingLog log) {
        return new BootGuard(state, marker, session(), 3, log);
    }

    /** The unit loses power: the tmpfs RAM root is gone (its parent, /ramdisk, stays a mount point). */
    private void powerCycle() {
        File[] files = ram().listFiles();
        if (files != null) {
            for (File f : files) {
                assertTrue(f.delete(), f.toString());
            }
        }
        assertTrue(!ram().exists() || ram().delete());
    }

    /** Loads plugins, then dies with no IgnitionChanged and no health: returns beginBoot's verdict. */
    private boolean crashingSessionBoot(RingLog log) {
        BootGuard g = sessionBoot(log);
        boolean safe = g.beginBoot();
        if (!safe) {
            g.markPluginsLoading(false);
        }
        return safe;
    }

    private static boolean logged(RingLog log, String level, String text) {
        for (String line : log.snapshot()) {
            if (line.contains(" " + level + " ") && line.contains(text)) {
                return true;
            }
        }
        return false;
    }

    /** 11-27: three wake-ups with KL15 off only, each powered down within 1-2 min, must not trip safe mode. */
    @Test
    void powerCycleWithoutIgnitionOnIsNotCounted() throws Exception {
        RingLog log = new RingLog(50);
        for (int i = 0; i < 3; i++) {
            powerCycle();
            assertFalse(BootGuard.wouldEnterSafeMode(state, marker, session(), 3), "configurator, wake-up " + (i + 1));
            assertFalse(crashingSessionBoot(log), "wake-up " + (i + 1)); // plugins load, then the power goes
            assertEquals("false", props().getProperty("lastShutdownClean"));
        }
        powerCycle();
        assertFalse(BootGuard.wouldEnterSafeMode(state, marker, session(), 3));
        assertFalse(sessionBoot(log).beginBoot(), "the next drive is normal");
        assertEquals("0", props().getProperty("unhealthyBoots"));
        assertTrue(logged(log, "INFO", "the ignition never came on"), log.snapshot().toString());
        assertFalse(logged(log, "WARN", "power.session"), log.snapshot().toString());
    }

    @Test
    void hmiRestartsInOnePowerSessionStillTripSafeModeAtThree() throws Exception {
        powerCycle();
        for (int i = 0; i < 3; i++) {
            assertFalse(crashingSessionBoot(null), "HMI start " + (i + 1)); // marker present from the 2nd on
        }
        assertTrue(BootGuard.wouldEnterSafeMode(state, marker, session(), 3), "configurator agrees");
        assertTrue(sessionBoot(null).beginBoot(), "three HMI crashes in one power session: safe mode");
        assertEquals("3", props().getProperty("unhealthyBoots"));

        powerCycle();
        assertTrue(sessionBoot(null).beginBoot(), "a power cycle does not end safe mode: only a reset does");
        assertEquals("3", props().getProperty("unhealthyBoots"));
    }

    @Test
    void aPowerCycleSkipsOnlyTheRunItEndedNotEarlierCrashes() throws Exception {
        powerCycle();
        assertFalse(crashingSessionBoot(null));
        assertFalse(crashingSessionBoot(null)); // 1
        assertFalse(crashingSessionBoot(null)); // 2; this run then ends with the power
        powerCycle();
        assertFalse(crashingSessionBoot(null), "the run the power cycle ended is not counted");
        assertEquals("2", props().getProperty("unhealthyBoots"));
        assertTrue(sessionBoot(null).beginBoot(), "an HMI crash after it is the third");
    }

    @Test
    void ignitionOnThenOffRunIsClean() throws Exception {
        for (int i = 0; i < 3; i++) {
            powerCycle();
            BootGuard g = sessionBoot(null);
            assertFalse(g.beginBoot(), "drive " + (i + 1));
            g.markPluginsLoading(false);
            g.markCleanShutdown(); // IgnitionChanged(false) after a short drive, before healthyAfterMs
            assertEquals("true", props().getProperty("lastShutdownClean"));
        }
        BootGuard g = sessionBoot(null); // HMI restart after ignition-off, same power session: also clean
        assertFalse(g.beginBoot());
        assertEquals("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=0\nignitionOn=false\n", text());
    }

    @Test
    void markerIsWrittenAtomically() throws Exception {
        powerCycle();
        assertFalse(sessionBoot(null).beginBoot());
        assertTrue(session().isFile());
        assertFalse(new File(ram(), "power.session.tmp").exists());
        assertEquals("power\n", text(session()));
    }

    /** The temp file without the marker: a boot of this power session died while creating it. Still one session. */
    @Test
    void leftoverMarkerTempFileMeansSamePowerSession() throws Exception {
        assertTrue(ram().mkdirs());
        assertTrue(new File(ram(), "power.session.tmp").createNewFile());
        write("unhealthyBoots=2\nlastShutdownClean=false\nwrapBoots=0\n");
        assertTrue(BootGuard.wouldEnterSafeMode(state, marker, session(), 3));
        assertTrue(sessionBoot(null).beginBoot());
    }

    /**
     * Fallback: with the RAM root unusable (here a file where /ramdisk should be) the marker cannot be created, so
     * a power cycle cannot be told from an HMI restart: every unclean run counts, as before power.session existed.
     */
    @Test
    void unwritableRamdiskFallsBackToCountingEveryUncleanRun() throws Exception {
        FileOutputStream f = new FileOutputStream(new File(tmp, "ramdisk"));
        f.close();
        RingLog log = new RingLog(50);
        for (int i = 0; i < 3; i++) {
            assertFalse(crashingSessionBoot(log), "boot " + (i + 1));
        }
        assertTrue(BootGuard.wouldEnterSafeMode(state, marker, session(), 3), "the configurator falls back too");
        assertTrue(sessionBoot(log).beginBoot(), "crash-loop protection kept");
        assertEquals("3", props().getProperty("unhealthyBoots"));
        assertTrue(logged(log, "WARN", "a power cycle cannot be told from an HMI restart"), log.snapshot().toString());
        assertFalse(logged(log, "INFO", "the ignition never came on"));
    }

    /** A missing RAM root is created (as after every power cycle, when /ramdisk/mibsdk is gone). */
    @Test
    void missingRamRootIsCreated() throws Exception {
        assertFalse(new File(tmp, "ramdisk").exists());
        write("unhealthyBoots=2\nlastShutdownClean=false\nwrapBoots=0\nignitionOn=false\n");
        assertFalse(BootGuard.wouldEnterSafeMode(state, marker, session(), 3));
        assertFalse(sessionBoot(null).beginBoot(), "first boot of the power session: the last run is not counted");
        assertTrue(session().isFile());
        assertEquals("2", props().getProperty("unhealthyBoots"));
    }

    // ---- power manager standby/off, the change log and boot.history, re-read before write ----

    private List<String> logLines(RingLog log, String prefix) {
        List<String> out = new ArrayList<String>();
        for (String line : log.snapshot()) {
            int at = line.indexOf(" INFO mibsdk " + prefix);
            if (at >= 0) {
                out.add(line.substring(at + " INFO mibsdk ".length()));
            }
        }
        return out;
    }

    private List<String> history() throws IOException {
        File f = BootGuard.historyFile(state);
        List<String> out = new ArrayList<String>();
        if (!f.isFile()) {
            return out;
        }
        for (String line : text(f).split("\n")) {
            assertTrue(line.matches("t=\\d+ .*"), line);
            out.add(line.substring(line.indexOf(' ') + 1));
        }
        return out;
    }

    /**
     * swagon 11-27 15:32-15:39: ignition-off wake-ups (KL15 never on) that the power manager ends with standby
     * within 60 s of the runtime start, in one power session (the RAM root survives standby). Neither counter may
     * move.
     */
    @Test
    void shortIgnitionOffWakeEndingInPowerDownIsNotCounted() throws Exception {
        powerCycle();
        for (int i = 0; i < 3; i++) {
            assertTrue(configuratorBoot(), "wake-up " + (i + 1) + " wraps"); // wrapBoots 0 -> 1
            BootGuard g = sessionBoot(null);
            assertFalse(g.beginBoot(), "wake-up " + (i + 1));
            if (i != 1) {
                g.markPluginsLoading(false); // the 30 s plugin delay ended before the standby
            }
            g.markCleanShutdown("power-standby(2)"); // before healthyAfterMs: no markHmiHealthy, no markHealthy
            assertEquals("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=0\nignitionOn=false\n", text());
        }
        assertFalse(BootGuard.wrapLoopDetected(state, 3));
        assertFalse(BootGuard.wouldEnterSafeMode(state, marker, session(), 3));
        assertTrue(configuratorBoot());
        assertFalse(sessionBoot(null).beginBoot());
    }

    /** The same wake-ups without the signal (power cut, no standby seen): wrapBoots still counts them. */
    @Test
    void realWrapLoopStillTripsAtThree() throws Exception {
        powerCycle();
        for (int i = 0; i < 3; i++) {
            assertTrue(configuratorBoot(), "HMI start " + (i + 1));
            BootGuard g = sessionBoot(null);
            assertFalse(g.beginBoot());
            // the wrapped services crash the HMI before healthyAfterMs: no mark at all
        }
        assertEquals("3", props().getProperty("wrapBoots"));
        assertTrue(BootGuard.wrapLoopDetected(state, 3));
        assertFalse(configuratorBoot(), "wrapping off from here");

        BootGuard g = sessionBoot(null);
        g.beginBoot();
        g.markCleanShutdown("power-standby(2)");
        assertEquals("3", props().getProperty("wrapBoots"), "a standby does not end the latch: only a reset does");
    }

    @Test
    void everyCounterChangeIsLoggedOnceWithOldNewAndReason() throws Exception {
        RingLog log = new RingLog(100);
        BootGuard.countWrapBoot(state, log);
        BootGuard g = new BootGuard(state, marker, 3, log);
        g.beginBoot(); // nothing changes: no line
        g.markPluginsLoading(false);
        g.markHealthy(); // already 0: no line
        g.markCleanShutdown("power-standby(2)");
        BootGuard h = new BootGuard(state, marker, 3, log);
        h.beginBoot();
        h.markPluginsLoading(false);
        BootGuard k = new BootGuard(state, marker, 3, log);
        k.beginBoot(); // h crashed
        k.markPluginsLoading(true);
        k.markHealthy();
        k.reset();

        List<String> expected = Arrays.asList(
                "boot.state wrapBoots 0 -> 1 reason=configurator-wrap",
                "boot.state lastShutdownClean true -> false reason=plugins-loading",
                "boot.state wrapBoots 1 -> 0 reason=power-standby(2)",
                "boot.state lastShutdownClean false -> true reason=power-standby(2)",
                "boot.state lastShutdownClean true -> false reason=plugins-loading",
                "boot.state unhealthyBoots 0 -> 1 reason=boot-start: previous run unclean",
                "boot.state lastShutdownClean false -> true reason=boot-start: previous run unclean",
                "boot.state lastShutdownClean true -> false reason=plugins-loading",
                "boot.state unhealthyBoots 1 -> 0 reason=healthy",
                "boot.state lastShutdownClean false -> true reason=reset");
        assertEquals(expected, logLines(log, "boot.state "));
        List<String> journal = new ArrayList<String>();
        for (String line : expected) {
            journal.add(line.substring("boot.state ".length()));
        }
        assertEquals(journal, history(), "boot.history has the same lines, persistent");
    }

    /** The log line comes before the write: it exists even when the write fails (or the unit dies during it). */
    @Test
    void counterChangeIsLoggedEvenWhenTheWriteFails() throws Exception {
        File dir = new File(tmp, "ro3");
        FileOutputStream f = new FileOutputStream(dir); // a file where the directory should be
        f.close();
        RingLog log = new RingLog(50);
        assertFalse(BootGuard.countWrapBoot(new File(dir, "boot.state"), log));
        assertEquals(Arrays.asList("boot.state wrapBoots 0 -> 1 reason=configurator-wrap"),
                logLines(log, "boot.state "));
    }

    /** mibpkg rewrites boot.state while the HMI runs: the guard's next write must build on that, not on its copy. */
    @Test
    void rereadsBootStateBeforeEveryWrite() throws Exception {
        write("unhealthyBoots=2\nlastShutdownClean=false\nwrapBoots=2\n");
        RingLog log = new RingLog(50);
        BootGuard g = new BootGuard(state, marker, 3, log);
        assertTrue(g.beginBoot());
        assertEquals(3, g.unhealthyBoots());

        write("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=0\n"); // mibpkg sdk safe-mode off
        g.markPluginsLoading(false);
        assertEquals("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=0\nignitionOn=true\n", text(),
                "the reset survives: neither 3 nor wrapBoots=2 comes back");
        assertTrue(logLines(log, "boot.state lastShutdownClean true -> false").size() == 1, log.snapshot().toString());

        write("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=3\n"); // mibpkg sdk boot-state set-wrap 3
        g.markCleanShutdown("ignition-off");
        assertEquals("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=3\nignitionOn=true\n", text(),
                "latched by the new file");
        g.markHmiHealthy();
        assertEquals("3", props().getProperty("wrapBoots"));
        assertTrue(g.wrapLoopLatched());

        write("unhealthyBoots=1\nlastShutdownClean=true\nwrapBoots=0\n");
        g.markHealthy();
        assertEquals("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=0\nignitionOn=true\n", text());
    }

    @Test
    void historyStaysBounded() throws Exception {
        for (int i = 0; i < 400; i++) {
            BootGuard g = boot();
            g.beginBoot();
            g.markPluginsLoading(false);
            g.markCleanShutdown("ignition-off");
        }
        File f = BootGuard.historyFile(state);
        assertTrue(f.length() <= BootGuard.HISTORY_MAX_BYTES, "length " + f.length());
        assertTrue(f.length() > BootGuard.HISTORY_MAX_BYTES / 4);
        List<String> lines = history();
        assertEquals("lastShutdownClean false -> true reason=ignition-off", lines.get(lines.size() - 1));
        assertEquals(lines.get(0).trim(), lines.get(0), "starts at a whole line");
    }

    private static String text(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            while (n < b.length) {
                int r = in.read(b, n, b.length - n);
                if (r < 0) {
                    break;
                }
                n += r;
            }
            return new String(b, 0, n, "ISO-8859-1");
        } finally {
            in.close();
        }
    }

    /** B1: boot.state on a read-only file system; the guard must report itself inert, not pretend to count. */
    @Test
    void inertWhileTheLastWriteFailed() throws IOException {
        File dir = new File(tmp, "ro");
        FileOutputStream f = new FileOutputStream(dir); // a file where the directory should be
        f.close();
        state = new File(dir, "boot.state");
        BootGuard g = boot();
        assertFalse(g.inert(), "nothing written yet");
        assertFalse(g.beginBoot());
        assertTrue(g.inert());

        assertTrue(dir.delete());
        g.markPluginsLoading(false);
        assertFalse(g.inert(), "writable again");
        assertEquals("false", props().getProperty("lastShutdownClean"));
    }

    /** Review fix: the configurator wraps only if it could record the wrap boot (fail safe). */
    @Test
    void countWrapBootSaysWhetherItRecordedTheBoot() throws IOException {
        assertTrue(BootGuard.countWrapBoot(state, null));
        assertEquals("1", props().getProperty("wrapBoots"));

        File dir = new File(tmp, "ro2");
        FileOutputStream f = new FileOutputStream(dir); // a file where the directory should be
        f.close();
        assertFalse(BootGuard.countWrapBoot(new File(dir, "boot.state"), null));
    }

    // ---- unit resets: a J9 crash resets the whole unit on the bench (slay -s11 j9), wiping /ramdisk ----

    /** One run: HMI start, plugins load, optionally KL15 on, then the run ends with the unit (no health, no off). */
    private boolean sessionRun(RingLog log, boolean ignitionOn) {
        BootGuard g = sessionBoot(log);
        boolean safe = g.beginBoot();
        if (!safe) {
            g.markPluginsLoading(false);
            if (ignitionOn) {
                g.markIgnitionOn();
            }
        }
        return safe;
    }

    /**
     * Bench F3/U7/C4/B6: a J9 crash resets the unit, so the RAM root is gone at the next start. With the ignition
     * on that is a crash and must count; three of them trip safe mode (and the configurator predicts it).
     */
    @Test
    void crashLoopWithUnitResetsWhileDrivingStillTrips() throws Exception {
        RingLog log = new RingLog(100);
        for (int i = 0; i < 3; i++) {
            powerCycle(); // the previous run's crash reset the unit
            assertFalse(BootGuard.wouldEnterSafeMode(state, marker, session(), 3), "configurator, drive " + (i + 1));
            assertFalse(sessionRun(log, true), "drive " + (i + 1));
            assertEquals("true", props().getProperty("ignitionOn"), "persisted, not in /ramdisk");
        }
        powerCycle();
        assertTrue(BootGuard.wouldEnterSafeMode(state, marker, session(), 3), "configurator agrees");
        assertTrue(sessionBoot(log).beginBoot(), "three crashes with the ignition on: safe mode");
        assertEquals("3", props().getProperty("unhealthyBoots"));
        assertTrue(logged(log, "INFO", "but the ignition had been on"), log.snapshot().toString());
    }

    /** The same resets with KL15 never on (ignition-off wake-ups ended by the unit): forgiven, however many. */
    @Test
    void unitResetsWithIgnitionNeverOnAreForgiven() throws Exception {
        for (int i = 0; i < 5; i++) {
            powerCycle();
            assertFalse(sessionRun(null, false), "wake-up " + (i + 1));
            assertEquals("false", props().getProperty("ignitionOn"));
        }
        powerCycle();
        assertFalse(BootGuard.wouldEnterSafeMode(state, marker, session(), 3));
        assertFalse(sessionBoot(null).beginBoot());
        assertEquals("0", props().getProperty("unhealthyBoots"));
    }

    /** The flag belongs to one run: a drive that crashed does not make the next, ignition-off wake-up count. */
    @Test
    void ignitionOnIsPerRunNotSticky() throws Exception {
        powerCycle();
        assertFalse(sessionRun(null, true)); // a drive, then the unit resets
        powerCycle();
        assertFalse(sessionRun(null, false)); // counted: 1. This wake-up never sees KL15 on
        assertEquals("1", props().getProperty("unhealthyBoots"));
        assertEquals("false", props().getProperty("ignitionOn"));
        powerCycle();
        assertFalse(sessionBoot(null).beginBoot());
        assertEquals("1", props().getProperty("unhealthyBoots"), "the wake-up is forgiven; the drive stays counted");
    }

    /** Within one power session (marker present) the ignition does not matter: every unclean run counts. */
    @Test
    void hmiRestartWithIgnitionNeverOnStillCountsInOneSession() throws Exception {
        powerCycle();
        for (int i = 0; i < 3; i++) {
            assertFalse(sessionRun(null, false), "HMI start " + (i + 1));
        }
        assertTrue(sessionBoot(null).beginBoot());
        assertEquals("3", props().getProperty("unhealthyBoots"));
    }

    @Test
    void ignitionOnIsWrittenOncePerRunAndLogged() throws Exception {
        RingLog log = new RingLog(100);
        BootGuard g = sessionBoot(log);
        g.beginBoot();
        g.markPluginsLoading(false);
        g.markIgnitionOn();
        g.markIgnitionOn(); // a second ignition on: nothing to write
        assertEquals(1, logLines(log, "boot.state ignitionOn false -> true reason=ignition-on").size(),
                log.snapshot().toString());
        assertEquals(1, history().size() - historyBefore(), history().toString());
        assertEquals("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=0\nignitionOn=true\n", text());
        g.markCleanShutdown();
        assertEquals("true", props().getProperty("ignitionOn"), "a clean shutdown keeps what the run saw");
        assertFalse(sessionBoot(null).beginBoot());
        assertEquals("false", props().getProperty("ignitionOn"), "the next run starts with none");
    }

    private int historyBefore() throws IOException {
        int n = 0;
        for (String line : history()) {
            if (!line.contains("ignitionOn")) {
                n++;
            }
        }
        return n;
    }

    /** The marker could not be created on one boot, then could: the later success forgives one run, not more. */
    @Test
    void markerCreatedAfterAFailedBootForgivesOnlyOneRun() throws Exception {
        File blocker = new File(tmp, "ramdisk");
        new FileOutputStream(blocker).close(); // a file where /ramdisk should be: no marker possible
        assertFalse(sessionRun(null, false));
        assertFalse(sessionRun(null, false)); // counts the first run (fallback): 1
        assertEquals("1", props().getProperty("unhealthyBoots"));
        assertTrue(blocker.delete());
        assertFalse(sessionRun(null, false)); // marker created now: the second run is forgiven
        assertEquals("1", props().getProperty("unhealthyBoots"));
        assertFalse(sessionRun(null, false)); // marker present: the third run counts
        assertEquals("2", props().getProperty("unhealthyBoots"));
        assertTrue(sessionBoot(null).beginBoot(), "the fourth run counts the third: safe mode");
        assertEquals("3", props().getProperty("unhealthyBoots"));
    }

    // ---- a failed re-read keeps the state in memory ----

    /** Unhealthy count 2 must survive a later write whatever the file looked like when it was re-read. */
    private void assertKeptAcrossBadFile(String badContent) throws Exception {
        write("unhealthyBoots=2\nlastShutdownClean=true\nwrapBoots=3\nignitionOn=false\n");
        RingLog log = new RingLog(50);
        BootGuard g = new BootGuard(state, marker, 3, log);
        assertFalse(g.beginBoot());
        assertEquals(2, g.unhealthyBoots());

        write(badContent);
        g.markPluginsLoading(false); // lastShutdownClean true -> false: this writes
        assertEquals("unhealthyBoots=2\nlastShutdownClean=false\nwrapBoots=3\nignitionOn=false\n", text(),
                "the count and the latch were not erased by " + badContent.replace("\n", "|"));
        assertEquals(2, g.unhealthyBoots());
        assertEquals(3, g.wrapBoots());
        assertTrue(logged(log, "WARN", "keeping the counts held in memory"), log.snapshot().toString());
    }

    @Test
    void emptyFileReadMidWriteKeepsTheStateInMemory() throws Exception {
        assertKeptAcrossBadFile("");
    }

    @Test
    void malformedCountKeepsTheStateInMemory() throws Exception {
        assertKeptAcrossBadFile("unhealthyBoots=abc\nlastShutdownClean=false\nwrapBoots=0\n");
        assertKeptAcrossBadFile("unhealthyBoots=0\nlastShutdownClean=true\nwrapBoots=1.5\n");
    }

    @Test
    void garbageFileKeepsTheStateInMemory() throws Exception {
        assertKeptAcrossBadFile("\\u12 not a properties file\n");
        assertKeptAcrossBadFile("garbage without keys\n");
    }

    @Test
    void unreadableFileKeepsTheStateInMemory() throws Exception {
        write("unhealthyBoots=2\nlastShutdownClean=true\nwrapBoots=3\nignitionOn=false\n");
        BootGuard g = new BootGuard(state, marker, 3, new RingLog(50));
        g.beginBoot();
        assertTrue(state.setReadable(false));
        org.junit.jupiter.api.Assumptions.assumeFalse(state.canRead(), "running as a user that reads anything");
        g.markPluginsLoading(false);
        assertTrue(state.setReadable(true));
        assertEquals("unhealthyBoots=2\nlastShutdownClean=false\nwrapBoots=3\nignitionOn=false\n", text());
    }

    /** A cleanly read file still wins, even a missing one (mibpkg removed it): that is a reset. */
    @Test
    void missingFileIsAResetNotAFailedRead() throws Exception {
        write("unhealthyBoots=2\nlastShutdownClean=true\nwrapBoots=2\nignitionOn=false\n");
        BootGuard g = boot();
        g.beginBoot();
        assertTrue(state.delete());
        g.markPluginsLoading(false);
        assertEquals("unhealthyBoots=0\nlastShutdownClean=false\nwrapBoots=0\nignitionOn=false\n", text());
    }

    /** Triage T1: boot.state is in place but its final sync failed: a WARN says it may not survive. */
    @Test
    void bootStateWriteWhoseFinalSyncFailsIsWarned() throws Exception {
        RingLog log = new RingLog(50);
        BootGuard g = new BootGuard(state, marker, 3, log);
        g.fileOps = new OverrideLedgerTest.TargetSyncFails();
        assertFalse(g.beginBoot());
        assertTrue(state.isFile());
        boolean warned = false;
        for (String line : log.snapshot()) {
            warned |= line.contains(" WARN ") && line.contains("boot.state written, but its final sync failed");
        }
        assertTrue(warned, log.snapshot().toString());
    }
}
