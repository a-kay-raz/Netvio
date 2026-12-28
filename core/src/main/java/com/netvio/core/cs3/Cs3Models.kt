package com.netvio.core.cs3

data class Cs3Repo(val url: String, val name: String)

data class Cs3ProviderState(
    val name: String,
    val lang: String?,
    val hasMainPage: Boolean,
    val supportedTypes: List<String>,
    val enabled: Boolean,
)

data class Cs3PluginState(
    val id: String,
    val name: String,
    val version: Int,
    val installedVersion: Int?,
    val iconUrl: String?,
    val description: String?,
    val language: String?,
    val repoUrl: String,
    val installed: Boolean,
    val enabled: Boolean,
    val providers: List<Cs3ProviderState>,
)

data class Cs3Item(
    val pluginId: String,
    val providerName: String,
    val name: String,
    val url: String,
    val posterUrl: String?,
    val type: String,
    val year: Int?,
    val posterHeaders: Map<String, String> = emptyMap(),
)

data class Cs3Section(val name: String, val items: List<Cs3Item>)

data class Cs3CatalogSection(
    val pluginId: String,
    val pluginName: String,
    val providerName: String,
    val sectionName: String,
)

data class Cs3Episode(
    val data: String,
    val name: String?,
    val season: Int?,
    val episode: Int?,
    val posterUrl: String?,
    val description: String?,
)

data class Cs3Detail(
    val name: String,
    val posterUrl: String?,
    val backgroundUrl: String?,
    val logoUrl: String?,
    val year: Int?,
    val plot: String?,
    val score: Double?,
    val durationMinutes: Int?,
    val tags: List<String>,
    val cast: List<String>,
    val type: String,
    val dataUrl: String?,
    val episodes: List<Cs3Episode>,
    val recommendations: List<Cs3Item>,
    val posterHeaders: Map<String, String> = emptyMap(),
)

data class Cs3Subtitle(val lang: String, val url: String)

data class Cs3Link(
    val url: String,
    val name: String,
    val source: String,
    val quality: Int,
    val referer: String?,
    val headers: Map<String, String>,
    val isM3u8: Boolean,
    val isDash: Boolean,
    val subtitles: List<Cs3Subtitle>,
)
