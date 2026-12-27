package com.clipdown.app.ui.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.clipdown.downloader.DownloadController
import com.clipdown.downloader.DownloadService
import com.clipdown.parser.core.ParserEngine
import com.clipdown.parser.model.ParseException
import com.clipdown.parser.model.PostKind
import com.clipdown.parser.model.ProfilePost
import com.clipdown.parser.model.ProfileResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** 单个主页标签页的内容状态 */
sealed interface ProfileUiState {
    data object Idle : ProfileUiState

    data class Loading(val url: String) : ProfileUiState

    data class Loaded(
        val result: ProfileResult,
        /** 已勾选的笔记 id，默认全选便于用户全页面直接一键下载 */
        val selected: Set<String> = result.posts.map { it.id }.toSet(),
        /** 类型筛选：null = 全部；PostKind.IMAGE 同时匹配单图与图集（PostKind.ALBUM） */
        val filter: PostKind? = null,
        /** 批量下载进行中的进度文案 */
        val progress: String? = null,
        /** 已加载的页数（"加载更多"时 +1 重新拉取并合并） */
        val pageCount: Int = 1,
        /** 正在加载下一页 */
        val loadingMore: Boolean = false,
        /** 翻页过程中的临时提示（如"没有更多了"） */
        val hint: String? = null
    ) : ProfileUiState {
        /** 当前筛选下可见的笔记 */
        val visible: List<ProfilePost>
            get() = when (filter) {
                null -> result.posts
                PostKind.IMAGE -> result.posts.filter { it.kind == PostKind.IMAGE || it.kind == PostKind.ALBUM }
                else -> result.posts.filter { it.kind == filter }
            }
    }

    data class Failed(val url: String, val message: String) : ProfileUiState
}

/** 一个「主页标签页」 */
data class ProfileSession(
    val url: String,
    val state: ProfileUiState,
    /** 标签上显示的名字（解析成功后取博主昵称） */
    val title: String
)

/**
 * 主页功能的进程级状态中心（多标签）。
 *
 * - 持久化读写全量下沉至串行 IO 调度器并走原子临时文件替换，零主线程磁盘阻塞；
 * - 异步操作（loadMore / downloadSelected）均锁定发起标签 url，切标签绝不串改其他标签，
 *   并在 finally 中安全复位加载/进度状态，取消协程也不会永久卡死按钮。
 */
object ProfileCenter {

    /** 并发解析笔记数（太大会被平台限速） */
    private const val PARSE_CONCURRENCY = 2

    /** 最多同时保留的标签数（超出时关掉最旧的） */
    private const val MAX_SESSIONS = 8

    private const val PERSIST_FILE = "profile_sessions.json"

    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    var sessions: List<ProfileSession> by mutableStateOf(emptyList())
        private set

    var activeUrl: String? by mutableStateOf(null)
        private set

    val active: ProfileSession?
        get() = sessions.firstOrNull { it.url == activeUrl }

    val lastUrl: String? get() = sessions.lastOrNull()?.url

    @Serializable
    private data class PersistedSession(
        val url: String,
        val title: String,
        val result: ProfileResult,
        val selected: List<String> = emptyList(),
        val pageCount: Int = 1
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private var storeFile: File? = null

    fun install(context: android.content.Context) {
        storeFile = File(context.filesDir, PERSIST_FILE)
        restoreAsync()
    }

    private fun restoreAsync() {
        val f = storeFile ?: return
        ioScope.launch {
            if (!f.exists()) return@launch
            val restored = runCatching {
                val list = json.decodeFromString<List<PersistedSession>>(f.readText())
                list.takeLast(MAX_SESSIONS).map { p ->
                    ProfileSession(
                        url = p.url,
                        state = ProfileUiState.Loaded(p.result, p.selected.toSet(), pageCount = p.pageCount),
                        title = p.title.ifBlank { p.result.displayName }
                    )
                }
            }.getOrNull() ?: return@launch

            if (restored.isNotEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    if (sessions.isEmpty()) {
                        sessions = restored
                        activeUrl = restored.last().url
                    }
                }
            }
        }
    }

    private fun persistAsync() {
        val f = storeFile ?: return
        val snapshot = sessions.mapNotNull { s ->
            val st = s.state as? ProfileUiState.Loaded ?: return@mapNotNull null
            PersistedSession(s.url, s.title, st.result, st.selected.toList(), st.pageCount)
        }
        ioScope.launch {
            runCatching {
                val encoded = json.encodeToString(snapshot)
                val tmp = File(f.parentFile, "$PERSIST_FILE.tmp")
                tmp.writeText(encoded)
                if (!tmp.renameTo(f)) {
                    tmp.copyTo(f, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    // ────────────────────────── 标签管理 ──────────────────────────

    suspend fun open(url: String, force: Boolean = false) {
        val existing = sessions.firstOrNull { it.url == url }
        activeUrl = url
        if (existing != null && !force && existing.state !is ProfileUiState.Failed) return
        load(url)
    }

    fun switchTo(url: String) {
        if (sessions.any { it.url == url }) activeUrl = url
    }

    fun close(url: String) {
        val idx = sessions.indexOfFirst { it.url == url }
        if (idx < 0) return
        val next = sessions.toMutableList().also { it.removeAt(idx) }
        sessions = next
        if (activeUrl == url) {
            activeUrl = next.getOrNull(idx.coerceAtMost(next.size - 1))?.url
        }
        persistAsync()
    }

    fun closeAll() {
        sessions = emptyList()
        activeUrl = null
        persistAsync()
    }

    private fun upsert(url: String, build: (ProfileSession?) -> ProfileSession) {
        val list = sessions.toMutableList()
        val i = list.indexOfFirst { it.url == url }
        val updated = build(if (i >= 0) list[i] else null)
        if (i >= 0) list[i] = updated else list.add(updated)
        while (list.size > MAX_SESSIONS) {
            val victim = list.firstOrNull { it.url != activeUrl && it.url != url } ?: break
            list.remove(victim)
        }
        sessions = list
        persistAsync()
    }

    private fun titleOf(state: ProfileUiState): String = when (state) {
        is ProfileUiState.Loaded -> state.result.displayName
        is ProfileUiState.Loading -> "加载中…"
        is ProfileUiState.Failed -> "打开失败"
        else -> "新标签"
    }

    // ────────────────────────── 加载 ──────────────────────────

    suspend fun load(url: String) {
        upsert(url) { ProfileSession(url, ProfileUiState.Loading(url), "加载中…") }
        val r = withContext(Dispatchers.IO) { runCatching { ParserEngine.parseProfile(url) } }
        val state = if (r.isSuccess) {
            ProfileUiState.Loaded(r.getOrThrow())
        } else {
            val e = r.exceptionOrNull()
            ProfileUiState.Failed(url, (e as? ParseException)?.message ?: e?.message ?: "主页解析失败")
        }
        upsert(url) { ProfileSession(url, state, titleOf(state)) }
    }

    fun adopt(url: String, result: ProfileResult) {
        val state = ProfileUiState.Loaded(result)
        upsert(url) { ProfileSession(url, state, titleOf(state)) }
        activeUrl = url
    }

    fun injectDemo() {
        val demo = ProfileResult(
            platform = com.clipdown.parser.model.Platform.XIAOHONGSHU,
            resolverId = "demo",
            sourceUrl = "https://www.xiaohongshu.com/user/profile/demo",
            userId = "demo",
            nickname = "折纸",
            bio = "画点小樱，偶尔发发 cos，更新很慢",
            stats = com.clipdown.parser.model.ProfileStats(
                posts = 42, followers = 12000, following = 128, likes = 3456
            ),
            posts = (1..8).map { i ->
                ProfilePost(
                    id = "demo$i",
                    url = "https://www.xiaohongshu.com/explore/demo$i",
                    title = when (i % 3) {
                        0 -> "今天穿这套去约会怎么样？第 $i 篇"
                        1 -> "搬一下之前画过的小樱（$i）"
                        else -> "🇲🇴 澳门随拍 · 第 $i 篇"
                    },
                    kind = if (i % 3 == 0) PostKind.VIDEO else PostKind.ALBUM,
                    mediaCount = if (i % 3 == 0) null else i % 5 + 1
                )
            },
            warning = "这是演示数据（未联网解析），用于走查页面版式"
        )
        adopt(demo.sourceUrl, demo)
    }

    // ────────────────────────── 选择（按 URL 精确变更） ──────────────────────────

    private fun mutateByUrl(url: String, block: (ProfileUiState.Loaded) -> ProfileUiState.Loaded) {
        val session = sessions.firstOrNull { it.url == url } ?: return
        val cur = session.state as? ProfileUiState.Loaded ?: return
        val next = block(cur)
        upsert(url) { ProfileSession(url, next, titleOf(next)) }
    }

    private fun mutateActive(block: (ProfileUiState.Loaded) -> ProfileUiState.Loaded) {
        val url = activeUrl ?: return
        mutateByUrl(url, block)
    }

    fun toggle(id: String) = mutateActive { s ->
        s.copy(selected = if (id in s.selected) s.selected - id else s.selected + id)
    }

    fun setFilter(filter: PostKind?) = mutateActive { s -> s.copy(filter = filter) }

    fun selectAllVisible() = mutateActive { s -> s.copy(selected = s.selected + s.visible.map { it.id }) }

    fun clearSelection() = mutateActive { s -> s.copy(selected = emptySet()) }

    // ────────────────────────── 下载 ──────────────────────────

    suspend fun downloadSelected(context: android.content.Context) {
        val targetUrl = activeUrl ?: return
        val s = sessions.firstOrNull { it.url == targetUrl }?.state as? ProfileUiState.Loaded ?: return
        val targets = s.result.posts.filter { it.id in s.selected }
        if (targets.isEmpty()) return

        var done = 0
        var ok = 0
        var failed = 0
        var completedSummary: String? = null
        mutateByUrl(targetUrl) { it.copy(progress = "正在解析 0/${targets.size}") }

        try {
            targets.chunked(PARSE_CONCURRENCY).forEach { batch ->
                val batchResults = coroutineScope {
                    batch.map { post ->
                        async(Dispatchers.IO) {
                            val parsed = ParserEngine.parseSafe(post.url).getOrNull()
                            if (parsed != null && !parsed.isEmpty) {
                                DownloadController.enqueueAll(
                                    parsed.media,
                                    parsed.platform,
                                    parsed.title,
                                    post.url,
                                    parsed.coverUrl ?: post.cover
                                )
                                true
                            } else {
                                false
                            }
                        }
                    }.awaitAll()
                }
                batchResults.forEach { success ->
                    if (success) ok++ else failed++
                    done++
                }
                mutateByUrl(targetUrl) { it.copy(progress = "正在解析 $done/${targets.size}") }
            }

            if (ok > 0) {
                runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        DownloadService.intent(context, DownloadService.ACTION_RESUME)
                    )
                }
            }
            completedSummary = if (failed == 0) "已加入下载队列：$ok 篇" else "已加入 $ok 篇，$failed 篇解析失败"
        } finally {
            mutateByUrl(targetUrl) {
                it.copy(
                    progress = completedSummary,
                    selected = if (completedSummary != null) emptySet() else it.selected
                )
            }
        }
    }

    /** 下载单篇（详情面板用） */
    suspend fun downloadSingle(context: android.content.Context, post: ProfilePost) {
        val enqueued = withContext(Dispatchers.IO) {
            val parsed = ParserEngine.parseSafe(post.url).getOrNull()
            if (parsed != null && !parsed.isEmpty) {
                DownloadController.enqueueAll(
                    parsed.media,
                    parsed.platform,
                    parsed.title,
                    post.url,
                    parsed.coverUrl ?: post.cover
                )
                true
            } else {
                false
            }
        }
        if (enqueued) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    DownloadService.intent(context, DownloadService.ACTION_RESUME)
                )
            }
        }
    }

    fun clearProgress() = mutateActive { it.copy(progress = null) }

    // ────────────────────────── 加载更多（翻页） ──────────────────────────

    suspend fun loadMore() {
        val targetUrl = activeUrl ?: return
        val cur = sessions.firstOrNull { it.url == targetUrl }?.state as? ProfileUiState.Loaded ?: return
        if (cur.loadingMore) return
        val targetPage = cur.pageCount + 1

        mutateByUrl(targetUrl) { it.copy(loadingMore = true, hint = null) }
        var settled = false
        try {
            val r = withContext(Dispatchers.IO) { runCatching { ParserEngine.parseProfile(targetUrl, targetPage) } }
            val next = r.getOrNull()

            if (next == null) {
                val msg = r.exceptionOrNull()?.message ?: "加载更多失败"
                mutateByUrl(targetUrl) { it.copy(loadingMore = false, hint = "加载更多失败：$msg") }
                settled = true
                return
            }

            mutateByUrl(targetUrl) { latest ->
                val known = latest.result.posts.map { it.id }.toSet()
                val added = next.posts.filter { it.id !in known }
                val merged = latest.result.copy(posts = latest.result.posts + added, hasMore = next.hasMore)
                latest.copy(
                    result = merged,
                    loadingMore = false,
                    pageCount = if (added.isEmpty()) latest.pageCount else targetPage,
                    hint = if (added.isEmpty()) "没有更多了" else null
                )
            }
            settled = true
        } finally {
            if (!settled) {
                mutateByUrl(targetUrl) { it.copy(loadingMore = false) }
            }
        }
    }
}
