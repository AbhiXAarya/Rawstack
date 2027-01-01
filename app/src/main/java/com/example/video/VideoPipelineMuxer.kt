package com.example.video

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class VideoEncoderSelection(
    val codecName: String?,
    val profile: Int,
    val isTenBit: Boolean,
    val isHlg10: Boolean,
    val clampedBitrateBps: Int,
    val width: Int,
    val height: Int,
    val fps: Int,
)

data class VideoSaveResult(
    val uri: Uri?,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val profileSummary: String,
    val hasAudio: Boolean,
    val error: String? = null,
)

/**
 * Hardware-accelerated HEVC (10-bit HLG10 / Main10 / Main fallback) + AAC-LC AudioRecord
 * MP4 muxing pipeline writing directly into `MediaStore.Video.Media` via `ParcelFileDescriptor`
 * (zero intermediate temp file copy and zero GPU shader overhead).
 */
class VideoPipelineMuxer(private val context: Context) {

    private val tag = "VideoPipelineMuxer"

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var displayName: String = ""

    private var videoInputSurface: Surface? = null
    private var videoTrackIndex: Int = -1
    private var audioTrackIndex: Int = -1
    private var expectedTracks: Int = 1
    private var tracksAdded: Int = 0
    private var muxerStarted: Boolean = false
    private val muxerLock = Any()

    private val recording = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    private var startMonoNanos: Long = 0L
    private var firstVideoPtsUs: Long = -1L
    private var lastVideoPtsUs: Long = 0L
    private var lastAudioPtsUs: Long = 0L
    private var muxedSamples: Long = 0L
    private var activeSelection: VideoEncoderSelection? = null
    private var hasAudioTrack: Boolean = false

    val inputSurface: Surface?
        get() = videoInputSurface

    val selection: VideoEncoderSelection?
        get() = activeSelection

    val isRecording: Boolean
        get() = recording.get()

    val elapsedMs: Long
        get() = if (recording.get() && startMonoNanos > 0L) {
            ((System.nanoTime() - startMonoNanos) / 1_000_000L).coerceAtLeast(0L)
        } else {
            0L
        }

    /**
     * Selects a hardware HEVC encoder and configures its `COLOR_FormatSurface` input.
     * Must be called before creating the Camera2 `SessionConfiguration`.
     */
    @SuppressLint("MissingPermission")
    fun prepare(
        width: Int,
        height: Int,
        fps: Int,
        requestedBitrateBps: Int,
        preferTenBit: Boolean,
        useHlg10Transfer: Boolean,
        orientationHintDeg: Int,
        recordAudio: Boolean,
        tagSuffix: String,
        wideGamutLogTag: Boolean = false,
    ): VideoEncoderSelection {
        release()

        val sel = selectHevcEncoder(
            width = width,
            height = height,
            fps = fps,
            requestedBitrateBps = requestedBitrateBps,
            preferTenBit = preferTenBit,
            useHlg10Transfer = useHlg10Transfer,
        )
        activeSelection = sel

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, sel.width, sel.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, sel.clampedBitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, sel.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_PROFILE, sel.profile)

            if (sel.isHlg10 && !wideGamutLogTag) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else if (wideGamutLogTag) {
                // ARRI Wide Gamut 3 / LogC3: wide-gamut BT.2020 container tag with neutral SDR transfer
                // so NLEs/players don't apply destructive HLG tone-mapping on top of LogC3.
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
        }

        val vCodec = if (sel.codecName != null) {
            runCatching { MediaCodec.createByCodecName(sel.codecName) }
                .getOrElse { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC) }
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        }
        vCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = vCodec.createInputSurface()
        videoEncoder = vCodec
        videoInputSurface = surface

        // Prepare optional AAC-LC 48kHz 192kbps audio pipeline
        hasAudioTrack = false
        if (recordAudio) {
            setupAudioPipeline()
        }

        // Open MediaStore MP4 file descriptor directly (IS_PENDING = 1 until finalized)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        displayName = "RAWSTACK_${stamp}_${tagSuffix}.mp4"
        val (uri, pfd) = createPendingMediaStoreVideo(displayName)
        outputUri = uri
        outputPfd = pfd

        val newMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        newMuxer.setOrientationHint(((orientationHintDeg % 360) + 360) % 360)
        muxer = newMuxer

        videoTrackIndex = -1
        audioTrackIndex = -1
        tracksAdded = 0
        expectedTracks = if (hasAudioTrack) 2 else 1
        muxerStarted = false
        firstVideoPtsUs = -1L
        lastVideoPtsUs = 0L
        lastAudioPtsUs = 0L
        muxedSamples = 0L

        Log.i(
            tag,
            "Prepared HEVC ${sel.width}x${sel.height}@${sel.fps} " +
                "${if (sel.isTenBit) "10-bit" else "8-bit"} " +
                "${if (sel.isHlg10) "HLG10" else "SDR"} " +
                "${sel.clampedBitrateBps / 1_000_000}Mbps audio=$hasAudioTrack",
        )
        return sel
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioPipeline() {
        val sampleRate = 48_000
        val bitrate = 192_000
        // Try stereo first, fall back cleanly to mono if mic HAL restricts stereo input
        val channelCandidates = listOf(
            AudioFormat.CHANNEL_IN_STEREO to 2,
            AudioFormat.CHANNEL_IN_MONO to 1,
        )
        for ((channelMask, channelCount) in channelCandidates) {
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) continue
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, 16_384),
                )
            }.getOrNull() ?: continue

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                continue
            }

            val aCodec = runCatching {
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                }
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                    it.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }.onFailure { err ->
                Log.w(tag, "AAC encoder init failed for ${channelCount}ch: ${err.message}")
            }.getOrNull()

            if (aCodec != null) {
                audioRecord = recorder
                audioEncoder = aCodec
                hasAudioTrack = true
                return
            } else {
                runCatching { recorder.release() }
            }
        }
        Log.w(tag, "Audio pipeline unavailable; recording video-only MP4.")
    }

    /**
     * Starts encoder drain threads and audio capture using a shared monotonic clock.
     */
    fun start() {
        val vCodec = videoEncoder ?: return
        if (recording.getAndSet(true)) return

        startMonoNanos = System.nanoTime()
        vCodec.start()
        if (hasAudioTrack) {
            runCatching {
                audioEncoder?.start()
                audioRecord?.startRecording()
            }.onFailure { err ->
                Log.w(tag, "Failed starting audio recording: ${err.message}")
                hasAudioTrack = false
                expectedTracks = 1
            }
        }

        videoDrainThread = Thread({ drainVideoLoop(vCodec) }, "RawStackVideoDrain").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
        if (hasAudioTrack) {
            val aCodec = audioEncoder
            val aRec = audioRecord
            if (aCodec != null && aRec != null) {
                audioThread = Thread({ recordAndDrainAudioLoop(aRec, aCodec) }, "RawStackAudioEnc").apply {
                    priority = Thread.NORM_PRIORITY + 1
                    start()
                }
            }
        }
    }

    /**
     * Signals EOS, drains pending packets, finalizes the MP4 in MediaStore, and releases all native codecs.
     */
    fun stopAndFinalize(): VideoSaveResult {
        val duration = elapsedMs
        val sel = activeSelection
        val hadAudio = hasAudioTrack
        val name = displayName
        val uri = outputUri
        val wasRecording = recording.getAndSet(false)

        if (wasRecording) {
            runCatching { videoEncoder?.signalEndOfInputStream() }
        }

        // Wait cleanly for audio and video drain threads to hit EOS
        runCatching { audioThread?.join(2500L) }
        runCatching { videoDrainThread?.join(3500L) }
        audioThread = null
        videoDrainThread = null

        var errorMsg: String? = null
        var sizeBytes = 0L
        val finalMuxedOk = synchronized(muxerLock) {
            if (muxerStarted && muxedSamples > 0L) {
                runCatching { muxer?.stop() }
                    .onFailure { err ->
                        errorMsg = "Muxer finalize failed: ${err.message}"
                        Log.e(tag, errorMsg!!, err)
                    }
                    .isSuccess
            } else {
                if (wasRecording) {
                    errorMsg = "No video frames were encoded."
                }
                false
            }
        }

        releaseCodecsOnly()

        // Close descriptor and publish or delete pending MediaStore entry
        runCatching { outputPfd?.close() }
        outputPfd = null

        if (uri != null) {
            if (finalMuxedOk && errorMsg == null) {
                publishPendingVideo(uri)
                sizeBytes = queryUriSizeBytes(uri)
            } else {
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
        }
        outputUri = null

        val profileSummary = buildString {
            if (sel != null) {
                append("${sel.width}×${sel.height}@${sel.fps} ")
                append(if (sel.isTenBit) "10-bit" else "8-bit")
                if (sel.isHlg10) append(" HLG10")
                append(" ${sel.clampedBitrateBps / 1_000_000}Mbps")
            }
        }

        return VideoSaveResult(
            uri = if (finalMuxedOk && errorMsg == null) uri else null,
            displayName = name,
            durationMs = duration,
            sizeBytes = sizeBytes,
            profileSummary = profileSummary,
            hasAudio = hadAudio,
            error = errorMsg,
        )
    }

    /**
     * Releases all encoders, surfaces, AudioRecord, and deletes any un-finalized pending MediaStore entry.
     */
    fun release() {
        val wasRecording = recording.getAndSet(false)
        if (wasRecording) {
            runCatching { videoEncoder?.signalEndOfInputStream() }
        }
        runCatching { audioThread?.join(1500L) }
        runCatching { videoDrainThread?.join(1500L) }
        audioThread = null
        videoDrainThread = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            muxerStarted = false
            runCatching { muxer?.release() }
            muxer = null
        }

        releaseCodecsOnly()

        runCatching { outputPfd?.close() }
        outputPfd = null
        outputUri?.let { pending ->
            runCatching { context.contentResolver.delete(pending, null, null) }
        }
        outputUri = null
        activeSelection = null
    }

    private fun releaseCodecsOnly() {
        synchronized(muxerLock) {
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null
        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { videoInputSurface?.release() }
        videoInputSurface = null
    }

    private fun drainVideoLoop(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        val deadlineAfterStop = LongArray(1) { Long.MAX_VALUE }
        while (true) {
            if (!recording.get() && deadlineAfterStop[0] == Long.MAX_VALUE) {
                deadlineAfterStop[0] = System.nanoTime() + 2_500_000_000L
            }
            if (System.nanoTime() > deadlineAfterStop[0]) break

            val outIdx = try {
                codec.dequeueOutputBuffer(info, 10_000L)
            } catch (e: IllegalStateException) {
                Log.w(tag, "Video codec stopped: ${e.message}")
                break
            }

            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!recording.get() && firstVideoPtsUs >= 0L && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        break
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val m = muxer
                        if (m != null && videoTrackIndex < 0) {
                            videoTrackIndex = m.addTrack(codec.outputFormat)
                            tracksAdded += 1
                            if (!muxerStarted && tracksAdded >= expectedTracks) {
                                m.start()
                                muxerStarted = true
                            }
                        }
                    }
                }
                outIdx >= 0 -> {
                    val buf = codec.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        // Rebase video PTS to 0 µs at first frame for clean A/V start
                        val rawPts = info.presentationTimeUs
                        if (firstVideoPtsUs < 0L) firstVideoPtsUs = rawPts
                        var adjPts = (rawPts - firstVideoPtsUs).coerceAtLeast(0L)
                        if (adjPts <= lastVideoPtsUs && muxedSamples > 0L) {
                            adjPts = lastVideoPtsUs + 1L
                        }
                        lastVideoPtsUs = adjPts
                        info.presentationTimeUs = adjPts

                        synchronized(muxerLock) {
                            val m = muxer
                            if (m != null && muxerStarted && videoTrackIndex >= 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                m.writeSampleData(videoTrackIndex, buf, info)
                                muxedSamples += 1L
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun recordAndDrainAudioLoop(recorder: AudioRecord, codec: MediaCodec) {
        val pcmChunk = ByteArray(4096)
        val info = MediaCodec.BufferInfo()
        var eosQueued = false

        while (true) {
            if (!eosQueued) {
                val read = if (recording.get()) {
                    recorder.read(pcmChunk, 0, pcmChunk.size)
                } else {
                    0
                }
                val inIdx = try {
                    codec.dequeueInputBuffer(5_000L)
                } catch (_: IllegalStateException) {
                    break
                }
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (!recording.get()) {
                        val ptsUs = ((System.nanoTime() - startMonoNanos) / 1_000L).coerceAtLeast(lastAudioPtsUs + 1L)
                        codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    } else if (read > 0 && inBuf != null) {
                        inBuf.clear()
                        val copyLen = minOf(read, inBuf.remaining())
                        inBuf.put(pcmChunk, 0, copyLen)
                        val ptsUs = ((System.nanoTime() - startMonoNanos) / 1_000L).coerceAtLeast(0L)
                        codec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, ((System.nanoTime() - startMonoNanos) / 1_000L).coerceAtLeast(0L), 0)
                    }
                }
            }

            // Drain any available AAC encoded packets
            while (true) {
                val outIdx = try {
                    codec.dequeueOutputBuffer(info, 0L)
                } catch (_: IllegalStateException) {
                    return
                }
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            val m = muxer
                            if (m != null && audioTrackIndex < 0) {
                                audioTrackIndex = m.addTrack(codec.outputFormat)
                                tracksAdded += 1
                                if (!muxerStarted && tracksAdded >= expectedTracks) {
                                    m.start()
                                    muxerStarted = true
                                }
                            }
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val pts = maxOf(info.presentationTimeUs, lastAudioPtsUs + 1L)
                            lastAudioPtsUs = pts
                            info.presentationTimeUs = pts
                            synchronized(muxerLock) {
                                val m = muxer
                                if (m != null && muxerStarted && audioTrackIndex >= 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    m.writeSampleData(audioTrackIndex, outBuf, info)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            return
                        }
                    }
                    else -> break
                }
            }
        }
    }

    private fun createPendingMediaStoreVideo(fileName: String): Pair<Uri, ParcelFileDescriptor> {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/RawStackHDR")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val uri = context.contentResolver.insert(collection, values)
            ?: error("Could not create MediaStore video entry.")
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: run {
                runCatching { context.contentResolver.delete(uri, null, null) }
                error("Could not open MediaStore video file descriptor.")
            }
        return uri to pfd
    }

    private fun publishPendingVideo(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching { context.contentResolver.update(uri, values, null, null) }
        }
    }

    private fun queryUriSizeBytes(uri: Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    companion object {
        /**
         * Returns a predicate checking whether at least one hardware HEVC encoder supports `(w, h)`.
         */
        fun buildEncoderSizeSupportPredicate(preferTenBit: Boolean = true): (Int, Int) -> Boolean {
            val capsList = mutableListOf<Pair<Boolean, MediaCodecInfo.VideoCapabilities>>()
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                val isSoftware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
                if (isSoftware) continue
                if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) continue
                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: continue
                val vCaps = caps.videoCapabilities ?: continue
                if (!caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) continue
                val hasMain10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                capsList += hasMain10 to vCaps
            }
            val preferred = if (preferTenBit) capsList.filter { it.first }.ifEmpty { capsList } else capsList
            if (preferred.isEmpty()) return { _, _ -> true }
            return { w, h ->
                preferred.any { (_, vCaps) ->
                    runCatching { vCaps.isSizeSupported(w, h) }.getOrDefault(false)
                }
            }
        }

        /**
         * Queries `MediaCodecList` for a hardware HEVC encoder supporting `HEVCProfileMain10`
         * (with safe fallback to `HEVCProfileMain` 8-bit) and clamps bitrate to `bitrateRange`.
         */
        fun selectHevcEncoder(
            width: Int,
            height: Int,
            fps: Int,
            requestedBitrateBps: Int,
            preferTenBit: Boolean,
            useHlg10Transfer: Boolean,
        ): VideoEncoderSelection {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var tenBitExact: Pair<String, MediaCodecInfo.VideoCapabilities>? = null
            var tenBitAny: Pair<String, MediaCodecInfo.VideoCapabilities>? = null
            var eightBitExact: Pair<String, MediaCodecInfo.VideoCapabilities>? = null
            var eightBitAny: Pair<String, MediaCodecInfo.VideoCapabilities>? = null

            for (info in list.codecInfos) {
                if (!info.isEncoder) continue
                val isSoftware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    info.name.startsWith("OMX.google.", ignoreCase = true) ||
                        info.name.startsWith("c2.android.", ignoreCase = true)
                }
                if (isSoftware) continue

                val supportsHevc = info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
                if (!supportsHevc) continue

                val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: continue
                val vCaps = caps.videoCapabilities ?: continue
                val hasSurface = caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                if (!hasSurface) continue

                val sizeOk = runCatching { vCaps.isSizeSupported(width, height) }.getOrDefault(true)
                val hasMain10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                val hasMain = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                }
                if (hasMain10) {
                    if (sizeOk && tenBitExact == null) tenBitExact = info.name to vCaps
                    if (tenBitAny == null) tenBitAny = info.name to vCaps
                }
                if (hasMain) {
                    if (sizeOk && eightBitExact == null) eightBitExact = info.name to vCaps
                    if (eightBitAny == null) eightBitAny = info.name to vCaps
                }
            }

            val useMain10 = preferTenBit && (tenBitExact != null || (eightBitExact == null && tenBitAny != null))
            val chosen = if (useMain10) {
                tenBitExact ?: tenBitAny
            } else {
                eightBitExact ?: eightBitAny ?: tenBitExact ?: tenBitAny
            }
            val vCaps = chosen?.second
            val clampedBitrate = if (vCaps != null) {
                val range = vCaps.bitrateRange
                requestedBitrateBps.coerceIn(range.lower, range.upper)
            } else {
                requestedBitrateBps
            }

            return VideoEncoderSelection(
                codecName = chosen?.first,
                profile = if (useMain10) {
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                } else {
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                },
                isTenBit = useMain10,
                isHlg10 = useMain10 && useHlg10Transfer,
                clampedBitrateBps = clampedBitrate,
                width = width,
                height = height,
                fps = fps,
            )
        }
    }
}
