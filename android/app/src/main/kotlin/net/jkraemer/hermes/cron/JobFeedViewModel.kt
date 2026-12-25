package net.jkraemer.hermes.cron

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mikepenz.markdown.model.State
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import net.jkraemer.hermes.chat.ParsedMarkdown
import net.jkraemer.hermes.core.cron.CronApi
import net.jkraemer.hermes.core.cron.CronRun
import net.jkraemer.hermes.core.cron.FeedStart
import net.jkraemer.hermes.core.cron.ShownRun
import net.jkraemer.hermes.core.cron.feedEntries
import net.jkraemer.hermes.core.cron.feedStart
import net.jkraemer.hermes.settings.DraftKey
import net.jkraemer.hermes.settings.DraftStore
import net.jkraemer.hermes.settings.SeenStore

/**
 * [entries] are the runs that reported something, oldest first. [loading] while the runs and their replies are
 * being read; [failed] when the runs could not be.
 */
data class JobFeedState(val entries: List<ShownRun> = emptyList(), val loading: Boolean = true, val failed: Boolean = false)

/**
 * The feed of one cron job: what each of its runs reported. It loads when created; entries appear as their replies
 * arrive, a few read at a time, newest first; the job is marked seen up to the newest one shown. A reply typed but not
 * sent is kept in [drafts] as the job's. [start] is where the feed opens, decided from how far the job was seen when
 * the feed was created.
 */
class JobFeedViewModel(
    private val source: CronSource,
    private val jobId: String,
    private val seen: SeenStore,
    private val drafts: DraftStore,
) : ViewModel() {
    private val _state = MutableStateFlow(JobFeedState())
    val state: StateFlow<JobFeedState> = _state.asStateFlow()

    private val markdown = ParsedMarkdown(viewModelScope)

    /** The job's unsent reply as stored now, for a composer to start with; a feed shown again may get a new composer. */
    val draft: String get() = drafts.draft(DraftKey.JobReply(jobId))

    /** Keeps what the composer holds as the job's reply draft. */
    fun draftChanged(text: String) = drafts.save(DraftKey.JobReply(jobId), text)

    /** Each entry's parsed reply, by its text. */
    val parsedReplies: StateFlow<Map<String, State.Success>> = markdown.parsed

    /** The replies read so far, by session id, kept across refreshes; a run without one is asked again. */
    private val replies = mutableMapOf<String, String>()

    /** The runs whose reply has been asked for, whether or not they had one. */
    private val asked = mutableSetOf<String>()

    /** How far the job was seen before this feed, which marks it seen as it shows its runs. */
    private val seenBefore = seen.jobSeenUntil(jobId) ?: seen.baseline

    private val _start = MutableStateFlow<FeedStart>(FeedStart.Pending)

    /** Where the feed opens: pending until known, and at its end once the screen has been taken to the start. */
    val start: StateFlow<FeedStart> = _start.asStateFlow()
    private var load: Job? = null

    /** Whether the screen has been shown; it loads when created, so only later showings load again. */
    private var shownBefore = false

    init {
        refresh()
    }

    /** The screen has been taken to [start]; a screen composed again, as after a run's chat, stays where it is. */
    fun startShown() {
        _start.value = FeedStart.AtEnd
    }

    /** Reads the job's runs again, and the replies of those not read before. */
    fun refresh() = load(quietly = false)

    /**
     * The screen is shown, after it was left for something else. The first time, the feed is loading already;
     * later, its runs are read again quietly: what it shows stays, and only new runs' replies are read.
     */
    fun shown() {
        if (shownBefore) load(quietly = true) else shownBefore = true
    }

    /** A quiet load shows no progress and, when the runs cannot be read, keeps showing what it has. */
    private fun load(quietly: Boolean) {
        load?.cancel()
        load = viewModelScope.launch {
            if (!quietly) _state.update { it.copy(loading = true, failed = false) }
            val runs = try {
                source.runs(jobId, CronApi.MAX_RUNS).runs
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { if (quietly) it else it.copy(loading = false, failed = true) }
                return@launch
            }
            show(runs)
            val reading = Semaphore(PARALLEL_REPLIES)
            coroutineScope {
                for (run in runs) {
                    if (run.archived || run.running || run.sessionId in replies) continue
                    launch {
                        val reply = reading.withPermit { replyOf(run) }
                        asked += run.sessionId
                        if (reply != null) replies[run.sessionId] = reply
                        show(runs)
                    }
                }
            }
            _state.update { it.copy(loading = false) }
        }
    }

    /** The run's reply; null when it has none or it could not be read, which leaves the run out. */
    private suspend fun replyOf(run: CronRun): String? = try {
        source.finalReply(run)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun show(runs: List<CronRun>) {
        val entries = feedEntries(runs, replies)
        entries.forEach { markdown.parse(it.reply) }
        _state.update { it.copy(entries = entries) }
        if (_start.value == FeedStart.Pending) _start.value = feedStart(runs, (asked - replies.keys).associateWith { null } + replies, seenBefore)
        entries.lastOrNull()?.let { seen.markJobSeen(jobId, it.time) }
    }

    private companion object {
        /** How many replies are read at once. */
        const val PARALLEL_REPLIES = 4
    }
}
