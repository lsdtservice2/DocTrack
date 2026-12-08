package com.logisparktech.doctrack.core.notification

import com.logisparktech.doctrack.core.common.DateProvider
import com.logisparktech.doctrack.core.push.retryable
import com.logisparktech.doctrack.data.remote.DocTrackApi
import com.logisparktech.doctrack.data.remote.NotificationSettingsDto
import com.logisparktech.doctrack.data.remote.UpdateNotificationSettingsRequest
import com.logisparktech.doctrack.data.sync.SessionRepository
import com.logisparktech.doctrack.domain.model.AppSettings
import com.logisparktech.doctrack.domain.repository.SettingsRepository
import com.logisparktech.doctrack.data.remote.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * While signed in, the server sends the expiry reminders (FCM pushes) and the phone schedules none
 * of its own, so they never arrive twice. The account's schedule lives in /notifications/settings:
 * this keeps it equal to the app's "Default reminders" and "Reminder time" settings, plus the
 * device's time zone.
 *
 * On sign-in (and at each app start while signed in) the server's saved settings win, so every
 * device of the account shows the same schedule; if the account still has the server defaults,
 * this device's settings are sent instead. After that, every change made in Settings is sent.
 */
class AccountReminderSettings(
    private val api: DocTrackApi,
    private val session: SessionRepository,
    private val settings: SettingsRepository,
    private val dateProvider: DateProvider,
) {
    /** True while the server is in charge of expiry reminders. */
    val serverManaged: Flow<Boolean> = session.state.map { it.isSignedIn }.distinctUntilChanged()

    @OptIn(FlowPreview::class)
    fun start(scope: CoroutineScope) {
        scope.launch {
            session.state.map { s -> s.account?.userId?.takeIf { s.isSignedIn } }
                .distinctUntilChanged()
                .collectLatest { userId ->
                    if (userId == null) return@collectLatest
                    untilDone { pull() }
                    settings.settings
                        .map { it.toSchedule() }
                        .distinctUntilChanged()
                        .drop(1) // the value pull() just matched
                        .debounce(1_000)
                        .collectLatest { untilDone { push(it) } }
                }
        }
    }

    /** Adopts the account's saved schedule, or uploads this device's one if the account has none yet. */
    suspend fun pull(): Boolean? = retryable {
        val remote = api.notificationSettings()
        if (remote.isDefault) {
            push(settings.current().toSchedule())
        } else {
            settings.update { it.withSchedule(remote) }
            // Keep the account's time zone equal to this device's.
            if (remote.timezone != zone()) {
                api.updateNotificationSettings(UpdateNotificationSettingsRequest(timezone = zone()))
            }
        }
    }

    private suspend fun push(schedule: Schedule): Boolean? = retryable {
        api.updateNotificationSettings(
            UpdateNotificationSettingsRequest(
                enabled = schedule.days.isNotEmpty(),
                // The server needs 1 to 10 days; with none, reminders are off and the list is kept.
                reminderDays = schedule.days.takeIf { it.isNotEmpty() },
                reminderHour = schedule.hour,
                timezone = zone(),
            )
        )
    }

    enum class TestResult { SENT, NO_DEVICES, FAILED }

    /** Asks the server to push a test notification to every device of the account. */
    suspend fun sendTest(): TestResult = try {
        if (api.sendTestNotification() > 0) TestResult.SENT else TestResult.FAILED
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiException.Http) {
        if (e.status == 404) TestResult.NO_DEVICES else TestResult.FAILED
    } catch (e: Exception) {
        TestResult.FAILED
    }

    private fun zone(): String = dateProvider.timeZone().id

    private suspend fun untilDone(block: suspend () -> Boolean?) {
        var wait = 30.seconds
        while (block() == null) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(30.minutes)
        }
    }

    private data class Schedule(val days: List<Int>, val hour: Int)

    private fun AppSettings.toSchedule() = Schedule(serverReminderDays(defaultReminderDays), reminderHour.coerceIn(0, 23))

    private fun AppSettings.withSchedule(remote: NotificationSettingsDto) = copy(
        defaultReminderDays = if (remote.enabled) serverReminderDays(remote.reminderDays) else emptyList(),
        reminderHour = remote.reminderHour.coerceIn(0, 23),
    )

    companion object {
        /** The server keeps at most this many reminder days per account. */
        const val MAX_DAYS = 10

        /** The days the server accepts: 0..365, no duplicates, largest first, at most [MAX_DAYS]. */
        fun serverReminderDays(days: List<Int>): List<Int> =
            days.filter { it in 0..AppSettings.MAX_REMINDER_DAYS }.distinct().sortedDescending().take(MAX_DAYS)
    }
}
