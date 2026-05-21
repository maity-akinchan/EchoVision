package com.platinumoon.echovision.ui.theme

import androidx.compose.ui.graphics.Color

// ═══════════════════════════════════════════════════════════════════════════════
// EchoVision Premium Color System
// A vibrant, accessible palette inspired by modern assistive-tech design.
// ═══════════════════════════════════════════════════════════════════════════════

// ── Primary: Deep Indigo → Vivid Blue ─────────────────────────────────────────
val EchoPrimary         = Color(0xFF6366F1)   // Indigo-500
val EchoPrimaryLight    = Color(0xFFA5B4FC)   // Indigo-300
val EchoPrimaryDark     = Color(0xFF4338CA)   // Indigo-700
val EchoPrimaryContainer     = Color(0xFF1E1B4B) // Indigo-950 (dark)
val EchoPrimaryContainerLight = Color(0xFFE0E7FF) // Indigo-100 (light)
val EchoOnPrimary       = Color(0xFFFFFFFF)

// ── Secondary: Teal / Cyan accents ────────────────────────────────────────────
val EchoSecondary       = Color(0xFF06B6D4)   // Cyan-500
val EchoSecondaryLight  = Color(0xFF67E8F9)   // Cyan-300
val EchoSecondaryDark   = Color(0xFF0E7490)   // Cyan-700
val EchoSecondaryContainer     = Color(0xFF164E63) // Cyan-900 (dark)
val EchoSecondaryContainerLight = Color(0xFFCFFAFE) // Cyan-100 (light)

// ── Tertiary: Warm Amber accents ──────────────────────────────────────────────
val EchoTertiary        = Color(0xFFF59E0B)   // Amber-500
val EchoTertiaryLight   = Color(0xFFFCD34D)   // Amber-300
val EchoTertiaryDark    = Color(0xFFD97706)   // Amber-600

// ── Semantic: Success / Warning / Error ───────────────────────────────────────
val EchoSuccess         = Color(0xFF10B981)   // Emerald-500
val EchoSuccessLight    = Color(0xFF6EE7B7)   // Emerald-300
val EchoSuccessDark     = Color(0xFF059669)   // Emerald-600
val EchoWarning         = Color(0xFFF59E0B)   // Amber-500
val EchoError           = Color(0xFFEF4444)   // Red-500
val EchoErrorDark       = Color(0xFFDC2626)   // Red-600
val EchoErrorLight      = Color(0xFFFCA5A5)   // Red-300

// ── Surfaces (Dark Mode) ──────────────────────────────────────────────────────
val EchoBgDark          = Color(0xFF0F0F1A)   // Deep navy/charcoal
val EchoBgDarkElevated  = Color(0xFF1A1A2E)   // Card backgrounds (dark)
val EchoBgDarkSurface   = Color(0xFF16213E)   // Elevated surface (dark)
val EchoBgDarkMuted     = Color(0xFF222244)   // Muted/disabled bg
val EchoTextPrimary     = Color(0xFFE2E8F0)   // Slate-200
val EchoTextSecondary   = Color(0xFF94A3B8)   // Slate-400
val EchoTextMuted       = Color(0xFF64748B)   // Slate-500
val EchoDivider         = Color(0xFF334155)   // Slate-700

// ── Surfaces (Light Mode) ─────────────────────────────────────────────────────
val EchoBgLight         = Color(0xFFF8FAFC)   // Slate-50
val EchoBgLightElevated = Color(0xFFFFFFFF)   // White cards
val EchoBgLightSurface  = Color(0xFFF1F5F9)   // Slate-100
val EchoBgLightMuted    = Color(0xFFE2E8F0)   // Slate-200
val EchoTextPrimaryLight = Color(0xFF1E293B)  // Slate-800
val EchoTextSecondaryLight = Color(0xFF475569) // Slate-600
val EchoDividerLight    = Color(0xFFCBD5E1)   // Slate-300

// ── Gradient helpers ──────────────────────────────────────────────────────────
val GradientStart       = Color(0xFF6366F1)   // Indigo-500
val GradientMid         = Color(0xFF8B5CF6)   // Violet-500
val GradientEnd         = Color(0xFFA78BFA)   // Violet-400
val GradientCyan        = Color(0xFF06B6D4)   // Cyan-500
val GradientTeal        = Color(0xFF14B8A6)   // Teal-500

// ── Status indicator colors ───────────────────────────────────────────────────
val StatusConnected     = Color(0xFF10B981)   // Emerald
val StatusConnecting    = Color(0xFFF59E0B)   // Amber
val StatusDisconnected  = Color(0xFFEF4444)   // Red
val StatusIdle          = Color(0xFF64748B)   // Slate

// ── Legacy compat (for screens that still reference old names) ────────────────
val Purple80 = EchoPrimaryLight
val PurpleGrey80 = Color(0xFFCCC2DC)
val Pink80 = Color(0xFFEFB8C8)
val Purple40 = EchoPrimary
val PurpleGrey40 = Color(0xFF625b71)
val Pink40 = Color(0xFF7D5260)
val Green80 = EchoSuccessLight
val GreenGrey80 = Color(0xFFB7CCB9)
val Mint80 = Color(0xFFC8E6C9)
val Green40 = EchoSuccessDark
val GreenGrey40 = Color(0xFF4B6B4D)
val Mint40 = EchoSuccess