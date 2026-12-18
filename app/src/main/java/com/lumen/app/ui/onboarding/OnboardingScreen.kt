package com.lumen.app.ui.onboarding

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.lumen.app.ui.common.FolderQuickPickRow
import com.lumen.app.ui.common.PickFolder
import com.lumen.app.ui.common.quantity
import com.lumen.app.ui.icons.FolderIcon
import com.lumen.app.ui.icons.LumenBrandIcon
import com.lumen.app.ui.icons.PrivacyIcon
import com.lumen.app.ui.icons.SearchDocIcon

private data class OnboardingPage(
    val iconKind: String,
    val title: String,
    val body: String,
)

private val pages = listOf(
    OnboardingPage(
        "privacy",
        "Your PDFs stay on this device",
        "Lumen has no internet permission, no analytics, and no uploads.",
    ),
    OnboardingPage(
        "folder",
        "Choose your first folder",
        "Pick a folder with PDFs. You can add more folders later in Library.",
    ),
    OnboardingPage(
        "search",
        "Building your search index",
        "Indexing starts in the background and search gets better as pages are processed.",
    ),
)

// The last page without a folder: a swipe leads there too.
// @spec NAV-027
private val noFolderPage = OnboardingPage(
    "search",
    "No folder chosen yet",
    "Pick one later in Library. Its PDFs become searchable then.",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    onFinished: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    var currentPage by rememberSaveable { mutableIntStateOf(0) }
    val folders by viewModel.folders.collectAsState()
    val isIndexing by viewModel.isIndexing.collectAsState()
    val indexingProgress by viewModel.indexingProgress.collectAsState()

    // System Back steps one page back, matching the horizontal-drag affordance,
    // instead of exiting the app from page 2/3.
    BackHandler(enabled = currentPage > 0) { currentPage-- }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        PickFolder()
    ) { uri: Uri? ->
        uri?.let { viewModel.addFolder(it) }
    }

    val context = LocalContext.current
    val notice by viewModel.notice.collectAsState()
    LaunchedEffect(notice) {
        notice?.let {
            Toast.makeText(context, it, Toast.LENGTH_LONG).show()
            viewModel.consumeNotice()
        }
    }

    val pageScroll = rememberScrollState()
    LaunchedEffect(currentPage) { pageScroll.scrollTo(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 24.dp, vertical = 16.dp)
            .pointerInput(Unit) {
                // Decided when the finger lifts: one swipe is one page, however long it is.
                // @spec NAV-026
                var drag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onDragEnd = {
                        if (drag < -48.dp.toPx() && currentPage < pages.lastIndex) currentPage++
                        else if (drag > 48.dp.toPx() && currentPage > 0) currentPage--
                    },
                ) { _, delta -> drag += delta }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LumenBrandIcon(
                modifier = Modifier
                    .size(32.dp)
            )
            Text(
                text = "Welcome to Lumen",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Only the page scrolls: the buttons below always keep their full height.
        // @spec NAV-023
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(pageScroll),
            verticalArrangement = Arrangement.Center,
        ) {
            AnimatedContent(
                targetState = currentPage,
                transitionSpec = {
                    if (targetState > initialState) {
                        slideInHorizontally { it } togetherWith slideOutHorizontally { -it }
                    } else {
                        slideInHorizontally { -it } togetherWith slideOutHorizontally { it }
                    }
                },
                label = "onboarding_page",
            ) { page ->
                PageContent(
                    if (page == pages.lastIndex && folders.isEmpty()) noFolderPage else pages[page],
                    currentPage = page,
                    hasFolder = folders.isNotEmpty(),
                    isIndexing = isIndexing,
                    indexingProgress = indexingProgress,
                    // Quick-picks land the SAF picker at the folder; the "Pick
                    // folder" button below stays as the generic affordance.
                    // @spec LIB-QPK-001
                    onPickFolder = if (page == 1) {
                        { uri -> folderPickerLauncher.launch(uri) }
                    } else null,
                )
            }
        }

        // Animated pill indicator
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            pages.indices.forEach { i ->
                val dotWidth by animateDpAsState(
                    targetValue = if (i == currentPage) 24.dp else 8.dp,
                    animationSpec = tween(300),
                    label = "dot_$i",
                )
                Box(
                    modifier = Modifier
                        .height(8.dp)
                        .width(dotWidth)
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            if (i == currentPage) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant
                        )
                )
            }
        }

        Spacer(Modifier.height(40.dp))

        if (currentPage < pages.lastIndex) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    viewModel.markDone()
                    onFinished()
                }) {
                    Text("Skip", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Wraps where large text leaves no room for both buttons on one line.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    if (currentPage == 1) {
                        OutlinedButton(
                            onClick = { folderPickerLauncher.launch(null) },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                when (folders.size) {
                                    0 -> "Pick folder"
                                    1 -> "Folder selected"
                                    else -> "${quantity(folders.size, "folder")} selected"
                                }
                            )
                        }
                    }
                    Button(
                        onClick = {
                            if (currentPage == 1 && folders.isEmpty()) {
                                folderPickerLauncher.launch(null)
                            } else {
                                currentPage++
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                        ),
                    ) {
                        Text("Next", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else {
            Button(
                onClick = {
                    viewModel.markDone()
                    onFinished()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                ),
            ) {
                Text(
                    if (isIndexing) "Start searching (indexing...)" else "Start searching",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun PageContent(
    page: OnboardingPage,
    currentPage: Int,
    hasFolder: Boolean = false,
    isIndexing: Boolean = false,
    indexingProgress: Pair<Int, Int>? = null,
    onPickFolder: ((Uri?) -> Unit)? = null,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(horizontal = 8.dp),
    ) {
        // Outer glow ring + inner filled circle
        Box(
            modifier = Modifier
                .size(152.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(116.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                when (page.iconKind) {
                    "privacy" -> PrivacyIcon(MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(56.dp))
                    "folder" -> FolderIcon(MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(56.dp))
                    else -> SearchDocIcon(MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(56.dp))
                }
            }
        }

        Spacer(Modifier.height(40.dp))

        Text(
            text = page.title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onBackground,
        )

        Spacer(Modifier.height(16.dp))

        Text(
            text = page.body,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(18.dp))

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(14.dp)),
        ) {
            val detail = when (currentPage) {
                0 -> "Verified by Android OS permissions. This app cannot make network calls."
                1 -> "Choose the folder where you keep your PDFs."
                else -> if (!hasFolder) "You can also open single PDFs from other apps with Lumen."
                else "Indexing runs in background and search is available right away."
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            )
        }

        if (onPickFolder != null) {
            Spacer(Modifier.height(14.dp))
            // The "Pick folder" button below is the generic affordance, so the
            // row skips its own choose-anywhere chip.
            // @spec LIB-QPK-001, LIB-QPK-002
            FolderQuickPickRow(onPick = onPickFolder, showChooseFolder = false)
        }

        if (currentPage == 2) {
            Spacer(Modifier.height(12.dp))
            // Real progress, not decoration: determinate when the worker reports,
            // indeterminate while it spins up, and no bar before indexing starts.
            val progress = indexingProgress
            when {
                progress != null -> {
                    val (done, total) = progress
                    LinearProgressIndicator(
                        progress = { (done + 1).toFloat() / total },
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Indexing ${minOf(done + 1, total)} of $total PDFs…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                isIndexing -> {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Indexing your PDFs…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                hasFolder -> {
                    Text(
                        text = "Your folder is added.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
