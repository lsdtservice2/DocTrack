package com.logisparktech.doctrack.core.notification

import com.logisparktech.doctrack.core.common.DateProvider
import com.logisparktech.doctrack.core.localization.stringsFor
import com.logisparktech.doctrack.domain.model.AppSettings
import com.logisparktech.doctrack.domain.model.Document
import com.logisparktech.doctrack.domain.model.Reminder
import com.logisparktech.doctrack.domain.repository.DocumentRepository
import com.logisparktech.doctrack.domain.repository.ReminderRepository
import com.logisparktech.doctrack.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps OS-scheduled notifications in sync with the database. Any change to documents,
 * reminders or settings (add, edit, delete, renew, language, reminder time) triggers a full,
 * idempotent re-plan: everything previously scheduled is replaced, so duplicates cannot occur.
 *
 * While [serverManaged] is true (signed in), the server pushes the expiry reminders instead and
 * nothing is scheduled on the device; [upcoming] then lists what the server will send: the
 * account's reminder days for every document with an expiry date that is not being renewed.
 */
class ReminderSyncService(
    private val documents: DocumentRepository,
    private val reminders: ReminderRepository,
    private val settings: SettingsRepository,
    private val scheduler: NotificationScheduler,
    private val dateProvider: DateProvider,
    private val serverManaged: Flow<Boolean> = flowOf(false),
) {
    private val mutex = Mutex()
    private var observeJob: Job? = null

    /** Reminders that are still in the future, for the Notifications screen. */
    fun upcoming(): Flow<List<PlannedReminder>> =
        combine(
            documents.observeDocuments(),
            reminders.observeAll(),
            settings.settings,
            serverManaged,
            dateProvider.todayFlow(),
        ) { docs, rems, s, server, _ ->
            val effective = if (server) accountReminders(docs, s) else rems
            ReminderPlanner.plan(docs, effective, s, dateProvider.nowMillis(), dateProvider.timeZone())
        }

    @OptIn(FlowPreview::class)
    fun start(scope: CoroutineScope) {
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            combine(documents.observeDocuments(), reminders.observeAll(), settings.settings, serverManaged) { _, _, _, _ -> }
                .debounce(500)
                .collect { runCatching { resync() } }
        }
    }

    suspend fun resync() = mutex.withLock {
        if (serverManaged.first()) {
            scheduler.replaceAll(emptyList())
            return@withLock
        }
        val s = settings.current()
        val strings = stringsFor(s.language)
        val planned = ReminderPlanner.plan(
            documents.observeDocuments().first(),
            reminders.observeAll().first(),
            s,
            dateProvider.nowMillis(),
            dateProvider.timeZone(),
        ).take(scheduler.maxPending)
        scheduler.replaceAll(
            planned.map {
                ScheduledNotification(
                    id = it.id,
                    documentId = it.documentId,
                    triggerAtMillis = it.triggerAtMillis,
                    title = strings.notificationTitle(it.documentName),
                    body = strings.notificationBody(it.documentName, it.daysBefore),
                )
            }
        )
    }

    /** The reminders the server sends: the account's days for each document, none while it is being renewed. */
    private fun accountReminders(docs: List<Document>, s: AppSettings): List<Reminder> {
        val days = AccountReminderSettings.serverReminderDays(s.defaultReminderDays)
        return docs.filter { it.expiryDate != null && !it.renewalInProgress }
            .flatMap { doc -> days.map { Reminder(id = 0, documentId = doc.id, daysBefore = it, enabled = true) } }
    }
}
