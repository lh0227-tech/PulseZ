package cc.pulsez.app.importer

import cc.pulsez.cardpack.OpenLorebook

/**
 * 角色卡导入来源类型常量（存入 `CharacterEntity.sourceType`，DB v12 零迁库）。
 */
object CardSourceTypes {
    const val CARD_PNG = "CARD_PNG"
    const val CARD_ZIP = "CARD_ZIP"
    const val CARD_JSON = "CARD_JSON"

    val ALL: Set<String> = setOf(CARD_PNG, CARD_ZIP, CARD_JSON)
}

enum class CardSourceKind(val sourceType: String) {
    PNG(CardSourceTypes.CARD_PNG),
    ZIP(CardSourceTypes.CARD_ZIP),
    JSON(CardSourceTypes.CARD_JSON),
}

data class CardWorldbookSection(
    val title: String,
    val content: String,
)

data class ParsedCharacterCard(
    val sourceKind: CardSourceKind,
    val sourceType: String,
    val name: String,
    val basePersona: String,
    val extraRulesText: String,
    val hasExtraRules: Boolean,
    val firstGreeting: String,
    val alternateGreetings: List<String>,
    val creatorNotes: String,
    val normalizedCardJson: String,
    val coverBytes: ByteArray?,
    val librarySections: List<CardWorldbookSection>,
    val overflowedToLibrary: Boolean,
    val worldbookTitle: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedCharacterCard) return false
        return sourceKind == other.sourceKind &&
            sourceType == other.sourceType &&
            name == other.name &&
            basePersona == other.basePersona &&
            extraRulesText == other.extraRulesText &&
            hasExtraRules == other.hasExtraRules &&
            firstGreeting == other.firstGreeting &&
            alternateGreetings == other.alternateGreetings &&
            creatorNotes == other.creatorNotes &&
            normalizedCardJson == other.normalizedCardJson &&
            coverBytes.contentEqualsNullable(other.coverBytes) &&
            librarySections == other.librarySections &&
            overflowedToLibrary == other.overflowedToLibrary &&
            worldbookTitle == other.worldbookTitle
    }

    override fun hashCode(): Int {
        var result = sourceKind.hashCode()
        result = 31 * result + sourceType.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + basePersona.hashCode()
        result = 31 * result + extraRulesText.hashCode()
        result = 31 * result + hasExtraRules.hashCode()
        result = 31 * result + firstGreeting.hashCode()
        result = 31 * result + alternateGreetings.hashCode()
        result = 31 * result + creatorNotes.hashCode()
        result = 31 * result + normalizedCardJson.hashCode()
        result = 31 * result + (coverBytes?.contentHashCode() ?: 0)
        result = 31 * result + librarySections.hashCode()
        result = 31 * result + overflowedToLibrary.hashCode()
        result = 31 * result + worldbookTitle.hashCode()
        return result
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
    when {
        this === other -> true
        this == null || other == null -> false
        else -> this.contentEquals(other)
    }

sealed interface CardParseOutcome {
    data class Card(val parsed: ParsedCharacterCard) : CardParseOutcome
    data class StandaloneWorldbook(
        val lorebook: OpenLorebook,
        val title: String,
        val sections: List<CardWorldbookSection>,
    ) : CardParseOutcome

    data class Error(val message: String) : CardParseOutcome
}
