# mxvideo

Запасной видеодекодер приложения: `libmxvideo.so` с декодерами FFmpeg и dav1d. Лицензия: LGPL-2.1 или новее.

Сборка в Git Bash на Windows или в Linux. Нужны Android NDK 27, meson и исходники [FFmpeg 7.1.3](https://ffmpeg.org/releases/ffmpeg-7.1.3.tar.xz) и [dav1d 1.5.2](https://downloads.videolan.org/pub/videolan/dav1d/1.5.2/dav1d-1.5.2.tar.xz).

```bash
bash dav1d.sh <папка dav1d> <рабочая папка dav1d>
DAV1D=<папка dav1d> DAV1D_WORK=<рабочая папка dav1d> OUT=<куда положить> bash build.sh <папка FFmpeg> <рабочая папка>
```

Рабочие папки: без пробелов и только латиницей. Чтобы проверить свою сборку, замените ею `lib/<архитектура>/libmxvideo.so` в APK и подпишите файл своим ключом.
