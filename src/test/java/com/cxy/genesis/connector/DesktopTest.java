package com.cxy.genesis.connector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.nio.file.*;
import java.util.List;

import static com.cxy.genesis.connector.Json.*;
import static org.junit.jupiter.api.Assertions.*;

class DesktopTest {
    @TempDir Path dir;

    private DesktopSettings settings(String db, boolean demo) throws Exception {
        Path home = dir.toRealPath();
        Path exe = home.resolve("e100/misc/gateway.exe");
        Files.createDirectories(exe.getParent());
        Files.writeString(exe, "never executed");
        return new DesktopSettings(demo ? "http://127.0.0.1:20010/api/ai/genesis-demo/v1" : "https://ai.invalid/api",
                "C-01","SITE-01","WS-01","LIB-A",exe.toString(),"cam@station.0",
                home.resolve("work").toString(),demo,db);
    }

    @Test void offlineFormNeverChangesSelectedSessionOrGrantsWrite() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var form = new DesktopForm();
            form.fill(DesktopSettings.defaults(dir));
            form.detected(new DesktopSettings.Detection(List.of("one@ws", "two@ws"),"db"));
            assertEquals("",form.settings().session());
            form.detected(new DesktopSettings.Detection(List.of("two@ws"), "db"));
            assertEquals("two@ws",form.settings().session());
            form.detected(new DesktopSettings.Detection(List.of("one@ws"), "db"));
            assertEquals("two@ws",form.settings().session());
            assertTrue(form.settings().panelDatabase().isBlank());
            assertFalse(form.settings().demo());
        });
    }

    @Test void configIsSeparateAndCannotBypassAnUnresolvedWrite() throws Exception {
        var input = settings("",false);
        assertFalse(input.online().genesis().panelEnabled());
        Path file = dir.resolve("settings.json");
        input.saveConfig(file);
        assertEquals(input, DesktopSettings.load(file));
        assertFalse(Files.readString(file).contains("activationCode"));
        Files.createDirectories(input.directory());
        Files.createFile(input.online().panelLock());
        input.checkTransition(file); // 同一配置允许原来的对账与停写机制接管。
        var other = settings("",true);
        assertEquals("CAM_UNRESOLVED_TASK", assertThrows(Fault.class, () -> other.saveConfig(file)).getMessage());
        assertEquals(input,DesktopSettings.load(file));
    }

    @Test void writeNeedsExplicitMatchingPhysicalDatabase() throws Exception {
        var input = settings("test_db",false);
        Path fw = Files.createDirectories(dir.toRealPath().resolve("fw"));
        Files.createDirectory(fw.resolve("jobs"));
        Path file = Files.createDirectory(dir.resolve("sys")).resolve("dblist");
        String single = "dbs { name=TEST_DB path=" + fw.toString().replace('\\','/') + " access= }";
        Files.writeString(file, single);
        assertTrue(input.online().genesis().panelEnabled());
        assertFalse(settings("",false).online().genesis().panelEnabled());
        assertThrows(Fault.class, () -> settings("wrong",false).online());
        Files.writeString(file, single + "\n" + single);
        assertThrows(Fault.class, input::online);
    }

    @Test void protectedCredentialInputIsClearedEvenWhenActivationIsRejected() throws Exception {
        var station = settings("",true).online();
        char[] code = "test-only".toCharArray();
        assertEquals("LAN_DEMO_DISABLED_ACTIVATION", assertThrows(Fault.class,
                () -> Device.activate(station, code)).getMessage());
        assertArrayEquals(new char[code.length],code);
    }

    @Test void desktopProbeCannotRaceCommandLineTaskOrLockedPanel() throws Exception {
        var input = settings("",true);
        ConnectorApplication.exclusive(input.directory(), () ->
                assertEquals("STATION_ALREADY_RUNNING",assertThrows(Fault.class,input::detect).getMessage()));
        Files.createFile(input.online().panelLock());
        assertEquals("CAM_UNRESOLVED_TASK",assertThrows(Fault.class,input::detect).getMessage());
    }
}
