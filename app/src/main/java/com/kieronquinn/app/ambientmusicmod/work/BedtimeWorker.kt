package com.kieronquinn.app.ambientmusicmod.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.kieronquinn.app.ambientmusicmod.repositories.BedtimeRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class BedtimeWorker(
    context: Context, workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams), KoinComponent {

    private val bedtimeRepository by inject<BedtimeRepository>()

    override suspend fun doWork(): Result {
        return try {
            bedtimeRepository.checkTimeAndSyncWorkers()
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }

}