package com.wearosios.companion.health

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.health.services.client.HealthServices
import androidx.health.services.client.PassiveListenerCallback
import androidx.health.services.client.data.DataPointContainer
import androidx.health.services.client.data.DataType
import androidx.health.services.client.data.PassiveListenerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Manages health data from WearOS Health Services
 */
class HealthServicesManager(private val context: Context) {

    companion object {
        private const val TAG = "HealthServicesManager"
    }

    private val healthServicesClient = HealthServices.getClient(context)
    private val passiveMonitoringClient = healthServicesClient.passiveMonitoringClient

    private val _stepsFlow = MutableStateFlow(DailyReading())
    val stepsFlow: StateFlow<DailyReading> = _stepsFlow

    private val _heartRateFlow = MutableStateFlow(HeartRateReading())
    val heartRateFlow: StateFlow<HeartRateReading> = _heartRateFlow

    private val _caloriesFlow = MutableStateFlow(DailyReading())
    val caloriesFlow: StateFlow<DailyReading> = _caloriesFlow

    private val _distanceFlow = MutableStateFlow(DailyReading())
    val distanceFlow: StateFlow<DailyReading> = _distanceFlow

    private val scope = CoroutineScope(Dispatchers.Default)
    private val passiveListenerCallback = object : PassiveListenerCallback {
        override fun onNewDataPointsReceived(dataPoints: DataPointContainer) {
            handlePassiveData(dataPoints)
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
                        DataType.DISTANCE_DAILY
                    )
                ).build()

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
            steps = _stepsFlow.value.value,
            calories = _caloriesFlow.value.value,
            distance = _distanceFlow.value.value
        )
    }

    private fun handlePassiveData(dataPoints: DataPointContainer) {
        // Samples are stamped relative to boot and can be delivered in late batches.
        val bootInstant = Instant.ofEpochMilli(System.currentTimeMillis() - SystemClock.elapsedRealtime())

        dataPoints.getData(DataType.STEPS_DAILY).forEach { dataPoint ->
            val steps = dataPoint.value.toDouble()
            _stepsFlow.value = DailyReading(steps, localDay(dataPoint.getEndInstant(bootInstant)))
            Log.d(TAG, "Steps: $steps")
        }

        dataPoints.getData(DataType.HEART_RATE_BPM).forEach { dataPoint ->
            val hr = dataPoint.value.toDouble()
            _heartRateFlow.value = HeartRateReading(hr, dataPoint.getTimeInstant(bootInstant).toEpochMilli())
            Log.d(TAG, "Heart Rate: $hr bpm")
        }

        dataPoints.getData(DataType.CALORIES_DAILY).forEach { dataPoint ->
            val calories = dataPoint.value.toDouble()
            _caloriesFlow.value = DailyReading(calories, localDay(dataPoint.getEndInstant(bootInstant)))
            Log.d(TAG, "Calories: $calories kcal")
        }

        dataPoints.getData(DataType.DISTANCE_DAILY).forEach { dataPoint ->
            val distance = dataPoint.value.toDouble()
            _distanceFlow.value = DailyReading(distance, localDay(dataPoint.getEndInstant(bootInstant)))
            Log.d(TAG, "Distance: $distance meters")
        }
    }

    private fun localDay(instant: Instant): LocalDate = instant.atZone(ZoneId.systemDefault()).toLocalDate()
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
