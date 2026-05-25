package com.platinumoon.echovision.ui.faces

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.data.db.EchoVisionDatabase
import com.platinumoon.echovision.data.db.FaceEntry
import com.platinumoon.echovision.data.FaceRepository
import com.platinumoon.echovision.ui.theme.*
import kotlinx.coroutines.launch
import java.io.File

/**
 * FacesScreen — Manage registered faces for face recognition (V2).
 *
 * V2 enhancements:
 * - Shows auto-enrolled faces with 160×160 thumbnails
 * - Named faces (top section) and Unnamed faces (bottom section)
 * - Tap "Name" to assign a real name to an auto-enrolled face
 * - Legacy compatibility: still shows old SharedPreferences faces
 */
@Composable
fun FacesScreen() {
    val faceEngine = PiConnectionManager.faceEngine
    val coroutineScope = rememberCoroutineScope()

    // Legacy faces from SharedPreferences
    var legacyFaces by remember { mutableStateOf(faceEngine?.listRegisteredFaces() ?: emptyList()) }

    // V2: Room DB faces (auto-enrolled + named)
    val context = androidx.compose.ui.platform.LocalContext.current
    val db = remember { EchoVisionDatabase.getInstance(context) }
    val faceDao = remember { db.faceDao() }
    val dbFaces by faceDao.getAllFaces().collectAsState(initial = emptyList())

    val namedFaces = dbFaces.filter { it.userLabel != null }
    val unnamedFaces = dbFaces.filter { it.userLabel == null }

    var showDeleteDialog by remember { mutableStateOf<FaceEntry?>(null) }
    var showDeleteLegacyDialog by remember { mutableStateOf<String?>(null) }
    var showNameDialog by remember { mutableStateOf<FaceEntry?>(null) }
    var showRegisterDialog by remember { mutableStateOf(false) }
    var newFaceName by remember { mutableStateOf("") }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    var faceToName by remember { mutableStateOf<FaceEntry?>(null) }
    val faceRepo = PiConnectionManager.faceRepository
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .semantics { contentDescription = "Registered faces management screen" },
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        Brush.linearGradient(listOf(EchoPrimary, EchoSecondary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Face,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    "Registered Faces",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.semantics { contentDescription = "Registered faces heading" }
                )
                val totalCount = dbFaces.size + legacyFaces.size
                Text(
                    "$totalCount face(s) registered",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { contentDescription = "$totalCount faces registered" }
                )
            }
        }

        // Legacy register button
        Button(
            onClick = {
                coroutineScope.launch {
                    val face = faceRepo?.getMostRecentUnnamedFace()
                    if (face != null) {
                        faceToName = face
                        showRegisterDialog = true
                    } else {
                        snackbarMessage = "No unrecognized face in memory yet"
                    }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .semantics { contentDescription = "Register the last unrecognized face" },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = EchoPrimary,
                contentColor = Color.White
            )
        ) {
            Icon(Icons.Filled.PersonAdd, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text("Register Last Unrecognized Face", style = MaterialTheme.typography.labelLarge)
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

        if (dbFaces.isEmpty() && legacyFaces.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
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
                            Icons.Filled.Face,
                            contentDescription = null,
                            modifier = Modifier.size(36.dp),
                            tint = EchoTextMuted
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "No faces registered yet",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Faces are auto-enrolled when detected, or tap register",
                        style = MaterialTheme.typography.bodySmall,
                        color = EchoTextMuted,
                        modifier = Modifier.semantics { contentDescription = "No faces registered. Detect a face first." }
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // ── Named Faces (Room DB) ────────────────────────────────────
                if (namedFaces.isNotEmpty()) {
                    item {
                        Text(
                            "Named",
                            style = MaterialTheme.typography.labelMedium,
                            color = EchoPrimary,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                    items(namedFaces, key = { it.id }) { face ->
                        FaceEntryCard(
                            face = face,
                            onDelete = { showDeleteDialog = face },
                            onName = { showNameDialog = face }
                        )
                    }
                }

                // ── Unnamed (Auto-enrolled) Faces ────────────────────────────
                if (unnamedFaces.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Auto-Enrolled (Unnamed)",
                            style = MaterialTheme.typography.labelMedium,
                            color = EchoWarning,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                    items(unnamedFaces, key = { it.id }) { face ->
                        FaceEntryCard(
                            face = face,
                            onDelete = { showDeleteDialog = face },
                            onName = { showNameDialog = face }
                        )
                    }
                }

                // ── Legacy Faces (SharedPreferences) ─────────────────────────
                if (legacyFaces.isNotEmpty()) {
                    item {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Legacy",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(bottom = 4.dp)
                        )
                    }
                    items(legacyFaces) { name ->
                        val sampleCount = faceEngine?.getSampleCount(name) ?: 0
                        val sampleColor = when {
                            sampleCount >= 5 -> EchoSuccess
                            sampleCount >= 3 -> EchoWarning
                            else -> EchoError
                        }
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Legacy face: $name with $sampleCount samples" },
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(42.dp)
                                            .clip(CircleShape)
                                            .background(
                                                Brush.linearGradient(listOf(EchoPrimary.copy(alpha = 0.2f), EchoSecondary.copy(alpha = 0.2f)))
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            name.take(1).uppercase(),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = EchoPrimary
                                        )
                                    }
                                    Spacer(Modifier.width(14.dp))
                                    Column {
                                        Text(
                                            name,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                modifier = Modifier
                                                    .size(6.dp)
                                                    .clip(CircleShape)
                                                    .background(sampleColor)
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                "$sampleCount sample${if (sampleCount != 1) "s" else ""}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = sampleColor
                                            )
                                        }
                                    }
                                }
                                IconButton(
                                    onClick = { showDeleteLegacyDialog = name },
                                    modifier = Modifier.semantics { contentDescription = "Delete $name" }
                                ) {
                                    Icon(
                                        Icons.Filled.Delete,
                                        contentDescription = "Delete $name",
                                        tint = EchoError.copy(alpha = 0.6f),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Snackbar message
        if (snackbarMessage != null) {
            Snackbar(
                modifier = Modifier.padding(4.dp),
                shape = RoundedCornerShape(12.dp),
                containerColor = MaterialTheme.colorScheme.inverseSurface,
                action = {
                    TextButton(onClick = { snackbarMessage = null }) { Text("OK") }
                }
            ) {
                Text(snackbarMessage!!)
            }
            LaunchedEffect(snackbarMessage) {
                kotlinx.coroutines.delay(3000)
                snackbarMessage = null
            }
        }
    }

    // ── Delete DB face dialog ─────────────────────────────────────────────────
    if (showDeleteDialog != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = null },
            title = { Text("Delete Face?") },
            text = { Text("Remove \"${showDeleteDialog!!.displayName}\"? This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        val face = showDeleteDialog!!
                        coroutineScope.launch {
                            faceDao.delete(face.id)
                            if (face.thumbnailPath != null) {
                                try { File(face.thumbnailPath).delete() } catch (_: Exception) {}
                            }
                        }
                        showDeleteDialog = null
                    },
                    modifier = Modifier.semantics { contentDescription = "Confirm delete face" }
                ) { Text("Delete", color = EchoError) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = null }) { Text("Cancel") }
            },
            shape = RoundedCornerShape(20.dp)
        )
    }

    // ── Delete legacy face dialog ─────────────────────────────────────────────
    if (showDeleteLegacyDialog != null) {
        AlertDialog(
            onDismissRequest = { showDeleteLegacyDialog = null },
            title = { Text("Delete Face?") },
            text = { Text("Remove \"${showDeleteLegacyDialog}\"? This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        faceEngine?.deleteRegisteredFace(showDeleteLegacyDialog!!)
                        legacyFaces = faceEngine?.listRegisteredFaces() ?: emptyList()
                        showDeleteLegacyDialog = null
                    },
                    modifier = Modifier.semantics { contentDescription = "Confirm delete face" }
                ) { Text("Delete", color = EchoError) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteLegacyDialog = null }) { Text("Cancel") }
            },
            shape = RoundedCornerShape(20.dp)
        )
    }

    // ── Name face dialog ──────────────────────────────────────────────────────
    if (showNameDialog != null) {
        var nameInput by remember { mutableStateOf(showNameDialog!!.userLabel ?: "") }
        AlertDialog(
            onDismissRequest = { showNameDialog = null },
            title = { Text("Name This Person") },
            text = {
                Column {
                    Text("Currently: ${showNameDialog!!.displayName}")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text("Name") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.semantics { contentDescription = "Enter person name field" }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (nameInput.isNotBlank()) {
                            val face = showNameDialog!!
                            coroutineScope.launch {
                                faceDao.setUserLabel(face.id, nameInput.trim())
                            }
                            snackbarMessage = "Named as \"${nameInput.trim()}\""
                        }
                        showNameDialog = null
                    },
                    modifier = Modifier.semantics { contentDescription = "Save face name" }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showNameDialog = null }) { Text("Cancel") }
            },
            shape = RoundedCornerShape(20.dp)
        )
    }

    // ── Legacy register dialog ────────────────────────────────────────────────
    if (showRegisterDialog) {
        AlertDialog(
            onDismissRequest = { showRegisterDialog = false },
            title = { Text("Register Face") },
            text = {
                Column {
                    Text("Enter the name for the last detected person:")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newFaceName,
                        onValueChange = { newFaceName = it },
                        label = { Text("Name") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.semantics { contentDescription = "Enter person name field" }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newFaceName.isNotBlank() && faceToName != null) {
                            coroutineScope.launch {
                                try {
                                    faceRepo?.setUserLabel(faceToName!!.id, newFaceName.trim())
                                    snackbarMessage = "\"${newFaceName.trim()}\" registered"
                                } catch (e: Exception) {
                                    snackbarMessage = "Registration failed"
                                }
                            }
                        }
                        showRegisterDialog = false
                        newFaceName = ""
                    },
                    modifier = Modifier.semantics { contentDescription = "Save face registration" }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showRegisterDialog = false; newFaceName = "" }) { Text("Cancel") }
            },
            shape = RoundedCornerShape(20.dp)
        )
    }
}

// ═════════════════════════════════════════════════════════════════════════════
// Face Entry Card Component
// ═════════════════════════════════════════════════════════════════════════════

@Composable
private fun FaceEntryCard(
    face: FaceEntry,
    onDelete: () -> Unit,
    onName: () -> Unit
) {
    val isNamed = face.userLabel != null
    val statusColor = if (isNamed) EchoSuccess else EchoWarning

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Face: ${face.displayName}, ${face.sampleCount} samples" },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                // Thumbnail or initial
                val thumbnailBitmap = remember(face.thumbnailPath) {
                    face.thumbnailPath?.let { path ->
                        try {
                            val file = File(path)
                            if (file.exists()) BitmapFactory.decodeFile(path) else null
                        } catch (_: Exception) { null }
                    }
                }

                if (thumbnailBitmap != null) {
                    Image(
                        bitmap = thumbnailBitmap.asImageBitmap(),
                        contentDescription = "Photo of ${face.displayName}",
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(listOf(EchoPrimary.copy(alpha = 0.2f), EchoSecondary.copy(alpha = 0.2f)))
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            face.displayName.take(1).uppercase(),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = EchoPrimary
                        )
                    }
                }

                Spacer(Modifier.width(14.dp))

                Column {
                    Text(
                        face.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "${face.sampleCount} sample${if (face.sampleCount != 1) "s" else ""} · ${if (isNamed) "Named" else "Unnamed"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor
                        )
                    }
                }
            }

            // Action buttons
            Row {
                if (!isNamed) {
                    IconButton(
                        onClick = onName,
                        modifier = Modifier.semantics { contentDescription = "Name ${face.displayName}" }
                    ) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = "Name ${face.displayName}",
                            tint = EchoPrimary.copy(alpha = 0.7f),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.semantics { contentDescription = "Delete ${face.displayName}" }
                ) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = "Delete ${face.displayName}",
                        tint = EchoError.copy(alpha = 0.6f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
