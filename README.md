# usanami-plugins

Plugin Tsuki mã nguồn mở cho [Usanami](https://github.com/UsagiApp/Usanami) (package `tsuki.*`, tương thích Unm-Tsuki 1.3.0).

## Danh sách plugin

| Plugin | Nguồn | Loại | Ngôn ngữ | Tệp phát hành |
| --- | --- | --- | --- | --- |
| HentaiZ | `hentaiz.taxi` + mirror | Hentai | vi | `sang765.jar` |
| AnimeVietSub | `animevietsub.zone` | Anime | vi | `sang765.jar` |
| HHPanda | `hhpanda.st` | Donghua | vi | `sang765.jar` |
| AnimeOnsen | `www.animeonsen.xyz` | Anime | all | `sang765.jar` |
| Rule34Videos | `rule34video.com` | Hentai | en | `sang765.jar` |
| XVideos | `www.xvideos.com` | Phim người lớn (`ADULT_MOVIE`) | en | `sang765.jar` |

### HentaiZ

- **Domain**: `hentaiz.taxi` (mặc định), `hentaiz2.com`, `hentaivs.cam`, `hentaiz.mov`, `hentaiz.to`. Các mirror dùng chung dữ liệu và remote function `1edhnia`.
- **Duyệt / tìm kiếm**: `/browse` 24 mục/trang; sắp xếp `publishedAt_desc` (mặc định), `views_desc`, `title_asc`, `title_desc`.
- **Bộ lọc**: nhiều tag (AND), loại trừ tag, tìm kiếm kèm bộ lọc, năm, studio (`studios`), tác giả (chữ thường, khoảng trắng → `-`).
- **Chi tiết**: tiêu đề, mô tả và thời lượng từ JSON-LD `VideoObject`, tag từ `/genres/`, studio từ `/studios/`, ảnh bìa `og:image`, ngày đăng, tên thay thế (`alternativeTitles`).
- **Danh sách tập**: remote `getSeriesEpisodes` (giải mã định dạng devalue), fallback về tập hiện tại nếu remote lỗi.
- **Nguồn phát**: trích `playlistUrl` (m3u8/HLS) từ payload SvelteKit; ưu tiên AVC trước HEVC, chất lượng cao trước (720p → 480p), kèm thumbnail.
- **Tập cũ chỉ có bản nhúng**: khi không có `playlistUrl`, parser gọi remote `getEpisodeEmbedUrl`, lấy UUID từ player `x.haiten.org`, tải tài liệu mã hóa AES-CTR từ `x.mimix.cc/watch/{uuid}` (khóa SHA-256 của UUID), giải mã để lấy `segmentDomains` rồi đọc `master.m3u8` và tách từng chất lượng (1080p/720p/480p...).
- **Bộ lọc thể loại**: lấy `allGenres` (72 thể loại) từ payload trang watch, cache trong bộ nhớ; fallback JSON-LD `/genres/`.
- **Giới hạn**: tập nhúng dùng `streamType: "tiktok"` sẽ thử `master_tiktok.m3u8`; nếu CDN chặn hoặc đổi định dạng mã hóa thì parser trả về danh sách rỗng thay vì lỗi.

### AnimeVietSub

- **Domain**: `animevietsub.zone`. Cookie phiên (`rocket-loader` 403 kèm `Set-Cookie`) được parser tự lưu và gửi lại, thử tối đa 4 lần.
- **Duyệt / tìm kiếm**: 30 mục/trang; `anime-moi/`, thể loại `the-loai/{slug}/`, tìm kiếm `tim-kiem/{query}/`; trang > 1 dùng `trang-{n}.html`; sắp xếp `sort=latest` (mặc định), `view`, `rating`, `nameaz`, `nameza`.
- **Bộ lọc**: một tag thể loại (47 thể loại lấy từ trang chủ, cache trong bộ nhớ).
- **Gợi ý tìm kiếm**: triển khai `MediaParserSearchSuggestionProvider`; khi người dùng gõ, parser tìm qua trang tìm kiếm hiện có và trả gợi ý gồm tiêu đề, URL, ảnh bìa và phụ đề (tập/"Hoàn tất" • chất lượng như `HD`); truy vấn rỗng trả danh sách rỗng. App tự xử lý debounce.
- **Chi tiết**: tiêu đề, tên thay thế (`h2.SubTitle`), poster (`/poster/`), banner (`/big_banner/`), mô tả, rating (thang 10 → 0..1), thể loại, đạo diễn, trạng thái (`Full`/`Hoàn thành` → `FINISHED`, `đang chiếu`/`Cập nhật` → `ONGOING`...).
- **Danh sách tập**: tải `xem-phim.html` của phim (fallback về link tập trên trang phim), gộp mọi nhóm server, khử trùng theo URL và theo số tập, sắp xếp tăng dần (tập không rõ số xếp cuối). Hỗ trợ cả phim lẻ (`Tập Full`).
- **Nguồn phát**: đọc `window.PLAYER_DATA` (link trực tiếp hoặc URL iframe/embed), gọi `/ajax/player` (hash + id), thử các server dự phòng `/ajax/player` (`backup=1`, `backuplinks=1`), và best-effort dò URL `.m3u8`/`.mp4`/`.mpd` trong trang embed (tối đa 3 ứng viên, timeout 8 giây). Phơi nguồn qua cả `getVideoSources` lẫn `getPages`/`getPageUrl`.
- **Đổi server**: `getVideoServers(episode)` liệt kê các server trong danh sách dự phòng của tập (ví dụ `DU`, `DU #2`, `HDX(ADS)`; id dạng `data-id:data-sv:data-play`, mặc định `0:0:api`) và cache danh sách 5 phút. `getVideoSources(episode, serverId)` / `getPages(episode, serverId)` gọi `/ajax/player` với đúng server được chọn; `serverId = null` giữ luồng chính → dự phòng như cũ. App dùng API này để hiện nút chọn server khi có từ 2 server trở lên và ghi nhớ lựa chọn theo nguồn.
- **Giới hạn**: phần lớn tập trả về player iframe bên thứ ba (`storage.googleapiscdn.com`, `abyssplayer.com`) có Cloudflare Turnstile và proof phiên WASM (`avs-core`), không thể vượt qua từ plugin OkHttp. Khi đó `getVideoSources` trả danh sách rỗng (không trả URL iframe/embed như thể là link phát được). Chưa xác minh phát được luồng thật nào.

### HHPanda

- **Loại**: Donghua (`ContentType.DONGHUA`, dùng từ Unm-Tsuki 1.3.0).
- **Domain**: `hhpanda.st`; User-Agent desktop Chrome. Không yêu cầu cookie/đăng nhập; nếu gặp Cloudflare sẽ đẩy `CloudFlareProtectedException` cho app mở WebView.
- **Duyệt / tìm kiếm**: 20 mục/trang; mới cập nhật `/moi-cap-nhat[/page/{n}]` (mặc định), phổ biến `/most-viewed[/page/{n}]`, thể loại `/the-loai/{slug}[/page/{n}]`, tìm kiếm `/?s={query}` (trang > 1 dùng `/page/{n}?s={query}`).
- **Bộ lọc**: một tag thể loại (11 thể loại lấy từ trang chủ, cache trong bộ nhớ, có fallback danh sách cứng).
- **Chi tiết**: tiêu đề `h1.movie_name`, tên khác `h2.org_title`, poster `div.head .first img`, ảnh lớn `og:image`, mô tả từ meta description (fallback `.entry-content`), thể loại `.list_cate a[href*='/the-loai/']`, rating từ `.kk-star-ratings[data-payload]` (`score`/`best` → 0..1), trạng thái `.hh3d-info` (Đang chiếu/Hoàn thành/Tạm ngừng...).
- **Danh sách tập**: lấy các thẻ `a[data-sv][href*='/watch-']`, chỉ giữ bản Vietsub (`data-sv=1`), khử trùng theo URL, sắp xếp tăng dần (giữ tập đặc biệt cùng số như `Tập 124-HTCK1/2`; tập không rõ số xếp cuối).
- **Nguồn phát**: `getVideoServers(episode)` phơi 2 server: `pro` = **1080P** (mặc định) và `vip4kv2` = **4K**. `getVideoSources`/`getPages` đọc trang watch, lấy `data-post-id`/`data-ep`/`data-sv` của tập đang active, gọi `player/player.php?action=dox_ajax_player` để lấy iframe `streamfree.vip/embed/v/...`, rồi giải mã giao thức phát lại: ECDH P-256 + HKDF-SHA256 + AES-256-GCM báo cáo/giải mã `POST /embed/api/playback` (AAD = video id, response có thể gzip). Playlist HLS và khóa AES-128 được trả về inline trong response (fetch trực tiếp playlist bị 401), nên parser mở một proxy loopback cục bộ phục vụ master/media playlist đã viết lại và endpoint key; segment trỏ thẳng tới CDN `photos.donghuavip24.com` (hỗ trợ Range). Không có phụ đề.
- **Giới hạn**: hai server `tiktik`/`vip4k` của site trả về embed `vt` với engine `parts` (worker multipart tùy biến) nên chưa hỗ trợ và không được phơi ra; chỉ dùng bản Vietsub (`sv=1`), bỏ qua bản Thuyết Minh (`sv=2`).

### AnimeOnsen

- **Domain**: `www.animeonsen.xyz` (SPA gọi API `api.animeonsen.xyz`); User-Agent desktop Chrome. Mỗi request API cần bearer token suy ra từ cookie `ao.session` (base64, mỗi ký tự +1) mà trang chủ đặt; parser cache token 30 phút và tự lấy lại khi gặp 401.
- **Duyệt / tìm kiếm**: 30 mục/trang; mới thêm `/v4/content/index?start=..&limit=..` (mặc định), thể loại `/v4/content/index/genre/{slug}` (API trả toàn bộ danh sách nên parser cache theo thể loại và phân trang cục bộ), tìm kiếm qua Meilisearch `search.animeonsen.xyz/indexes/content/search` (hỗ trợ offset, token lấy từ meta trang chủ, có fallback cứng).
- **Bộ lọc**: một tag thể loại (74 thể loại lấy từ `/genres`, cache trong bộ nhớ, có fallback danh sách cứng).
- **Chi tiết**: tiêu đề ưu tiên tiếng Anh (`content_title_en`, tên gốc vào `altTitles`), poster `/v4/image/210x300/{id}`, banner `/v4/image/1200x360/{id}?blur=5`, mô tả/tag/trạng thái/điểm từ `mal_data` (`mean_score` thang 10 → 0..1).
- **Danh sách tập**: `/v4/content/{id}/episodes` (map số tập → tên), fallback sinh tập 1..`total_episodes` nếu lỗi/rỗng.
- **Nguồn phát**: `/v4/content/{id}/video/{ep}` → manifest DASH trên `cdn.animeonsen.xyz` (format `dash`, chất lượng dò `maxHeight|height` trong MPD, fallback `auto`) và danh sách phụ đề ASS đa ngôn ngữ (mặc định ưu tiên ngôn ngữ thiết bị, rồi `en-US`, rồi track đầu). CDN yêu cầu `Referer` trang chủ, phụ đề cần thêm bearer token → parser mở proxy loopback `AnimeOnsenLocalProxy` phục vụ manifest, segment tương đối và phụ đề (forward Range, lấy token hiện tại qua callback).
- **Giới hạn**: cần mạng tới cả trang chủ, API, CDN và Meilisearch; nếu token hết hạn hoặc trang chủ đổi cấu trúc meta thì parser tự làm mới khi 401 nhưng có thể trả rỗng nếu bị chặn. Chưa chạy trên thiết bị thật (mới kiểm tra qua `animeOnsenLiveTest`).

### XVideos

- **Domain**: `www.xvideos.com` (mặc định), `www.xvideos2.com`, `www.xvideos3.com`, `www.xvideos.es`; User-Agent desktop Chrome. Dùng `OkHttpClient` riêng (kế thừa DNS/DoH, proxy, TLS, cookie, cache của app nhưng bỏ app interceptor) để tránh lỗi `Error in interceptor: null` khi tải nguồn; dùng HTTP/1.1 và header điều hướng giống trình duyệt.
- **Vượt chặn kết nối (Việt Nam)**: Google DoH chỉ sửa DNS, không vượt được reset TLS/SNI của nhà mạng. Khi domain hiện tại lỗi mạng/5xx, parser tự chuyển sang mirror chính thức của WGCZ (Cloudflare) và nhớ domain đang dùng trong phiên; cũng có thể chọn mirror thủ công trong **Cài đặt nguồn → Tên miền**. Lỗi 5xx được thử lại một lần rồi báo kèm mã từng domain (`XVideos unreachable: ...`) để phân biệt chặn mạng, 500 từ mirror và lỗi VPN.
- **Duyệt / tìm kiếm**: 27 mục/trang; `/new/{page}` (mặc định), `/best/{yyyy-MM}` (phổ biến), thể loại `/c/{slug}`, tag `/tags/{tag}`, tìm kiếm `/?k=...&sort=uploaddate|views|rating` (trang > 1 dùng `p={n-1}`).
- **Bộ lọc**: một tag; danh sách thể loại (`cat:{slug}`) lấy từ trang chủ và cache trong bộ nhớ; lọc tác giả dùng tìm kiếm.
- **Chi tiết**: tiêu đề `h2.page-title`, mô tả, ảnh bìa `og:image`, rating `rating-good-perc` (%), thời lượng và ngày đăng từ JSON-LD `VideoObject`, tag `a.is-keyword` trong `.video-tags-list`, diễn viên `li.model`/`li.main-uploader`.
- **Nguồn phát**: trích `html5player.setVideoUrlHigh` (chất lượng theo `.video-hd-mark`, mặc định HD), `setVideoUrlLow` (SD) và `setVideoHLS` (HLS), khử trùng theo URL, sắp xếp chất lượng cao → HLS → thấp; phơi qua cả `getVideoSources` lẫn `getPages`/`getPageUrl`.
- **Giới hạn**: đã kiểm chứng offline bằng fixture HTML thật; chưa chạy được `xvideosLiveTest` với site thật do mạng/DNS nội bộ chặn `www.xvideos.com`.

## Cài đặt

Tải `sang765.jar` ở mục [Releases](../../releases/latest), sau đó:

1. Mở Usanami → **Cài đặt → Nguồn → Plugin**.
2. Chọn `sang765.jar` để nhập.
3. Chọn nguồn **HentaiZ**, **AnimeVietSub**, **HHPanda**, **AnimeOnsen**, **Rule34Videos** hoặc **XVideos** trong danh sách nguồn.

Thủ công (nếu cần): chép jar vào `/data/data/org.draken.usanami/files/plugins/` (bản debug: `org.draken.usanami.debug`), rồi khởi động lại app.

## Phát triển

Yêu cầu: JDK 17. Gradle wrapper tự tải Gradle 8.14.3; các thư viện (Unm-Tsuki 1.3.0 qua JitPack, jsoup, okhttp, coroutines, org.json) do Gradle quản lý. Khi có checkout `../Unm-Tsuki` cạnh repo này, build tự dùng nó; truyền `-PuseJitPackTsuki=true` để buộc lấy bản JitPack.

```bash
./gradlew liveTest              # 60 kiểm tra HentaiZ với site thật (cần mạng)
./gradlew animeVietSubLiveTest  # 74 kiểm tra AnimeVietSub với site thật (cần mạng)
./gradlew hhpandaLiveTest       # kiểm tra HHPanda với site thật, gồm proxy HLS 1080P/4K (cần mạng)
./gradlew animeOnsenLiveTest     # kiểm tra AnimeOnsen với site thật, gồm proxy DASH + phụ đề (cần mạng)
./gradlew rule34VideosLiveTest  # kiểm tra Rule34Videos với site thật (cần mạng)
./gradlew xvideosLiveTest       # kiểm tra XVideos với site thật (cần mạng)
./gradlew dexJar                # build classes rồi D8 → dist/sang765.jar
./gradlew clean dexJar  # build sạch
```

- `dexJar` dùng R8/D8 8.13.25 (lấy từ Google Maven qua Gradle) và `android.jar` trong `$ANDROID_HOME`/`$ANDROID_SDK_ROOT` hoặc `~/Android/Sdk` (có thể chỉ định `ANDROID_JAR=/path/to/android.jar`). Nếu không tìm thấy `android.jar`, D8 vẫn chạy nhưng chỉ cảnh báo thiếu thư viện nền.
- Plugin **không** đóng gói các thư viện phụ thuộc (kotlin-stdlib, jsoup, okhttp, coroutines, org.json...) vì app đã cung cấp lúc chạy.
- `PluginClassLoader` của Usanami ủy quyền các lớp `tsuki.*` cho app; plugin chỉ đóng gói các lớp không có trong AAR: `tsuki.MangaParserFactoryKt`, `tsuki.model.MangaParserSource` và các parser trong `tsuki.site.*` (kể cả `tsuki.site.vi.hhpanda.*`).

### Cấu trúc

```
src/main/kotlin/tsuki/model/MangaParserSource.kt       enum nguồn (HENTAIZ, ANIMEVIETSUB, HHPANDA, ANIMEONSEN, RULE34VIDEOS, XVIDEOS)
src/main/kotlin/tsuki/MangaParserFactory.kt            MangaParserSource.newParser(context)
src/main/kotlin/tsuki/site/vi/HentaiZParser.kt          parser HentaiZ
src/main/kotlin/tsuki/site/vi/AnimeVietSubParser.kt     parser AnimeVietSub
src/main/kotlin/tsuki/site/vi/HHPandaParser.kt          parser HHPanda
src/main/kotlin/tsuki/site/vi/hhpanda/                  resolver streamfree.vip + proxy HLS loopback
src/main/kotlin/tsuki/site/en/AnimeOnsenParser.kt       parser AnimeOnsen
src/main/kotlin/tsuki/site/en/animeonsen/               proxy DASH/phụ đề loopback cho AnimeOnsen
src/main/kotlin/tsuki/site/en/Rule34VideosParser.kt     parser Rule34Videos
src/main/kotlin/tsuki/site/en/XVideosParser.kt          parser XVideos
src/test/kotlin/tsuki/site/vi/HentaiZLiveTest.kt        test sống HentaiZ với MediaLoaderContext giả lập
src/test/kotlin/tsuki/site/vi/AnimeVietSubLiveTest.kt   test sống AnimeVietSub
src/test/kotlin/tsuki/site/vi/HHPandaLiveTest.kt        test sống HHPanda
src/test/kotlin/tsuki/site/en/AnimeOnsenLiveTest.kt     test sống AnimeOnsen
src/test/kotlin/tsuki/site/en/Rule34VideosLiveTest.kt   test sống Rule34Videos
src/test/kotlin/tsuki/site/en/XVideosLiveTest.kt        test sống XVideos
.github/workflows/release.yml                          release tự động cho nhánh main
dist/sang765.jar                                kết quả build (không commit), chứa mọi parser
```

## Release

Workflow [`.github/workflows/release.yml`](.github/workflows/release.yml) **chỉ chạy khi có commit được push lên nhánh `main`** (và chỉ release từ `main`, kể cả khi chạy tay bằng `workflow_dispatch` từ nhánh khác).

Mỗi lần push lên `main`:

1. Cài JDK 17, chạy `./gradlew dexJar`.
2. Tính tag `v<version>-main.<số commit>` (ví dụ `v1.0.0-main.12`).
3. Tạo GitHub Release mới (hoặc cập nhật asset nếu tag đã tồn tại) kèm `sang765.jar`.

Quyền cần thiết: `contents: write` (đã khai báo trong workflow, dùng `GITHUB_TOKEN` mặc định, không cần secret thêm).

## Giấy phép

[GPL-3.0](LICENSE) — đồng bộ với Unm-Tsuki và Usanami. Dự án sử dụng API của [Unm-Tsuki](https://github.com/UsagiApp/Unm-Tsuki) (GPL-3.0).
