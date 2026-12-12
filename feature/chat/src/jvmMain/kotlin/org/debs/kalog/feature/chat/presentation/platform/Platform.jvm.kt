package org.debs.kalog.feature.chat.presentation.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Desktop
import java.awt.Image
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilenameFilter
import java.net.URI
import java.nio.file.Files
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine
import javax.swing.JPanel
import java.util.UUID
import javax.imageio.ImageIO
import javafx.application.Platform as FxPlatform
import javafx.embed.swing.JFXPanel
import javafx.scene.Scene
import javafx.scene.layout.StackPane
import javafx.scene.media.Media
import javafx.scene.media.MediaPlayer
import javafx.scene.media.MediaView
import javafx.scene.media.VideoTrack
import javafx.scene.paint.Color as FxColor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.debs.kalog.feature.chat.data.cache.SecureJvmAttachmentStore
import org.debs.kalog.feature.chat.domain.model.ChatAttachment
import org.debs.kalog.feature.chat.domain.model.ChatAttachmentKind
import org.debs.kalog.feature.chat.localization.chatLocalized

internal actual val hasSoftwareKeyboard: Boolean = false

@Composable
actual fun ConfigureSystemBars(fullScreenMediaVisible: Boolean) = Unit

internal actual suspend fun pickFileAttachment(): ChatAttachment? = withContext(Dispatchers.IO) {
    if (GraphicsEnvironment.isHeadless()) return@withContext null

    val dialog = FileDialog(null as Frame?, "Attach file", FileDialog.LOAD)
    dialog.isVisible = true

    val selectedFileName = dialog.file ?: return@withContext null
    val selectedDirectory = dialog.directory ?: return@withContext null
    val file = File(selectedDirectory, selectedFileName)
    if (!file.isFile) return@withContext null

    file.toChatAttachment()
}

internal actual suspend fun pickImageAttachments(): List<ChatAttachment> = withContext(Dispatchers.IO) {
    if (GraphicsEnvironment.isHeadless()) return@withContext emptyList()

    val dialog = FileDialog(null as Frame?, "Attach images", FileDialog.LOAD).apply {
        isMultipleMode = true
        filenameFilter = FilenameFilter { _, name -> name.hasImageExtension() }
    }
    dialog.isVisible = true

    dialog.files
        .orEmpty()
        .filter(File::isFile)
        .mapNotNull(File::toChatAttachment)
        .filter { attachment -> attachment.kind == ChatAttachmentKind.Image }
}

internal actual suspend fun takePhotoAttachment(): ChatAttachment? = null

internal actual fun readClipboardAttachments(): List<ChatAttachment> {
    if (GraphicsEnvironment.isHeadless()) return emptyList()
    return runCatching {
        val transferable = Toolkit.getDefaultToolkit()
            .systemClipboard
            .getContents(null)
            ?: return emptyList()
        transferable.toChatAttachments()
    }.getOrDefault(emptyList())
}

@OptIn(ExperimentalComposeUiApi::class)
internal actual fun readDroppedAttachments(event: DragAndDropEvent): List<ChatAttachment> {
    return runCatching {
        when (val dragData = event.dragData()) {
            is DragData.FilesList -> dragData.readFiles().mapNotNull { uri ->
                runCatching { File(URI(uri)).toChatAttachment() }.getOrNull()
            }
            else -> emptyList()
        }
    }.getOrDefault(emptyList())
}

private fun String?.toAttachmentKind(): ChatAttachmentKind {
    return when {
        this?.startsWith("image/") == true -> ChatAttachmentKind.Image
        this?.startsWith("video/") == true -> ChatAttachmentKind.Video
        this?.startsWith("audio/") == true -> ChatAttachmentKind.Audio
        else -> ChatAttachmentKind.File
    }
}

private fun Transferable.toChatAttachments(): List<ChatAttachment> {
    return when {
        isDataFlavorSupported(DataFlavor.javaFileListFlavor) -> {
            val files = getTransferData(DataFlavor.javaFileListFlavor) as? List<*>
            files.orEmpty()
                .filterIsInstance<File>()
                .mapNotNull { file -> file.toChatAttachment() }
        }
        isDataFlavorSupported(DataFlavor.imageFlavor) -> {
            val image = getTransferData(DataFlavor.imageFlavor) as? Image
            listOfNotNull(image?.toClipboardImageAttachment())
        }
        else -> emptyList()
    }
}

private fun File.toChatAttachment(): ChatAttachment? {
    if (!isFile) return null
    val mimeType = runCatching { Files.probeContentType(toPath()) }.getOrNull()
    val fileSize = length()
    return ChatAttachment(
        id = UUID.randomUUID().toString(),
        kind = mimeType.toAttachmentKind(),
        name = name,
        mimeType = mimeType,
        sizeBytes = fileSize,
        localUri = toURI().toString(),
        contentBytes = if (fileSize <= INLINE_ATTACHMENT_BYTES_LIMIT) readBytes() else null,
    )
}

private fun Image.toClipboardImageAttachment(): ChatAttachment? {
    val bufferedImage = toBufferedImage()
    val bytes = ByteArrayOutputStream().use { stream ->
        ImageIO.write(bufferedImage, "png", stream)
        stream.toByteArray()
    }
    if (bytes.isEmpty()) return null
    return ChatAttachment(
        id = UUID.randomUUID().toString(),
        kind = ChatAttachmentKind.Image,
        name = "clipboard-image.png",
        mimeType = "image/png",
        sizeBytes = bytes.size.toLong(),
        localUri = null,
        contentBytes = bytes,
    )
}

private fun Image.toBufferedImage(): BufferedImage {
    if (this is BufferedImage) return this
    val bufferedImage = BufferedImage(getWidth(null), getHeight(null), BufferedImage.TYPE_INT_ARGB)
    val graphics = bufferedImage.createGraphics()
    try {
        graphics.drawImage(this, 0, 0, null)
    } finally {
        graphics.dispose()
    }
    return bufferedImage
}

private fun String.hasImageExtension(): Boolean {
    val extension = substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return extension in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
}

internal actual fun openLocalAttachment(localUri: String): Boolean {
    return openLocalAttachment(localUri = localUri, fileName = null)
}

internal actual fun openLocalAttachment(attachment: ChatAttachment): Boolean {
    val localUri = attachment.localUri ?: return false
    return openLocalAttachment(localUri = localUri, fileName = attachment.name)
}

private fun openLocalAttachment(localUri: String, fileName: String?): Boolean {
    if (!Desktop.isDesktopSupported()) return false
    val file = localUri.toOpenableAttachmentFile(fileName) ?: return false
    return runCatching {
        Desktop.getDesktop().open(file)
        true
    }.getOrDefault(false)
}

private fun String.toOpenableAttachmentFile(fileName: String?): File? {
    return if (SecureJvmAttachmentStore.isSecureUri(this)) {
        runCatching {
            val directory = File(System.getProperty("java.io.tmpdir"), OPEN_ATTACHMENT_CACHE_DIRECTORY)
                .apply {
                    mkdirs()
                    deleteOldOpenAttachments()
                }
            val file = File(directory, "${System.currentTimeMillis()}-${fileName.safeOpenAttachmentFileName()}")
            val copied = file.outputStream().use { output ->
                var position = 0L
                var success = true
                while (true) {
                    val chunk = SecureJvmAttachmentStore.read(this, position, OPEN_ATTACHMENT_COPY_BUFFER_BYTES)
                    if (chunk == null) {
                        success = false
                        break
                    }
                    if (chunk.isEmpty()) break
                    output.write(chunk)
                    position += chunk.size
                }
                success
            }
            if (!copied || !file.isFile) {
                file.delete()
                null
            } else {
                file.deleteOnExit()
                file
            }
        }.getOrNull()
    } else {
        runCatching { File(URI(this)).takeIf(File::isFile) }.getOrNull()
    }
}

private fun File.deleteOldOpenAttachments() {
    val threshold = System.currentTimeMillis() - OPEN_ATTACHMENT_CACHE_MAX_AGE_MS
    listFiles()
        .orEmpty()
        .filter { file -> file.isFile && file.lastModified() < threshold }
        .forEach { file -> runCatching { file.delete() } }
}

private fun String?.safeOpenAttachmentFileName(): String {
    val rawName = this
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.trim()
        .orEmpty()
    val safeName = rawName
        .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        .trim('.', ' ')
        .take(OPEN_ATTACHMENT_FILE_NAME_MAX_LENGTH)
    return safeName.ifBlank { "attachment" }
}

internal actual fun playLocalAudio(
    localUri: String,
    onProgress: (positionMillis: Long, durationMillis: Long) -> Unit,
    onFinished: () -> Unit,
): Boolean {
    return DesktopAudioPlayer.play(localUri, onProgress, onFinished)
}

internal actual fun stopLocalAudio() {
    DesktopAudioPlayer.stop()
}

internal actual fun seekLocalAudio(positionMillis: Long): Boolean {
    return DesktopAudioPlayer.seekTo(positionMillis)
}

internal actual fun loadImagePreview(
    localUri: String?,
    contentBytes: ByteArray?,
    maxSidePx: Int,
): ByteArray? {
    return runCatching {
        val source = when {
            contentBytes != null -> ByteArrayInputStream(contentBytes).use(ImageIO::read)
            localUri != null && SecureJvmAttachmentStore.isSecureUri(localUri) ->
                SecureJvmAttachmentStore.readAll(localUri)?.let { bytes ->
                    ByteArrayInputStream(bytes).use(ImageIO::read)
                }
            localUri != null -> ImageIO.read(File(URI(localUri)))
            else -> null
        } ?: return@runCatching null
        val largestSide = maxOf(source.width, source.height)
        val safeMaxSide = maxSidePx.coerceAtLeast(128)
        val scale = (safeMaxSide.toDouble() / largestSide.toDouble()).coerceAtMost(1.0)
        val targetWidth = (source.width * scale).toInt().coerceAtLeast(1)
        val targetHeight = (source.height * scale).toInt().coerceAtLeast(1)
        val preview = BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB)
        val graphics = preview.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, targetWidth, targetHeight)
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null)
        } finally {
            graphics.dispose()
        }
        ByteArrayOutputStream().use { stream ->
            ImageIO.write(preview, "jpg", stream)
            stream.toByteArray()
        }
    }.getOrNull()
}

internal actual fun loadVideoThumbnail(localUri: String, maxSidePx: Int): ByteArray? = null

internal actual val videoPlayerOverlaysCompose: Boolean = true

@Composable
internal actual fun PlatformVideoPlayer(
    localUri: String,
    fileName: String?,
    mimeType: String?,
    modifier: Modifier,
) = key(localUri, fileName, mimeType) {
    val panelReady = remember { CompletableDeferred<JFXPanel?>() }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(panelReady) {
        val panel = panelReady.await()
        if (panel == null) {
            failed = true
            return@LaunchedEffect
        }

        val playbackFailed = CompletableDeferred<Unit>()
        var temporaryFile: File? = null
        var player: MediaPlayer? = null
        try {
            val file = withContext(Dispatchers.IO) {
                val preparedFile = runCatching { localUri.toJvmVideoPlaybackFile(fileName, mimeType) }.getOrNull()
                if (SecureJvmAttachmentStore.isSecureUri(localUri)) temporaryFile = preparedFile
                preparedFile
            }
            if (file != null) {
                FxPlatform.runLater {
                    if (!playbackFailed.isActive) return@runLater
                    val reportFailure = Runnable { playbackFailed.complete(Unit) }
                    player = runCatching { panel.playVideo(file, reportFailure) }
                        .onFailure { reportFailure.run() }
                        .getOrNull()
                }
                playbackFailed.await()
            }
            failed = true
        } finally {
            playbackFailed.cancel()
            FxPlatform.runLater {
                try {
                    player?.dispose()
                    panel.scene = null
                } finally {
                    temporaryFile?.delete()
                }
            }
        }
    }

    if (failed) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = chatLocalized("Could not play this video", "Не удалось воспроизвести видео"),
                modifier = Modifier.padding(24.dp),
                color = Color.White,
                textAlign = TextAlign.Center,
            )
        }
    } else {
        SwingPanel(
            modifier = modifier,
            background = Color.Black,
            factory = {
                val panel = runCatching {
                    if (System.getProperty("prism.order") == null) System.setProperty("prism.order", "sw")
                    JFXPanel().apply {
                        FxPlatform.setImplicitExit(false)
                        isFocusable = false
                        isRequestFocusEnabled = false
                    }
                }.getOrNull()
                panelReady.complete(panel)
                panel ?: JPanel().apply { background = java.awt.Color.BLACK }
            },
        )
    }
}

private fun JFXPanel.playVideo(file: File, reportFailure: Runnable): MediaPlayer {
    val media = Media(file.toURI().toASCIIString())
    val player = MediaPlayer(media)
    try {
        val root = StackPane()
        val mediaView = MediaView(player).apply {
            isPreserveRatio = true
            fitWidthProperty().bind(root.widthProperty())
            fitHeightProperty().bind(root.heightProperty())
            setOnError { reportFailure.run() }
        }
        root.children.add(mediaView)
        scene = Scene(root, FxColor.BLACK)

        media.onError = reportFailure
        player.onError = reportFailure
        player.onHalted = reportFailure
        player.onReady = Runnable {
            if (media.tracks.any { it is VideoTrack }) player.play() else reportFailure.run()
        }
        return player
    } catch (error: RuntimeException) {
        player.dispose()
        throw error
    }
}

private fun String.toJvmVideoPlaybackFile(
    fileName: String?,
    mimeType: String?,
): File? {
    return if (SecureJvmAttachmentStore.isSecureUri(this)) {
        val bytes = SecureJvmAttachmentStore.readAll(this) ?: return null
        val extension = fileName?.substringAfterLast('.', missingDelimiterValue = "")
            ?.takeIf { it.isNotBlank() }
            ?: mimeType.toVideoExtension()
        val file = Files.createTempFile("kalog-video-", ".$extension").toFile()
        try {
            file.deleteOnExit()
            file.writeBytes(bytes)
            file
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    } else {
        runCatching { File(URI(this)).takeIf(File::isFile) }.getOrNull()
    }
}

private fun String?.toVideoExtension(): String {
    return when (this) {
        "video/webm" -> "webm"
        "video/quicktime" -> "mov"
        "video/x-matroska" -> "mkv"
        else -> "mp4"
    }
}

internal actual suspend fun toggleVoiceRecording(): VoiceRecordingResult = withContext(Dispatchers.IO) {
    DesktopVoiceRecorder.toggle()
}

private const val INLINE_ATTACHMENT_BYTES_LIMIT = 16L * 1024L * 1024L
private const val OPEN_ATTACHMENT_CACHE_DIRECTORY = "mayday-chat-opened-attachments"
private const val OPEN_ATTACHMENT_COPY_BUFFER_BYTES = 64 * 1024
private const val OPEN_ATTACHMENT_CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
private const val OPEN_ATTACHMENT_FILE_NAME_MAX_LENGTH = 180

private object DesktopAudioPlayer {
    @Volatile
    private var activeClip: Clip? = null

    fun play(
        localUri: String,
        onProgress: (positionMillis: Long, durationMillis: Long) -> Unit,
        onFinished: () -> Unit,
    ): Boolean {
        stop()
        val clip = runCatching {
            val audioInputStream = if (SecureJvmAttachmentStore.isSecureUri(localUri)) {
                val bytes = SecureJvmAttachmentStore.readAll(localUri) ?: return false
                AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes))
            } else {
                val file = File(URI(localUri))
                AudioSystem.getAudioInputStream(file)
            }
            AudioSystem.getClip().apply {
                open(audioInputStream)
                start()
            }
        }.getOrElse {
            val opened = openLocalAttachment(localUri)
            onFinished()
            return opened
        }

        activeClip = clip
        Thread {
            try {
                while (activeClip == clip && clip.isOpen && clip.isRunning) {
                    onProgress(
                        clip.microsecondPosition / 1000L,
                        clip.microsecondLength / 1000L,
                    )
                    Thread.sleep(150L)
                }
                if (activeClip == clip && clip.isOpen) {
                    onProgress(clip.microsecondLength / 1000L, clip.microsecondLength / 1000L)
                    activeClip = null
                    clip.close()
                    onFinished()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }.apply {
            isDaemon = true
            name = "KALog audio progress"
            start()
        }
        return true
    }

    fun stop() {
        activeClip?.let { clip ->
            activeClip = null
            runCatching { clip.stop() }
            runCatching { clip.close() }
        }
    }

    fun seekTo(positionMillis: Long): Boolean {
        val clip = activeClip ?: return false
        return runCatching {
            clip.microsecondPosition = positionMillis.coerceAtLeast(0L) * 1000L
            true
        }.getOrDefault(false)
    }
}

private object DesktopVoiceRecorder {
    private val format = AudioFormat(44_100f, 16, 1, true, false)

    @Volatile
    private var activeRecorder: ActiveDesktopVoiceRecorder? = null

    fun toggle(): VoiceRecordingResult {
        activeRecorder?.let { recorder ->
            activeRecorder = null
            return recorder.stop()
        }

        val recorder = runCatching {
            val info = DataLine.Info(TargetDataLine::class.java, format)
            val line = AudioSystem.getLine(info) as TargetDataLine
            line.open(format)
            ActiveDesktopVoiceRecorder(line, format)
        }.getOrNull() ?: return VoiceRecordingResult.Unavailable

        activeRecorder = recorder
        recorder.start()
        return VoiceRecordingResult.Started
    }
}

private class ActiveDesktopVoiceRecorder(
    private val line: TargetDataLine,
    private val format: AudioFormat,
) {
    private val rawAudio = ByteArrayOutputStream()
    private val startedAtMillis = System.currentTimeMillis()

    @Volatile
    private var isRecording = false

    private val captureThread = Thread {
        val buffer = ByteArray(4096)
        while (isRecording) {
            val read = runCatching { line.read(buffer, 0, buffer.size) }.getOrDefault(-1)
            if (read > 0) {
                synchronized(rawAudio) {
                    rawAudio.write(buffer, 0, read)
                }
            }
        }
    }.apply {
        isDaemon = true
        name = "KALog voice recorder"
    }

    fun start() {
        isRecording = true
        line.start()
        captureThread.start()
    }

    fun stop(): VoiceRecordingResult {
        isRecording = false
        runCatching { line.stop() }
        runCatching { line.close() }
        runCatching { captureThread.join(800L) }

        val pcmBytes = synchronized(rawAudio) { rawAudio.toByteArray() }
        if (pcmBytes.isEmpty()) {
            return VoiceRecordingResult.Unavailable
        }

        val wavBytes = pcmBytes.toWavBytes(format)
        val durationMillis = (System.currentTimeMillis() - startedAtMillis).coerceAtLeast(0L)

        return VoiceRecordingResult.Finished(
            ChatAttachment(
                id = UUID.randomUUID().toString(),
                kind = ChatAttachmentKind.Voice,
                name = "voice.wav",
                mimeType = "audio/wav",
                sizeBytes = wavBytes.size.toLong(),
                localUri = null,
                contentBytes = wavBytes,
                durationMillis = durationMillis,
            ),
        )
    }
}

private fun ByteArray.toWavBytes(format: AudioFormat): ByteArray {
    val wav = ByteArrayOutputStream()
    val byteRate = (format.sampleRate * format.frameSize).toInt()
    val dataSize = size
    wav.writeAscii("RIFF")
    wav.writeIntLe(36 + dataSize)
    wav.writeAscii("WAVE")
    wav.writeAscii("fmt ")
    wav.writeIntLe(16)
    wav.writeShortLe(1)
    wav.writeShortLe(format.channels)
    wav.writeIntLe(format.sampleRate.toInt())
    wav.writeIntLe(byteRate)
    wav.writeShortLe(format.frameSize)
    wav.writeShortLe(format.sampleSizeInBits)
    wav.writeAscii("data")
    wav.writeIntLe(dataSize)
    wav.write(this)
    return wav.toByteArray()
}

private fun ByteArrayOutputStream.writeAscii(value: String) {
    write(value.encodeToByteArray())
}

private fun ByteArrayOutputStream.writeIntLe(value: Int) {
    write(value and 0xFF)
    write((value ushr 8) and 0xFF)
    write((value ushr 16) and 0xFF)
    write((value ushr 24) and 0xFF)
}

private fun ByteArrayOutputStream.writeShortLe(value: Int) {
    write(value and 0xFF)
    write((value ushr 8) and 0xFF)
}
