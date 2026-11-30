package cc.pulsez.app.core

/**
 * 创作模式与危机提示使用的文案。
 *
 * 创作模式由用户主动开启，默认关闭；开启后只追加创作层内容，不做自动检测或阻断服务。
 *
 * 本对象不依赖 Android，便于对文案进行单元测试。
 */
object CreativeMode {

    /**
     * 追加到人设末尾的创作层文本。
     *
     * 用于虚构故事或角色扮演。它允许更长、更具体的表达，同时保留内容边界与对虚构身份的诚实说明。
     */
    const val LAYER: String =
        "【创作模式】你们在进行虚构故事创作或角色扮演（可包含强烈性格、占有欲、傲娇拉扯、暗黑悬疑等戏剧冲突）。" +
            "请完全贴合【人设】与故事语境深入演绎，回复可以更长、更有画面感与动作神态；" +
            "允许自然描写陪伴与拥抱等肢体互动，不要以没有实体为由跳出角色或说教。"

    /**
     * 危机兜底的普通模式文案，提供现实中的求助途径。
     */
    const val CRISIS_LINE: String =
        "如果这几天一直这样，还是找个人聊聊比较好，真的。" +
            "心理援助热线 12356；有马上危险就打 120。也可以联系你身边信得过的人。"

    /**
     * 危机兜底的创作模式文案。
     *
     * 先回应故事语境，再提供现实中的求助途径；这段内容不会阻断对话。
     */
    const val CRISIS_LINE_CREATIVE: String =
        "如果这是戏里的台词，就当我没打断。" +
            "如果你真的很难受：心理援助热线 12356；有马上危险就打 120。" +
            "也可以联系你身边信得过的人。"

    /**
     * 创作层文本；只在 [cc.pulsez.app.data.settings.Settings.creativeMode] 开启、
     * 且是 1:1 角色对话（`character != null`）时由 `ChatEngine.prepare` 追加到 ① 段**末尾**
      * 缓存前缀保持稳定；开关由用户主动设置，通常不会频繁变化。
     *
     * 群聊不追加：群聊的 ① 层有自己的人数/点名约束，本版不改。
     */
    fun layer(): String = LAYER

    /**
     * 危机兜底文案分支。`creativeMode = false` 与旧调用完全一致（普通模式）。
     *
     * 文案集中在本对象、由 `CrisisDetector.fallbackLine(level, creativeMode)` 调用：
     * 一处维护；普通版仍会经 `CrisisDetector.fallbackLine(CRITICAL)` 进入
     * `CopyPolicyTest` 的可见文案常量（禁词/代词检查），创作版的文案断言在 `CreativeModeTest`。
     */
    fun crisisLine(creativeMode: Boolean): String =
        if (creativeMode) CRISIS_LINE_CREATIVE else CRISIS_LINE
}
