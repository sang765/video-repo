# usanami-plugins

Plugin Tsuki mã nguồn mở cho [Usanami](https://github.com/UsagiApp/Usanami) (package `tsuki.*`, tương thích Unm-Tsuki 1.0.3).

## Danh sách plugin

| Plugin | Nguồn | Loại | Ngôn ngữ | Tệp phát hành |
| --- | --- | --- | --- | --- |
| HentaiZ | `hentaiz.taxi` + mirror | Hentai | vi | `hentaiz-plugin.jar` |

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

## Cài đặt

Tải `hentaiz-plugin.jar` ở mục [Releases](../../releases/latest), sau đó:

1. Mở Usanami → **Cài đặt → Nguồn → Plugin**.
2. Chọn `hentaiz-plugin.jar` để nhập.
3. Chọn nguồn **HentaiZ** trong danh sách nguồn.

Thủ công (nếu cần): chép jar vào `/data/data/org.draken.usanami/files/plugins/` (bản debug: `org.draken.usanami.debug`), rồi khởi động lại app.

## Phát triển

Yêu cầu: JDK 17. Gradle wrapper tự tải Gradle 8.14.3; các thư viện (Unm-Tsuki 1.0.3 qua JitPack, jsoup, okhttp, coroutines, org.json) do Gradle quản lý.

```bash
./gradlew liveTest      # 50 kiểm tra với site thật (cần mạng)
./gradlew dexJar        # build classes rồi D8 → dist/hentaiz-plugin.jar
./gradlew clean dexJar  # build sạch
```

- `dexJar` dùng R8/D8 8.13.25 (lấy từ Google Maven qua Gradle) và `android.jar` trong `$ANDROID_HOME`/`$ANDROID_SDK_ROOT` hoặc `~/Android/Sdk` (có thể chỉ định `ANDROID_JAR=/path/to/android.jar`). Nếu không tìm thấy `android.jar`, D8 vẫn chạy nhưng chỉ cảnh báo thiếu thư viện nền.
- Plugin **không** đóng gói các thư viện phụ thuộc (kotlin-stdlib, jsoup, okhttp, coroutines, org.json...) vì app đã cung cấp lúc chạy.
- `PluginClassLoader` của Usanami ủy quyền các lớp `tsuki.*` cho app; plugin chỉ đóng gói những lớp Tsuki không có trong AAR: `tsuki.MangaParserFactoryKt`, `tsuki.model.MangaParserSource`, `tsuki.site.all.HentaiZParser*`.

### Cấu trúc

```
src/main/kotlin/tsuki/model/MangaParserSource.kt   enum nguồn (HENTAIZ)
src/main/kotlin/tsuki/MangaParserFactory.kt        MangaParserSource.newParser(context)
src/main/kotlin/tsuki/site/all/HentaiZParser.kt    parser chính
src/test/kotlin/tsuki/site/all/HentaiZLiveTest.kt  test sống với MediaLoaderContext giả lập
.github/workflows/release.yml                      release tự động cho nhánh main
dist/hentaiz-plugin.jar                            kết quả build (không commit)
```

## Release

Workflow [`.github/workflows/release.yml`](.github/workflows/release.yml) **chỉ chạy khi có commit được push lên nhánh `main`** (và chỉ release từ `main`, kể cả khi chạy tay bằng `workflow_dispatch` từ nhánh khác).

Mỗi lần push lên `main`:

1. Cài JDK 17, chạy `./gradlew dexJar`.
2. Tính tag `v<version>-main.<số commit>` (ví dụ `v1.0.0-main.12`).
3. Tạo GitHub Release mới (hoặc cập nhật asset nếu tag đã tồn tại) kèm `hentaiz-plugin.jar`.

Quyền cần thiết: `contents: write` (đã khai báo trong workflow, dùng `GITHUB_TOKEN` mặc định, không cần secret thêm).

## Giấy phép

[GPL-3.0](LICENSE) — đồng bộ với Unm-Tsuki và Usanami. Dự án sử dụng API của [Unm-Tsuki](https://github.com/UsagiApp/Unm-Tsuki) (GPL-3.0).
