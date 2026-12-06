package com.videodownloader.app.data.model

import kotlinx.serialization.Serializable

enum class SponsorBlockMode(val settingsSummary: String) {
    ALL("All"),
    SPONSOR("Sponsor only"),
    RECOMMENDED("Recommended"),
    CUSTOM("Custom"),
}

@Serializable
enum class SponsorBlockFetchChoice(val displayLabel: String) {
    AS_PER_SETTING("As per setting"),
    ALL("All"),
    SPONSOR_ONLY("Sponsor only"),
    RECOMMENDED("Recommended"),
}

enum class SponsorBlockAction(val label: String) {
    OFF("Off"),
    REMOVE("Remove"),
    CHAPTER("Add as chapter"),
}

enum class SponsorBlockCategory(
    val ytDlpId: String,
    val displayName: String,
    val description: String,
    val supportsRemove: Boolean = true,
) {
    SPONSOR(
        ytDlpId = "sponsor",
        displayName = "Sponsor",
        description = "Paid promotion, paid referrals and direct advertisements.",
    ),
    SELF_PROMO(
        ytDlpId = "selfpromo",
        displayName = "Unpaid/Self promotion",
        description = "Like a sponsor, but for the creator's own things such as merch, donations or collabs.",
    ),
    INTERACTION(
        ytDlpId = "interaction",
        displayName = "Interaction reminder",
        description = "Reminders to like, subscribe, comment or follow.",
    ),
    INTRO(
        ytDlpId = "intro",
        displayName = "Intermission/Intro animation",
        description = "A pause or an animation with no real content.",
    ),
    OUTRO(
        ytDlpId = "outro",
        displayName = "Endcards/Credits",
        description = "Credits or end cards with no real content.",
    ),
    PREVIEW(
        ytDlpId = "preview",
        displayName = "Preview/Recap",
        description = "Clips from this or other videos in the series, or a recap.",
    ),
    FILLER(
        ytDlpId = "filler",
        displayName = "Filler tangent/Jokes",
        description = "Tangents or jokes that aren't needed to follow the video.",
    ),
    MUSIC_OFFTOPIC(
        ytDlpId = "music_offtopic",
        displayName = "Non-music section",
        description = "Parts of a music video that aren't music.",
    ),
    POI_HIGHLIGHT(
        ytDlpId = "poi_highlight",
        displayName = "Highlight",
        description = "The part most people come for. It can't be removed, only marked.",
        supportsRemove = false,
    ),
}

enum class SponsorBlockStatus {
    NONE,
    APPLIED,
    UNAVAILABLE,
    FAILED,
}

@Serializable
data class SponsorBlockFilterSpec(
    val removeIds: List<String> = emptyList(),
    val markIds: List<String> = emptyList(),
)

fun defaultSponsorBlockCustom(): Map<SponsorBlockCategory, SponsorBlockAction> =
    SponsorBlockCategory.entries.associateWith { cat ->
        when {
            !cat.supportsRemove -> SponsorBlockAction.OFF
            cat == SponsorBlockCategory.FILLER -> SponsorBlockAction.OFF
            else -> SponsorBlockAction.REMOVE
        }
    }

fun resolveSponsorBlockFilters(
    enabled: Boolean,
    mode: SponsorBlockMode,
    customMap: Map<SponsorBlockCategory, SponsorBlockAction>,
): SponsorBlockFilterSpec {
    if (!enabled) return SponsorBlockFilterSpec()
    return when (mode) {
        SponsorBlockMode.ALL -> SponsorBlockFilterSpec(
            removeIds = SponsorBlockCategory.entries.filter { it.supportsRemove }.map { it.ytDlpId },
            markIds = emptyList(),
        )
        SponsorBlockMode.SPONSOR -> SponsorBlockFilterSpec(
            removeIds = listOf(SponsorBlockCategory.SPONSOR.ytDlpId),
            markIds = emptyList(),
        )
        SponsorBlockMode.RECOMMENDED -> SponsorBlockFilterSpec(
            removeIds = SponsorBlockCategory.entries
                .filter { it.supportsRemove && it != SponsorBlockCategory.FILLER }
                .map { it.ytDlpId },
            markIds = emptyList(),
        )
        SponsorBlockMode.CUSTOM -> {
            val removes = mutableListOf<String>()
            val marks = mutableListOf<String>()
            SponsorBlockCategory.entries.forEach { cat ->
                when (customMap[cat] ?: SponsorBlockAction.OFF) {
                    SponsorBlockAction.REMOVE -> if (cat.supportsRemove) removes += cat.ytDlpId
                    SponsorBlockAction.CHAPTER -> marks += cat.ytDlpId
                    SponsorBlockAction.OFF -> Unit
                }
            }
            SponsorBlockFilterSpec(removeIds = removes, markIds = marks)
        }
    }
}

fun resolveEffectiveSponsorBlockFilters(
    choice: SponsorBlockFetchChoice,
    enabledInSettings: Boolean,
    modeInSettings: SponsorBlockMode,
    customMap: Map<SponsorBlockCategory, SponsorBlockAction>,
): SponsorBlockFilterSpec = when (choice) {
    SponsorBlockFetchChoice.AS_PER_SETTING -> resolveSponsorBlockFilters(enabledInSettings, modeInSettings, customMap)
    SponsorBlockFetchChoice.ALL -> resolveSponsorBlockFilters(true, SponsorBlockMode.ALL, customMap)
    SponsorBlockFetchChoice.SPONSOR_ONLY -> resolveSponsorBlockFilters(true, SponsorBlockMode.SPONSOR, customMap)
    SponsorBlockFetchChoice.RECOMMENDED -> resolveSponsorBlockFilters(true, SponsorBlockMode.RECOMMENDED, customMap)
}
