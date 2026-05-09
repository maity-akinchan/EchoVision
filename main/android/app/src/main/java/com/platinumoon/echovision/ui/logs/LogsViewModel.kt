package com.platinumoon.echovision.ui.logs

import androidx.lifecycle.ViewModel
import com.platinumoon.echovision.connection.pi.PiConnectionManager

class LogsViewModel : ViewModel() {
    val logs = PiConnectionManager.logs
}