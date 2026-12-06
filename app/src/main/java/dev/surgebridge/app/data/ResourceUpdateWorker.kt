package dev.surgebridge.app.data

import android.content.Context
import androidx.work.*
import dev.surgebridge.core.*
import java.util.concurrent.TimeUnit

/** Updates stored snapshots only. A running VPN keeps its validated snapshot until reconnect. */
class ResourceUpdateWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val store = ProfileStore(applicationContext)
        return try {
            store.list().forEach { current ->
                val parsed = ProfileParser().parse(current.text, current.name)
                val interval = parsed.profile.groups.mapNotNull { it.options["update-interval"]?.toDoubleOrNull() }
                    .minOrNull()?.coerceAtLeast(900.0) ?: 86400.0
                val remote = current.resources.filterKeys { it.startsWith("https://") }
                if (remote.isEmpty() || remote.values.all { System.currentTimeMillis() - it.fetchedAt < interval * 1000 }) return@forEach
                val repository = ResourceRepository(current.resources, refresh = true)
                val expanded = ProfileExpander().expand(parsed, repository)
                val overrides = current.overrides.withAvailableTargets(expanded.profile.globalProxyTargets())
                if (repository.failures.isEmpty() && !expanded.hasErrors && ProfileCompiler().compile(expanded.profile, overrides).canActivate) {
                    store.compareAndSave(current, current.copy(resources = repository.cache.toMap(), updatedAt = System.currentTimeMillis()))
                }
            }
            Result.success()
        } catch (_: Exception) { Result.retry() }
    }
    companion object {
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<ResourceUpdateWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("resource-refresh", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
