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
import com.example.brain.MemoryManager
import com.example.brain.MemoryPressureLevel
import com.example.brain.MemoryUsageLogger
import com.example.brain.PlannedTaskType
import com.example.brain.SessionMemory
import com.example.music.MediaControlAction
import com.example.music.MusicCommandParser
import com.example.music.MusicIntent
import com.example.music.MusicSource
import com.example.routines.HabitAssessmentEngine
import com.example.routines.TimeOfDayBucket
import com.example.service.ExtractedScreenText
import com.example.service.OmniAccessibilityService
import com.example.service.ScopedResourceTracker
import com.example.service.ScrollDirection
import com.example.service.VoiceUiAction
import com.example.service.VoiceUiCommandParser
import com.example.setup.HardwareProfiler
import com.example.setup.LocalModelTier
import com.example.setup.QuantizationLevel
import com.example.speech.VoskSpeechService
import com.example.ui.downloadStatusLabel
import com.example.ui.normalizeMicRms
import com.example.ui.overallDownloadProgress
import com.example.ui.overallReadinessSummary
import com.omnivoice.agent.service.DefaultAssistantEnforcer
import com.omnivoice.agent.service.WakeWordService
import com.omnivoice.agent.setup.AssetDownloadState
import com.omnivoice.agent.setup.DownloadCenter
import com.omnivoice.agent.setup.DownloadCenterState
import com.omnivoice.agent.setup.DownloadStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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
        // 4 GB RAM Optimization Rule: strictly locked to Gemma-3-1B-INT4 (~550 MB) or Qwen2.5-1.5B-Q4 (~950 MB)
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.recommendTier(2.0))
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.recommendTier(3.0))
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.recommendTier(3.5))
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, HardwareProfiler.recommendTier(4.0))
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, HardwareProfiler.recommendTier(5.5))
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, HardwareProfiler.recommendTier(6.0))
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, HardwareProfiler.recommendTier(8.0))

        assertEquals(
            listOf(LocalModelTier.GEMMA_3_1B_INT4, LocalModelTier.QWEN_2_5_1_5B_INT4),
            HardwareProfiler.ALLOWED_4GB_LOCKED_TIERS
        )
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, HardwareProfiler.enforceAllowedTier(LocalModelTier.GEMMA_3_1B_INT4))
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, HardwareProfiler.enforceAllowedTier(LocalModelTier.QWEN_2_5_1_5B_INT4))
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, HardwareProfiler.enforceAllowedTier(LocalModelTier.QWEN_2_5_3B_INT4))
        assertEquals("~550 MB", LocalModelTier.GEMMA_3_1B_INT4.sizeLabel)
        assertEquals("~950 MB", LocalModelTier.QWEN_2_5_1_5B_INT4.sizeLabel)
    }

    @Test
    fun hardwareProfiler_buildsStableQuantizationConfigFromRamAndCpuCores() {
        // 1. Low-end 3 GB / 4-core phone -> INT4 Ultra-Lite, Gemma-3-1B-INT4, 256 tokens, 30 UI nodes, 45s unload
        val lowEnd = HardwareProfiler.buildLlmRuntimeConfig(
            totalRamGb = 3.0,
            availableRamMb = 950L,
            cpuCores = 4
        )
        assertEquals(QuantizationLevel.INT4_ULTRA_LITE, lowEnd.quantizationLevel)
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, lowEnd.recommendedTier)
        assertEquals(256, lowEnd.maxTokens)
        assertEquals(30, lowEnd.maxUiMapNodes)
        assertEquals(2, lowEnd.inferenceThreads)
        assertEquals(45_000L, lowEnd.idleUnloadTimeoutMs)
        assertFalse(lowEnd.preferGpuDelegate)

        // 2. 6 GB / 8-core phone with low available RAM (550 MB) -> safely downgrades to INT4 Ultra-Lite
        val tightAvailRam = HardwareProfiler.buildLlmRuntimeConfig(
            totalRamGb = 6.0,
            availableRamMb = 550L,
            cpuCores = 8
        )
        assertEquals(QuantizationLevel.INT4_ULTRA_LITE, tightAvailRam.quantizationLevel)
        assertEquals(LocalModelTier.GEMMA_3_1B_INT4, tightAvailRam.recommendedTier)
        assertEquals(30, tightAvailRam.maxUiMapNodes)
        assertTrue(tightAvailRam.maxTokens <= 384)
        assertTrue(tightAvailRam.idleUnloadTimeoutMs <= 60_000L)
        assertFalse(tightAvailRam.preferGpuDelegate)

        // 3. 4 GB / 8-core phone with healthy 1.3 GB free -> INT4 Balanced locked to Qwen2.5-1.5B-Q4, 384 maxTokens, 60s unload
        val midRange = HardwareProfiler.buildLlmRuntimeConfig(
            totalRamGb = 4.0,
            availableRamMb = 1_300L,
            cpuCores = 8
        )
        assertEquals(QuantizationLevel.INT4_BALANCED, midRange.quantizationLevel)
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, midRange.recommendedTier)
        assertEquals(384, midRange.maxTokens)
        assertEquals(30, midRange.maxUiMapNodes)
        assertEquals(4, midRange.inferenceThreads)
        assertEquals(60_000L, midRange.idleUnloadTimeoutMs)
        assertFalse(midRange.preferGpuDelegate)

        // 4. Even on 8 GB / 8-core phones, 4 GB RAM Optimization Rule enforces hard caps
        val highEnd = HardwareProfiler.buildLlmRuntimeConfig(
            totalRamGb = 8.0,
            availableRamMb = 3_200L,
            cpuCores = 8
        )
        assertEquals(QuantizationLevel.INT4_BALANCED, highEnd.quantizationLevel)
        assertEquals(LocalModelTier.QWEN_2_5_1_5B_INT4, highEnd.recommendedTier)
        assertEquals(384, highEnd.maxTokens)
        assertEquals(30, highEnd.maxUiMapNodes)
        assertEquals(60_000L, highEnd.idleUnloadTimeoutMs)
        assertFalse(highEnd.preferGpuDelegate)

        // 5. Verify AccessibilityService UI map cap & LocalBrainEngine runtime clamps
        assertEquals(30, OmniAccessibilityService.MAX_SUMMARY_NODES)
        assertEquals(384, LocalBrainEngine.MAX_TOKENS_CAP)
        assertEquals(60_000L, LocalBrainEngine.IDLE_UNLOAD_DELAY_MS)
        assertEquals(384, LocalBrainEngine.clampMaxTokens(768))
        assertEquals(60_000L, LocalBrainEngine.clampIdleUnloadMs(180_000L))
        assertTrue(HardwareProfiler.detectCpuCores() >= 1)
    }

    @Test
    fun wakeWordService_detectsRestrictedGrammarAndIgnoresUnknown() {
        assertEquals("ok", WakeWordService.detectWakeWord("""{"partial":"ok"}"""))
        assertEquals("ok omni", WakeWordService.detectWakeWord("""{"text":"ok omni"}"""))
        assertEquals("okay", WakeWordService.detectWakeWord("""{"partial":"[unk] okay"}"""))
        assertNull(WakeWordService.detectWakeWord("""{"partial":"[unk]"}"""))
        assertNull(WakeWordService.detectWakeWord("""{"text":"hello world"}"""))
        assertNull(WakeWordService.detectWakeWord(""))
    }

    @Test
    fun downloadCenter_verifiesFileSizeAndSha256Checksum() {
        val tempFile = File.createTempFile("omnivoice_verify_", ".task")
        try {
            tempFile.writeBytes("omnivoice-local-model-test-payload".toByteArray())
            val actualHash = DownloadCenter.computeSha256(tempFile)
            assertEquals(64, actualHash.length)

            val ok = DownloadCenter.verifyDownloadedFileIntegrity(
                file = tempFile,
                minExpectedBytes = 10L,
                expectedSha256 = actualHash
            )
            assertTrue(ok.isValid)
            assertEquals(actualHash, ok.sha256Hex)

            val tooSmall = DownloadCenter.verifyDownloadedFileIntegrity(
                file = tempFile,
                minExpectedBytes = 1024L * 1024L
            )
            assertFalse(tooSmall.isValid)

            val badHash = DownloadCenter.verifyDownloadedFileIntegrity(
                file = tempFile,
                minExpectedBytes = 10L,
                expectedSha256 = "0".repeat(64)
            )
            assertFalse(badHash.isValid)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun localBrainEngine_parsesCompactHinglishFewShotJsonArrayAndSynthesizesCommands() {
        val rawArray = """
            [
              {"action":"PLAY_SONG","target":"youtube","value":"kesariya","sort":"most_viewed"},
              {"action":"TORCH_OFF"},
              {"action":"SET_ALARM","value":"06:00"},
              {"action":"OPEN_PDF","target":"physics"},
              {"action":"EXTERNAL_LOOP","target":"My Files","value":"rename document to buy from"},
              {"action":"DELETE","target":"old_file.pdf"}
            ]
        """.trimIndent()

        val parsed = LocalBrainEngine.parseTaskQueueJson(rawArray, "fallback")
        val normalized = LocalBrainEngine.normalizeTaskQueue(parsed)

        assertEquals(6, normalized.size)
        // PLAY_SONG must be moved LAST automatically
        assertEquals("PLAY_SONG", normalized.last().action)
        assertEquals("most_viewed", normalized.last().sort)
        assertEquals("youtube par most viewed kesariya song play karo", normalized.last().toExecutableCommand())

        // TORCH_OFF and SET_ALARM are INTERNAL
        assertEquals("TORCH_OFF", normalized[0].action)
        assertEquals(PlannedTaskType.INTERNAL, normalized[0].type)
        assertEquals("torch off", normalized[0].toExecutableCommand())

        assertEquals("SET_ALARM", normalized[1].action)
        assertEquals("06:00 alarm lagao", normalized[1].toExecutableCommand())

        // OPEN_PDF is INTERNAL
        assertEquals("OPEN_PDF", normalized[2].action)
        assertEquals("physics pdf kholo", normalized[2].toExecutableCommand())

        // EXTERNAL_LOOP is EXTERNAL
        assertEquals("EXTERNAL_LOOP", normalized[3].action)
        assertEquals(PlannedTaskType.EXTERNAL, normalized[3].type)

        // DELETE enforces mandatory Safety Gate
        assertEquals("DELETE", normalized[4].action)
        assertTrue(normalized[4].requiresOk)
    }

    @Test
    fun downloadCenter_triggersSpokenMilestonesAndComputesByteProgress() {
        assertEquals(0, DownloadCenter.nextSpokenMilestone(10, 0))
        assertEquals(25, DownloadCenter.nextSpokenMilestone(27, 0))
        assertEquals(0, DownloadCenter.nextSpokenMilestone(40, 25))
        assertEquals(50, DownloadCenter.nextSpokenMilestone(52, 25))
        assertEquals(75, DownloadCenter.nextSpokenMilestone(80, 50))
        assertEquals(100, DownloadCenter.nextSpokenMilestone(100, 75))

        assertEquals(0, DownloadCenter.computeProgressPercent(0L, 100L))
        assertEquals(0, DownloadCenter.computeProgressPercent(50L, 0L))
        assertEquals(50, DownloadCenter.computeProgressPercent(250L * 1024L * 1024L, 500L * 1024L * 1024L))
        assertEquals(100, DownloadCenter.computeProgressPercent(600L, 500L))

        assertEquals(
            "21.0 / 42.0 MB",
            DownloadCenter.formatProgressMb(21L * 1024L * 1024L, 42L * 1024L * 1024L)
        )
        assertEquals(
            "15.0 MB",
            DownloadCenter.formatProgressMb(15L * 1024L * 1024L, 0L)
        )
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

    @Test
    fun memoryManager_evaluatesPressureAndRecommendsDownscaling() {
        // Healthy 3 GB phone with 1.1 GB free
        assertEquals(
            MemoryPressureLevel.HEALTHY,
            MemoryManager.evaluatePressure(
                availableRamMb = 1_100L,
                totalRamMb = 3_072L,
                lowMemoryThresholdMb = 180L,
                isLowMemoryFlag = false
            )
        )

        // Moderate pressure on 3 GB phone with 480 MB free
        assertEquals(
            MemoryPressureLevel.MODERATE,
            MemoryManager.evaluatePressure(
                availableRamMb = 480L,
                totalRamMb = 3_072L,
                lowMemoryThresholdMb = 180L,
                isLowMemoryFlag = false
            )
        )

        // Critical pressure when below 300 MB or lowMemory flag is set
        assertEquals(
            MemoryPressureLevel.CRITICAL,
            MemoryManager.evaluatePressure(
                availableRamMb = 260L,
                totalRamMb = 3_072L,
                lowMemoryThresholdMb = 180L,
                isLowMemoryFlag = false
            )
        )
        assertEquals(
            MemoryPressureLevel.CRITICAL,
            MemoryManager.evaluatePressure(
                availableRamMb = 700L,
                totalRamMb = 4_096L,
                lowMemoryThresholdMb = 200L,
                isLowMemoryFlag = true
            )
        )

        // Model downscaling ladder
        assertEquals(
            LocalModelTier.QWEN_2_5_1_5B_INT4,
            MemoryManager.recommendDownscaleTier(
                currentTier = LocalModelTier.QWEN_2_5_3B_INT4,
                availableRamMb = 500L,
                pressure = MemoryPressureLevel.CRITICAL
            )
        )
        assertEquals(
            LocalModelTier.GEMMA_3_1B_INT4,
            MemoryManager.recommendDownscaleTier(
                currentTier = LocalModelTier.QWEN_2_5_3B_INT4,
                availableRamMb = 250L,
                pressure = MemoryPressureLevel.CRITICAL
            )
        )
        assertEquals(
            LocalModelTier.GEMMA_3_1B_INT4,
            MemoryManager.recommendDownscaleTier(
                currentTier = LocalModelTier.QWEN_2_5_1_5B_INT4,
                availableRamMb = 280L,
                pressure = MemoryPressureLevel.CRITICAL
            )
        )
        assertNull(
            MemoryManager.recommendDownscaleTier(
                currentTier = LocalModelTier.GEMMA_3_1B_INT4,
                availableRamMb = 240L,
                pressure = MemoryPressureLevel.CRITICAL
            )
        )
        assertNull(
            MemoryManager.recommendDownscaleTier(
                currentTier = LocalModelTier.QWEN_2_5_3B_INT4,
                availableRamMb = 2_000L,
                pressure = MemoryPressureLevel.HEALTHY
            )
        )

        // Tier inference from installed filename/size
        assertEquals(
            LocalModelTier.QWEN_2_5_3B_INT4,
            MemoryManager.inferTierFromModelName("Qwen2.5-3B-Instruct.task", 1_850L)
        )
        assertEquals(
            LocalModelTier.QWEN_2_5_1_5B_INT4,
            MemoryManager.inferTierFromModelName("Qwen2.5-1.5B-Instruct.task", 980L)
        )
        assertEquals(
            LocalModelTier.GEMMA_3_1B_INT4,
            MemoryManager.inferTierFromModelName("gemma3-1b-it-int4.task", 550L)
        )
    }

    @Test
    fun voskSpeechService_parsesEventsComputesPcmRmsAndHandlesTimeouts() {
        // 1. JSON field extraction & [unk] token stripping
        assertEquals(
            "torch on karo",
            VoskSpeechService.parseVoskJsonField("""{"partial":"[unk] torch   on karo "}""", "partial")
        )
        assertEquals(
            "6 baje alarm lagao",
            VoskSpeechService.parseVoskJsonField("""{"text":"6 baje alarm lagao [unk]"}""", "text")
        )
        assertEquals("", VoskSpeechService.parseVoskJsonField("""{"text":"[unk]"}""", "text"))
        assertEquals("", VoskSpeechService.parseVoskJsonField("", "text"))

        // 2. Real 16-bit PCM RMS dB computation
        val silence = ShortArray(512) { 0 }
        val quietSpeech = ShortArray(512) { if (it % 2 == 0) 1_600 else -1_600 }
        val loudSpeech = ShortArray(512) { if (it % 2 == 0) 16_000 else -16_000 }

        val silenceDb = VoskSpeechService.computeRmsDb(silence, silence.size)
        val quietDb = VoskSpeechService.computeRmsDb(quietSpeech, quietSpeech.size)
        val loudDb = VoskSpeechService.computeRmsDb(loudSpeech, loudSpeech.size)

        assertEquals(-2f, silenceDb, 0.001f)
        assertEquals(-2f, VoskSpeechService.computeRmsDb(ShortArray(0), 0), 0.001f)
        assertTrue(quietDb > silenceDb)
        assertTrue(loudDb > quietDb)
        assertTrue(loudDb <= 10f)

        // 3. Silence finalization & no-speech timeout rules
        assertFalse(
            VoskSpeechService.shouldFinalizeOnSilence(
                hasSpokenContent = false,
                lastSpeechActivityMs = 1_000L,
                nowMs = 5_000L,
                silenceTimeoutMs = 2_500L
            )
        )
        assertFalse(
            VoskSpeechService.shouldFinalizeOnSilence(
                hasSpokenContent = true,
                lastSpeechActivityMs = 3_000L,
                nowMs = 5_000L,
                silenceTimeoutMs = 2_500L
            )
        )
        assertTrue(
            VoskSpeechService.shouldFinalizeOnSilence(
                hasSpokenContent = true,
                lastSpeechActivityMs = 2_000L,
                nowMs = 4_600L,
                silenceTimeoutMs = 2_500L
            )
        )
        assertTrue(
            VoskSpeechService.shouldTriggerNoSpeechTimeout(
                hasSpokenContent = false,
                sessionStartMs = 1_000L,
                nowMs = 8_600L,
                noSpeechTimeoutMs = 7_500L
            )
        )
        assertFalse(
            VoskSpeechService.shouldTriggerNoSpeechTimeout(
                hasSpokenContent = true,
                sessionStartMs = 1_000L,
                nowMs = 12_000L,
                noSpeechTimeoutMs = 7_500L
            )
        )
    }

    @Test
    fun voiceUiCommandParser_parsesClicksScrollsAndTextExtraction() {
        // 1. Clicking buttons (English & Hinglish)
        assertEquals(VoiceUiAction.ClickButton("save"), VoiceUiCommandParser.parse("Click Save button"))
        assertEquals(VoiceUiAction.ClickButton("allow"), VoiceUiCommandParser.parse("Tap on Allow"))
        assertEquals(VoiceUiAction.ClickButton("continue"), VoiceUiCommandParser.parse("Press Continue"))
        assertEquals(VoiceUiAction.ClickButton("send"), VoiceUiCommandParser.parse("Send button dabao"))
        assertEquals(VoiceUiAction.ClickButton("submit"), VoiceUiCommandParser.parse("Submit par click karo"))

        // 2. Scrolling in all directions
        assertEquals(VoiceUiAction.Scroll(ScrollDirection.DOWN), VoiceUiCommandParser.parse("scroll down"))
        assertEquals(VoiceUiAction.Scroll(ScrollDirection.DOWN), VoiceUiCommandParser.parse("niche scroll karo"))
        assertEquals(VoiceUiAction.Scroll(ScrollDirection.UP), VoiceUiCommandParser.parse("scroll up"))
        assertEquals(VoiceUiAction.Scroll(ScrollDirection.LEFT), VoiceUiCommandParser.parse("swipe left"))
        assertEquals(VoiceUiAction.Scroll(ScrollDirection.RIGHT), VoiceUiCommandParser.parse("scroll right"))

        // 3. Extracting & reading text from other apps
        assertTrue(VoiceUiCommandParser.parse("extract text") is VoiceUiAction.ExtractText)
        assertTrue(VoiceUiCommandParser.parse("screen ka text nikalo") is VoiceUiAction.ExtractText)
        assertTrue(VoiceUiCommandParser.parse("read screen") is VoiceUiAction.ExtractText)

        // 4. Typing & system navigation
        assertEquals(VoiceUiAction.TypeText("Hello Rahul"), VoiceUiCommandParser.parse("type Hello Rahul"))
        assertEquals(VoiceUiAction.GoBack, VoiceUiCommandParser.parse("go back"))
        assertEquals(VoiceUiAction.GoHome, VoiceUiCommandParser.parse("home jao"))
        assertNull(VoiceUiCommandParser.parse("battery kitni hai"))

        // 5. Text normalization & spoken summary
        val normalized = VoiceUiCommandParser.normalizeExtractedTexts(
            listOf("  WhatsApp  ", "a", "Hello   World", "hello world", "", "Send")
        )
        assertEquals(listOf("WhatsApp", "Hello World", "Send"), normalized)

        val screenText = ExtractedScreenText(
            packageName = "com.whatsapp",
            entries = normalized,
            clickableLabels = listOf("Send"),
            fullText = normalized.joinToString("\n")
        )
        assertFalse(screenText.isEmpty)
        assertEquals("Screen par dikh raha hai: WhatsApp, Hello World, Send", screenText.toSpokenSummary())
    }

    @Test
    fun downloadCenterScreen_computesStatusLabelsAndCombinedProgress() {
        assertEquals("Not Installed", downloadStatusLabel(DownloadStatus.NOT_INSTALLED, 0))
        assertEquals("Downloading 42%", downloadStatusLabel(DownloadStatus.DOWNLOADING, 42))
        assertEquals("Paused (60%)", downloadStatusLabel(DownloadStatus.PAUSED, 60))
        assertEquals("Unpacking Model…", downloadStatusLabel(DownloadStatus.UNPACKING, 95))
        assertEquals("Installed & Ready", downloadStatusLabel(DownloadStatus.READY, 100))

        val emptyState = DownloadCenterState()
        assertEquals(0f, overallDownloadProgress(emptyState), 0.001f)
        assertEquals("Offline Setup Required (0/2 Ready)", overallReadinessSummary(emptyState))

        val activeState = DownloadCenterState(
            speechPack = AssetDownloadState(status = DownloadStatus.READY, progressPercent = 100),
            localLlm = AssetDownloadState(status = DownloadStatus.DOWNLOADING, progressPercent = 50)
        )
        assertEquals(0.75f, overallDownloadProgress(activeState), 0.001f)
        assertEquals("Downloading in Background (1/2 Ready)", overallReadinessSummary(activeState))

        val readyState = DownloadCenterState(
            speechPack = AssetDownloadState(status = DownloadStatus.READY, progressPercent = 100),
            localLlm = AssetDownloadState(status = DownloadStatus.READY, progressPercent = 100)
        )
        assertEquals(1f, overallDownloadProgress(readyState), 0.001f)
        assertEquals("All Offline Engines Ready (2/2)", overallReadinessSummary(readyState))
    }

    @Test
    fun defaultAssistantEnforcer_plansBootRestoreAndBuildsShizukuCommands() {
        // 1. OEM reset assistant after reboot while user lock is ON -> notify restore & restart enabled services
        val resetAfterReboot = DefaultAssistantEnforcer.evaluateBootRestorationPlan(
            keepDefaultAssistantLocked = true,
            isCurrentlyDefaultAssistant = false,
            wakeWordWanted = true,
            floatingOrbWanted = true,
            hasOverlayPermission = true
        )
        assertTrue(resetAfterReboot.shouldNotifyRestoreAssistant)
        assertTrue(resetAfterReboot.shouldStartWakeWord)
        assertTrue(resetAfterReboot.shouldStartFloatingOrb)

        // 2. Assistant still intact after reboot -> no nag notification, still restores services
        val stillActive = DefaultAssistantEnforcer.evaluateBootRestorationPlan(
            keepDefaultAssistantLocked = true,
            isCurrentlyDefaultAssistant = true,
            wakeWordWanted = true,
            floatingOrbWanted = true,
            hasOverlayPermission = false
        )
        assertFalse(stillActive.shouldNotifyRestoreAssistant)
        assertTrue(stillActive.shouldStartWakeWord)
        assertFalse(stillActive.shouldStartFloatingOrb)

        // 3. User turned OFF persistence lock -> never nags even if assistant isn't set
        val userDisabled = DefaultAssistantEnforcer.evaluateBootRestorationPlan(
            keepDefaultAssistantLocked = false,
            isCurrentlyDefaultAssistant = false,
            wakeWordWanted = false,
            floatingOrbWanted = false,
            hasOverlayPermission = true
        )
        assertFalse(userDisabled.shouldNotifyRestoreAssistant)
        assertFalse(userDisabled.shouldStartWakeWord)
        assertFalse(userDisabled.shouldStartFloatingOrb)

        // 4. Shizuku / ADB lock commands include both ASSISTANT and optional HOME roles
        val assistantOnly = DefaultAssistantEnforcer.buildShizukuLockCommands(
            packageName = "com.aistudio.omnivoice.qvxkpm",
            includeDefaultLauncher = false
        )
        assertTrue(assistantOnly.contains("cmd role add-role-holder android.app.role.ASSISTANT com.aistudio.omnivoice.qvxkpm"))
        assertTrue(assistantOnly.contains("OmniVoiceInteractionService"))
        assertTrue(assistantOnly.contains("OmniRecognitionService"))
        assertFalse(assistantOnly.contains("android.app.role.HOME"))

        val withLauncher = DefaultAssistantEnforcer.buildShizukuLockCommands(
            packageName = "com.aistudio.omnivoice.qvxkpm",
            includeDefaultLauncher = true
        )
        assertTrue(withLauncher.contains("cmd role add-role-holder android.app.role.HOME com.aistudio.omnivoice.qvxkpm"))
    }

    @Test
    fun sessionMemory_tracksSixTurnWindowEnrichesCrossAppFollowUpsAndResetsOnInactivity() {
        var now = 1_000_000L
        val memory = SessionMemory(clock = { now })

        // 1. YouTube multi-turn chain without repeating app name
        memory.recordTurn("Open YouTube", resolvedApp = "YouTube")
        assertEquals("In YouTube, Search kesariya song", memory.enrichFollowUpCommand("Search kesariya song"))
        memory.recordTurn("Search kesariya song")
        assertEquals("In YouTube, Play 1st video", memory.enrichFollowUpCommand("Play 1st video"))

        // 2. My Files rename chain using remembered query/item
        memory.recordTurn("Open My Files", resolvedApp = "My Files")
        memory.recordTurn("Search document", query = "document")
        assertEquals("In My Files, rename document to buy from", memory.enrichFollowUpCommand("Rename to buy from"))

        // 3. WhatsApp follow-up send
        memory.recordTurn("Open WhatsApp", resolvedApp = "WhatsApp")
        assertEquals("In WhatsApp, click send message", memory.enrichFollowUpCommand("Send"))

        // 4. Sliding window caps at 6 turns
        repeat(5) { idx -> memory.recordTurn("Turn $idx") }
        assertEquals(SessionMemory.MAX_TURNS, memory.state.value.turns.size)

        // 5. Explicit reset & regenerate phrase detection
        assertTrue(memory.isResetCommand("new task"))
        assertTrue(memory.isResetCommand("fresh start"))
        assertTrue(memory.isRegenerateCommand("Regenerate"))
        assertTrue(memory.isRegenerateCommand("galat hai"))

        // 6. Auto-reset after 3 minutes (180,000 ms) of inactivity
        now += SessionMemory.INACTIVITY_RESET_MS + 5_000L
        assertTrue(memory.checkInactivityExpiry())
        assertTrue(memory.state.value.turns.isEmpty())
        assertEquals("", memory.state.value.lastApp)
    }

    @Test
    fun habitAssessmentEngine_learnsLocalPreferencesAndRoundTripsJson() {
        val storage = HabitAssessmentEngine.InMemoryHabitStorage()
        val engine = HabitAssessmentEngine(storage)

        engine.observeCommand("YouTube par kesariya song play karo", resolvedApp = "YouTube", hourOfDay = 8)
        engine.observeCommand("YouTube par lo-fi music chalao", resolvedApp = "YouTube", hourOfDay = 9)
        engine.observeCommand("Drive se physics PDF kholo", resolvedApp = "Drive", hourOfDay = 10)
        engine.observeCommand("Telegram par Rahul ko message bhejo", resolvedApp = "Telegram", hourOfDay = 15)
        engine.observeCommand("Phone lock karo", resolvedApp = "", hourOfDay = 23)

        val snap = engine.profile.value
        assertEquals("YouTube", snap.preferredMusicSource)
        assertEquals("Drive", snap.preferredPdfApp)
        assertEquals("Telegram", snap.preferredChatApp)
        assertEquals(3, snap.morningCommands)
        assertEquals(1, snap.daytimeCommands)
        assertEquals(1, snap.nightCommands)
        assertEquals(TimeOfDayBucket.MORNING_STUDY, TimeOfDayBucket.fromHour(8))
        assertEquals(TimeOfDayBucket.DAYTIME_WORK, TimeOfDayBucket.fromHour(15))
        assertEquals(TimeOfDayBucket.NIGHT_SLEEP, TimeOfDayBucket.fromHour(23))
        assertEquals("play tum hi ho on YouTube", engine.applyLearnedPreferenceIfOmitted("play tum hi ho"))

        // Verify 100% local JSON persistence round-trip
        val restored = HabitAssessmentEngine(storage).profile.value
        assertEquals("YouTube", restored.preferredMusicSource)
        assertEquals("Drive", restored.preferredPdfApp)
        assertEquals("Telegram", restored.preferredChatApp)
        assertEquals(5, restored.totalObservedCommands)
        assertEquals(2, restored.appUsageCounts["YouTube"])
    }

    @Test
    fun voiceUiCommandParser_parsesNthItemLockScreenAndPowerMenu() {
        assertEquals(VoiceUiAction.ClickNthItem(1), VoiceUiCommandParser.parse("open 1st video"))
        assertEquals(VoiceUiAction.ClickNthItem(2), VoiceUiCommandParser.parse("open 2nd file"))
        assertEquals(VoiceUiAction.ClickNthItem(3), VoiceUiCommandParser.parse("click 3rd result"))
        assertEquals(VoiceUiAction.ClickNthItem(1), VoiceUiCommandParser.parse("pehla video chalao"))
        assertEquals(VoiceUiAction.ClickNthItem(2), VoiceUiCommandParser.parse("doosra pdf kholo"))
        assertEquals(VoiceUiAction.LockScreen, VoiceUiCommandParser.parse("phone lock karo"))
        assertEquals(VoiceUiAction.LockScreen, VoiceUiCommandParser.parse("screen lock"))
        assertEquals(VoiceUiAction.OpenPowerMenu, VoiceUiCommandParser.parse("power menu kholo"))
    }

    @Test
    fun localBrainEngine_enforcesLockScreenGateAndRegeneratesWithoutRepeatingFailedId() {
        // 1. LOCK_SCREEN enforces mandatory Safety Gate
        val lockTasks = LocalBrainEngine.normalizeTaskQueue(
            LocalBrainEngine.splitCompoundCommandHeuristic("phone lock karo")
        )
        assertEquals(1, lockTasks.size)
        assertEquals("LOCK_SCREEN", lockTasks.first().action)
        assertTrue(lockTasks.first().requiresOk)

        // 2. Command Regenerate excludes failed node ID and selects alternative element
        val screenMap = """
            [1] [BTN] Back
            [2] [ITEM] Physics Notes.pdf
            [3] [BTN] More options
            [4] [ITEM] Physics Syllabus.pdf
        """.trimIndent()

        val firstTry = LocalBrainEngine.decideHeuristicFallbackAction(
            userGoal = "Open physics pdf",
            stepHistory = listOf("OPEN_APP(My Files)"),
            currentApp = "com.sec.android.app.myfiles",
            screenElements = screenMap,
            failedNodeIds = emptySet()
        )
        assertEquals("CLICK_ID", firstTry.action)
        assertEquals(2, firstTry.id)

        val regenerated = LocalBrainEngine.decideHeuristicFallbackAction(
            userGoal = "Open physics pdf",
            stepHistory = listOf("OPEN_APP(My Files)", "CLICK_ID(2) -> failed"),
            currentApp = "com.sec.android.app.myfiles",
            screenElements = screenMap,
            failedNodeIds = setOf(2),
            previousFailureReason = "CLICK_ID(2) left screen unchanged"
        )
        assertEquals("CLICK_ID", regenerated.action)
        assertEquals(4, regenerated.id)

        // 3. If all matching IDs failed, regenerate scrolls down instead of repeating failed IDs
        val scrollFallback = LocalBrainEngine.decideHeuristicFallbackAction(
            userGoal = "Open physics pdf",
            stepHistory = listOf("OPEN_APP(My Files)"),
            currentApp = "com.sec.android.app.myfiles",
            screenElements = screenMap,
            failedNodeIds = setOf(2, 4),
            previousFailureReason = "Both matches failed"
        )
        assertEquals("SCROLL_DOWN", scrollFallback.action)
    }
}
