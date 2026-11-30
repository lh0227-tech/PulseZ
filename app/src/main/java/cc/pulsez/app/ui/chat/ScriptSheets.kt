package cc.pulsez.app.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import cc.pulsez.app.ui.components.PulsezPrimaryButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.pulsez.app.data.db.ScriptAiRoleMode
import cc.pulsez.app.data.db.ScriptRetrievalMode
import cc.pulsez.app.data.settings.Settings
import cc.pulsez.app.script.ProtagonistCandidate
import cc.pulsez.app.script.ScriptImportProgress
import cc.pulsez.app.script.ScriptProtagonistProber
import cc.pulsez.app.script.ScriptSectionMatchSource
import cc.pulsez.app.script.ScriptSplitter
import cc.pulsez.app.ui.settings.WindowTierCopy
import cc.pulsez.app.ui.theme.DarkSurfaceHigh
import cc.pulsez.app.ui.theme.LightSurfaceHigh
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 单聊专属剧本模式用户可见文案（全纯中文、零技术禁词、角色代词统一用 TA）。
 */
internal object ScriptCopy {
    const val MENU_ENTRY_TITLE = "剧本"
    const val MENU_BADGE_IMPORT = "导入"
    fun menuBadgeActive(currentOrdinal: Int, totalScenes: Int): String =
        "第 $currentOrdinal/$totalScenes 幕"

    const val IMPORT_TITLE = "导入剧本"
    const val REPLACE_TITLE = "替换当前剧本"
    const val IMPORT_DESCRIPTION =
        "选一份文档或直接粘贴正文，本地会自动按章节拆成一幕一幕；载入后还会打开创作模式，让 TA 跟着剧本慢慢演。"
    const val FORMAT_HINT =
        "支持 .txt、.md、.docx；如果是旧版 .doc，请先另存为 .docx 或 .txt，也可以直接粘贴正文。"
    const val PICK_FILE = "从手机里选文件"
    const val PICK_FILE_SUB = "支持 .txt / .md / .docx"
    const val PASTE_TEXT = "直接粘贴长文本"
    const val PASTE_TEXT_SUB = "自己填剧本题名，把正文贴进来"
    const val PARSING_HINT = "正在读取并整理章节……"
    const val IMPORT_CANCEL = "取消"
    fun importProgressText(sectionsParsed: Int, percent: Int?): String =
        if (percent != null) {
            "正在整理第 $sectionsParsed 幕（已读 $percent%）……"
        } else {
            "正在整理第 $sectionsParsed 幕……"
        }

    const val PROBE_LOADING = "正在为你找找故事里的主角……"
    fun probeQuestion(name: String): String = "你要扮演「$name」吗？"
    const val PROBE_RETRY = "不是，再帮我找找"
    const val PROBE_MANUAL = "我自己填"

    const val ROLE_CONFIG_TITLE = "角色分工与使用方式"
    const val AI_ROLE_LABEL = "TA 演谁"
    const val AI_ROLE_KEEP_SELF = "保持 TA 原来的人设"
    const val AI_ROLE_PLAY_CHARACTER = "演书里的指定角色"
    const val AI_ROLE_DIRECTOR = "当导演，演书里的所有人"
    const val AI_ROLE_NAME_LABEL = "TA 扮演的角色"
    const val AI_ROLE_NAME_PLACEHOLDER = "输入书里的角色名，如：沈策……"
    const val USER_ROLE_LABEL = "你演谁（选填）"
    const val USER_ROLE_PLACEHOLDER = "留空表示你自己进入故事……"
    const val USER_ROLE_SELF_HINT = "留空表示你自己进入故事。"
    const val RETRIEVAL_MODE_LABEL = "使用方式"
    const val RETRIEVAL_MODE_SCENE = "按幕演（不剧透后面）"
    const val RETRIEVAL_MODE_LIBRARY = "当资料库随查"
    const val MODE_LIBRARY_SHORT = "资料库"
    const val LIBRARY_AUTO_ADVANCE_HINT = "资料库模式下不会自动翻页，你仍可随时手动切幕。"
    const val SAVE_ROLE_NAMES = "保存角色设定"

    const val SEARCH_SECTION_PLACEHOLDER = "输入章节名或剧情里的词……"
    const val SEARCH_BUTTON = "搜索"
    const val SEARCH_CLEAR_CD = "清空查找"
    const val SEARCH_GUIDE_HINT = "输入章节名或剧情里的词，点「搜索」即可找出对应章节，点结果直接跳幕。"
    const val SEARCH_INCLUDE_FUTURE_TITLE = "同时查找未演到的后续章节（可能剧透）"
    const val SEARCH_SCOPE_SCENE_DEFAULT_HINT = "默认只查当前及之前已演到的部分。"
    const val SEARCH_SCOPE_LIBRARY_HINT = "当前为资料库模式，查找覆盖全本章节与正文。"
    const val SEARCH_LOADING_HINT = "正在查找……"
    const val SEARCH_SECTION_EMPTY = "没有找到相关内容，换个词试试。"
    const val SEARCH_SECTION_EMPTY_SCENE_HINT = "没有找到相关内容，换个词试试，或在上方开启查找后续章节。"
    fun searchMatchCountHint(count: Int): String = "找到 $count 处匹配，点击任意一条直接跳到该幕"
    const val MATCH_SOURCE_TITLE = "标题匹配"
    const val MATCH_SOURCE_CONTENT = "正文提及"
    const val MATCH_SOURCE_BOTH = "标题与正文"
    const val MANAGE_TAB_DIRECTORY = "目录与查找"
    const val MANAGE_TAB_SETTINGS = "角色与设定"
    fun jumpInputPlaceholder(totalScenes: Int): String = "输入幕号（1~$totalScenes）"
    const val JUMP_BUTTON = "跳到这幕"

    const val PASTE_SHEET_TITLE = "粘贴剧本正文"
    const val PASTE_TITLE_LABEL = "剧本题名（选填）"
    const val PASTE_TITLE_PLACEHOLDER = "不填会试着从开头自动认出书名"
    const val PASTE_BODY_LABEL = "剧本正文"
    const val PASTE_BODY_PLACEHOLDER = "把剧本、小说章节或世界观设定贴在这里……"
    const val PASTE_SUBMIT = "整理目录并预览"

    const val PREVIEW_TITLE = "剧本目录预览"
    const val PREVIEW_DESCRIPTION =
        "标为「总纲」的段落会一直带在前面，适合放世界观、人物设定和规则；其余段落会在演到那一幕或聊到相关内容时自然接上。"
    const val EXTRA_OUTLINE_LABEL = "补充总纲（选填）"
    const val EXTRA_OUTLINE_PLACEHOLDER = "想额外叮嘱 TA 始终记住的设定、关系或禁忌，可以写在这里……"
    const val OUTLINE_OVER_LIMIT_HINT =
        "总纲已超过 100,000 字上限，载入时会自动保留前 100,000 字作为常驻设定；其余内容仍会在聊到相关话题时自然翻出来。"
    const val OUTLINE_ADJUST_TIER = "调整记忆长度"
    const val PREVIEW_CANCEL = "取消"
    const val PREVIEW_CONFIRM = "载入剧本并开始演"

    const val MANAGE_TITLE = "剧本与章节"
    const val AUTO_ADVANCE_TITLE = "自动翻页（默认）"
    const val AUTO_ADVANCE_ON_DESC = "TA 演完当前这一幕后，会自动悄悄翻到下一幕。"
    const val AUTO_ADVANCE_OFF_DESC = "已切到手动翻页：由你决定什么时候切到下一幕。"
    const val MODE_AUTO_SHORT = "自动翻页"
    const val MODE_MANUAL_SHORT = "手动翻页"
    const val PREV_SCENE = "退回上一幕"
    const val NEXT_SCENE = "下一幕"
    const val EDIT_EXTRA_OUTLINE = "编辑补充总纲"
    const val SAVE_EXTRA_OUTLINE = "保存"
    const val CANCEL_EDIT_EXTRA = "先不改"
    const val CURRENT_SCENE_BADGE = "正在演"
    const val OUTLINE_ON_LABEL = "★ 总纲"
    const val OUTLINE_OFF_LABEL = "☆ 设为总纲"
    const val REIMPORT_SCRIPT = "重新导入剧本"
    const val DELETE_SCRIPT = "移除剧本"

    const val DELETE_DIALOG_TITLE = "移除这本剧本？"
    const val DELETE_DIALOG_BODY = "移除之后，TA 不会再按剧本推进，但之前已经聊过的消息和记住的事都会留着。"
    const val DELETE_DIALOG_CONFIRM = "移除"
    const val DELETE_DIALOG_CANCEL = "先不移除"

    fun outlineWarnHint(effectiveBudget: Int): String =
        if (effectiveBudget <= Settings.TIER_64K) {
            "常驻总纲内容较长，当前对话记忆长度选的是「${WindowTierCopy.shortLabel(effectiveBudget)}」，不改也能继续用；如果想让 TA 多记住一些近期对话细节，建议调高当前对话记忆长度。"
        } else {
            "常驻总纲已超过 50,000 字，内容较厚实；不调整也能正常载入，有需要时可以让当前对话记忆长度更充裕。"
        }

    fun allStaticCopyForTest(): List<Pair<String, String>> = listOf(
        "MENU_ENTRY_TITLE" to MENU_ENTRY_TITLE,
        "MENU_BADGE_IMPORT" to MENU_BADGE_IMPORT,
        "menuBadgeActive" to menuBadgeActive(1, 3),
        "IMPORT_TITLE" to IMPORT_TITLE,
        "REPLACE_TITLE" to REPLACE_TITLE,
        "IMPORT_DESCRIPTION" to IMPORT_DESCRIPTION,
        "FORMAT_HINT" to FORMAT_HINT,
        "PICK_FILE" to PICK_FILE,
        "PICK_FILE_SUB" to PICK_FILE_SUB,
        "PASTE_TEXT" to PASTE_TEXT,
        "PASTE_TEXT_SUB" to PASTE_TEXT_SUB,
        "PARSING_HINT" to PARSING_HINT,
        "IMPORT_CANCEL" to IMPORT_CANCEL,
        "importProgressText_pct" to importProgressText(12, 45),
        "importProgressText_nopct" to importProgressText(12, null),
        "PROBE_LOADING" to PROBE_LOADING,
        "probeQuestion" to probeQuestion("沈策"),
        "PROBE_RETRY" to PROBE_RETRY,
        "PROBE_MANUAL" to PROBE_MANUAL,
        "ROLE_CONFIG_TITLE" to ROLE_CONFIG_TITLE,
        "AI_ROLE_LABEL" to AI_ROLE_LABEL,
        "AI_ROLE_KEEP_SELF" to AI_ROLE_KEEP_SELF,
        "AI_ROLE_PLAY_CHARACTER" to AI_ROLE_PLAY_CHARACTER,
        "AI_ROLE_DIRECTOR" to AI_ROLE_DIRECTOR,
        "AI_ROLE_NAME_LABEL" to AI_ROLE_NAME_LABEL,
        "AI_ROLE_NAME_PLACEHOLDER" to AI_ROLE_NAME_PLACEHOLDER,
        "USER_ROLE_LABEL" to USER_ROLE_LABEL,
        "USER_ROLE_PLACEHOLDER" to USER_ROLE_PLACEHOLDER,
        "USER_ROLE_SELF_HINT" to USER_ROLE_SELF_HINT,
        "RETRIEVAL_MODE_LABEL" to RETRIEVAL_MODE_LABEL,
        "RETRIEVAL_MODE_SCENE" to RETRIEVAL_MODE_SCENE,
        "RETRIEVAL_MODE_LIBRARY" to RETRIEVAL_MODE_LIBRARY,
        "MODE_LIBRARY_SHORT" to MODE_LIBRARY_SHORT,
        "LIBRARY_AUTO_ADVANCE_HINT" to LIBRARY_AUTO_ADVANCE_HINT,
        "SAVE_ROLE_NAMES" to SAVE_ROLE_NAMES,
        "SEARCH_SECTION_PLACEHOLDER" to SEARCH_SECTION_PLACEHOLDER,
        "SEARCH_BUTTON" to SEARCH_BUTTON,
        "SEARCH_CLEAR_CD" to SEARCH_CLEAR_CD,
        "SEARCH_GUIDE_HINT" to SEARCH_GUIDE_HINT,
        "SEARCH_INCLUDE_FUTURE_TITLE" to SEARCH_INCLUDE_FUTURE_TITLE,
        "SEARCH_SCOPE_SCENE_DEFAULT_HINT" to SEARCH_SCOPE_SCENE_DEFAULT_HINT,
        "SEARCH_SCOPE_LIBRARY_HINT" to SEARCH_SCOPE_LIBRARY_HINT,
        "SEARCH_LOADING_HINT" to SEARCH_LOADING_HINT,
        "SEARCH_SECTION_EMPTY" to SEARCH_SECTION_EMPTY,
        "SEARCH_SECTION_EMPTY_SCENE_HINT" to SEARCH_SECTION_EMPTY_SCENE_HINT,
        "searchMatchCountHint" to searchMatchCountHint(5),
        "MATCH_SOURCE_TITLE" to MATCH_SOURCE_TITLE,
        "MATCH_SOURCE_CONTENT" to MATCH_SOURCE_CONTENT,
        "MATCH_SOURCE_BOTH" to MATCH_SOURCE_BOTH,
        "MANAGE_TAB_DIRECTORY" to MANAGE_TAB_DIRECTORY,
        "MANAGE_TAB_SETTINGS" to MANAGE_TAB_SETTINGS,
        "jumpInputPlaceholder" to jumpInputPlaceholder(120),
        "JUMP_BUTTON" to JUMP_BUTTON,
        "PASTE_SHEET_TITLE" to PASTE_SHEET_TITLE,
        "PASTE_TITLE_LABEL" to PASTE_TITLE_LABEL,
        "PASTE_TITLE_PLACEHOLDER" to PASTE_TITLE_PLACEHOLDER,
        "PASTE_BODY_LABEL" to PASTE_BODY_LABEL,
        "PASTE_BODY_PLACEHOLDER" to PASTE_BODY_PLACEHOLDER,
        "PASTE_SUBMIT" to PASTE_SUBMIT,
        "PREVIEW_TITLE" to PREVIEW_TITLE,
        "PREVIEW_DESCRIPTION" to PREVIEW_DESCRIPTION,
        "EXTRA_OUTLINE_LABEL" to EXTRA_OUTLINE_LABEL,
        "EXTRA_OUTLINE_PLACEHOLDER" to EXTRA_OUTLINE_PLACEHOLDER,
        "OUTLINE_OVER_LIMIT_HINT" to OUTLINE_OVER_LIMIT_HINT,
        "OUTLINE_ADJUST_TIER" to OUTLINE_ADJUST_TIER,
        "PREVIEW_CANCEL" to PREVIEW_CANCEL,
        "PREVIEW_CONFIRM" to PREVIEW_CONFIRM,
        "MANAGE_TITLE" to MANAGE_TITLE,
        "AUTO_ADVANCE_TITLE" to AUTO_ADVANCE_TITLE,
        "AUTO_ADVANCE_ON_DESC" to AUTO_ADVANCE_ON_DESC,
        "AUTO_ADVANCE_OFF_DESC" to AUTO_ADVANCE_OFF_DESC,
        "MODE_AUTO_SHORT" to MODE_AUTO_SHORT,
        "MODE_MANUAL_SHORT" to MODE_MANUAL_SHORT,
        "PREV_SCENE" to PREV_SCENE,
        "NEXT_SCENE" to NEXT_SCENE,
        "EDIT_EXTRA_OUTLINE" to EDIT_EXTRA_OUTLINE,
        "SAVE_EXTRA_OUTLINE" to SAVE_EXTRA_OUTLINE,
        "CANCEL_EDIT_EXTRA" to CANCEL_EDIT_EXTRA,
        "CURRENT_SCENE_BADGE" to CURRENT_SCENE_BADGE,
        "OUTLINE_ON_LABEL" to OUTLINE_ON_LABEL,
        "OUTLINE_OFF_LABEL" to OUTLINE_OFF_LABEL,
        "REIMPORT_SCRIPT" to REIMPORT_SCRIPT,
        "DELETE_SCRIPT" to DELETE_SCRIPT,
        "DELETE_DIALOG_TITLE" to DELETE_DIALOG_TITLE,
        "DELETE_DIALOG_BODY" to DELETE_DIALOG_BODY,
        "DELETE_DIALOG_CONFIRM" to DELETE_DIALOG_CONFIRM,
        "DELETE_DIALOG_CANCEL" to DELETE_DIALOG_CANCEL,
        "outlineWarnHint_64k" to outlineWarnHint(Settings.TIER_64K),
        "outlineWarnHint_128k" to outlineWarnHint(Settings.TIER_128K),
    )
}

/**
 * 紧凑剧本状态条（仅在单聊已载入剧本时显示于顶栏下方，触控高度 ≥ 48dp）。
 */
@Composable
internal fun ScriptStatusStrip(
    script: ChatViewModel.ScriptUiSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ordinal = script.currentSectionIndex + 1
    val modeLabel = when {
        script.retrievalMode == ScriptRetrievalMode.LIBRARY -> ScriptCopy.MODE_LIBRARY_SHORT
        script.autoAdvance -> ScriptCopy.MODE_AUTO_SHORT
        else -> ScriptCopy.MODE_MANUAL_SHORT
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = "打开剧本与章节管理",
                    onClick = onClick,
                )
                .semantics {
                    contentDescription =
                        "${script.title}，第 $ordinal / ${script.totalScenes} 幕，${script.currentSectionTitle}，$modeLabel"
                }
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "第 $ordinal/${script.totalScenes} 幕 · ${script.currentSectionTitle}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = modeLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)
    }
}

/**
 * 顶部 2.5 秒渐消翻页轻提示（不弹窗、不抢焦点、不挤压消息列表）。
 */
@Composable
internal fun SceneAdvanceToastBanner(
    banner: ChatViewModel.SceneAdvanceBanner?,
    reduceMotion: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accessibilityManager = LocalAccessibilityManager.current
    val stayMillis = remember(accessibilityManager) {
        accessibilityManager?.calculateRecommendedTimeoutMillis(
            SCENE_BANNER_STAY_MS,
            false,
            true,
            false,
        ) ?: SCENE_BANNER_STAY_MS
    }
    var shown by remember { mutableStateOf(false) }

    LaunchedEffect(banner?.token) {
        if (banner == null) {
            shown = false
            return@LaunchedEffect
        }
        shown = true
        delay(stayMillis)
        shown = false
        if (!reduceMotion) {
            delay(SCENE_BANNER_EXIT_MS.toLong())
        }
        onDismiss()
    }

    AnimatedVisibility(
        visible = shown && banner != null,
        enter = if (reduceMotion) EnterTransition.None else fadeIn(tween(SCENE_BANNER_ENTER_MS)),
        exit = if (reduceMotion) ExitTransition.None else fadeOut(tween(SCENE_BANNER_EXIT_MS)),
        modifier = modifier,
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            shadowElevation = 2.dp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Text(
                text = banner?.message.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * 剧本导入方式弹层：支持选择 `.txt` / `.md` / `.docx` 文件（含 `.doc` 引导）与直接粘贴长文本。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptImportSheet(
    hasExistingScript: Boolean,
    isParsing: Boolean,
    errorMessage: String?,
    importProgress: ScriptImportProgress? = null,
    onCancelImport: () -> Unit = {},
    onClearError: () -> Unit,
    onPickFile: () -> Unit,
    onSubmitPastedText: (title: String, rawText: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pasteMode by rememberSaveable { mutableStateOf(false) }
    var pasteTitle by rememberSaveable { mutableStateOf("") }
    var pasteBody by rememberSaveable { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = {
            if (isParsing) {
                onCancelImport()
            } else {
                onDismiss()
            }
        },
        sheetState = sheetState,
        containerColor = if (isSystemInDarkTheme()) DarkSurfaceHigh else LightSurfaceHigh,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        if (isParsing) {
            BackHandler(enabled = true) {
                onCancelImport()
            }
        }
        if (!pasteMode) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 20.dp),
            ) {
                Text(
                    text = if (hasExistingScript) ScriptCopy.REPLACE_TITLE else ScriptCopy.IMPORT_TITLE,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
                Text(
                    text = ScriptCopy.IMPORT_DESCRIPTION,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
                Text(
                    text = ScriptCopy.FORMAT_HINT,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 10.dp),
                )
                if (isParsing) {
                    ScriptImportProgressBlock(
                        progress = importProgress,
                        onCancel = onCancelImport,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                }
                errorMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                }
                ScriptSheetActionRow(
                    title = ScriptCopy.PICK_FILE,
                    subtitle = ScriptCopy.PICK_FILE_SUB,
                    enabled = !isParsing,
                    onClick = {
                        onClearError()
                        onPickFile()
                    },
                )
                ScriptSheetActionRow(
                    title = ScriptCopy.PASTE_TEXT,
                    subtitle = ScriptCopy.PASTE_TEXT_SUB,
                    enabled = !isParsing,
                    onClick = {
                        onClearError()
                        pasteMode = true
                    },
                )
            }
        } else {
            BackHandler(enabled = true) {
                if (isParsing) {
                    onCancelImport()
                } else {
                    onClearError()
                    pasteMode = false
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IconButton(
                        onClick = {
                            if (isParsing) {
                                onCancelImport()
                            } else {
                                onClearError()
                                pasteMode = false
                            }
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回上一级")
                    }
                    Text(
                        text = ScriptCopy.PASTE_SHEET_TITLE,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
                OutlinedTextField(
                    value = pasteTitle,
                    onValueChange = { pasteTitle = it },
                    label = { Text(ScriptCopy.PASTE_TITLE_LABEL) },
                    placeholder = { Text(ScriptCopy.PASTE_TITLE_PLACEHOLDER) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pasteBody,
                    onValueChange = {
                        pasteBody = it
                        if (errorMessage != null) onClearError()
                    },
                    label = { Text(ScriptCopy.PASTE_BODY_LABEL) },
                    placeholder = { Text(ScriptCopy.PASTE_BODY_PLACEHOLDER) },
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isParsing) {
                    ScriptImportProgressBlock(
                        progress = importProgress,
                        onCancel = onCancelImport,
                    )
                }
                errorMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                PulsezPrimaryButton(
                    onClick = { onSubmitPastedText(pasteTitle, pasteBody) },
                    enabled = !isParsing,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(if (isParsing) ScriptCopy.PARSING_HINT else ScriptCopy.PASTE_SUBMIT)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun ScriptImportProgressBlock(
    progress: ScriptImportProgress?,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val percent = progress?.let { p ->
            if (p.totalBytes > 0L) {
                ((p.bytesRead * 100L) / p.totalBytes).toInt().coerceIn(0, 100)
            } else {
                null
            }
        }
        val statusText = if (progress != null) {
            ScriptCopy.importProgressText(progress.sectionsParsed, percent)
        } else {
            ScriptCopy.PARSING_HINT
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onCancel,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(ScriptCopy.IMPORT_CANCEL)
            }
        }
        if (progress != null && progress.totalBytes > 0L) {
            LinearProgressIndicator(
                progress = { (progress.bytesRead.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * 目录预览与总纲三合一设置页：
 * 1. 自动识别的总纲星标与一键勾选/取消任意幕为「总纲」；
 * 2. 两轮主角探测卡片 + TA 演谁 / 你演谁 / 使用方式分工设置；
 * 3. 顶部选填「补充总纲」输入框，实时展示字数与 100,000 字上限及记忆长度温和提醒；
 * 4. 大目录 LazyColumn + 章节标题搜索与快捷跳幕。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptPreviewSheet(
    preview: ChatViewModel.ScriptImportPreview,
    effectiveWindowBudget: Int,
    isBusy: Boolean,
    errorMessage: String?,
    onUpdateExtraOutline: (String) -> Unit,
    onToggleOutline: (Int) -> Unit,
    onOpenWindowTierSheet: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    onSelectProbedUserRole: (String) -> Unit = {},
    onExpandManualUserRole: () -> Unit = {},
    onProbeMoreProtagonists: () -> Unit = {},
    onUpdateRetrievalMode: (String) -> Unit = {},
    onUpdateAiRoleMode: (String) -> Unit = {},
    onUpdateAiRoleName: (String) -> Unit = {},
    onUpdateUserRoleName: (String) -> Unit = {},
    onSearchSections: (String) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var draftSearchQuery by rememberSaveable(preview.stagingScriptId, preview.title) {
        mutableStateOf(preview.sectionSearchQuery)
    }
    var lastSubmittedQuery by remember(preview.stagingScriptId, preview.title) {
        mutableStateOf(preview.sectionSearchQuery)
    }
    LaunchedEffect(preview.sectionSearchQuery) {
        if (preview.sectionSearchQuery.isEmpty() && lastSubmittedQuery.isNotEmpty()) {
            draftSearchQuery = ""
        }
        lastSubmittedQuery = preview.sectionSearchQuery
    }
    var jumpInput by rememberSaveable(preview.stagingScriptId, preview.title) {
        mutableStateOf("")
    }

    val activeQuery = preview.sectionSearchQuery
    val displayedSections = remember(preview.sections, preview.filteredSections, activeQuery) {
        when {
            activeQuery.isBlank() -> preview.sections
            preview.filteredSections != null -> preview.filteredSections
            else -> preview.sections.filter {
                it.title.contains(activeQuery.trim(), ignoreCase = true)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = if (isSystemInDarkTheme()) DarkSurfaceHigh else LightSurfaceHigh,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = ScriptCopy.PREVIEW_TITLE,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = "${preview.title} · 共 ${preview.sections.size} 幕 · ${formatScriptNumber(preview.totalChars)} 字",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            OutlineCountAndNoticeBlock(
                outlineCharCount = preview.outlineCharCount,
                effectiveWindowBudget = effectiveWindowBudget,
                onOpenWindowTierSheet = onOpenWindowTierSheet,
            )
            errorMessage?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                item(key = "preview-probe-card") {
                    ProtagonistProbeCard(
                        probeState = preview.probeState,
                        selectedUserRoleName = preview.userRoleName,
                        onSelectCandidate = onSelectProbedUserRole,
                        onRetryProbe = onProbeMoreProtagonists,
                        onChooseManual = onExpandManualUserRole,
                    )
                }
                item(key = "preview-role-mode-card") {
                    val showUserInput = preview.probeState.manualInputExpanded ||
                        preview.userRoleName.isNotBlank() ||
                        (preview.probeState.candidates.isEmpty() && !preview.probeState.isProbing)
                    ScriptRoleAndModeCard(
                        retrievalMode = preview.retrievalMode,
                        aiRoleMode = preview.aiRoleMode,
                        aiRoleName = preview.aiRoleName,
                        userRoleName = preview.userRoleName,
                        showUserRoleInput = showUserInput,
                        showSaveNamesButton = false,
                        onSelectRetrievalMode = onUpdateRetrievalMode,
                        onSelectAiRoleMode = onUpdateAiRoleMode,
                        onAiRoleNameChange = onUpdateAiRoleName,
                        onUserRoleNameChange = onUpdateUserRoleName,
                        onSaveNames = {},
                    )
                }
                item(key = "preview-extra-outline") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = ScriptCopy.PREVIEW_DESCRIPTION,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = preview.extraOutline,
                            onValueChange = onUpdateExtraOutline,
                            label = { Text(ScriptCopy.EXTRA_OUTLINE_LABEL) },
                            placeholder = { Text(ScriptCopy.EXTRA_OUTLINE_PLACEHOLDER) },
                            minLines = 1,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                item(key = "preview-search-jump") {
                    ScriptDirectorySearchAndJumpBar(
                        searchQuery = draftSearchQuery,
                        jumpInput = jumpInput,
                        totalScenes = preview.sections.size,
                        showFutureToggle = false,
                        retrievalMode = ScriptRetrievalMode.LIBRARY,
                        searchIncludeFuture = false,
                        onSearchQueryChange = { q ->
                            draftSearchQuery = q
                            if (q.isEmpty() && preview.sectionSearchQuery.isNotEmpty()) {
                                onSearchSections("")
                            }
                        },
                        onSearchSubmit = { q -> onSearchSections(q) },
                        onClearSearch = {
                            draftSearchQuery = ""
                            onSearchSections("")
                        },
                        onToggleIncludeFuture = {},
                        onJumpInputChange = { jumpInput = it },
                        onJumpClick = { targetZeroBased ->
                            jumpInput = ""
                            val headerCount = if (activeQuery.isNotBlank()) 5 else 4
                            val idxInShown = displayedSections.indexOfFirst { it.orderIndex == targetZeroBased }
                            if (idxInShown >= 0) {
                                scope.launch { listState.animateScrollToItem(headerCount + idxInShown) }
                            } else {
                                draftSearchQuery = ""
                                onSearchSections("")
                                val fullIdx = preview.sections.indexOfFirst { it.orderIndex == targetZeroBased }
                                if (fullIdx >= 0) {
                                    scope.launch { listState.animateScrollToItem(4 + fullIdx) }
                                }
                            }
                        },
                    )
                }
                if (activeQuery.isNotBlank()) {
                    item(key = "preview-search-status") {
                        ScriptSearchStatusBanner(
                            isSearching = preview.isSearching,
                            matchCount = displayedSections.size,
                            showSceneFutureHint = false,
                        )
                    }
                }
                if (!(displayedSections.isEmpty() && activeQuery.isNotBlank() && !preview.isSearching)) {
                    items(displayedSections, key = { it.orderIndex }) { sec ->
                        ScriptOutlineSectionRow(
                            title = sec.title,
                            charCount = sec.charCount,
                            isOutline = sec.isOutline,
                            isCurrent = false,
                            matchSource = if (activeQuery.isNotBlank()) {
                                sec.id?.let { preview.searchMatchSources[it] }
                            } else {
                                null
                            },
                            onRowClick = null,
                            onToggleOutline = { onToggleOutline(sec.orderIndex) },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.PREVIEW_CANCEL)
                }
                PulsezPrimaryButton(
                    onClick = onConfirm,
                    enabled = !isBusy,
                    modifier = Modifier
                        .weight(1.6f)
                        .heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.PREVIEW_CONFIRM)
                }
            }
        }
    }
}

/**
 * 剧本与章节管理弹层：切换自动/手动翻页、退回上一幕/下一幕、跳转章节、改总纲星标与补充总纲、
 * 修改 TA 演谁 / 你演谁 / 使用方式、章节标题搜索与跳幕、替换或移除剧本。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptManageSheet(
    script: ChatViewModel.ScriptUiSummary,
    effectiveWindowBudget: Int,
    onToggleAutoAdvance: (Boolean) -> Unit,
    onPreviousSection: () -> Unit,
    onNextSection: () -> Unit,
    onJumpToSection: (Int) -> Unit,
    onToggleSectionOutline: (String) -> Unit,
    onUpdateExtraOutline: (String) -> Unit,
    onOpenWindowTierSheet: () -> Unit,
    onReimport: () -> Unit,
    onDeleteScript: () -> Unit,
    onDismiss: () -> Unit,
    onUpdateRoleAndMode: (retrievalMode: String, aiRoleMode: String, aiRoleName: String, userRoleName: String) -> Unit = { _, _, _, _ -> },
    onSearchSections: (String) -> Unit = {},
    onToggleSearchIncludeFuture: (Boolean) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var selectedTab by rememberSaveable(script.scriptId) { mutableStateOf(0) }
    var editingExtra by rememberSaveable(script.scriptId) { mutableStateOf(false) }
    var extraDraft by rememberSaveable(script.scriptId, script.extraOutline) {
        mutableStateOf(script.extraOutline)
    }
    var aiRoleNameDraft by rememberSaveable(script.scriptId, script.aiRoleName) {
        mutableStateOf(script.aiRoleName)
    }
    var userRoleNameDraft by rememberSaveable(script.scriptId, script.userRoleName) {
        mutableStateOf(script.userRoleName)
    }
    var draftSearchQuery by rememberSaveable(script.scriptId) {
        mutableStateOf(script.sectionSearchQuery)
    }
    var lastSubmittedQuery by remember(script.scriptId) {
        mutableStateOf(script.sectionSearchQuery)
    }
    LaunchedEffect(script.sectionSearchQuery) {
        if (script.sectionSearchQuery.isEmpty() && lastSubmittedQuery.isNotEmpty()) {
            draftSearchQuery = ""
        }
        lastSubmittedQuery = script.sectionSearchQuery
    }
    var jumpInput by rememberSaveable(script.scriptId) {
        mutableStateOf("")
    }
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }

    val activeQuery = script.sectionSearchQuery
    val displayedSections = remember(script.sections, script.filteredSections, activeQuery) {
        when {
            activeQuery.isBlank() -> script.sections
            script.filteredSections != null -> script.filteredSections
            else -> script.sections.filter {
                it.title.contains(activeQuery.trim(), ignoreCase = true)
            }
        }
    }
    val isLibraryMode = script.retrievalMode == ScriptRetrievalMode.LIBRARY

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = if (isSystemInDarkTheme()) DarkSurfaceHigh else LightSurfaceHigh,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        if (editingExtra) {
            BackHandler(enabled = true) {
                extraDraft = script.extraOutline
                editingExtra = false
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 顶部固定区：剧本题名 + 当前幕进度 + 上一幕/下一幕
            Text(
                text = script.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${ScriptCopy.CURRENT_SCENE_BADGE}：第 ${script.currentSectionIndex + 1} / ${script.totalScenes} 幕 · ${script.currentSectionTitle}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onPreviousSection,
                    enabled = script.currentSectionIndex > 0,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.PREV_SCENE)
                }
                OutlinedButton(
                    onClick = onNextSection,
                    enabled = script.currentSectionIndex + 1 < script.totalScenes,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.NEXT_SCENE)
                }
            }

            // 双标签切换栏：默认选中「目录与查找」，另一页为「角色与设定」
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    modifier = Modifier.heightIn(min = 48.dp),
                    text = {
                        Text(
                            text = ScriptCopy.MANAGE_TAB_DIRECTORY,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    modifier = Modifier.heightIn(min = 48.dp),
                    text = {
                        Text(
                            text = ScriptCopy.MANAGE_TAB_SETTINGS,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
            }

            if (selectedTab == 0) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    item(key = "manage-search-jump") {
                        ScriptDirectorySearchAndJumpBar(
                            searchQuery = draftSearchQuery,
                            jumpInput = jumpInput,
                            totalScenes = script.totalScenes,
                            showFutureToggle = true,
                            retrievalMode = script.retrievalMode,
                            searchIncludeFuture = script.searchIncludeFuture,
                            onSearchQueryChange = { q ->
                                draftSearchQuery = q
                                if (q.isEmpty() && script.sectionSearchQuery.isNotEmpty()) {
                                    onSearchSections("")
                                }
                            },
                            onSearchSubmit = { q -> onSearchSections(q) },
                            onClearSearch = {
                                draftSearchQuery = ""
                                onSearchSections("")
                            },
                            onToggleIncludeFuture = onToggleSearchIncludeFuture,
                            onJumpInputChange = { jumpInput = it },
                            onJumpClick = { targetZeroBased ->
                                draftSearchQuery = ""
                                jumpInput = ""
                                onJumpToSection(targetZeroBased)
                                val fullIdx = script.sections.indexOfFirst { it.orderIndex == targetZeroBased }
                                if (fullIdx >= 0) {
                                    scope.launch { listState.animateScrollToItem(1 + fullIdx) }
                                }
                            },
                        )
                    }

                    if (activeQuery.isNotBlank()) {
                        item(key = "manage-search-status") {
                            ScriptSearchStatusBanner(
                                isSearching = script.isSearching,
                                matchCount = displayedSections.size,
                                showSceneFutureHint = !isLibraryMode && !script.searchIncludeFuture,
                            )
                        }
                    }

                    if (!(displayedSections.isEmpty() && activeQuery.isNotBlank() && !script.isSearching)) {
                        items(displayedSections, key = { it.id }) { sec ->
                            ScriptOutlineSectionRow(
                                title = sec.title,
                                charCount = sec.charCount,
                                isOutline = sec.isOutline,
                                isCurrent = sec.orderIndex == script.currentSectionIndex,
                                matchSource = if (activeQuery.isNotBlank()) {
                                    script.searchMatchSources[sec.id]
                                } else {
                                    null
                                },
                                onRowClick = {
                                    draftSearchQuery = ""
                                    jumpInput = ""
                                    onJumpToSection(sec.orderIndex)
                                    val fullIdx = script.sections.indexOfFirst { it.orderIndex == sec.orderIndex }
                                    if (fullIdx >= 0) {
                                        scope.launch { listState.animateScrollToItem(1 + fullIdx) }
                                    }
                                },
                                onToggleOutline = { onToggleSectionOutline(sec.id) },
                            )
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 380.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                            .toggleable(
                                value = script.autoAdvance && !isLibraryMode,
                                enabled = !isLibraryMode,
                                role = Role.Switch,
                                onValueChange = onToggleAutoAdvance,
                            )
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = ScriptCopy.AUTO_ADVANCE_TITLE,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Text(
                                text = when {
                                    isLibraryMode -> ScriptCopy.LIBRARY_AUTO_ADVANCE_HINT
                                    script.autoAdvance -> ScriptCopy.AUTO_ADVANCE_ON_DESC
                                    else -> ScriptCopy.AUTO_ADVANCE_OFF_DESC
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = script.autoAdvance && !isLibraryMode,
                            enabled = !isLibraryMode,
                            onCheckedChange = null,
                        )
                    }

                    val namesDirty = aiRoleNameDraft.trim() != script.aiRoleName.trim() ||
                        userRoleNameDraft.trim() != script.userRoleName.trim()
                    ScriptRoleAndModeCard(
                        retrievalMode = script.retrievalMode,
                        aiRoleMode = script.aiRoleMode,
                        aiRoleName = aiRoleNameDraft,
                        userRoleName = userRoleNameDraft,
                        showUserRoleInput = true,
                        showSaveNamesButton = namesDirty,
                        onSelectRetrievalMode = { newMode ->
                            onUpdateRoleAndMode(
                                newMode,
                                script.aiRoleMode,
                                aiRoleNameDraft,
                                userRoleNameDraft,
                            )
                        },
                        onSelectAiRoleMode = { newAiMode ->
                            onUpdateRoleAndMode(
                                script.retrievalMode,
                                newAiMode,
                                aiRoleNameDraft,
                                userRoleNameDraft,
                            )
                        },
                        onAiRoleNameChange = { aiRoleNameDraft = it },
                        onUserRoleNameChange = { userRoleNameDraft = it },
                        onSaveNames = {
                            onUpdateRoleAndMode(
                                script.retrievalMode,
                                script.aiRoleMode,
                                aiRoleNameDraft,
                                userRoleNameDraft,
                            )
                        },
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlineCountAndNoticeBlock(
                            outlineCharCount = script.outlineCharCount,
                            effectiveWindowBudget = effectiveWindowBudget,
                            onOpenWindowTierSheet = onOpenWindowTierSheet,
                        )
                        if (!editingExtra) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = if (script.extraOutline.isBlank()) {
                                        "补充总纲：暂未填写"
                                    } else {
                                        "补充总纲：${script.extraOutline.trim().take(28)}${if (script.extraOutline.trim().length > 28) "……" else ""}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        extraDraft = script.extraOutline
                                        editingExtra = true
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(ScriptCopy.EDIT_EXTRA_OUTLINE)
                                }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = extraDraft,
                                    onValueChange = { extraDraft = it },
                                    label = { Text(ScriptCopy.EXTRA_OUTLINE_LABEL) },
                                    placeholder = { Text(ScriptCopy.EXTRA_OUTLINE_PLACEHOLDER) },
                                    minLines = 2,
                                    maxLines = 4,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = {
                                            extraDraft = script.extraOutline
                                            editingExtra = false
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(ScriptCopy.CANCEL_EDIT_EXTRA)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    PulsezPrimaryButton(
                                        onClick = {
                                            onUpdateExtraOutline(extraDraft)
                                            editingExtra = false
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(ScriptCopy.SAVE_EXTRA_OUTLINE)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(
                    onClick = onReimport,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.REIMPORT_SCRIPT)
                }
                TextButton(
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = ScriptCopy.DELETE_SCRIPT,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(ScriptCopy.DELETE_DIALOG_TITLE) },
            text = { Text(ScriptCopy.DELETE_DIALOG_BODY) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteScript()
                        onDismiss()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = ScriptCopy.DELETE_DIALOG_CONFIRM,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteConfirm = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.DELETE_DIALOG_CANCEL)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProtagonistProbeCard(
    probeState: ChatViewModel.ScriptProtagonistProbeState,
    selectedUserRoleName: String,
    onSelectCandidate: (String) -> Unit,
    onRetryProbe: () -> Unit,
    onChooseManual: () -> Unit,
) {
    if (!probeState.isProbing && probeState.candidates.isEmpty()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (probeState.isProbing) {
            Text(
                text = ScriptCopy.PROBE_LOADING,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        val leadCandidate = probeState.candidates.firstOrNull()
        if (leadCandidate != null) {
            Text(
                text = ScriptCopy.probeQuestion(leadCandidate.name),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                probeState.candidates.forEach { candidate: ProtagonistCandidate ->
                    val selected = selectedUserRoleName.trim() == candidate.name
                    val label = if (candidate.hint.isNotBlank()) {
                        "${candidate.name} · ${candidate.hint}"
                    } else {
                        candidate.name
                    }
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectCandidate(candidate.name) },
                        label = {
                            Text(
                                text = label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (probeState.round < ScriptProtagonistProber.MAX_PROBE_ROUNDS && !probeState.isProbing) {
                    TextButton(
                        onClick = onRetryProbe,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(ScriptCopy.PROBE_RETRY)
                    }
                }
                TextButton(
                    onClick = onChooseManual,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.PROBE_MANUAL)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScriptRoleAndModeCard(
    retrievalMode: String,
    aiRoleMode: String,
    aiRoleName: String,
    userRoleName: String,
    showUserRoleInput: Boolean,
    showSaveNamesButton: Boolean,
    onSelectRetrievalMode: (String) -> Unit,
    onSelectAiRoleMode: (String) -> Unit,
    onAiRoleNameChange: (String) -> Unit,
    onUserRoleNameChange: (String) -> Unit,
    onSaveNames: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = ScriptCopy.ROLE_CONFIG_TITLE,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )

        Text(
            text = ScriptCopy.AI_ROLE_LABEL,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                ScriptAiRoleMode.KEEP_SELF to ScriptCopy.AI_ROLE_KEEP_SELF,
                ScriptAiRoleMode.PLAY_CHARACTER to ScriptCopy.AI_ROLE_PLAY_CHARACTER,
                ScriptAiRoleMode.DIRECTOR to ScriptCopy.AI_ROLE_DIRECTOR,
            ).forEach { (mode, label) ->
                FilterChip(
                    selected = aiRoleMode == mode,
                    onClick = { onSelectAiRoleMode(mode) },
                    label = { Text(label) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }

        if (aiRoleMode == ScriptAiRoleMode.PLAY_CHARACTER) {
            OutlinedTextField(
                value = aiRoleName,
                onValueChange = onAiRoleNameChange,
                label = { Text(ScriptCopy.AI_ROLE_NAME_LABEL) },
                placeholder = { Text(ScriptCopy.AI_ROLE_NAME_PLACEHOLDER) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (showUserRoleInput) {
            OutlinedTextField(
                value = userRoleName,
                onValueChange = onUserRoleNameChange,
                label = { Text(ScriptCopy.USER_ROLE_LABEL) },
                placeholder = { Text(ScriptCopy.USER_ROLE_PLACEHOLDER) },
                supportingText = { Text(ScriptCopy.USER_ROLE_SELF_HINT) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (showSaveNamesButton) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                PulsezPrimaryButton(
                    onClick = onSaveNames,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.SAVE_ROLE_NAMES)
                }
            }
        }

        Text(
            text = ScriptCopy.RETRIEVAL_MODE_LABEL,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                ScriptRetrievalMode.SCENE to ScriptCopy.RETRIEVAL_MODE_SCENE,
                ScriptRetrievalMode.LIBRARY to ScriptCopy.RETRIEVAL_MODE_LIBRARY,
            ).forEach { (mode, label) ->
                FilterChip(
                    selected = retrievalMode == mode,
                    onClick = { onSelectRetrievalMode(mode) },
                    label = { Text(label) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}

@Composable
private fun ScriptDirectorySearchAndJumpBar(
    searchQuery: String,
    jumpInput: String,
    totalScenes: Int,
    showFutureToggle: Boolean,
    retrievalMode: String,
    searchIncludeFuture: Boolean,
    onSearchQueryChange: (String) -> Unit,
    onSearchSubmit: (String) -> Unit,
    onClearSearch: () -> Unit,
    onToggleIncludeFuture: (Boolean) -> Unit,
    onJumpInputChange: (String) -> Unit,
    onJumpClick: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 第 1 行：显式搜索行（放大镜 + 一键清空 + 键盘搜索 + 明确「搜索」主按钮）
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchQueryChange,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                    )
                },
                trailingIcon = if (searchQuery.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = onClearSearch,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = ScriptCopy.SEARCH_CLEAR_CD,
                            )
                        }
                    }
                } else {
                    null
                },
                placeholder = {
                    Text(
                        text = ScriptCopy.SEARCH_SECTION_PLACEHOLDER,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearchSubmit(searchQuery) }),
                modifier = Modifier.weight(1f),
            )
            PulsezPrimaryButton(
                onClick = { onSearchSubmit(searchQuery) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(ScriptCopy.SEARCH_BUTTON)
            }
        }

        // 第 2 行：人话引导 + 防剧透范围开关/提示
        Text(
            text = ScriptCopy.SEARCH_GUIDE_HINT,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showFutureToggle) {
            if (retrievalMode == ScriptRetrievalMode.SCENE) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .toggleable(
                            value = searchIncludeFuture,
                            role = Role.Checkbox,
                            onValueChange = onToggleIncludeFuture,
                        )
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = searchIncludeFuture,
                        onCheckedChange = null,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = ScriptCopy.SEARCH_INCLUDE_FUTURE_TITLE,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = ScriptCopy.SEARCH_SCOPE_SCENE_DEFAULT_HINT,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                Text(
                    text = ScriptCopy.SEARCH_SCOPE_LIBRARY_HINT,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // 第 3 行：幕号直达行
        val parsedOrdinal = jumpInput.trim().toIntOrNull()
        val jumpValid = parsedOrdinal != null && parsedOrdinal in 1..totalScenes
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = jumpInput,
                onValueChange = { next ->
                    if (next.all { it.isDigit() } && next.length <= 6) {
                        onJumpInputChange(next)
                    }
                },
                placeholder = { Text(ScriptCopy.jumpInputPlaceholder(totalScenes.coerceAtLeast(1))) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = {
                    val ordinal = parsedOrdinal ?: return@OutlinedButton
                    if (ordinal in 1..totalScenes) {
                        onJumpClick(ordinal - 1)
                    }
                },
                enabled = jumpValid,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(ScriptCopy.JUMP_BUTTON)
            }
        }
    }
}

@Composable
private fun ScriptSearchStatusBanner(
    isSearching: Boolean,
    matchCount: Int,
    showSceneFutureHint: Boolean,
) {
    val message = when {
        isSearching -> ScriptCopy.SEARCH_LOADING_HINT
        matchCount == 0 && showSceneFutureHint -> ScriptCopy.SEARCH_SECTION_EMPTY_SCENE_HINT
        matchCount == 0 -> ScriptCopy.SEARCH_SECTION_EMPTY
        else -> ScriptCopy.searchMatchCountHint(matchCount)
    }
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = if (matchCount > 0 && !isSearching) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    )
}

@Composable
private fun ScriptSheetActionRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) {
                MaterialTheme.colorScheme.onBackground
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun OutlineCountAndNoticeBlock(
    outlineCharCount: Int,
    effectiveWindowBudget: Int,
    onOpenWindowTierSheet: () -> Unit,
) {
    val overHardLimit = outlineCharCount > ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS
    val warnSize = shouldWarnOutlineSize(outlineCharCount, effectiveWindowBudget)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "常驻总纲字数：${formatScriptNumber(outlineCharCount)} / ${formatScriptNumber(ScriptSplitter.OUTLINE_HARD_LIMIT_CHARS)} 字",
            style = MaterialTheme.typography.bodySmall,
            color = if (overHardLimit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (overHardLimit) {
            Text(
                text = ScriptCopy.OUTLINE_OVER_LIMIT_HINT,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        } else if (warnSize) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp))
                    .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
            ) {
                Text(
                    text = ScriptCopy.outlineWarnHint(effectiveWindowBudget),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = onOpenWindowTierSheet,
                    modifier = Modifier
                        .align(Alignment.End)
                        .heightIn(min = 48.dp),
                ) {
                    Text(ScriptCopy.OUTLINE_ADJUST_TIER)
                }
            }
        }
    }
}

@Composable
private fun ScriptOutlineSectionRow(
    title: String,
    charCount: Int,
    isOutline: Boolean,
    isCurrent: Boolean,
    matchSource: ScriptSectionMatchSource? = null,
    onRowClick: (() -> Unit)?,
    onToggleOutline: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val borderColor = if (isCurrent) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(shape)
            .border(if (isCurrent) 1.5.dp else 1.dp, borderColor, shape)
            .then(
                if (onRowClick != null) {
                    Modifier.clickable(
                        role = Role.Button,
                        onClickLabel = "跳到 $title",
                        onClick = onRowClick,
                    )
                } else {
                    Modifier
                },
            )
            .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isCurrent) {
                    Text(
                        text = ScriptCopy.CURRENT_SCENE_BADGE,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "${formatScriptNumber(charCount)} 字",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (matchSource != null) {
                    val badgeLabel = when (matchSource) {
                        ScriptSectionMatchSource.TITLE -> ScriptCopy.MATCH_SOURCE_TITLE
                        ScriptSectionMatchSource.CONTENT -> ScriptCopy.MATCH_SOURCE_CONTENT
                        ScriptSectionMatchSource.BOTH -> ScriptCopy.MATCH_SOURCE_BOTH
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        val outlineShape = RoundedCornerShape(999.dp)
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .widthIn(min = 48.dp)
                .clip(outlineShape)
                .clickable(
                    role = Role.Switch,
                    onClickLabel = if (isOutline) "取消 $title 的总纲标记" else "把 $title 设为总纲",
                    onClick = onToggleOutline,
                )
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (isOutline) ScriptCopy.OUTLINE_ON_LABEL else ScriptCopy.OUTLINE_OFF_LABEL,
                style = MaterialTheme.typography.labelMedium,
                color = if (isOutline) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

private fun formatScriptNumber(value: Int): String =
    NumberFormat.getIntegerInstance(Locale.US).format(value)

private const val SCENE_BANNER_STAY_MS: Long = 2_500L
private const val SCENE_BANNER_ENTER_MS: Int = 200
private const val SCENE_BANNER_EXIT_MS: Int = 300
