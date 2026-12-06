package com.fr.colorostools.ui.compose.pages

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fr.colorostools.R
import com.fr.colorostools.ui.compose.FunctionPageData
import com.fr.colorostools.ui.compose.ScopeRoute
import com.fr.colorostools.ui.compose.components.ScopeScreen
import com.fr.colorostools.ui.compose.components.material.MaterialPageScaffold
import com.fr.colorostools.ui.compose.components.material.MaterialTextField
import com.fr.colorostools.ui.compose.pageTitle
import com.fr.colorostools.ui.compose.scopes.ScopePageRegistry
import com.fr.colorostools.utils.OtherPrefs
import com.fr.colorostools.utils.PrefState
import com.fr.colorostools.utils.SettingsPrefs
import com.fr.colorostools.utils.getString
import com.fr.colorostools.utils.putString

/** 最近搜索历史的存放位置：只在本机 prefs 里，不参与 hook 侧读取。 */
private const val SearchHistoryPrefs = OtherPrefs
private const val SearchHistoryKey = "search_history"
private const val SearchHistoryLimit = 8

/** 读取最近搜索历史：按写入顺序保存，越靠前越新。 */
private fun readSearchHistory(context: Context): List<String> =
    context.getString(SearchHistoryPrefs, SearchHistoryKey)
        .split('\n')
        .filter { it.isNotBlank() }
        .distinct()
        .take(SearchHistoryLimit)

/** 写回最近搜索历史（去重、截断后整串覆盖）。 */
private fun writeSearchHistory(context: Context, terms: List<String>) {
    context.putString(
        SearchHistoryPrefs,
        SearchHistoryKey,
        terms.filter { it.isNotBlank() }.distinct().take(SearchHistoryLimit).joinToString("\n"),
    )
}

/**
 * 搜索页：一级标签页（替代原日志占位页）。
 *
 * 索引与功能树同一份预取快照（[FunctionPageData]），进页面即有结果可搜；
 * 输入为空时展示最近搜索历史（点击即填入），命中结果点击后跳转目标页或本页定位。
 *
 * 搜索框固定在列表之外，列表只在输入/索引变化时用 `key` 重建：
 * `ScopeScreen` 的列表内容 lambda 会因捕获稳定快照而被 Compose 跳过重组，
 * 症状是索引明明有 79 条、输入后却仍显示首次组合时的“正在构建搜索索引”。
 */
@Composable
fun SearchPage(isCurrentPage: Boolean, onOpen: (ScopeRoute) -> Unit) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var history by remember(context) { mutableStateOf(readSearchHistory(context)) }

    // 切到搜索页即聚焦输入框并拉起输入法：分页器会预组合相邻页面，
    // 因此焦点只在「本页是当前标签」时请求，否则启动即弹输入法。
    val searchFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage) {
            keyboardController?.hide()
            return@LaunchedEffect
        }
        // 等首帧布局完成（focus 节点挂载）后再请求焦点：节点未挂载时 requestFocus 会抛未初始化。
        // 两次都失败也不阻塞页面，用户点击输入框即可聚焦。
        withFrameNanos { }
        var focused = false
        for (attempt in 0..1) {
            if (runCatching { searchFocusRequester.requestFocus() }.isSuccess) {
                focused = true
                break
            }
            withFrameNanos { }
        }
        if (focused) {
            // 焦点建立后输入法连接还要一帧，立即 show 在部分 ROM 上会被忽略
            withFrameNanos { }
            keyboardController?.show()
        }
    }

    // 索引与功能树同一份预取快照，进搜索页即有结果，不再现场构建
    val snapshot by FunctionPageData.snapshot.collectAsStateWithLifecycle()
    val entries = snapshot?.searchEntries.orEmpty()
    // 图标预热尺寸必须与功能树读取时一致（AppIconCache 的键含 size，不一致会白热一份）
    val iconSize = with(LocalDensity.current) { 48.dp.roundToPx() }
    LaunchedEffect(context, iconSize) {
        FunctionPageData.revalidate(context, iconSize)
        // 首帧兜底：启动预取未完成时在这里等一次，避免搜索页停在“正在构建搜索索引”
        FunctionPageData.ensure(context)
    }

    val recordHistory: (String) -> Unit = { term ->
        if (term.isNotBlank()) {
            val next = listOf(term) + history.filterNot { it == term }
            history = next.take(SearchHistoryLimit)
            writeSearchHistory(context, history)
        }
    }

    MaterialPageScaffold(title = stringResource(R.string.menu_search)) { padding ->
        val settings = remember { PrefState.of(context, SettingsPrefs) }
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // 搜索框固定在列表之外，输入时只重建列表，输入法连接不被打断
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                MaterialTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.menu_search)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { recordHistory(query) }),
                    focusRequester = searchFocusRequester,
                    leadingContent = {
                        Icon(
                            painterResource(R.drawable.ic_baseline_search_24),
                            contentDescription = null,
                        )
                    },
                    trailingContent = if (query.isNotEmpty()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    painterResource(R.drawable.ic_baseline_close_24),
                                    contentDescription = stringResource(R.string.clear),
                                )
                            }
                        }
                    } else {
                        null
                    },
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                // 字符串在组合作用域内先取一次：ScopeScreen 的 content lambda 不是 @Composable，
                // 不能在里面调用 stringResource。
                val searchIndexLoadingText = stringResource(R.string.search_index_loading)
                val searchNoResultsText = stringResource(R.string.search_no_results)
                val historyTitleText = stringResource(R.string.search_history)
                val historyClearText = stringResource(R.string.search_history_clear)
                val emptyHintText = stringResource(R.string.search_empty_hint)
                key(query, entries.size) {
                    ScopeScreen(state = settings, modifier = Modifier.fillMaxSize()) {
                        // 列表内容可能复用首次组合的 lambda：这里不捕获函数体变量，
                        // 而是读 StateFlow / MutableState 的当前值，旧 lambda 也能拿到最新索引与输入。
                        val snapshotNow = FunctionPageData.snapshot.value
                        val entriesNow = snapshotNow?.searchEntries.orEmpty()
                        val queryNow = query
                        val q = queryNow.trim()
                        val filteredNow = if (q.isEmpty()) emptyList() else entriesNow.filter { entry ->
                            entry.item.key.contains(q, ignoreCase = true) ||
                                entry.item.title?.contains(q, ignoreCase = true) == true ||
                                entry.item.summary?.contains(q, ignoreCase = true) == true ||
                                entry.pageTitle.contains(q, ignoreCase = true)
                        }
                        val historyNow = history
                        if (queryNow.isBlank()) {
                            if (historyNow.isNotEmpty()) {
                                category(historyTitleText)
                                historyNow.forEach { term ->
                                    click(
                                        title = term,
                                        trailing = {
                                            IconButton(
                                                onClick = {
                                                    history = history.filterNot { it == term }
                                                    writeSearchHistory(context, history)
                                                },
                                            ) {
                                                Icon(
                                                    painterResource(R.drawable.ic_baseline_close_24),
                                                    contentDescription = stringResource(R.string.clear),
                                                )
                                            }
                                        },
                                        onClick = { query = term },
                                    )
                                }
                                click(
                                    title = historyClearText,
                                    onClick = {
                                        history = emptyList()
                                        writeSearchHistory(context, history)
                                    },
                                )
                            } else {
                                click(title = emptyHintText)
                            }
                        } else {
                            if (entriesNow.isEmpty()) {
                                click(title = searchIndexLoadingText)
                            }
                            if (entriesNow.isNotEmpty() && filteredNow.isEmpty()) {
                                click(title = searchNoResultsText)
                            }
                            filteredNow.forEach { entry ->
                                click(
                                    title = entry.item.title ?: entry.item.key,
                                    summary = buildString {
                                        if (!entry.item.summary.isNullOrBlank()) {
                                            append(entry.item.summary)
                                            append('\n')
                                        }
                                        append(entry.pageTitle)
                                    },
                                    trailing = {
                                        Icon(
                                            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                            contentDescription = null,
                                        )
                                    },
                                    onClick = {
                                        recordHistory(entry.item.title ?: entry.item.key)
                                        // page DSL 命中 → 跳目标页；普通偏好命中 → 本页滚动定位
                                        val targetSpec = entry.item.pageTarget
                                            ?.let { ScopePageRegistry.pageTargetMap[it] }
                                            ?.let { ScopePageRegistry[it] }
                                        if (targetSpec != null) {
                                            onOpen(
                                                ScopeRoute(
                                                    targetSpec.pageKey,
                                                    pageTitle(context, targetSpec),
                                                ),
                                            )
                                        } else {
                                            onOpen(
                                                ScopeRoute(
                                                    entry.pageKey,
                                                    entry.pageTitle,
                                                    entry.item.key,
                                                    entry.item.slot,
                                                ),
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}