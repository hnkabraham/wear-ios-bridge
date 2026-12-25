package com.wearosios.companion.health

import android.content.Context
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import androidx.health.services.client.data.UserActivityInfo
import androidx.health.services.client.data.UserActivityState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Manages health data from WearOS Health Services
 */
class HealthServicesManager(private val context: Context) {

    companion object {
        private const val TAG = "HealthServicesManager"
    }

    private val healthServicesClient = HealthServices.getClient(context)
    private val passiveMonitoringClient = healthServicesClient.passiveMonitoringClient

    private val _stepsFlow = MutableStateFlow(0.0)
    val stepsFlow: StateFlow<Double> = _stepsFlow

    private val _heartRateFlow = MutableStateFlow(0.0)
    val heartRateFlow: StateFlow<Double> = _heartRateFlow

    private val _caloriesFlow = MutableStateFlow(0.0)
    val caloriesFlow: StateFlow<Double> = _caloriesFlow

    private val _distanceFlow = MutableStateFlow(0.0)
    val distanceFlow: StateFlow<Double> = _distanceFlow

    private val _floorsFlow = MutableStateFlow(0.0)
    val floorsFlow: StateFlow<Double> = _floorsFlow

    /**
     * Called when the watch reports the user fell asleep (true) or stopped sleeping (false),
     * with the time the state changed. That time may be in the past.
     */
    @Volatile
    var onSleepStateChanged: ((asleep: Boolean, changedAtMillis: Long) -> Unit)? = null

    private val scope = CoroutineScope(Dispatchers.Default)
    private val passiveListenerCallback = object : PassiveListenerCallback {
        override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
            handlePassiveData(dataPoints)
        }

        override fun onUserActivityInfoReceived(info: UserActivityInfo) {
            val asleep = info.userActivityState == UserActivityState.USER_ACTIVITY_ASLEEP
            if (!asleep && info.userActivityState == UserActivityState.USER_ACTIVITY_UNKNOWN) return
            Log.d(TAG, "User activity: ${info.userActivityState} since ${info.stateChangeTime}")
            onSleepStateChanged?.invoke(asleep, info.stateChangeTime.toEpochMilli())
        }

        override fun onRegistrationFailed(throwable: Throwable) {
            Log.e(TAG, "Passive health listener registration failed", throwable)
        }
    }

    /**
     * Start monitoring health data
     */
    fun startMonitoring() {
        scope.launch {
            try {
                val config = PassiveListenerConfig.builder().setDataTypes(
                    setOf(
                        DataType.STEPS_DAILY,
                        DataType.HEART_RATE_BPM,
                        DataType.CALORIES_DAILY,
                        DataType.DISTANCE_DAILY,
                        DataType.FLOORS_DAILY
                    )
                )
                    // Sleep detection: Health Services reports asleep/awake transitions.
                    .setShouldUserActivityInfoBeRequested(true)
                    .build()

                passiveMonitoringClient.setPassiveListenerCallback(
                    config,
                    passiveListenerCallback
                )

                Log.d(TAG, "Started monitoring health data")
            } catch (e: Exception) {
                Log.e(TAG, "Error starting health monitoring", e)
            }
        }
    }

    /**
     * Stop monitoring health data
     */
    fun stopMonitoring() {
        scope.launch {
            try {
                passiveMonitoringClient.clearPassiveListenerCallbackAsync()
                Log.d(TAG, "Stopped monitoring health data")
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping health monitoring", e)
            }
        }
    }

    /**
     * Get current daily stats from the latest passive samples.
     */
    fun getDailyStats(): DailyHealthStats {
        return DailyHealthStats(
            steps = _stepsFlow.value,
            calories = _caloriesFlow.value,
            distance = _distanceFlow.value
        )
    }

    private fun handlePassiveData(dataPoints: DataPointContainer) {
        dataPoints.getData(DataType.STEPS_DAILY).forEach { dataPoint ->
            val steps = dataPoint.value.toDouble()
            _stepsFlow.value = steps
            Log.d(TAG, "Steps: $steps")
        }

        dataPoints.getData(DataType.HEART_RATE_BPM).forEach { dataPoint ->
            val hr = dataPoint.value.toDouble()
            _heartRateFlow.value = hr
            Log.d(TAG, "Heart Rate: $hr bpm")
        }

        dataPoints.getData(DataType.CALORIES_DAILY).forEach { dataPoint ->
            val calories = dataPoint.value.toDouble()
            _caloriesFlow.value = calories
            Log.d(TAG, "Calories: $calories kcal")
        }

        dataPoints.getData(DataType.DISTANCE_DAILY).forEach { dataPoint ->
            val distance = dataPoint.value.toDouble()
            _distanceFlow.value = distance
            Log.d(TAG, "Distance: $distance meters")
        }

        dataPoints.getData(DataType.FLOORS_DAILY).forEach { dataPoint ->
            val floors = dataPoint.value.toDouble()
            _floorsFlow.value = floors
            Log.d(TAG, "Floors: $floors")
        }
    }
}

/**
 * Daily health statistics
 */
data class DailyHealthStats(
    val steps: Double = 0.0,
    val calories: Double = 0.0,
    val distance: Double = 0.0,
    val timestamp: Long = System.currentTimeMillis()
)
