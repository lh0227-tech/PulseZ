package cc.pulsez.app.ui.copy

import java.util.Locale

/**
 * 聊天页顶栏「入戏中 / 已出戏」胶囊开关与屏幕居中渐消浮窗文案。
 *
 * 严守文案规则：不出现 token / 上下文 / 窗口 / 向量 / 模型 等禁用词，
 * 角色代词只用 TA（不用「她 / 他」）。
 */
internal object RoleplayCopy {

    const val PILL_ACTIVE = "入戏中"
    const val PILL_INACTIVE = "已出戏"

    const val THINKING_BLOCKED = "当前深度思考开启，无法开启入戏，请先关闭深度思考"

    fun formatTemperature(temperature: Double): String =
        String.format(Locale.US, "%.2f", temperature)

    fun enteredToast(temperature: Double): String =
        "入戏成功 · 当前温度 ${formatTemperature(temperature)}，更沉浸更有画面感"

    fun exitedToast(temperature: Double): String =
        "出戏成功 · 当前温度 ${formatTemperature(temperature)}，回归日常聊天"

    fun allStaticCopyForTest(
        creativeTemperature: Double,
        defaultTemperature: Double,
    ): List<Pair<String, String>> = listOf(
        "PILL_ACTIVE" to PILL_ACTIVE,
        "PILL_INACTIVE" to PILL_INACTIVE,
        "THINKING_BLOCKED" to THINKING_BLOCKED,
        "enteredToast" to enteredToast(creativeTemperature),
        "exitedToast" to exitedToast(defaultTemperature),
    )
}
