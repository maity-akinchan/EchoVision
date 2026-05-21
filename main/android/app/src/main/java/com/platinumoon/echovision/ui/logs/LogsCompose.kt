package com.platinumoon.echovision.ui.logs

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.platinumoon.echovision.ui.theme.*

@Composable
fun LogsScreen(
    viewModel: LogsViewModel = viewModel()
) {
    val logs by viewModel.logs.collectAsState()
    val listState = rememberLazyListState()

    // Auto-scroll to bottom on new logs
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.size - 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        Brush.linearGradient(listOf(EchoSuccess, EchoSecondary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Terminal,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    "System Logs",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    "${logs.size} entries",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // ── Terminal Surface ────────────────────────────────────────────────
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color(0xFF0A0E17),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 0.dp,
            shadowElevation = 4.dp
        ) {
            Column {
                // Terminal title bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF151B2B))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Mac-style traffic light dots
                    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFFF5F57)))
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFFFEBC2E)))
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(10.dp).clip(CircleShape).background(Color(0xFF28C840)))
                    Spacer(Modifier.width(16.dp))
                    Text(
                        "echovision — system logs",
                        color = Color(0xFF5A6B8A),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    )
                }

                // Log entries
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(14.dp),
                    state = listState
                ) {
                    if (logs.isEmpty()) {
                        item {
                            Text(
                                text = "▶ Waiting for logs...",
                                color = Color(0xFF3D5A80),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(vertical = 4.dp)
                            )
                        }
                    } else {
                        items(logs) { log ->
                            val logColor = when {
                                log.contains("\"type\":\"error\"") || log.contains("error", ignoreCase = true) ->
                                    Color(0xFFFF6B6B)
                                log.contains("ocr_result") || log.contains("text") ->
                                    Color(0xFFFCD34D) // Amber for OCR
                                log.contains("environment") || log.contains("detections") ->
                                    Color(0xFF67E8F9) // Cyan for detections
                                log.contains("heartbeat") ->
                                    Color(0xFF3D5A80) // Dim for heartbeat
                                log.contains("connect") ->
                                    Color(0xFF6EE7B7) // Green for connections
                                else ->
                                    Color(0xFF8AE0A8) // Default green
                            }
                            Text(
                                text = log,
                                color = logColor,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp)
                            )
                            HorizontalDivider(color = Color(0xFF1A2235), thickness = 0.5.dp)
                        }
                    }
                }
            }
        }
    }
}
