# Авторы и лицензии

**Movixio Плеер** сделан на основе [LAMPA для Android](https://github.com/lampa-app/LAMPA). Права на её код принадлежат её авторам, лицензия в её репозитории не указана. Поэтому и у приложения в целом нет открытой лицензии: код показан, чтобы его можно было проверить. Приложение открывает клиент [Lampa](https://github.com/yumata/lampa) (автор Yumata, GPL-2.0) с сервера, который вы выбрали: сам клиент в приложение не входит. Movixio не связан с авторами этих проектов и не одобрен ими.

## Входит в приложение

| Компонент | Лицензия |
| --- | --- |
| [FFmpeg](https://ffmpeg.org) 7.1.3, видеодекодеры, в `libmxvideo.so` | LGPL-2.1 или новее. Собран без частей под GPL, сценарий сборки и наш код в папке [tools/mxvideo](tools/mxvideo), исходный код: <https://ffmpeg.org/releases/ffmpeg-7.1.3.tar.xz> |
| [dav1d](https://code.videolan.org/videolan/dav1d) 1.5.2, в `libmxvideo.so` | BSD-2-Clause |
| [Jellyfin AndroidX Media, FFmpeg decoder](https://github.com/jellyfin/jellyfin-androidx-media) 1.3.1+2, звук | GPL-3.0 |
| [AndroidX Media3](https://github.com/androidx/media) 1.3.1 и библиотеки AndroidX, Material Components | Apache-2.0 |
| [OkHttp](https://github.com/square/okhttp) 3.12, [Gson](https://github.com/google/gson), [Lottie](https://github.com/airbnb/lottie-android) | Apache-2.0 |
| [Kotlin](https://github.com/JetBrains/kotlin) и kotlinx.coroutines | Apache-2.0 |
| [Glide](https://github.com/bumptech/glide) | BSD, MIT, Apache-2.0 |
| [Conscrypt](https://github.com/google/conscrypt), [NetCipher](https://github.com/guardianproject/NetCipher) | Apache-2.0 |
| [Rhino](https://github.com/mozilla/rhino) | MPL-2.0 |
| [Brotli](https://github.com/google/brotli) | MIT |
| [Crosswalk](https://github.com/crosswalk-project/crosswalk), общая библиотека | BSD |
| Google Cast SDK | [условия Google](https://developers.google.com/cast/docs/terms) |
| Плеер Movixio, внутри [React](https://react.dev) и [Motion](https://motion.dev) (MIT) | AGPL-3.0, исходный код: [movixioApp/movixio](https://github.com/movixioApp/movixio/tree/main/tools/player-ui) |

Файлы в папке `tools/mxvideo` написаны для Movixio и распространяются по LGPL-2.1 или новее, как и сам FFmpeg.

## Данные

*This product uses the TMDB API but is not endorsed or certified by TMDB.*

Названия и знаки других проектов и служб принадлежат их владельцам.
