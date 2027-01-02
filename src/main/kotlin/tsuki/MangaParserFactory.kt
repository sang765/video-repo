package tsuki

import tsuki.core.MediaParserWrapper
import tsuki.model.MangaParserSource
import tsuki.site.en.AnimeOnsenParser
import tsuki.site.en.Rule34VideosParser
import tsuki.site.en.XVideosParser
import tsuki.site.vi.AnimeVietSubParser
import tsuki.site.vi.HHPandaParser
import tsuki.site.vi.HentaiZParser

public fun MangaParserSource.newParser(context: MediaLoaderContext): MediaParser = when (this) {
	MangaParserSource.HENTAIZ -> HentaiZParser(context)
	MangaParserSource.ANIMEVIETSUB -> AnimeVietSubParser(context)
	MangaParserSource.HHPANDA -> HHPandaParser(context)
	MangaParserSource.ANIMEONSEN -> AnimeOnsenParser(context)
	MangaParserSource.RULE34VIDEOS -> Rule34VideosParser(context)
	MangaParserSource.XVIDEOS -> XVideosParser(context)
}.let {
	require(it.source == this) {
		"Cannot instantiate media parser: $name mapped to ${it.source}"
	}
	MediaParserWrapper(it)
}
