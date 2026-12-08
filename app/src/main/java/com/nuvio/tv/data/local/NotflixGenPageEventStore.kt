package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** GenPage-lite (S7.1): one play / My-List event in the local log. */
enum class NotflixGenPageEventKind { PLAY_START, PLAY_END, COMPLETED, MY_LIST_ADD, MY_LIST_REMOVE }

data class NotflixGenPageEvent(
    val kind: String,
    val key: String,
    /** "type:id", normalized (see [com.nuvio.tv.ui.screens.home.notflixTitleKey]). */
    val at: Long,
    val fraction: Float? = null,
    val durationMs: Long? = null
)

/**
 * GenPage-lite (S7.1): the local per-profile event log — play start, play
 * end (fraction watched + duration), My List add/remove. Same pattern as
 * [NotflixTasteDataStore]: one DataStore per profile via
 * [ProfileDataStoreFactory], a JSON list, bounded to the last 200 events
 * (the box has 2 GB RAM / 16 GB storage). Local only — nothing leaves the
 * device — and deleted with the profile
 * ([ProfileDataStoreFactory.clearProfile]).
 *
 * The WBC-lite scores (S7.2) derive from the durable watch-progress record,
 * not from this log: progress includes everything watched before this build
 * existed, which a forward-only log cannot. This store is the audit trail
 * for those transitions, going forward.
 */
@Singleton
class NotflixGenPageEventStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "notflix_genpage"
        internal const val MAX_EVENTS = 200
    }

    private val gson = Gson()
    private val eventsKey = stringPreferencesKey("genpage_events")
    private val eventListType = object : TypeToken<List<NotflixGenPageEvent>>() {}.type

    private fun parse(raw: String?): List<NotflixGenPageEvent> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { gson.fromJson<List<NotflixGenPageEvent>>(raw, eventListType) ?: emptyList() }
            .getOrDefault(emptyList())
    }

    suspend fun record(event: NotflixGenPageEvent, profileId: Int = profileManager.activeProfileId.value) {
        val store = factory.get(profileId, FEATURE)
        val current = parse(store.data.first()[eventsKey])
        val updated = (listOf(event) + current).take(MAX_EVENTS)
        store.edit { prefs -> prefs[eventsKey] = gson.toJson(updated) }
    }

    suspend fun eventsNow(profileId: Int = profileManager.activeProfileId.value): List<NotflixGenPageEvent> {
        return parse(factory.get(profileId, FEATURE).data.first()[eventsKey])
    }
}
