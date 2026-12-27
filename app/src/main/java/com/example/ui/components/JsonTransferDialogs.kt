package com.example.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.SaveAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.ProfileSerializer
import com.example.data.model.GameEntry
import com.example.ui.theme.KfCoralError
import com.example.ui.theme.KfCyanAccent
import com.example.ui.theme.KfEmeraldConnected
import com.example.ui.theme.KfIndigoPrimary
import com.example.ui.theme.KfPanelElevated
import com.example.ui.theme.KfPanelSurface
import com.example.ui.theme.KfTextMuted
import com.example.ui.theme.KfTextPrimary
import com.example.ui.theme.KfTextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun KeymapImportDialog(
    title: String,
    games: List<GameEntry> = emptyList(),
    fixedPackageName: String? = null,
    onDismiss: () -> Unit,
    onConfirmImport: (json: String, targetPackageName: String?, onResult: (Result<*>) -> Unit) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var importText by remember { mutableStateOf("") }
    var selectedFileName by remember { mutableStateOf<String?>(null) }
    var selectedGamePkg by remember(games, fixedPackageName) {
        mutableStateOf(fixedPackageName ?: games.firstOrNull()?.packageName)
    }
    var userChoseGame by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    val previewResult = remember(importText) {
        if (importText.isBlank()) null
        else ProfileSerializer.importFromJson(importText)
    }

    // Automatically match the imported JSON's package to an added game unless the user picked manually.
    LaunchedEffect(previewResult, games, fixedPackageName) {
        if (fixedPackageName == null && !userChoseGame) {
            val parsedPkg = previewResult?.getOrNull()?.gamePackageName
            if (!parsedPkg.isNullOrBlank() && games.any { it.packageName == parsedPkg }) {
                selectedGamePkg = parsedPkg
            }
        }
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            localError = null
            val fileOutcome = withContext(Dispatchers.IO) {
                runCatching {
                    val displayName = resolveDisplayName(context, uri)
                    val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                        val maxBytes = 2 * 1024 * 1024
                        val data = stream.readBytes()
                        if (data.size > maxBytes) {
                            throw IllegalArgumentException("Selected file is larger than 2 MB.")
                        }
                        data
                    } ?: throw IllegalStateException("Unable to open selected file.")
                    displayName to bytes.toString(Charsets.UTF_8)
                }
            }
            isBusy = false
            fileOutcome.onSuccess { (fileName, content) ->
                selectedFileName = fileName
                importText = content
                userChoseGame = false
            }.onFailure { err ->
                localError = err.message ?: "Failed to read selected file."
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        containerColor = KfPanelSurface,
        title = { Text(title, color = KfTextPrimary) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = { openDocLauncher.launch(arrayOf("*/*")) },
                        enabled = !isBusy,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("import_pick_file_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FolderOpen,
                            contentDescription = null,
                            tint = KfCyanAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Pick .json", color = KfTextPrimary, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            val clipText = readClipboardText(context)
                            if (clipText.isNullOrBlank()) {
                                localError = "Clipboard is empty."
                            } else {
                                localError = null
                                selectedFileName = null
                                userChoseGame = false
                                importText = clipText
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("import_paste_clipboard_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentPaste,
                            contentDescription = null,
                            tint = KfCyanAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Paste", color = KfTextPrimary, maxLines = 1)
                    }
                }

                if (!selectedFileName.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            tint = KfCyanAccent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = selectedFileName!!,
                            style = MaterialTheme.typography.labelMedium,
                            color = KfTextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                OutlinedTextField(
                    value = importText,
                    onValueChange = {
                        importText = it
                        localError = null
                    },
                    placeholder = { Text("Paste exported KeyForge JSON or choose a .json file…") },
                    trailingIcon = if (importText.isNotEmpty()) {
                        {
                            IconButton(
                                onClick = {
                                    importText = ""
                                    selectedFileName = null
                                    localError = null
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Clear,
                                    contentDescription = "Clear JSON text",
                                    tint = KfTextSecondary
                                )
                            }
                        }
                    } else null,
                    minLines = 4,
                    maxLines = 7,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("import_json_text_field")
                )

                val parsedProfile = previewResult?.getOrNull()
                val parseError = previewResult?.exceptionOrNull()?.message
                val displayedError = localError ?: parseError

                if (parsedProfile != null) {
                    Surface(
                        color = KfEmeraldConnected.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, KfEmeraldConnected.copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = KfEmeraldConnected,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${parsedProfile.name} • ${parsedProfile.nodes.size} controls",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = KfTextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Source package: ${parsedProfile.gamePackageName}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = KfTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                } else if (!displayedError.isNullOrBlank()) {
                    Surface(
                        color = KfCoralError.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, KfCoralError.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = KfCoralError,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = displayedError,
                                style = MaterialTheme.typography.bodySmall,
                                color = KfTextPrimary
                            )
                        }
                    }
                }

                if (fixedPackageName == null && games.size > 1) {
                    Text(
                        text = "Assign to game",
                        style = MaterialTheme.typography.labelMedium,
                        color = KfTextSecondary
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                    ) {
                        games.forEach { game ->
                            val selected = selectedGamePkg == game.packageName
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    userChoseGame = true
                                    selectedGamePkg = game.packageName
                                },
                                label = { Text(game.displayName, maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = KfIndigoPrimary.copy(alpha = 0.35f),
                                    selectedLabelColor = KfTextPrimary,
                                    labelColor = KfTextSecondary
                                ),
                                modifier = Modifier.heightIn(min = 48.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (importText.isBlank()) {
                        localError = "Paste JSON text or pick a .json file first."
                        return@Button
                    }
                    isBusy = true
                    localError = null
                    val targetPkg = fixedPackageName ?: selectedGamePkg
                    onConfirmImport(importText, targetPkg) { result ->
                        isBusy = false
                        result.onSuccess {
                            onDismiss()
                        }.onFailure { err ->
                            localError = err.message ?: "Invalid keymap JSON format."
                        }
                    }
                },
                enabled = !isBusy,
                colors = ButtonDefaults.buttonColors(containerColor = KfIndigoPrimary),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("confirm_import_json_button")
            ) {
                Text(if (isBusy) "Importing…" else "Import")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isBusy,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun KeymapExportDialog(
    profileTitle: String,
    json: String,
    onDismiss: () -> Unit,
    onShareFile: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val suggestedName = remember(profileTitle) { ProfileSerializer.suggestedFileName(profileTitle) }
    val nodeCount = remember(json) {
        ProfileSerializer.importFromJson(json).getOrNull()?.nodes?.size
    }
    var statusText by remember { mutableStateOf<String?>(null) }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: throw IllegalStateException("Could not open destination file.")
                }
            }
            outcome.onSuccess {
                val msg = "Saved $suggestedName"
                statusText = msg
                onShowMessage(msg)
            }.onFailure { err ->
                statusText = err.message ?: "Failed to save JSON file."
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KfPanelSurface,
        title = { Text("Export Keymap JSON", color = KfTextPrimary) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = buildString {
                        append(profileTitle.ifBlank { "KeyForge Profile" })
                        if (nodeCount != null) append(" • $nodeCount controls")
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = KfCyanAccent,
                    fontWeight = FontWeight.Bold
                )

                Surface(
                    color = KfPanelElevated,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 140.dp)
                ) {
                    Text(
                        text = json.take(1600) + if (json.length > 1600) "\n…" else "",
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = KfTextSecondary,
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    )
                }

                if (!statusText.isNullOrBlank()) {
                    Text(
                        text = statusText!!,
                        style = MaterialTheme.typography.labelMedium,
                        color = KfEmeraldConnected
                    )
                }

                Button(
                    onClick = { saveFileLauncher.launch(suggestedName) },
                    colors = ButtonDefaults.buttonColors(containerColor = KfIndigoPrimary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("export_save_file_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SaveAlt,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Save .json File")
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = {
                            copyToClipboard(context, "KeyForge Keymap JSON", json)
                            statusText = "Copied JSON to clipboard."
                            onShowMessage("Copied keymap JSON to clipboard.")
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("export_copy_json_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = null,
                            tint = KfCyanAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy JSON", color = KfTextPrimary, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = {
                            onShareFile()
                            onDismiss()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("export_share_file_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = null,
                            tint = KfCyanAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share", color = KfTextPrimary, maxLines = 1)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("Close", color = KfTextMuted)
            }
        }
    )
}

private fun resolveDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
    }.getOrNull() ?: uri.lastPathSegment
}

private fun readClipboardText(context: Context): String? {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}
