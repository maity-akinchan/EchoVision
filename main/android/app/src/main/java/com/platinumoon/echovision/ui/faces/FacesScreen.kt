package com.platinumoon.echovision.ui.faces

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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.ui.theme.*

/**
 * FacesScreen — Manage registered faces for face recognition.
 *
 * Feature 2: FaceNet Integration end-to-end.
 * Shows list of registered faces with delete buttons.
 * Note: > 50 faces will cause slow load from SharedPreferences.
 */
@Composable
fun FacesScreen() {
    val faceEngine = PiConnectionManager.faceEngine

    // Refresh face list when screen is shown
    var faces by remember { mutableStateOf(faceEngine?.listRegisteredFaces() ?: emptyList()) }
    var showDeleteDialog by remember { mutableStateOf<String?>(null) }
    var showRegisterDialog by remember { mutableStateOf(false) }
    var newFaceName by remember { mutableStateOf("") }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }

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
                Text(
                    "${faces.size} face(s) registered",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { contentDescription = "${faces.size} faces registered" }
                )
            }
        }

        // Register new face button
        Button(
            onClick = {
                if (faceEngine?.lastUnrecognizedEmbedding != null) {
                    showRegisterDialog = true
                } else {
                    snackbarMessage = "No unrecognized face in memory yet"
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

        if (faces.isEmpty()) {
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
                        "Detect an unrecognized face, then tap register",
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
                items(faces) { name ->
                    val sampleCount = faceEngine?.getSampleCount(name) ?: 0
                    val sampleColor = when {
                        sampleCount >= 5 -> EchoSuccess
                        sampleCount >= 3 -> EchoWarning
                        else -> EchoError
                    }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "Registered face: $name with $sampleCount samples" },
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
                                // Avatar circle with initial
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
                                onClick = { showDeleteDialog = name },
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
            // Auto-dismiss after 3 seconds
            LaunchedEffect(snackbarMessage) {
                kotlinx.coroutines.delay(3000)
                snackbarMessage = null
            }
        }
    }

    // Delete confirmation dialog
    if (showDeleteDialog != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = null },
            title = { Text("Delete Face?") },
            text = { Text("Remove \"${showDeleteDialog}\" from registered faces? This cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        faceEngine?.deleteRegisteredFace(showDeleteDialog!!)
                        faces = faceEngine?.listRegisteredFaces() ?: emptyList()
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

    // Register dialog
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
                        if (newFaceName.isNotBlank()) {
                            val success = faceEngine?.registerLastFace(newFaceName.trim()) ?: false
                            if (success) {
                                faces = faceEngine?.listRegisteredFaces() ?: emptyList()
                                snackbarMessage = "\"${newFaceName.trim()}\" registered"
                            } else {
                                snackbarMessage = "Registration failed — no embedding available"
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
