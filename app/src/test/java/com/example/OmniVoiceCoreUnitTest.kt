package com.example

import com.example.actions.AppLauncher
import com.example.actions.BlindFileAssistant
import com.example.actions.LocalActionRouter
import com.example.actions.PdfVoiceCommand
import com.example.actions.SafeCaller
import com.example.actions.SafetyDecision
import com.example.actions.SafetyGateParser
import com.example.actions.SystemController
import com.example.brain.AgentAction
import com.example.brain.HeapMemorySnapshot
import com.example.brain.LocalBrainEngine
import com.example.brain.MemoryUsageLogger
import com.example.music.MediaControlAction
import com.example.music.MusicCommandParser
import com.example.music.MusicIntent
import com.example.music.MusicSource
import com.example.service.ScopedResourceTracker
import com.example.setup.DownloadCenter
import com.example.setup.HardwareProfiler
import com.example.setup.LocalModelTier
import com.example.ui.normalizeMicRms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OmniVoiceCoreUnitTest {

    @Test
    fun safetyGateParser_recognizesHinglishAndEnglishDecisions() {
        assertEquals(SafetyDecision.CONFIRM, SafetyGateParser.parse("OK"))
        assertEquals(SafetyDecision.CONFIRM, SafetyGateParser.parse("Haan kar do"))
        assertEquals(SafetyDecision.CONFIRM, SafetyGateParser.parse("Yes confirm"))
        assertEquals(SafetyDecision.CANCEL, SafetyGateParser.parse("Nahi cancel karo"))
        // Safety precedence: if both cancel & confirm words appear, cancel must win
        assertEquals(SafetyDecision.CANCEL, SafetyGateParser.parse("nahi ok ruko"))
        assertEquals(SafetyDecision.UNCLEAR, SafetyGateParser.parse("kal milte hain"))
        assertEquals(SafetyDecision.UNCLEAR, SafetyGateParser.parse("   "))
    }

    @Test
    fun systemController_parsesHinglishAnd24HourAlarmTimes() {
        val morning = SystemController.parseAlarmTime("Subah 6:30 ka alarm lagao")
        assertNotNull(morning)
        assertEquals(6, morning?.hour24)
        assertEquals(30, morning?.minute)

        val evening = SystemController.parseAlarmTime("7 baje shaam ka alarm")
        assertNotNull(evening)
        assertEquals(19, evening?.hour24)
        assertEquals(0, evening?.minute)

        val midnight = SystemController.parseAlarmTime("12 am alarm")
        assertNotNull(midnight)
        assertEquals(0, midnight?.hour24)
        assertEquals(0, midnight?.minute)

        val invalid = SystemController.parseAlarmTime("alarm lagao please")
        assertNull(invalid)
    }

    @Test
    fun appLauncher_extractsCleanAppQuery() {
        assertEquals("whatsapp", AppLauncher.extractAppQuery("WhatsApp kholo"))
        assertEquals("youtube", AppLauncher.extractAppQuery("Please open YouTube app"))
        assertEquals("com.whatsapp", AppLauncher.extractAppQuery("launch com.whatsapp"))
    }

    @Test
    fun safeCaller_detectsCallCommandsAndExtractsContact() {
        assertTrue(SafeCaller.isCallCommand("Maa ko call karo"))
        assertTrue(SafeCaller.isCallCommand("Rahul ko phone lagao"))
        assertFalse(SafeCaller.isCallCommand("WhatsApp kholo"))
        assertEquals("maa", SafeCaller.extractContactQuery("Maa ko call karo"))
        assertEquals("rahul sharma", SafeCaller.extractContactQuery("Rahul Sharma ko phone lagao"))
    }

    @Test
    fun hardwareProfiler_selectsSafeQuantizedTierByRam() {
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.recommendTier(2.0))
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.recommendTier(3.0))
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.recommendTier(3.5))
        assertEquals(LocalModelTier.GEMMA_2_2B_INT4, HardwareProfiler.recommendTier(4.0))
        assertEquals(LocalModelTier.GEMMA_2_2B_INT4, HardwareProfiler.recommendTier(8.0))
    }

    @Test
    fun downloadCenter_triggersSpokenMilestonesAt25_50_75_100() {
        assertEquals(0, DownloadCenter.nextSpokenMilestone(10, 0))
        assertEquals(25, DownloadCenter.nextSpokenMilestone(27, 0))
        assertEquals(0, DownloadCenter.nextSpokenMilestone(40, 25))
        assertEquals(50, DownloadCenter.nextSpokenMilestone(52, 25))
        assertEquals(75, DownloadCenter.nextSpokenMilestone(80, 50))
        assertEquals(100, DownloadCenter.nextSpokenMilestone(100, 75))
    }

    @Test
    fun localBrainEngine_splitsCompoundCommandAndReordersPlaySongLastWithSafetyGate() {
        val raw = "Torch off karo, my files se pehla song play karo, 6 baje alarm lagao, physics PDF kholo aur Maa ko call karo"
        val split = LocalBrainEngine.splitCompoundCommandHeuristic(raw)
        val normalized = LocalBrainEngine.normalizeTaskQueue(split)

        assertEquals(5, normalized.size)
        // Auto-Reorder Rule: PLAY_SONG must ALWAYS be the LAST task in the queue
        assertEquals("PLAY_SONG", normalized.last().action)
        assertEquals(5, normalized.last().id)

        // Torch, Alarm, Open PDF, and Call must execute before music starts
        assertTrue(normalized.any { it.action == "TORCH" && !it.requiresOk })
        assertTrue(normalized.any { it.action == "ALARM" && !it.requiresOk })
        assertTrue(normalized.any { it.action == "OPEN_PDF" && !it.requiresOk })
        // Mandatory Safety Gate on CALL
        assertTrue(normalized.any { it.action == "CALL" && it.requiresOk })
    }

    @Test
    fun localBrainEngine_sanitizesActionsAndPreservesSilentNoBreakDone() {
        // 1. Safe YouTube most-viewed URL allowed
        val ytUrl = LocalBrainEngine.sanitizeAgentAction(
            AgentAction(
                action = "open_url",
                value = "https://www.youtube.com/results?search_query=arijit+singh&sp=CAM%253D",
                reason = "Fast YouTube most-viewed search"
            )
        )
        assertEquals("OPEN_URL", ytUrl.action)
        assertTrue(LocalBrainEngine.isSafeHttpUrl(ytUrl.value))

        // 2. Non-HTTP(S) URL schemes must be blocked for security
        val unsafeUrl = LocalBrainEngine.sanitizeAgentAction(
            AgentAction(action = "OPEN_URL", value = "javascript:alert(1)", reason = "Bad scheme")
        )
        assertEquals("FAIL", unsafeUrl.action)

        // 3. ASK_OK ensures "OK boliye" confirmation cue
        val askOk = LocalBrainEngine.sanitizeAgentAction(
            AgentAction(action = "ASK_OK", speak = "Kya main yeh file delete kar du?", reason = "Delete file")
        )
        assertEquals("ASK_OK", askOk.action)
        assertTrue(askOk.isConfirmationGate)
        assertTrue(askOk.speak.contains("OK", ignoreCase = true))

        // 4. CLEAR_AND_TYPE_ID preserves ID, value, and pressEnter
        val renameStep = LocalBrainEngine.sanitizeAgentAction(
            AgentAction(
                action = "clear_and_type_id",
                id = 5,
                value = "buy from",
                pressEnter = true,
                reason = "Rename file"
            )
        )
        assertEquals("CLEAR_AND_TYPE_ID", renameStep.action)
        assertEquals(5, renameStep.id)
        assertEquals("buy from", renameStep.value)
        assertTrue(renameStep.pressEnter)

        // 5. DONE preserves empty speak ("") for strict No-Break music playback
        val silentDone = LocalBrainEngine.sanitizeAgentAction(
            AgentAction(
                action = "DONE",
                speak = "",
                reason = "Playback started with no-break rule"
            )
        )
        assertEquals("DONE", silentDone.action)
        assertEquals("", silentDone.speak)
        assertTrue(silentDone.isTerminal)

        // 6. Unsupported hallucinated action safely fails instead of crashing
        val unknown = LocalBrainEngine.sanitizeAgentAction(
            AgentAction(action = "FORMAT_PHONE", reason = "Invalid")
        )
        assertEquals("FAIL", unknown.action)
        assertTrue(unknown.isTerminal)
    }

    @Test
    fun blindFileAssistant_parsesPdfCommandsAndDownloadUrls() {
        assertEquals(PdfVoiceCommand.OpenPdf("physics"), BlindFileAssistant.parsePdfCommand("physics PDF kholo"))
        assertEquals(PdfVoiceCommand.ReadPdfAloud("physics"), BlindFileAssistant.parsePdfCommand("physics PDF padh kar sunao"))
        assertEquals(PdfVoiceCommand.ReadPdfAloud(""), BlindFileAssistant.parsePdfCommand("PDF padh kar sunao"))
        assertEquals(PdfVoiceCommand.NextPage, BlindFileAssistant.parsePdfCommand("agla page"))
        assertEquals(PdfVoiceCommand.PreviousPage, BlindFileAssistant.parsePdfCommand("pichla page"))
        assertEquals(PdfVoiceCommand.PauseReading, BlindFileAssistant.parsePdfCommand("pause reading"))
        assertEquals(PdfVoiceCommand.StopReading, BlindFileAssistant.parsePdfCommand("stop reading"))
        assertNull(BlindFileAssistant.parsePdfCommand("torch on karo"))

        assertEquals(
            "https://example.com/physics_notes.pdf",
            BlindFileAssistant.parseFileDownloadUrl("file download https://example.com/physics_notes.pdf.")
        )
        assertNull(BlindFileAssistant.parseFileDownloadUrl("battery kitni hai"))
    }

    @Test
    fun localActionRouter_guardsMultiStepCommandsForLocalBrainQueue() {
        assertTrue(LocalActionRouter.isMultiStepWorkflow("whatsapp khol kar rahul ko message bhejo"))
        assertTrue(LocalActionRouter.isMultiStepWorkflow("open youtube and play lo-fi songs"))
        assertTrue(LocalActionRouter.isMultiStepWorkflow("my files khol kar rename kar buy from rakhe"))
        assertTrue(LocalActionRouter.isMultiStepWorkflow("audio search kar pehla song play kare"))
        assertTrue(LocalActionRouter.isMultiStepWorkflow("gpay par 500 paise bhejo"))
        assertFalse(LocalActionRouter.isMultiStepWorkflow("whatsapp kholo"))
        assertFalse(LocalActionRouter.isMultiStepWorkflow("torch on karo"))
        assertTrue(LocalActionRouter.isCompoundMultiTask("Torch off karo, 6 baje alarm lagao aur song play karo"))
        assertFalse(LocalActionRouter.isCompoundMultiTask("my files se pehla gaana bajao"))
    }

    @Test
    fun scopedResourceTracker_recyclesAllTrackedNodesExactlyOnceEvenOnException() {
        val released = mutableListOf<String>()
        val n1 = String(charArrayOf('n', '1'))
        val n2 = String(charArrayOf('n', '2'))
        val n3 = String(charArrayOf('n', '3'))

        ScopedResourceTracker<String> { released.add(it) }.use { tracker ->
            tracker.track(n1)
            tracker.track(n1)
            tracker.track(n2)
            tracker.track(n3)
            tracker.detach(n2)
            assertEquals(2, tracker.trackedCount)
        }
        assertEquals(2, released.size)
        assertTrue(released.contains(n1))
        assertTrue(released.contains(n3))
        assertFalse(released.contains(n2))

        val releasedOnErr = mutableListOf<String>()
        val e1 = String(charArrayOf('e', '1'))
        val e2 = String(charArrayOf('e', '2'))
        try {
            ScopedResourceTracker<String> { releasedOnErr.add(it) }.use { tracker ->
                tracker.track(e1)
                tracker.track(e2)
                throw IllegalStateException("Simulated traversal error")
            }
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(2, releasedOnErr.size)
        assertTrue(releasedOnErr.contains(e1))
        assertTrue(releasedOnErr.contains(e2))
    }

    @Test
    fun memoryUsageLogger_formatsPerTurnHeapAndValidates300MbBudget() {
        val healthy = HeapMemorySnapshot(javaHeapMb = 28.4, nativeHeapMb = 19.6, maxJavaHeapMb = 256.0)
        assertTrue(healthy.isWithinBudget)
        val okLine = MemoryUsageLogger.formatTurnReport(step = 3, actionLabel = "CLICK_ID", retainedNodes = 0, snapshot = healthy)
        assertTrue(okLine.contains("[Turn 3 | CLICK_ID]"))
        assertTrue(okLine.contains("Total=48.0MB"))
        assertTrue(okLine.contains("RetainedNodes=0"))
        assertTrue(okLine.contains("OK (<300MB)"))

        val high = HeapMemorySnapshot(javaHeapMb = 210.0, nativeHeapMb = 110.5, maxJavaHeapMb = 256.0)
        assertFalse(high.isWithinBudget)
        val warnLine = MemoryUsageLogger.formatTurnReport(step = 4, actionLabel = "SCROLL_DOWN", retainedNodes = 0, snapshot = high)
        assertTrue(warnLine.contains("OVER_BUDGET (>=300MB)"))
    }

    @Test
    fun musicCommandParser_extractsDualSourcePreferenceAndCleanHinglishQuery() {
        val autoFirst = MusicCommandParser.parse("song play karo")
        assertEquals(MusicIntent.Play(MusicSource.AUTO, ""), autoFirst)

        val localMyFiles = MusicCommandParser.parse("my files se pehla gaana bajao")
        assertEquals(MusicIntent.Play(MusicSource.LOCAL, ""), localMyFiles)

        val localAudioSearch = MusicCommandParser.parse("audio search kar 1st song play karo")
        assertEquals(MusicIntent.Play(MusicSource.LOCAL, ""), localAudioSearch)

        val ytSong = MusicCommandParser.parse("YouTube par Kesariya chalao")
        assertEquals(MusicIntent.Play(MusicSource.YOUTUBE, "kesariya"), ytSong)

        val ytMostViewed = MusicCommandParser.parse("Chrome par Arijit Singh most viewed song chalao")
        assertEquals(
            MusicIntent.Play(
                source = MusicSource.YOUTUBE,
                query = "arijit singh",
                preferBrowser = true,
                sortMostViewed = true
            ),
            ytMostViewed
        )

        val phoneLocal = MusicCommandParser.parse("phone se pehla song play karo")
        assertEquals(MusicIntent.Play(MusicSource.LOCAL, ""), phoneLocal)

        val localNamed = MusicCommandParser.parse("local song tum hi ho bajao")
        assertEquals(MusicIntent.Play(MusicSource.LOCAL, "tum hi ho"), localNamed)

        // Non-breaking playback controls
        assertEquals(MusicIntent.Control(MediaControlAction.NEXT), MusicCommandParser.parse("agla gaana"))
        assertEquals(MusicIntent.Control(MediaControlAction.NEXT), MusicCommandParser.parse("next song"))
        assertEquals(MusicIntent.Control(MediaControlAction.PAUSE), MusicCommandParser.parse("pause"))
        assertEquals(MusicIntent.Control(MediaControlAction.RESUME), MusicCommandParser.parse("resume"))
        assertEquals(MusicIntent.Control(MediaControlAction.STOP), MusicCommandParser.parse("gaana band karo"))

        // Non-music automation commands must NOT be hijacked by MusicCommandParser
        assertNull(MusicCommandParser.parse("my files khol kar rename kar buy from rakhe"))
        assertNull(MusicCommandParser.parse("whatsapp khol kar rahul ko message bhejo"))
        assertNull(MusicCommandParser.parse("torch on karo"))
    }

    @Test
    fun waveformVisualizer_normalizesSpeechRecognizerRmsSafely() {
        assertEquals(0f, normalizeMicRms(-2f), 0.001f)
        assertEquals(0f, normalizeMicRms(-10f), 0.001f)
        assertEquals(0.5f, normalizeMicRms(4f), 0.001f)
        assertEquals(1f, normalizeMicRms(10f), 0.001f)
        assertEquals(1f, normalizeMicRms(24f), 0.001f)
        assertEquals(0f, normalizeMicRms(Float.NaN), 0.001f)
        assertEquals(0f, normalizeMicRms(Float.POSITIVE_INFINITY), 0.001f)
    }
}
