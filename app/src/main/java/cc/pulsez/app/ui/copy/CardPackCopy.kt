package cc.pulsez.app.ui.copy

/**
 * 角色卡、世界书与开放角色包导入导出的大白话文案（v0.9.0）。
 *
 * 严格遵守 与 CopyPolicyTest / WarmCopyTest 红线：
 * - 不出现 token / 上下文 / 窗口 / 向量 / embedding / 缓存 / 关键词 / 记忆检索 / 记忆系统 / Baton / 片 / 我们 / 亲 / 小可爱 / 您好 / 她 / 他
 * - 不露出任何内部字段名
 * - 统一用「TA」指代角色，省略号统一用「……」
 */
object CardPackCopy {
    const val IM_COMPRESSED_CARD_ERROR =
        "微信或 QQ 发图会压掉图里带的角色信息，请让对方改用「原图」或「文件」发来，也可以直接导入 .zip 角色包或 .json 文件。"

    const val UNSUPPORTED_IMAGE_CARD_ERROR =
        "这张图里没有角色卡信息，或原图尺寸超出支持范围。请换一张未压过的原图，或改导 .zip / .json 文件。"

    const val INVALID_ZIP_PACK_ERROR =
        "这个压缩包不是有效的角色包，或包体已损坏。"

    const val EXTRA_RULES_TOGGLE_LABEL =
        "这张角色卡自带额外的扮演规则，是否启用？"

    const val EXTRA_RULES_TOGGLE_HINT =
        "开启后会一并告诉 TA 这些规则；关闭则只按上面的人设聊天。"

    const val CREATOR_NOTES_LABEL = "作者说明"

    const val WORLDBOOK_OVERFLOW_NOTICE =
        "补充设定较长，已自动整理进资料库，聊天提到相关内容时会自动翻阅。"

    const val WORLDBOOK_STANDALONE_IMPORTED =
        "已将这份世界书导入当前对话的资料库。"

    const val WORLDBOOK_EMPTY_ERROR =
        "这份世界书里没有可用条目。"

    const val EXPORT_PRIVACY_NOTE =
        "导出不会自动附带你的本机聊天记录、记忆、你的称呼和密钥；原卡自带的公开扩展信息会原样保留，分享前请确认角色设定、世界书和剧本不含隐私内容。"

    const val EXPORT_FAILED =
        "导出失败，请检查存储空间后重试。"

    const val EXPORT_PNG_UNAVAILABLE =
        "当前角色没有可导出的角色原图，可改用角色包导出。"

    const val EXPORT_WORLDBOOK_UNAVAILABLE =
        "当前角色还没有可导出的世界书内容。"
}
