package com.genymobile.scrcpy.net;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public class AuditLogTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testRecordPersistsAndReloadsNewestFirst() throws Exception {
        File file = new File(tmp.getRoot(), "audit.jsonl");
        AuditLog log = new AuditLog(file, 50);

        List<AuditLog.Entry> notified = new ArrayList<>();
        log.addListener(notified::add);

        log.record(AuditLog.TYPE_SESSION_START, "10.0.0.5", "my-mac",
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "Started\nwith newline\tand \"quotes\"");
        log.record(AuditLog.TYPE_REJECTED_UNPAIRED, "10.0.0.99", "",
                "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
                "Unpaired client");

        Assert.assertEquals(2, notified.size());
        List<AuditLog.Entry> recent = log.getRecent(10);
        Assert.assertEquals(2, recent.size());
        Assert.assertEquals(AuditLog.TYPE_REJECTED_UNPAIRED, recent.get(0).getType());
        Assert.assertEquals("fedcba9876543210", recent.get(0).getFingerprintPrefix());
        Assert.assertEquals(AuditLog.TYPE_SESSION_START, recent.get(1).getType());
        Assert.assertEquals("0123456789abcdef", recent.get(1).getFingerprintPrefix());
        Assert.assertFalse(recent.get(1).getDetail().contains("\n"));

        // Reload from disk into a fresh AuditLog instance
        AuditLog reloaded = new AuditLog(file, 50);
        List<AuditLog.Entry> reloadedEntries = reloaded.getRecent(10);
        Assert.assertEquals(2, reloadedEntries.size());
        Assert.assertEquals(AuditLog.TYPE_REJECTED_UNPAIRED, reloadedEntries.get(0).getType());
        Assert.assertEquals("10.0.0.99", reloadedEntries.get(0).getIp());
        Assert.assertEquals("my-mac", reloadedEntries.get(1).getLabel());
        Assert.assertTrue(reloadedEntries.get(1).getDetail().contains("\"quotes\""));
    }

    @Test
    public void testRingBufferBoundsAndCompaction() throws Exception {
        File file = new File(tmp.getRoot(), "bounded.jsonl");
        AuditLog log = new AuditLog(file, 5);
        for (int i = 0; i < 15; ++i) {
            log.record(AuditLog.TYPE_REJECTED_HANDSHAKE, "192.168.1." + i, "", "", "attempt " + i);
        }

        List<AuditLog.Entry> recent = log.getRecent(0);
        Assert.assertEquals(5, recent.size());
        Assert.assertEquals("192.168.1.14", recent.get(0).getIp());
        Assert.assertEquals("192.168.1.10", recent.get(4).getIp());

        AuditLog reloaded = new AuditLog(file, 5);
        List<AuditLog.Entry> fromDisk = reloaded.getRecent(0);
        Assert.assertEquals(5, fromDisk.size());
        Assert.assertEquals("192.168.1.14", fromDisk.get(0).getIp());
    }
}
