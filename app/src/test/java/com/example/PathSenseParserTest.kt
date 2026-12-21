package com.example

import com.example.pathsense.bluetooth.SerialPacketParser
import com.example.pathsense.model.VoiceCommand
import com.example.pathsense.voice.OfflineVoiceCommandManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PathSenseParserTest {

    @Test
    fun `buffers partial serial chunks until newline`() {
        val parser = SerialPacketParser()
        val first = parser.feed("DIST:1.45,ALE")
        assertTrue("Partial packet must not emit early", first.isEmpty())

        val second = parser.feed("RT:1,SOS:0,NOTE:500\n")
        assertEquals(1, second.size)
        val pkt = second.first()
        assertEquals(1.45, pkt.distanceMeters ?: -1.0, 0.001)
        assertEquals(true, pkt.alertActive)
        assertEquals(false, pkt.sosActive)
        assertEquals(500, pkt.noteValue)
    }

    @Test
    fun `parses DIST_CM to meters cleanly`() {
        val parser = SerialPacketParser()
        val packets = parser.feed("DIST_CM:145,ALERT:0\r\n")
        assertEquals(1, packets.size)
        assertEquals(1.45, packets.first().distanceMeters ?: -1.0, 0.001)
        assertFalse(packets.first().alertActive == true)
    }

    @Test
    fun `matches multilingual offline voice commands`() {
        assertEquals(VoiceCommand.TRIGGER_SOS, OfflineVoiceCommandManager.matchCommand("emergency help"))
        assertEquals(VoiceCommand.TRIGGER_SOS, OfflineVoiceCommandManager.matchCommand("बचाओ मदद"))
        assertEquals(VoiceCommand.TRIGGER_SOS, OfflineVoiceCommandManager.matchCommand("ਐਮਰਜੈਂਸੀ ਬਚਾਓ"))
        assertEquals(VoiceCommand.CANCEL_SOS, OfflineVoiceCommandManager.matchCommand("cancel sos"))
        assertEquals(VoiceCommand.CHECK_DISTANCE, OfflineVoiceCommandManager.matchCommand("कितनी दूर"))
        assertEquals(VoiceCommand.CHECK_DISTANCE, OfflineVoiceCommandManager.matchCommand("ਅੱਗੇ ਦੂਰੀ"))
        assertEquals(VoiceCommand.DETECT_CURRENCY, OfflineVoiceCommandManager.matchCommand("check note"))
        assertEquals(VoiceCommand.DETECT_CURRENCY, OfflineVoiceCommandManager.matchCommand("ਨੋਟ ਪਛਾਣੋ"))
    }

    @Test
    fun `normalizes calibration thresholds ordering invariant`() {
        val bad = com.example.pathsense.calibration.CalibrationSettings(
            nearThresholdMeters = 1.4,
            mediumThresholdMeters = 0.8,
            farThresholdMeters = 1.0,
            headphoneGain = 2.5f,
            speakerDelayMs = 999
        ).normalized()

        assertTrue(bad.nearThresholdMeters < bad.mediumThresholdMeters)
        assertTrue(bad.mediumThresholdMeters < bad.farThresholdMeters)
        assertEquals(1.5f, bad.headphoneGain, 0.001f)
        assertEquals(300, bad.speakerDelayMs)
    }

    @Test
    fun `applies dual audio delay offset silence padding and gain clamping`() {
        val samples = shortArrayOf(10000, -10000, 20000)
        // 1000 Hz sample rate, 100 ms delay = 100 silence frames * 2 bytes = 200 bytes prefix
        val processed = com.example.pathsense.audio.DualAudioOutputController.applyGainAndDelay(
            source = samples,
            sampleRate = 1000,
            channels = 1,
            gain = 1.5f,
            delayMs = 100
        )
        assertEquals((100 + 3) * 2, processed.size)
        val bb = java.nio.ByteBuffer.wrap(processed).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.toShort(), bb.getShort(0))
        assertEquals(15000.toShort(), bb.getShort(200))
        assertEquals((-15000).toShort(), bb.getShort(202))
        assertEquals(30000.toShort(), bb.getShort(204))
    }

    @Test
    fun `detects fall after free-fall dip and sharp impact with cooldown`() {
        val detector = com.example.pathsense.safety.FallDetectionAlgorithm()
        // Resting gravity ~9.8 m/s^2 must not trigger.
        assertFalse(detector.feed(0.0, 9.8, 0.0, 1000L))
        // Brief free-fall drop (< 3.5 m/s^2)
        assertFalse(detector.feed(0.5, 1.0, 0.5, 1200L))
        // Sharp impact spike (> 24 m/s^2) within 650ms triggers once
        assertTrue(detector.feed(18.0, 20.0, 8.0, 1500L))
        // Second impact inside cooldown window must not re-trigger
        assertFalse(detector.feed(0.2, 0.5, 0.2, 2000L))
        assertFalse(detector.feed(20.0, 20.0, 5.0, 2200L))
    }

    @Test
    fun `ignores normal walking bumps without prior free-fall`() {
        val detector = com.example.pathsense.safety.FallDetectionAlgorithm()
        assertFalse(detector.feed(25.0, 15.0, 5.0, 1000L))
    }
}
