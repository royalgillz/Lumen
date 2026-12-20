package com.lumen.app.ui.search

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.domain.model.indexWarningLine
import com.lumen.app.ui.common.folderDisplayName
import com.lumen.app.ui.common.quantity
import com.lumen.app.ui.icons.LumenBrandIcon
import com.lumen.app.ui.library.LibraryViewModel
import com.lumen.app.ui.library.ProblemRows
import com.lumen.app.ui.theme.AmberAccent
import com.lumen.app.ui.theme.DeepForestBg
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

/** What the lantern shows, with the words a screen reader says for it. */
// @spec SEARCH-STAT-001
enum class LanternLook(val spoken: String) {
    READING("Reading your PDFs"),
    PAUSED("Paused"),
    NEEDS_YOU("Needs your attention"),
    FINISHED("Finished reading"),
    IDLE("Not reading"),
}

// @spec SEARCH-STAT-001
internal fun lanternLook(isReading: Boolean, isPaused: Boolean, needsYou: Boolean, justFinished: Boolean): LanternLook = when {
    isReading -> LanternLook.READING
    isPaused -> LanternLook.PAUSED
    needsYou -> LanternLook.NEEDS_YOU
    justFinished -> LanternLook.FINISHED
    else -> LanternLook.IDLE
}

/** The lantern: its look says what Lumen is doing, and a tap says more. */
// @spec SEARCH-STAT-001
@Composable
internal fun StatusLogo(look: LanternLook, progress: () -> Pair<Int, Int>?, onClick: () -> Unit) {
    val glow = animateFloatAsState(if (look == LanternLook.READING) 0.75f else 0f, tween(600), label = "glow")
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .drawBehind {
                if (glow.value > 0f) {
                    drawCircle(Brush.radialGradient(0.55f to AmberAccent.copy(alpha = glow.value), 1f to Color.Transparent))
                }
            }
            .semantics {
                contentDescription = "Index status"
                stateDescription = look.spoken
            },
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .clearAndSetSemantics { }
        ) {
            LumenBrandIcon(
                Modifier.fillMaxSize().graphicsLayer(LOGO_ZOOM, LOGO_ZOOM, transformOrigin = TransformOrigin(0.5f, 0.344f))
            )
            Canvas(Modifier.fillMaxSize()) {
                // In the logo's own units: 512 across, of which the zoomed logo shows 320.
                withTransform({
                    scale(size.width * LOGO_ZOOM / 512, size.height * LOGO_ZOOM / 512, Offset.Zero)
                    translate(-96f, -66f)
                }) { drawInGlass(look, progress) }
            }
        }
    }
}

private const val LOGO_ZOOM = 1.6f
private val Flame = Color(0xFFFBDF85)
private val FlameShape by lazy {
    PathParser()
        .parsePathString("M256,216C272,216 282,238 282,258C282,280 270,295 256,295C242,295 230,280 230,258C230,238 240,216 256,216Z")
        .toPath()
}

private fun DrawScope.drawInGlass(look: LanternLook, progress: () -> Pair<Int, Int>?) {
    if (look == LanternLook.IDLE) return
    val topLeft = Offset(185f, 191f)
    val glass = Size(142f, 146f)
    if (look == LanternLook.READING) {
        val (done, total) = progress() ?: return
        val height = glass.height * done / total
        val bottom = topLeft.y + glass.height
        clipPath(Path().apply { addRoundRect(RoundRect(Rect(topLeft, glass), CornerRadius(20f))) }) {
            drawRect(AmberAccent, Offset(topLeft.x, bottom - height), Size(glass.width, height))
        }
        drawPath(FlameShape, Flame)
        return
    }
    drawRoundRect(DeepForestBg, topLeft, glass, CornerRadius(20f))
    when (look) {
        LanternLook.PAUSED -> for (x in listOf(221f, 267f)) {
            drawRoundRect(Flame, Offset(x, 220f), Size(24f, 88f), CornerRadius(7f))
        }
        LanternLook.NEEDS_YOU -> {
            drawRoundRect(Flame, Offset(243f, 208f), Size(26f, 66f), CornerRadius(10f))
            drawCircle(Flame, 15f, Offset(256f, 302f))
        }
        else -> drawPath(
            Path().apply { moveTo(216f, 266f); lineTo(244f, 295f); lineTo(297f, 234f) },
            Flame,
            style = Stroke(22f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

/** "Indexing 5 of 40…", once the first PDF is being read. */
// @spec SEARCH-STAT-005
internal fun indexingText(progress: Pair<Int, Int>?): String =
    progress?.let { (done, total) -> "Indexing ${minOf(done + 1, total)} of $total…" } ?: "Indexing…"

/** "352 of 360 PDFs ready", and what the others are waiting for. */
// @spec SEARCH-STAT-002, SEARCH-STAT-009
internal fun indexStatusLines(
    statuses: List<String>,
    isIndexing: Boolean,
    // false while only a PDF from another app is read, which is not one of [statuses].
    readsFolders: Boolean = isIndexing,
    isPaused: Boolean = false,
    progress: Pair<Int, Int>? = null,
    waitingBecause: Int? = null,
    unreadableFolders: List<String> = emptyList(),
    // Every PDF still to be read is in one of [unreadableFolders].
    waitsForFolders: Boolean = false,
): List<String> {
    val indexed = statuses.count { it == DocumentEntity.STATUS_INDEXED }
    val waiting = statuses.count { it == DocumentEntity.STATUS_PENDING || it == DocumentEntity.STATUS_INDEXING }
    val state = if (statuses.isEmpty()) listOf(
        when {
            isPaused -> "Reading is paused"
            !isIndexing -> "No PDFs in your library yet"
            readsFolders -> "Looking for your PDFs…"
            else -> "Reading a PDF from another app…"
        }
    ) else listOfNotNull(
        if (indexed == statuses.size) if (indexed == 1) "Your PDF is ready" else "All $indexed PDFs ready"
        else "$indexed of ${quantity(statuses.size, "PDF")} ready",
        when {
            readsFolders && progress != null -> indexingText(progress)
            waiting > 0 -> "$waiting still " + if (readsFolders) "being read" else "to be read"
            readsFolders -> "Looking for new PDFs…"
            else -> null
        },
        if (isIndexing && !readsFolders) "Reading a PDF from another app…" else null,
        if (isPaused) "Reading is paused" else null,
    )
    return state + listOfNotNull(
        when {
            isIndexing || isPaused -> null
            waitingBecause != null -> waitingText(waitingBecause)
            waiting > 0 && !waitsForFolders -> "Lumen goes on at its next check, or when you tap Index now."
            else -> null
        },
        when (unreadableFolders.size) {
            0 -> null
            1 -> "Lumen can't read “${unreadableFolders.single()}” now. Reinsert its SD card or add the folder again."
            else -> "Lumen can't read ${unreadableFolders.size} folders now: ${unreadableFolders.joinToString()}. " +
                "Reinsert the SD card or add them again."
        },
    )
}

/** Why a pass waits for its next try. Without a time: Android almost never keeps the one it names. */
// @spec SEARCH-STAT-009
internal fun waitingText(stopReason: Int): String = when (stopReason) {
    WorkInfo.STOP_REASON_DEVICE_STATE ->
        "Android stopped the reading to save battery or memory. Lumen goes on by itself."
    WorkInfo.STOP_REASON_TIMEOUT, WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT,
    WorkInfo.STOP_REASON_QUOTA, WorkInfo.STOP_REASON_APP_STANDBY ->
        "Android limits how long apps may work in the background. Lumen goes on by itself."
    WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION ->
        "Android doesn't let Lumen work in the background. It reads while you have it open."
    else -> "The reading was interrupted. Lumen goes on by itself."
}

/** "Last looked for new PDFs 5 minutes ago". */
// @spec SEARCH-STAT-011
internal fun lastListedText(listedAt: Long, now: Long): String? {
    val minutes = TimeUnit.MILLISECONDS.toMinutes(now - listedAt).toInt()
    return if (listedAt <= 0 || now < listedAt) null else "Last looked for new PDFs " + when {
        minutes < 1 -> "just now"
        minutes < 60 -> "${quantity(minutes, "minute")} ago"
        minutes < 24 * 60 -> "${quantity(minutes / 60, "hour")} ago"
        else -> "${quantity(minutes / (24 * 60), "day")} ago"
    }
}

/** "3 files need attention": a tap shows which, with what can be done. */
// @spec SEARCH-STAT-010
@Composable
internal fun ProblemsButton(
    documents: List<DocumentEntity>,
    onOpenDocument: (DocumentEntity) -> Unit,
    onRetryDocument: (DocumentEntity) -> Unit,
) {
    val locked = documents.filter { it.status == DocumentEntity.STATUS_ENCRYPTED }
    val failed = documents.filter { it.status == DocumentEntity.STATUS_ERROR }
    // Before the return: while the only one is read again, the list must not forget that it was open.
    var expanded by rememberSaveable { mutableStateOf(false) }
    val warning = indexWarningLine(locked.size, failed.size) ?: return
    // Nothing is wrong with a PDF that needs a password.
    val color = if (failed.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.secondary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { expanded = !expanded }
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(if (failed.isEmpty()) Icons.Default.Lock else Icons.Default.Warning, null, Modifier.size(18.dp), color)
        Text(
            warning,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
        Icon(
            if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (expanded) {
        ProblemRows(locked + failed, onOpenDocument, onRetryDocument)
        Spacer(Modifier.height(16.dp))
    }
}

// @spec SEARCH-STAT-002, SEARCH-STAT-003, SEARCH-STAT-007, SEARCH-STAT-009
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IndexStatusSheet(
    viewModel: LibraryViewModel,
    onAddFolder: () -> Unit,
    onOpenDocument: (DocumentEntity) -> Unit,
    onDismiss: () -> Unit,
) {
    // Collected here only: the list changes with every file that is read.
    val documents by viewModel.documents.collectAsState()
    val folders by viewModel.folders.collectAsState()
    val isPaused by viewModel.readingPaused.collectAsState()
    val progress by viewModel.indexingProgress.collectAsState()
    val isReading by viewModel.isReading.collectAsState()
    val readsFolders by viewModel.isReadingFolders.collectAsState()
    val waitingBecause by viewModel.waitingBecause.collectAsState()
    val unreadableFolders by viewModel.unreadableFolders.collectAsState()
    val lastListedAt by viewModel.lastListedAt.collectAsState()
    var now by remember(lastListedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(lastListedAt) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    // @spec SEARCH-STAT-008
    LaunchedEffect(viewModel) { viewModel.markProblemsSeen() }
    // Pause takes the place of "Index now" and Resume: the second tap of a double tap would undo the first.
    val changedAt = remember(isReading, isPaused) { SystemClock.uptimeMillis() }
    fun tapped(action: () -> Unit) {
        if (SystemClock.uptimeMillis() - changedAt > 500) action()
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            val lines = documents?.let { docs ->
                indexStatusLines(
                    docs.map { it.status }, isReading, readsFolders, isPaused, progress, waitingBecause,
                    unreadableFolders.map(::folderDisplayName),
                    waitsForFolders = docs.none { doc ->
                        (doc.status == DocumentEntity.STATUS_PENDING || doc.status == DocumentEntity.STATUS_INDEXING) &&
                            unreadableFolders.none { it.toString() == doc.treeUri }
                    },
                )
            }.orEmpty()
            Text(
                lines.firstOrNull().orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            lines.drop(1).forEach {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(16.dp))
            if (isReading) {
                val count = progress
                if (readsFolders && count != null) {
                    LinearProgressIndicator(progress = { count.first.toFloat() / count.second }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { tapped(viewModel::pauseReading) }) { Text("Pause") }
                    OutlinedButton(onClick = { tapped(viewModel::stopReading) }) { Text("Stop") }
                }
            } else if (folders?.isEmpty() == true && !isPaused) {
                Button(onClick = { onDismiss(); onAddFolder() }) { Text("Add a folder") }
            } else {
                Button(onClick = { tapped(viewModel::checkFolders) }) { 
                    Text(if (isPaused) "Resume" else if (waitingBecause != null) "Continue now" else "Index now")
                 }
            }
            Spacer(Modifier.height(16.dp))
            ProblemsButton(
                documents = documents.orEmpty(),
                onOpenDocument = { onDismiss(); onOpenDocument(it) },
                onRetryDocument = viewModel::retryDocument,
            )
            lastListedText(lastListedAt, now)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
            }
            Text(
                "Everything stays on this phone. Lumen has no internet permission.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
