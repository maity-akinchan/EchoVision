package com.platinumoon.echovision.ui.faces

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager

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
            .padding(horizontal = 16.dp)
            .padding(top = 42.dp, bottom = 16.dp)
            .semantics { contentDescription = "Registered faces management screen" },
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Registered Faces",
            fontSize = 22.sp,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { contentDescription = "Registered faces heading" }
        )

        Text(
            "${faces.size} face(s) registered",
            style = MaterialTheme.typography.bodySmall,
            color = Color.Gray,
            modifier = Modifier.semantics { contentDescription = "${faces.size} faces registered" }
        )

        // Register new face button
        OutlinedButton(
            onClick = {
                if (faceEngine?.lastUnrecognizedEmbedding != null) {
                    showRegisterDialog = true
                } else {
                    snackbarMessage = "No unrecognized face in memory yet"
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Register the last unrecognized face" }
        ) {
            Icon(Icons.Filled.PersonAdd, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Register Last Unrecognized Face")
        }

        HorizontalDivider()

        if (faces.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Filled.Face,
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        tint = Color.Gray
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "No faces registered yet.\nDetect an unrecognized face, then tap the register button.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.Gray,
                        modifier = Modifier.semantics { contentDescription = "No faces registered. Detect a face first." }
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(faces) { name ->
                    val sampleCount = faceEngine?.getSampleCount(name) ?: 0
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "Registered face: $name with $sampleCount samples" }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Filled.Face,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(12.dp))
                                Column {
                                    Text(name, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        "$sampleCount sample${if (sampleCount != 1) "s" else ""}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (sampleCount >= 3) Color(0xFF4CAF50) else Color(0xFFFFC107)
                                    )
                                }
                            }
                            IconButton(
                                onClick = { showDeleteDialog = name },
                                modifier = Modifier.semantics { contentDescription = "Delete $name" }
                            ) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "Delete $name",
                                    tint = MaterialTheme.colorScheme.error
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
                modifier = Modifier.padding(8.dp),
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
                ) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = null }) { Text("Cancel") }
            }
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
            }
        )
    }
}
