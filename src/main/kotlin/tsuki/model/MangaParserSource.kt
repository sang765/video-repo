package tsuki.model

public enum class MangaParserSource(
	override val title: String,
	override val locale: String,
	override val contentType: ContentType,
	override val isBroken: Boolean,
) : MediaSource {
	HENTAIZ("HentaiZ", "vi", ContentType.HENTAI, false),
	ANIMEVIETSUB("AnimeVietSub", "vi", ContentType.ANIME, false),
	HHPANDA("HHPanda", "vi", ContentType.DONGHUA, false),
	ANIMEONSEN("AnimeOnsen", "all", ContentType.ANIME, false),
	RULE34VIDEOS("Rule34Videos", "en", ContentType.HENTAI, false),
	XVIDEOS("XVideos", "en", ContentType.ADULT_MOVIE, false),
	;
}
