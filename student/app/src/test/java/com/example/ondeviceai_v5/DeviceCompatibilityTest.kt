package com.example.ondeviceai_v5

import kr.ondevice.classroom.ClassroomModel
import kr.ondevice.classroom.DeviceChoice
import kr.ondevice.classroom.DevicePolicy
import org.junit.Assert.*
import org.junit.Test

class DeviceCompatibilityTest {
    private val galaxy = DevicePolicy(
        DeviceChoice.AUTO, DeviceChoice.TAB_S9, arm64 = true, lowRam = false, systemSpeechAvailable = true
    )

    @Test fun identifiesKnownModelsWithoutGuessingFutureIdentifiers() {
        assertEquals(DeviceChoice.TAB_S9, DeviceChoice.detect("SM-X610", false))
        assertEquals(DeviceChoice.TAB_S9, DeviceChoice.detect("sm-x616n", false))
        assertEquals(DeviceChoice.TAB_S10, DeviceChoice.detect("SM-X620", false))
        assertEquals(DeviceChoice.TAB_S10, DeviceChoice.detect("SM-X626N", false))
        assertEquals(DeviceChoice.TAB_S11, DeviceChoice.detect("Galaxy Tab S11 FE+", false))
        assertEquals(DeviceChoice.TABLET, DeviceChoice.detect("SM-X730", false))
        assertEquals(DeviceChoice.TABLET, DeviceChoice.detect("SM-X630", false))
        assertEquals(DeviceChoice.CHROMEBOOK, DeviceChoice.detect("SM-X610", true))
    }

    @Test fun chromebookUsesPortableBackendsWithAutomaticAndManualSelection() {
        for (policy in listOf(
            galaxy.copy(choice = DeviceChoice.CHROMEBOOK),
            galaxy.copy(choice = DeviceChoice.TAB_S11, detected = DeviceChoice.CHROMEBOOK)
        )) {
            assertTrue(policy.desktop)
            assertTrue(policy.preferPcm16)
            assertFalse(policy.tryGpu)
            assertFalse(policy.useSystemSpeech)
        }
    }

    @Test fun systemServicesAndComputeAreCheckedIndependently() {
        assertTrue(galaxy.tryGpu)
        assertTrue(galaxy.useSystemSpeech)
        assertFalse(galaxy.copy(systemSpeechAvailable = false).useSystemSpeech)
        assertFalse(galaxy.copy(arm64 = false).tryGpu)
        assertFalse(galaxy.copy(lowRam = true).tryGpu)
        assertFalse(galaxy.copy(detected = DeviceChoice.TABLET).tryGpu)
    }

    @Test fun cardColumnsFollowTheSpaceLeftAfterTheSidePanel() {
        assertEquals(1, galaxy.groupColumns(719))
        assertEquals(2, galaxy.groupColumns(720))
    }

    @Test fun modelFilesAreLimitedToTheAppAndKnownNames() {
        assertEquals(ClassroomModel.STUDENT, ClassroomModel.identify("gemma-4-e2b-it.litertlm", true))
        assertEquals(ClassroomModel.TOPIC, ClassroomModel.identify("embeddinggemma-300M_seq256_mixed-precision.tflite", true))
        assertEquals(ClassroomModel.VOCAB, ClassroomModel.identify("gemma_spm.vocab", true))
        assertEquals(ClassroomModel.TEACHER, ClassroomModel.identify("gemma3-1b-it-int4.litertlm", false))
        assertNull(ClassroomModel.identify("../gemma_spm.vocab", true))
        assertNull(ClassroomModel.identify("gemma3-1b-it-int4.litertlm", true))
        assertNull(ClassroomModel.identify("gemma-4-E2B-it.litertlm", false))
    }

    @Test fun directLinkAcceptsOnlyPrivateIpv4AndValidPort() {
        assertEquals("192.168.2.1" to 58002, ClassroomAddress.parse(" 192.168.2.1:58002 "))
        assertEquals("10.0.2.2" to 1, ClassroomAddress.parse("10.0.2.2:1"))
        assertEquals("172.31.4.20" to 65535, ClassroomAddress.parse("172.31.4.20:65535"))
        for (invalid in listOf("172.32.0.1:10", "127.0.0.1:12", "8.8.8.8:53",
            "192.168.300.1:20", "10.0.0.1:0", "10.0.0.1:65536", "test:80", "10.1.1.1", "10.0.0.1:+12")) {
            assertNull(invalid, ClassroomAddress.parse(invalid))
        }
    }
}
