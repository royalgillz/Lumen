package com.lumen.app.ui.search

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.domain.model.indexWarningLine
import com.lumen.app.ui.common.quantity
import com.lumen.app.ui.icons.LumenBrandIcon
import com.lumen.app.ui.library.LibraryViewModel
import com.lumen.app.ui.theme.AmberAccent

/** The lantern: it glows while Lumen reads PDFs, and a tap says how far it is. */
// @spec SEARCH-STAT-001
@Composable
internal fun StatusLogo(isIndexing: Boolean, isPaused: Boolean, onClick: () -> Unit) {
    val glow = if (isIndexing) {
        rememberInfiniteTransition(label = "lantern").animateFloat(
            initialValue = 0.35f,
            targetValue = 0.9f,
            animationSpec = infiniteRepeatable(tween(1_100), RepeatMode.Reverse),
            label = "glow",
        )
    } else {
        null
    }
    IconButton(
        onClick = onClick,
        modifier = Modifier
            // Read while drawing only, so the pulse does not recompose anything.
            .drawBehind {
                glow?.let {
                    val amber = AmberAccent.copy(alpha = it.value)
                    drawCircle(Brush.radialGradient(0.55f to amber, 1f to Color.Transparent))
                }
            }
            .semantics {
                contentDescription = "Index status"
                stateDescription = when {
                    isIndexing -> "Reading your PDFs"
                    isPaused -> "Paused"
                    else -> "Not reading"
                }
            },
    ) {
        LumenBrandIcon(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .clearAndSetSemantics { }
        )
    }
}

/** "352 of 360 PDFs ready", and what the others are waiting for. */
// @spec SEARCH-STAT-002
internal fun indexStatusLines(
    statuses: List<String>,
    isIndexing: Boolean,
    hasFolders: Boolean = true,
    isPaused: Boolean = false,
): List<String> {
    if (statuses.isEmpty()) return listOf(
        when {
            !isIndexing -> "No PDFs in your library yet"
            hasFolders -> "Looking for your PDFs…"
            else -> "Reading a PDF from another app…"
        }
    )
    val indexed = statuses.count { it == DocumentEntity.STATUS_INDEXED }
    val locked = statuses.count { it == DocumentEntity.STATUS_ENCRYPTED }
    val failed = statuses.count { it == DocumentEntity.STATUS_ERROR }
    val waiting = statuses.size - indexed - locked - failed
    return listOfNotNull(
        if (indexed == statuses.size) if (indexed == 1) "Your PDF is ready" else "All $indexed PDFs ready"
        else "$indexed of ${quantity(statuses.size, "PDF")} ready",
        if (waiting > 0) "$waiting still " + (if (isIndexing) "being read" else "to be read") else null,
        indexWarningLine(locked, failed),
        if (isPaused) "Reading is paused" else null,
    )
}

// @spec SEARCH-STAT-002, SEARCH-STAT-003
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IndexStatusSheet(
    viewModel: LibraryViewModel,
    isIndexing: Boolean,
    onAddFolder: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Collected here only: the list changes with every file that is read.
    val documents by viewModel.documents.collectAsState()
    val folders by viewModel.folders.collectAsState()
    val isPaused by viewModel.readingPaused.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            val lines = documents?.let { docs -> 
                indexStatusLines(docs.map { it.status }, isIndexing, hasFolders = folders?.isEmpty() != true, isPaused = isPaused)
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
            if (isIndexing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (folders?.isEmpty() == true && !isPaused) {
                Button(onClick = { onDismiss(); onAddFolder() }) { Text("Add a folder") }
            } else {
                Button(onClick = { viewModel.checkFolders() }) { Text(if (isPaused) "Resume" else "Index now") }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "Everything stays on this phone. Lumen has no internet permission.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
