package com.platinumoon.echovision.ui.documents

import android.app.Activity
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.ml.DocumentScannerManager
import com.platinumoon.echovision.ml.ScannedDocument
import com.platinumoon.echovision.ui.theme.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * DocumentsScreen — Document scanner and saved document history.
 *
 * Features:
 * - Scan via Edge Camera (primary) or Phone Camera (fallback)
 * - View scanned documents with thumbnails
 * - Read OCR text of scanned pages
 * - Share PDFs via system share sheet
 * - Delete documents
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocumentsScreen() {
    val context = LocalContext.current
    val documents by DocumentScannerManager.scannedDocuments.collectAsState()
    val isScanning by DocumentScannerManager.isScanning.collectAsState()
    val isEdgeScanning by DocumentScannerManager.isEdgeScanning.collectAsState()
    val lastResult by DocumentScannerManager.lastScanResult.collectAsState()
    val connectionStatus by PiConnectionManager.connectionStatus.collectAsState()

    var selectedDoc by remember { mutableStateOf<ScannedDocument?>(null) }
    var showDeleteDialog by remember { mutableStateOf<ScannedDocument?>(null) }

    // Scanner launcher
    val scannerLauncher = rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
        DocumentScannerManager.handleScanResult(
            context,
            result.resultCode,
            result.data
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .semantics { contentDescription = "Documents screen" }
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.semantics { contentDescription = "Documents heading" }
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        Brush.linearGradient(listOf(EchoTertiary, EchoSecondary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Description,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    "Documents",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    "Scan & read with edge camera or phone",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // ── Edge Camera Scan Button (Primary) ───────────────────────────────
        Button(
            onClick = {
                PiConnectionManager.requestEdgeDocumentScan()
            },
            enabled = !isEdgeScanning && !isScanning && connectionStatus == "Connected",
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .semantics { contentDescription = "Scan document using edge camera button" },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = EchoPrimary,
                contentColor = Color.White,
                disabledContainerColor = EchoPrimary.copy(alpha = 0.3f)
            )
        ) {
            if (isEdgeScanning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    color = Color.White,
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text("Waiting for edge camera…", style = MaterialTheme.typography.labelLarge)
            } else {
                Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(10.dp))
                Text("Scan via Edge Camera", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
        }

        if (connectionStatus != "Connected") {
            Row(
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(StatusDisconnected)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "Connect to Pi to use edge camera",
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusDisconnected
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // ── Phone Camera Scan Button (Secondary) ────────────────────────────
        OutlinedButton(
            onClick = {
                val activity = context as? Activity
                if (activity != null) {
                    DocumentScannerManager.launchScanner(activity, scannerLauncher)
                } else {
                    Toast.makeText(context, "Cannot launch scanner from this context", Toast.LENGTH_SHORT).show()
                }
            },
            enabled = !isScanning && !isEdgeScanning,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .semantics { contentDescription = "Scan document using phone camera button" },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        ) {
            if (isScanning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text("Scanning…")
            } else {
                Icon(Icons.Default.DocumentScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(10.dp))
                Text("Scan via Phone Camera", style = MaterialTheme.typography.labelLarge)
            }
        }

        // ── Last Scan Result ────────────────────────────────────────────────
        lastResult?.let { result ->
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (result.success)
                        EchoSuccess.copy(alpha = 0.1f)
                    else
                        EchoError.copy(alpha = 0.1f)
                ),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        if (result.success) Icons.Default.CheckCircle else Icons.Default.Error,
                        contentDescription = null,
                        tint = if (result.success) EchoSuccess else EchoError,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        result.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (result.success) EchoSuccess else EchoError
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ── Document Detail View ────────────────────────────────────────────
        if (selectedDoc != null) {
            DocumentDetailView(
                document = selectedDoc!!,
                onBack = { selectedDoc = null },
                onDelete = { showDeleteDialog = it },
                onShare = { doc ->
                    val uri = DocumentScannerManager.getPdfUri(context, doc.id)
                    if (uri != null) {
                        val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "application/pdf"
                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(android.content.Intent.createChooser(shareIntent, "Share Document"))
                    } else {
                        Toast.makeText(context, "PDF not available", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        } else {
            // ── Document List ───────────────────────────────────────────────
            if (documents.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(36.dp),
                                tint = EchoTextMuted
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            "No scanned documents yet",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Tap a scan button above to get started",
                            style = MaterialTheme.typography.bodySmall,
                            color = EchoTextMuted
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${documents.size} document(s)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(EchoPrimary.copy(alpha = 0.1f))
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            "${documents.sumOf { it.pageCount }} pages",
                            style = MaterialTheme.typography.labelSmall,
                            color = EchoPrimary
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))

                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(documents, key = { it.id }) { doc ->
                        DocumentCard(
                            document = doc,
                            onClick = { selectedDoc = doc },
                            onDelete = { showDeleteDialog = doc }
                        )
                    }
                }
            }
        }
    }

    // ── Delete Confirmation Dialog ──────────────────────────────────────────
    showDeleteDialog?.let { doc ->
        AlertDialog(
            onDismissRequest = { showDeleteDialog = null },
            title = { Text("Delete Document?") },
            text = { Text("This will permanently delete \"${doc.title}\" and all its pages.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        DocumentScannerManager.deleteDocument(context, doc.id)
                        if (selectedDoc?.id == doc.id) selectedDoc = null
                        showDeleteDialog = null
                    }
                ) { Text("Delete", color = EchoError) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = null }) { Text("Cancel") }
            },
            shape = RoundedCornerShape(20.dp)
        )
    }
}

@Composable
private fun DocumentCard(
    document: ScannedDocument,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .semantics { contentDescription = "Document: ${document.title}, ${document.pageCount} pages" },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Thumbnail
            val thumb = document.thumbnailPath?.let { path ->
                remember(path) {
                    val file = File(path)
                    if (file.exists()) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
                    } else null
                }
            }

            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .then(
                        if (thumb != null) {
                            Modifier.background(Color.Transparent)
                        } else {
                            Modifier.background(
                                Brush.linearGradient(
                                    listOf(
                                        EchoPrimary.copy(alpha = 0.15f),
                                        EchoSecondary.copy(alpha = 0.15f)
                                    )
                                )
                            )
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb,
                        contentDescription = "Document thumbnail",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Icon(
                        Icons.Default.Description,
                        contentDescription = null,
                        tint = EchoPrimary.copy(alpha = 0.5f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    document.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "${document.pageCount} page(s) • ${formatTimestamp(document.timestamp)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (document.ocrText != null) {
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.TextSnippet,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                            tint = EchoSecondary
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            document.ocrText.take(50) + if (document.ocrText.length > 50) "…" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = EchoSecondary.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "Delete document",
                    tint = EchoError.copy(alpha = 0.6f),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun DocumentDetailView(
    document: ScannedDocument,
    onBack: () -> Unit,
    onDelete: (ScannedDocument) -> Unit,
    onShare: (ScannedDocument) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Back button & actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "Back to documents")
            }
            Text(
                document.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onBackground
            )
            if (document.pdfFile != null) {
                IconButton(onClick = { onShare(document) }) {
                    Icon(Icons.Default.Share, contentDescription = "Share PDF", tint = EchoSecondary)
                }
            }
            IconButton(onClick = { onDelete(document) }) {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = "Delete document",
                    tint = EchoError
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Page thumbnails (horizontal scroll)
        Text(
            "${document.pageCount} page(s) • ${formatTimestamp(document.timestamp)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        Spacer(modifier = Modifier.height(10.dp))

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(document.pageFiles) { pagePath ->
                val bmp = remember(pagePath) {
                    val file = File(pagePath)
                    if (file.exists()) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeFile(pagePath, opts)?.asImageBitmap()
                    } else null
                }
                Box(
                    modifier = Modifier
                        .width(120.dp)
                        .height(160.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    if (bmp != null) {
                        Image(
                            bitmap = bmp,
                            contentDescription = "Scanned page",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Icon(Icons.Default.BrokenImage, contentDescription = null, tint = EchoTextMuted)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // OCR text
        if (document.ocrText != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.TextSnippet,
                            contentDescription = null,
                            tint = EchoTertiary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "Recognized Text",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
                    Spacer(modifier = Modifier.height(10.dp))
                    LazyColumn {
                        item {
                            Text(
                                document.ocrText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                lineHeight = 22.sp
                            )
                        }
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "No text recognized in this document",
                    style = MaterialTheme.typography.bodyMedium,
                    color = EchoTextMuted
                )
            }
        }
    }
}

private fun formatTimestamp(ts: Long): String {
    return SimpleDateFormat("MMM d, yyyy • h:mm a", Locale.getDefault()).format(Date(ts))
}
