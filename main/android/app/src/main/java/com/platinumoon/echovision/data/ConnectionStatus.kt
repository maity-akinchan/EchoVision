package com.platinumoon.echovision.data

enum class ConnectionState {
    CONNECTED,
    CONNECTING,
    DISCONNECTED;

    fun label(): String = when (this) {
        CONNECTED -> "ON"
        CONNECTING -> "..."
        DISCONNECTED -> "OFF"
    }
}

data class NetworkSpeed(
    val kbps: Float
)

data class StatusUiState(
    val pi: ConnectionState = ConnectionState.DISCONNECTED,
    val ble: ConnectionState = ConnectionState.DISCONNECTED,
    val wifi: ConnectionState = ConnectionState.DISCONNECTED,
    val upload: NetworkSpeed = NetworkSpeed(0f),
    val download: NetworkSpeed = NetworkSpeed(0f)
)