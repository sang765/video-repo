package tsuki

import tsuki.core.MediaParserWrapper
import tsuki.model.MangaParserSource
import tsuki.site.vi.AnimeVietSubParser
import tsuki.site.vi.HentaiZParser

public fun MangaParserSource.newParser(context: MediaLoaderContext): MediaParser = when (this) {
	MangaParserSource.HENTAIZ -> HentaiZParser(context)
	MangaParserSource.ANIMEVIETSUB -> AnimeVietSubParser(context)
}.let {
	require(it.source == this) {
		"Cannot instantiate media parser: $name mapped to ${it.source}"
	}
	MediaParserWrapper(it)
}
