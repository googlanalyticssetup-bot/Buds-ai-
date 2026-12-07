package com.example.routines

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.actions.LocalActionRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class RoutineRunner(context: Context) {
    private val localRouter = LocalActionRouter(context.applicationContext)

    fun run(routine: Routine): String {
        val results = mutableListOf<String>()
        for (cmd in routine.commands) {
            val res = localRouter.route(cmd)
            if (res.handled && res.feedback.isNotBlank()) {
                results.add(res.feedback)
            }
        }
        return if (results.isEmpty()) {
            "${routine.name} routine me koi valid action nahi mila."
        } else {
            "${routine.name} chalu ho gaya: ${results.joinToString(" ")}"
        }
    }
}

class RoutineEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val trigger = when (intent.action) {
            Intent.ACTION_BATTERY_LOW -> "BATTERY_LOW"
            Intent.ACTION_POWER_CONNECTED -> "POWER_CONNECTED"
            else -> return
        }
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repo = UserPreferencesRepository(appContext)
                val runner = RoutineRunner(appContext)
                repo.findEventRoutines(trigger).forEach { routine ->
                    runner.run(routine)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
