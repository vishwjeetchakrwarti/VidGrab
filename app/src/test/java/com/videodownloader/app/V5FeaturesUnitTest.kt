package com.videodownloader.app

import com.videodownloader.app.data.engine.DownloadRouter
import com.videodownloader.app.data.engine.N3u8DlEngine
import com.videodownloader.app.data.engine.PlaylistEngine
import com.videodownloader.app.data.model.*
import com.videodownloader.app.data.repository.ContactUsValidator
import com.videodownloader.app.ui.playlist.PlaylistQueueHelper
import org.junit.Assert.*
import org.junit.Test

class V5FeaturesUnitTest {

    private fun vidStream(id: String, height: Int, codec: String = "avc1", container: String = "mp4") =
        StreamFormat(
            id = id,
            kind = StreamKind.VIDEO_ONLY,
            qualityLabel = "${height}p",
            codec = codec,
            container = container,
            estimatedSizeBytes = null,
            effectiveResolutionPx = height,
            directUrl = "https://example.com/$id.$container",
        )

    private fun audStream(id: String, kbps: Int, codec: String = "mp4a", container: String = "m4a") =
        StreamFormat(
            id = id,
            kind = StreamKind.AUDIO_ONLY,
            qualityLabel = "$kbps kbps",
            codec = codec,
            container = container,
            estimatedSizeBytes = null,
            bitrateBps = kbps * 1000L,
            directUrl = "https://example.com/$id.$container",
        )

    @Test
    fun playlistCommonQualities_intersectsHeightAndCodec() {
        val v1Streams = listOf(
            vidStream("v1_1080", 1080),
            vidStream("v1_720", 720),
            vidStream("v1_480_vp9", 480, codec = "vp9", container = "webm"),
        )
        val v1Audio = listOf(
            audStream("a1_128", 128),
            audStream("a1_60", 60, codec = "opus", container = "webm"),
        )
        val v2Streams = listOf(
            vidStream("v2_720", 720),
            vidStream("v2_360", 360),
        )
        val v2Audio = listOf(
            audStream("a2_128", 128),
        )

        val e1 = PlaylistEntry("id1", "First", "https://example.com/1", playlistIndex = 0)
        val e2 = PlaylistEntry("id2", "Second", "https://example.com/2", playlistIndex = 1)
        val a1 = PlaylistVideoAnalysis(
            e1,
            PlaylistVideoState.READY,
            FetchResult("https://example.com/1", "First", null, emptyList(), v1Streams, v1Audio, emptyList(), RequestHeaders(), 5)
        )
        val a2 = PlaylistVideoAnalysis(
            e2,
            PlaylistVideoState.READY,
            FetchResult("https://example.com/2", "Second", null, emptyList(), v2Streams, v2Audio, emptyList(), RequestHeaders(), 3)
        )

        val common = PlaylistEngine.computeCommonQualities(listOf(a1, a2))
        assertEquals(1, common.videoQualities.size)
        assertEquals(720, common.videoQualities.first().heightPx)
        assertEquals("AVC", common.videoQualities.first().codecFamily)

        assertEquals(1, common.audioQualities.size)
        assertEquals(128, common.audioQualities.first().bitrateKbps)
        assertEquals("AAC", common.audioQualities.first().codecFamily)
    }

    @Test
    fun playlistMatchQualityToStreams_skipsMissingOrSelectsExact() {
        val streams = FetchResult(
            sourceUrl = "https://example.com/v",
            pageTitle = "Video",
            thumbnailUrl = null,
            mixStreams = emptyList(),
            videoOnlyStreams = listOf(
                vidStream("v1080", 1080),
                vidStream("v720", 720),
            ),
            audioOnlyStreams = listOf(
                audStream("a128", 128),
            ),
            subtitles = emptyList(),
            headers = RequestHeaders(),
            rawStreamCount = 3,
        )

        val choice720 = PlaylistQualityChoice(PlaylistQualityKind.VIDEO, heightPx = 720, codecFamily = null, displayLabel = "720p")
        val match720 = PlaylistEngine.matchQualityToStreams(choice720, streams)
        assertNotNull(match720)
        assertEquals("v720", match720?.video?.id)
        assertEquals("a128", match720?.audio?.firstOrNull()?.id)

        val choice4k = PlaylistQualityChoice(PlaylistQualityKind.VIDEO, heightPx = 2160, codecFamily = null, displayLabel = "4K")
        assertNull(PlaylistEngine.matchQualityToStreams(choice4k, streams))
    }

    @Test
    fun sponsorBlockPresets_resolveExpectedCategories() {
        val off = resolveSponsorBlockFilters(false, SponsorBlockMode.RECOMMENDED, defaultSponsorBlockCustom())
        assertTrue(off.removeIds.isEmpty() && off.markIds.isEmpty())

        val recommended = resolveSponsorBlockFilters(true, SponsorBlockMode.RECOMMENDED, defaultSponsorBlockCustom())
        assertTrue("sponsor" in recommended.removeIds)
        assertTrue("selfpromo" in recommended.removeIds)
        assertFalse("filler" in recommended.removeIds)
        assertFalse("poi_highlight" in recommended.removeIds)

        val sponsorOnly = resolveSponsorBlockFilters(true, SponsorBlockMode.SPONSOR, defaultSponsorBlockCustom())
        assertEquals(listOf("sponsor"), sponsorOnly.removeIds)
        assertTrue(sponsorOnly.markIds.isEmpty())

        val all = resolveSponsorBlockFilters(true, SponsorBlockMode.ALL, defaultSponsorBlockCustom())
        assertTrue("filler" in all.removeIds)
        assertFalse("poi_highlight" in all.removeIds)

        val custom = defaultSponsorBlockCustom().toMutableMap().apply {
            clear()
            SponsorBlockCategory.entries.forEach { put(it, SponsorBlockAction.OFF) }
            put(SponsorBlockCategory.POI_HIGHLIGHT, SponsorBlockAction.CHAPTER)
            put(SponsorBlockCategory.SPONSOR, SponsorBlockAction.REMOVE)
        }
        val customRes = resolveSponsorBlockFilters(true, SponsorBlockMode.CUSTOM, custom)
        assertEquals(listOf("sponsor"), customRes.removeIds)
        assertEquals(listOf("poi_highlight"), customRes.markIds)
    }

    @Test
    fun n3u8CliProgress_parsesSpectreConsoleAndSegmentProgress() {
        val line1 = "\u001B[32mVid  1920x1080 | 45.2% 12.34MB/27.30MB 2.40MB/s 00:00:06\u001B[0m"
        val p1 = N3u8DlEngine.parseCliProgressLine(line1)
        assertNotNull(p1)
        assertEquals(45, p1?.percent)
        assertTrue((p1?.speedBps ?: 0L) > 2_000_000L)
        assertEquals(6L, p1?.etaSec)

        val line2 = "Aud ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━  35/100  70.0% 512KB/s 01:15"
        val p2 = N3u8DlEngine.parseCliProgressLine(line2)
        assertNotNull(p2)
        assertEquals(70, p2?.percent)
        assertTrue((p2?.speedBps ?: 0L) in 500_000L..600_000L)
        assertEquals(75L, p2?.etaSec)

        // Wall-clock log prefix before % must not be mistaken for an ETA
        val line3 = "13:19:37.284 INFO : Start downloading...Vid 1920x1080 | 3200 Kbps 5/10 50.00% 2.10MBps --:--:--"
        val p3 = N3u8DlEngine.parseCliProgressLine(line3)
        assertNotNull(p3)
        assertEquals(50, p3?.percent)
        assertNull(p3?.etaSec)

        assertNull(N3u8DlEngine.parseCliProgressLine("INFO : Loading URL..."))
    }

    @Test
    fun dualStreamProgress_buildsTwoBarsForSeparateAndSynthMix() {
        val v = vidStream("v1080", 1080).copy(estimatedSizeBytes = 20_000_000L)
        val a = audStream("a128", 128).copy(estimatedSizeBytes = 2_000_000L)
        val sepSel = StreamSelection(video = v, audio = listOf(a))
        val sepBars = DownloadRouter.buildInitialStreamProgress(sepSel)
        assertEquals(2, sepBars.size)
        assertTrue(sepBars[0].label.startsWith("Video"))
        assertTrue(sepBars[1].label.startsWith("Audio"))

        val synthMix = StreamFormat(
            id = "synth_v1080:::a128",
            kind = StreamKind.MIX,
            qualityLabel = "1080p",
            codec = "avc1+mp4a",
            container = "mp4",
            estimatedSizeBytes = 22_000_000L,
            effectiveResolutionPx = 1080,
            directUrl = "https://example.com/v1080.mp4:::https://example.com/a128.m4a:::mp4:::m4a",
            isSynthesized = true,
        )
        val synthBars = DownloadRouter.buildInitialStreamProgress(StreamSelection(mix = synthMix))
        assertEquals(2, synthBars.size)
        assertTrue(synthBars[0].label.startsWith("Video"))
        assertTrue(synthBars[1].label.startsWith("Audio"))

        val singleMix = StreamFormat(
            id = "18",
            kind = StreamKind.MIX,
            qualityLabel = "360p",
            codec = "avc1",
            container = "mp4",
            estimatedSizeBytes = 8_000_000L,
            directUrl = "https://example.com/18.mp4",
        )
        assertTrue(DownloadRouter.buildInitialStreamProgress(StreamSelection(mix = singleMix)).isEmpty())
    }

    @Test
    fun playlistUnionAndAutoLowerQualityFallback_workAsDesigned() {
        val e1 = PlaylistEntry("id1", "Episode 01", "https://example.com/1", playlistIndex = 0)
        val e2 = PlaylistEntry("id2", "Episode 02", "https://example.com/2", playlistIndex = 1)
        val r1 = FetchResult(
            "https://example.com/1", "Episode 01", null, emptyList(),
            listOf(vidStream("v1080", 1080), vidStream("v720", 720)),
            listOf(audStream("a128", 128)),
            emptyList(), RequestHeaders(), 3,
        )
        val r2 = FetchResult(
            "https://example.com/2", "Episode 02", null, emptyList(),
            listOf(vidStream("v720_2", 720), vidStream("v360_2", 360)),
            listOf(audStream("a128_2", 128)),
            emptyList(), RequestHeaders(), 3,
        )
        val qualities = PlaylistEngine.computePlaylistQualities(
            listOf(
                PlaylistVideoAnalysis(e1, PlaylistVideoState.READY, r1),
                PlaylistVideoAnalysis(e2, PlaylistVideoState.READY, r2),
            )
        )
        val q1080 = qualities.videoQualities.firstOrNull { it.heightPx == 1080 }
        assertNotNull(q1080)
        assertEquals(1, q1080?.availableCount)
        assertEquals(2, q1080?.totalReadyCount)

        val resolved1 = PlaylistEngine.resolveEffectiveSelection(q1080!!, r1)
        assertTrue(resolved1.isExactMatch)
        assertFalse(resolved1.usedLowerFallback)

        val resolved2 = PlaylistEngine.resolveEffectiveSelection(q1080, r2)
        assertFalse(resolved2.isExactMatch)
        assertTrue(resolved2.usedLowerFallback)
        assertEquals("720p", resolved2.matchedLabel)
        assertEquals("v720_2", resolved2.selection?.video?.id)
    }

    @Test
    fun playlistRangeParserAndFormatter_andHlsDetection() {
        val parsed = PlaylistEngine.parseVideoRange("1-3, 5, 8-10", totalCount = 12)
        assertEquals(setOf(0, 1, 2, 4, 7, 8, 9), parsed)

        val entries = (1..10).map { i ->
            PlaylistEntry("id_$i", "Ep $i", "https://example.com/$i", playlistIndex = i - 1)
        }
        val excluded = entries.mapIndexedNotNull { idx, e -> if (idx !in parsed!!) e.id else null }.toSet()
        assertEquals("1-3,5,8-10", PlaylistQueueHelper.formatEntryRange(entries, excluded))

        assertTrue(PlaylistEngine.containsHlsOrDash("https://cdn.example.com/live/master.m3u8?token=abc"))
        assertTrue(PlaylistEngine.containsHlsOrDash("https://cdn.example.com/dash/manifest.mpd"))
        assertFalse(PlaylistEngine.containsHlsOrDash("https://example.com/playlist?list=PL123"))

        val pMib = com.videodownloader.app.data.engine.N3u8DlEngine.parseCliProgressLine(
            "Vid  1280x720 ━━━━━━━━━━━━━━━━ 64.5% 4.50MiB/s 00:12"
        )
        assertEquals(65, pMib?.percent)
        assertEquals((4.50 * 1024 * 1024).toLong(), pMib?.speedBps)
        assertEquals(12L, pMib?.etaSec)
    }

    @Test
    fun sponsorBlockFetchChoice_resolvesSettingsAndOverrides() {
        val customMap = mapOf(
            SponsorBlockCategory.SPONSOR to SponsorBlockAction.REMOVE,
            SponsorBlockCategory.POI_HIGHLIGHT to SponsorBlockAction.CHAPTER,
        )
        val offBySetting = resolveEffectiveSponsorBlockFilters(
            choice = SponsorBlockFetchChoice.AS_PER_SETTING,
            enabledInSettings = false,
            modeInSettings = SponsorBlockMode.ALL,
            customMap = customMap,
        )
        assertTrue(offBySetting.removeIds.isEmpty())
        assertTrue(offBySetting.markIds.isEmpty())

        val customBySetting = resolveEffectiveSponsorBlockFilters(
            choice = SponsorBlockFetchChoice.AS_PER_SETTING,
            enabledInSettings = true,
            modeInSettings = SponsorBlockMode.CUSTOM,
            customMap = customMap,
        )
        assertEquals(listOf(SponsorBlockCategory.SPONSOR.ytDlpId), customBySetting.removeIds)
        assertEquals(listOf(SponsorBlockCategory.POI_HIGHLIGHT.ytDlpId), customBySetting.markIds)

        val allOverride = resolveEffectiveSponsorBlockFilters(
            choice = SponsorBlockFetchChoice.ALL,
            enabledInSettings = false,
            modeInSettings = SponsorBlockMode.SPONSOR,
            customMap = customMap,
        )
        assertTrue(SponsorBlockCategory.SPONSOR.ytDlpId in allOverride.removeIds)
        assertTrue(SponsorBlockCategory.FILLER.ytDlpId in allOverride.removeIds)

        val sponsorOnly = resolveEffectiveSponsorBlockFilters(
            choice = SponsorBlockFetchChoice.SPONSOR_ONLY,
            enabledInSettings = false,
            modeInSettings = SponsorBlockMode.ALL,
            customMap = customMap,
        )
        assertEquals(listOf(SponsorBlockCategory.SPONSOR.ytDlpId), sponsorOnly.removeIds)
        assertTrue(sponsorOnly.markIds.isEmpty())

        val recommended = resolveEffectiveSponsorBlockFilters(
            choice = SponsorBlockFetchChoice.RECOMMENDED,
            enabledInSettings = false,
            modeInSettings = SponsorBlockMode.ALL,
            customMap = customMap,
        )
        assertTrue(SponsorBlockCategory.SPONSOR.ytDlpId in recommended.removeIds)
        assertFalse(SponsorBlockCategory.FILLER.ytDlpId in recommended.removeIds)
    }

    @Test
    fun youTubeVideoUrlDetection_distinguishesVideoVsPlaylistAndNonYouTube() {
        assertTrue(
            DownloadRouter.isYouTubeVideoUrl(
                "https://www.youtube.com/watch?v=BrhsR-Mz8UE&list=RDBrhsR-Mz8UE&start_radio=1&pp=ygUDcGFsoAcB"
            )
        )
        assertTrue(
            DownloadRouter.isYouTubeVideoUrl(
                """https://www.youtube.com/watch?v=BrhsR-Mz8UE\&list=RDBrhsR-Mz8UE"""
            )
        )
        assertTrue(DownloadRouter.isYouTubeVideoUrl("https://youtu.be/BrhsR-Mz8UE"))
        assertTrue(DownloadRouter.isYouTubeVideoUrl("https://www.youtube.com/shorts/abc123def45"))
        assertFalse(
            DownloadRouter.isYouTubeVideoUrl(
                "https://www.youtube.com/playlist?list=PLkXDBjERT-mawy67b3S6WawYrl4Ynp5iC"
            )
        )
        assertFalse(DownloadRouter.isYouTubeVideoUrl("https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8"))
    }

    @Test
    fun parallelDownloadsDefaultsAndBounds_matchSpec() {
        assertEquals(2, DEFAULT_PARALLEL_DOWNLOADS)
        assertEquals(1, MIN_PARALLEL_DOWNLOADS)
        assertEquals(8, MAX_PARALLEL_DOWNLOADS)
        assertEquals(2, AppSettings().parallelDownloads)
    }

    @Test
    fun sponsorBlockProcessor_videoIdKeepIntervalsAndChapters_behaveCorrectly() {
        val sp = com.videodownloader.app.data.engine.SponsorBlockProcessor
        assertEquals(
            "BrhsR-Mz8UE",
            sp.extractYouTubeVideoId(
                "https://www.youtube.com/watch?v=BrhsR-Mz8UE&list=RDBrhsR-Mz8UE&start_radio=1&pp=ygUDcGFsoAcB"
            ),
        )
        assertEquals("abc123def45", sp.extractYouTubeVideoId("https://youtu.be/abc123def45"))
        assertEquals("shortId123", sp.extractYouTubeVideoId("https://www.youtube.com/shorts/shortId123?feature=share"))
        assertNull(sp.extractYouTubeVideoId("https://www.youtube.com/playlist?list=PL123"))

        // Leading sponsor [0, 6.9] on 301.161s video -> single interval [6.9, EOF]
        val leadKeep = sp.computeKeepIntervals(
            listOf(com.videodownloader.app.data.engine.SponsorBlockSegment("sponsor", "skip", 0.0, 6.9, 301.161)),
            videoDurationHint = 301.161,
        )
        assertEquals(1, leadKeep.size)
        assertEquals(6.9, leadKeep[0].startSec, 0.001)
        assertNull(leadKeep[0].endSec)

        // Middle overlapping cuts [50, 70] & [69.9, 90] -> 2 keep segments [0, 50] & [90, null]
        val midKeep = sp.computeKeepIntervals(
            listOf(
                com.videodownloader.app.data.engine.SponsorBlockSegment("sponsor", "skip", 50.0, 70.0, 200.0),
                com.videodownloader.app.data.engine.SponsorBlockSegment("selfpromo", "skip", 69.9, 90.0, 200.0),
            ),
            videoDurationHint = 200.0,
        )
        assertEquals(2, midKeep.size)
        assertEquals(0.0, midKeep[0].startSec, 0.001)
        assertEquals(50.0, midKeep[0].endSec!!, 0.001)
        assertEquals(90.0, midKeep[1].startSec, 0.001)
        assertNull(midKeep[1].endSec)

        // Degenerate full-video cut preserves video instead of producing 0 intervals
        val fullKeep = sp.computeKeepIntervals(
            listOf(com.videodownloader.app.data.engine.SponsorBlockSegment("sponsor", "skip", 0.0, 120.0, 120.0)),
            videoDurationHint = 120.0,
        )
        assertTrue(fullKeep.isEmpty())

        // Chapter metadata shifts timestamps after earlier cuts
        val meta = sp.buildChapterMetadataContent(
            markSegments = listOf(
                com.videodownloader.app.data.engine.SponsorBlockSegment("poi_highlight", "poi", 120.0, 120.0, 200.0),
            ),
            removedIntervals = listOf(0.0 to 10.0),
        )
        assertNotNull(meta)
        assertTrue(meta!!.contains("START=110000"))
        assertTrue(meta.contains("END=111000"))
        assertTrue(meta.contains("Highlight"))
    }

    @Test
    fun defaultAudioPreference_originalThenHindiThenEnglishThenFirst() {
        val dubbedIt = audStream("a_it_dub", 160, codec = "opus", container = "webm").copy(
            languageTag = "it", languageLabel = "Italian (Dubbed)", isDefaultLanguage = false,
        )
        val dubbedHi = audStream("a_hi_dub", 160, codec = "opus", container = "webm").copy(
            languageTag = "hi", languageLabel = "Hindi (Dubbed)", isDefaultLanguage = false,
        )
        val origEn = audStream("a_en_orig", 129, codec = "mp4a", container = "m4a").copy(
            languageTag = "en", languageLabel = "English (Original)", isDefaultLanguage = true,
        )

        // Case 1: Mix of Dubbed + Original -> Original wins even with lower bitrate
        val pickedOrig = pickPreferredDefaultAudio(listOf(dubbedIt, dubbedHi, origEn))
        assertEquals("a_en_orig", pickedOrig?.id)

        // Case 2: All tracks are Original -> Hindi wins over English & German
        val origDe = audStream("a_de", 192).copy(languageTag = "de", languageLabel = "German", isDefaultLanguage = true)
        val origEnAll = audStream("a_en", 192).copy(languageTag = "en", languageLabel = "English", isDefaultLanguage = true)
        val origHiAll = audStream("a_hi", 128).copy(languageTag = "hi", languageLabel = "Hindi", isDefaultLanguage = true)
        assertEquals("a_hi", pickPreferredDefaultAudio(listOf(origDe, origEnAll, origHiAll))?.id)

        // Case 3: All Original without Hindi -> English wins
        assertEquals("a_en", pickPreferredDefaultAudio(listOf(origDe, origEnAll))?.id)

        // Case 4: All Original without Hindi or English -> 1st audio track wins
        val origFr = audStream("a_fr", 256).copy(languageTag = "fr", languageLabel = "French", isDefaultLanguage = true)
        assertEquals("a_de", pickPreferredDefaultAudio(listOf(origDe, origFr))?.id)

        // Case 5: Display sort places Original above Dubbed
        val sorted = sortAudioStreamsByPreference(listOf(dubbedIt, origEn, dubbedHi))
        assertEquals("a_en_orig", sorted.first().id)
    }

    @Test
    fun multiAudioSelection_forcesMkvContainer() {
        val vm = com.videodownloader.app.ui.fetchresults.FetchResultsViewModel()
        val v = vidStream("v1", 720, codec = "avc1", container = "mp4")
        val aEn = audStream("a_en", 128, codec = "mp4a", container = "m4a").copy(languageTag = "en", isDefaultLanguage = true)
        val aHi = audStream("a_hi", 128, codec = "mp4a", container = "m4a").copy(languageTag = "hi", isDefaultLanguage = false)

        val singleSel = StreamSelection(video = v, audio = listOf(aEn))
        assertEquals("mp4", vm.pickContainer(singleSel))

        val multiSel = StreamSelection(video = v, audio = listOf(aEn, aHi))
        assertEquals("mkv", vm.pickContainer(multiSel))

        val multiAudioOnlySel = StreamSelection(audio = listOf(aEn, aHi))
        assertEquals("mkv", vm.pickContainer(multiAudioOnlySel))
    }

    @Test
    fun contactUs_splitEmailAndValidation_handlesPresetsAndOtherCustomDomain() {
        assertEquals("", ContactUsValidator.buildConfirmedEmail("alex", EmailDomainOption.NONE, ""))
        assertEquals("alex@gmail.com", ContactUsValidator.buildConfirmedEmail(" alex ", EmailDomainOption.GMAIL, ""))
        assertEquals("alex@outlook.com", ContactUsValidator.buildConfirmedEmail("alex", EmailDomainOption.OUTLOOK, ""))
        assertEquals("alex@yahoo.com", ContactUsValidator.buildConfirmedEmail("alex", EmailDomainOption.YAHOO, ""))
        assertEquals("alex@company.org", ContactUsValidator.buildConfirmedEmail("alex", EmailDomainOption.OTHER, " @Company.org "))

        val validForm = ContactUsValidator.validateForm(
            usernameInput = "alex.dev",
            domainOption = EmailDomainOption.OTHER,
            customDomainInput = "vidgrab.org",
            title = "Feedback",
            message = "Download speed works well.",
            attachments = emptyList(),
        )
        assertTrue(validForm.isValid)
        assertEquals("alex.dev@vidgrab.org", validForm.confirmedEmail)

        val badUser = ContactUsValidator.validateForm(
            usernameInput = "alex@gmail.com",
            domainOption = EmailDomainOption.GMAIL,
            customDomainInput = "",
            title = "Hi",
            message = "Body",
            attachments = emptyList(),
        )
        assertFalse(badUser.isValid)
        assertNotNull(badUser.emailError)

        val badCustomDomain = ContactUsValidator.validateForm(
            usernameInput = "alex",
            domainOption = EmailDomainOption.OTHER,
            customDomainInput = "localhost",
            title = "Hi",
            message = "Body",
            attachments = emptyList(),
        )
        assertFalse(badCustomDomain.isValid)
        assertNotNull(badCustomDomain.customDomainError)
    }

    @Test
    fun contactUs_attachmentRules_enforcesCountSizeFormatsAndMagicBytes() {
        val validHeaders = mapOf(
            "photo.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()),
            "photo.jpeg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()),
            "shot.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            "pic.webp" to "RIFF1234WEBP".toByteArray(),
            "anim.gif" to "GIF89a1234".toByteArray(),
            "clip.mp4" to byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()),
            "clip.mov" to byteArrayOf(0, 0, 0, 0x14, 'q'.code.toByte().let { 'm'.code.toByte() }, 'o'.code.toByte(), 'o'.code.toByte(), 'v'.code.toByte()),
            "clip.webm" to byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()),
            "song.mp3" to "ID3\u0003\u0000".toByteArray(),
            "note.wav" to "RIFF1234WAVE".toByteArray(),
            "voice.m4a" to byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()),
            "tone.aac" to byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte()),
            "audio.ogg" to "OggS\u0000\u0002".toByteArray(),
        )
        validHeaders.forEach { (name, hdr) ->
            assertNull(
                "Expected $name to pass",
                ContactUsValidator.validateAttachmentCandidate(
                    fileName = name,
                    mimeType = null,
                    sizeBytes = 1024L,
                    headerBytes = hdr,
                    existingCount = 0,
                    existingTotalBytes = 0L,
                )
            )
        }

        // Spoofed extension rejected via magic bytes
        assertNotNull(
            ContactUsValidator.validateAttachmentCandidate(
                fileName = "fake.png",
                mimeType = "image/png",
                sizeBytes = 512L,
                headerBytes = "<html>not a png</html>".toByteArray(),
                existingCount = 0,
                existingTotalBytes = 0L,
            )
        )

        // Unsupported extension rejected
        assertNotNull(
            ContactUsValidator.validateAttachmentCandidate(
                fileName = "doc.pdf",
                mimeType = "application/pdf",
                sizeBytes = 512L,
                headerBytes = "%PDF-1.7".toByteArray(),
                existingCount = 0,
                existingTotalBytes = 0L,
            )
        )

        // 5-file cap enforced
        assertNotNull(
            ContactUsValidator.validateAttachmentCandidate(
                fileName = "extra.png",
                mimeType = "image/png",
                sizeBytes = 512L,
                headerBytes = validHeaders["shot.png"]!!,
                existingCount = 5,
                existingTotalBytes = 1024L,
            )
        )

        // 15 MB combined cap enforced
        assertNull(
            ContactUsValidator.validateAttachmentCandidate(
                fileName = "exact.png",
                mimeType = "image/png",
                sizeBytes = ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES,
                headerBytes = validHeaders["shot.png"]!!,
                existingCount = 0,
                existingTotalBytes = 0L,
            )
        )
        assertNotNull(
            ContactUsValidator.validateAttachmentCandidate(
                fileName = "over.png",
                mimeType = "image/png",
                sizeBytes = 1L,
                headerBytes = validHeaders["shot.png"]!!,
                existingCount = 1,
                existingTotalBytes = ContactUsValidator.MAX_TOTAL_ATTACHMENT_BYTES,
            )
        )
    }

    @Test
    fun contactUsRepository_httpPost_handlesSuccessFailureAndRedirect() {
        val serverSocket = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val capturedPayloads = mutableListOf<String>()
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    val input = sock.getInputStream().bufferedReader()
                    val reqLine = input.readLine() ?: continue
                    var contentLength = 0
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.lowercase().startsWith("content-length:")) {
                            contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    val bodyChars = CharArray(contentLength)
                    var off = 0
                    while (off < contentLength) {
                        val n = input.read(bodyChars, off, contentLength - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off > 0) capturedPayloads += String(bodyChars, 0, off)

                    val path = reqLine.split(' ').getOrElse(1) { "/" }
                    val response = when (path) {
                        "/exec" -> "HTTP/1.1 302 Found\r\nLocation: /echo\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        "/echo" -> {
                            val json = """{"ok":true,"message":"delivered"}"""
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json"
                        }
                        else -> {
                            val json = """{"ok":false,"message":"Quota exceeded"}"""
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json"
                        }
                    }
                    sock.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val base = "http://127.0.0.1:${serverSocket.localPort}"
            val payload = com.videodownloader.app.data.repository.ContactUsRepository.buildSubmissionJson(
                email = "user@gmail.com",
                confirmedEmail = "user@gmail.com",
                title = "Bug report",
                message = "Test body",
                submissionId = "sub-12345678",
                appToken = "tok",
                deviceInfo = "Pixel 7",
                attachments = emptyList(),
            )
            val okRes = com.videodownloader.app.data.repository.ContactUsRepository.postSubmissionJson("$base/exec", payload)
            assertTrue(okRes is ContactSubmissionResult.Success)
            assertTrue(capturedPayloads.any { it.contains("sub-12345678") && it.contains("user@gmail.com") })

            val failRes = com.videodownloader.app.data.repository.ContactUsRepository.postSubmissionJson("$base/fail", payload)
            assertTrue(failRes is ContactSubmissionResult.Failure)
            assertEquals(
                ContactUsValidator.FAILURE_MESSAGE,
                (failRes as ContactSubmissionResult.Failure).userMessage,
            )
        } finally {
            running.set(false)
            runCatching { serverSocket.close() }
            runCatching { serverThread.join(1000) }
        }
    }

    @Test
    fun appArchitectureHelper_resolvesVariantNm3u8SupportAndSelectsMatchingApk() {
        fun asset(name: String) = com.videodownloader.app.data.update.ApkAssetDescriptor(
            name = name,
            downloadUrl = "https://github.com/vishwjeetchakrwarti/VidGrab/releases/download/v1.0.1/$name",
        )

        val partialReleaseAssets = listOf(
            asset("vidgrab-universal-release-signed.apk"),
            asset("vidgrab-arm64-v8a-release-signed.apk"),
            asset("vidgrab-x86_64-release-signed.apk"),
        )
        val fullReleaseAssets = partialReleaseAssets + asset("vidgrab-armeabi-v7a-release-signed.apk")

        val uniPhone = com.videodownloader.app.data.update.AppArchitectureHelper.resolveFrom(
            packagedAbis = setOf("arm64-v8a", "x86_64"),
            deviceAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertEquals(com.videodownloader.app.data.update.AppBuildVariant.UNIVERSAL, uniPhone.variant)
        assertTrue(uniPhone.supportsNativeNm3u8)
        assertEquals(
            "vidgrab-universal-release-signed.apk",
            com.videodownloader.app.data.update.AppArchitectureHelper.selectApkAssetDescriptorForVariant(uniPhone, partialReleaseAssets)?.name,
        )

        val uniEmulator = com.videodownloader.app.data.update.AppArchitectureHelper.resolveFrom(
            packagedAbis = setOf("arm64-v8a", "x86_64"),
            deviceAbis = listOf("x86_64", "arm64-v8a"),
        )
        assertEquals(com.videodownloader.app.data.update.AppBuildVariant.UNIVERSAL, uniEmulator.variant)
        assertFalse(uniEmulator.supportsNativeNm3u8)

        val arm64Info = com.videodownloader.app.data.update.AppArchitectureHelper.resolveFrom(
            packagedAbis = setOf("arm64-v8a"),
            deviceAbis = listOf("arm64-v8a"),
        )
        assertEquals(com.videodownloader.app.data.update.AppBuildVariant.ARM64_V8A, arm64Info.variant)
        assertTrue(arm64Info.supportsNativeNm3u8)
        assertEquals(
            "vidgrab-arm64-v8a-release-signed.apk",
            com.videodownloader.app.data.update.AppArchitectureHelper.selectApkAssetDescriptorForVariant(arm64Info, partialReleaseAssets)?.name,
        )

        val x86Info = com.videodownloader.app.data.update.AppArchitectureHelper.resolveFrom(
            packagedAbis = setOf("x86_64"),
            deviceAbis = listOf("x86_64"),
        )
        assertEquals(com.videodownloader.app.data.update.AppBuildVariant.X86_64, x86Info.variant)
        assertFalse(x86Info.supportsNativeNm3u8)
        assertEquals(
            "vidgrab-x86_64-release-signed.apk",
            com.videodownloader.app.data.update.AppArchitectureHelper.selectApkAssetDescriptorForVariant(x86Info, partialReleaseAssets)?.name,
        )

        val v7aInfo = com.videodownloader.app.data.update.AppArchitectureHelper.resolveFrom(
            packagedAbis = setOf("armeabi-v7a"),
            deviceAbis = listOf("arm64-v8a", "armeabi-v7a"),
        )
        assertEquals(com.videodownloader.app.data.update.AppBuildVariant.ARMEABI_V7A, v7aInfo.variant)
        assertFalse(v7aInfo.supportsNativeNm3u8)
        assertNull(
            com.videodownloader.app.data.update.AppArchitectureHelper.selectApkAssetDescriptorForVariant(v7aInfo, partialReleaseAssets),
        )
        assertEquals(
            "vidgrab-armeabi-v7a-release-signed.apk",
            com.videodownloader.app.data.update.AppArchitectureHelper.selectApkAssetDescriptorForVariant(v7aInfo, fullReleaseAssets)?.name,
        )
    }
}
