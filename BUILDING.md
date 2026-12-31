# Сборка и проверка

## Собрать приложение

Нужны JDK 17 и Android SDK (платформа 34).

```bash
./gradlew :app:assemblePlayerDebug      # можно сразу поставить на устройство
./gradlew :app:assemblePlayerRelease    # без ключа получится неподписанный APK
```

Готовые файлы: `app/build/outputs/apk/player/`. Свой ключ для подписи описывается в `app/keystore/keystore_config`: `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. Приложение, подписанное другим ключом, не встанет поверх нашего: сначала удалите наше.

## Проверить, что APK собран из этого кода

1. Скачайте исходный код архивом и соберите `assemblePlayerRelease`. Если вы взяли код через `git clone`, сначала выполните `git remote remove origin`: адрес репозитория попадает в сборку. Готовую сборку делает и GitHub, она лежит во вкладке Actions.
2. Сравните с выложенным APK:

   ```bash
   python movixio/compare.py Movixio-Player-1.0.8.apk app/build/outputs/apk/player/release/app-player-release-unsigned.apk
   ```

Скрипт сравнивает все файлы внутри APK, кроме подписи. Отличаться может только `assets/dexopt/baseline.profm`: это служебный файл для ускорения запуска, кода в нём нет. Выпуск 1.0.8 проверен: все 1926 файлов совпали. Он собран из коммита [6277f47](https://github.com/movixioApp/movixio-android/commit/6277f47238892f0819c528cd28f78f90405b43b6): возьмите код оттуда. Позже обновились таблицы языков (`be.js`, `en.js` и `uk.js` в `assets/mx`), в сборке из свежего кода отличаются и они.

| Версия | SHA-256 |
| --- | --- |
| 1.0.8 | `f7d8a77259400f765777319d189ca5df3457de9ac3c8e291e37e70fca5773a04` |
| 1.0.7 | `3e3a617f40112432e104875d2db3fdeb86e5fe2d92da6f9ba21f9f7cf6cc4450` |
| 1.0.6 | `a43967218c2d9cf2f0da34b1bd179826f6e9382a5b540b00c2afdd088187f988` |
| 1.0.5 | `13015375d17074971620a29fedc8e54f7598b490a63168fdbffe045023668e96` |

## Что здесь наше

Всё остальное написали авторы [LAMPA для Android](https://github.com/lampa-app/LAMPA), их история коммитов сохранена.

| Где | Что |
| --- | --- |
| `app/src/mxengine` | видеоплеер на Media3, Chromecast, звук при выключенном экране, запасной декодер |
| `app/src/main/java/top/rootu/lampa/movixio` | загрузки, работа без интернета, связь со страницей сервера |
| `app/src/player` | настройки приложения «Movixio Плеер» |
| `app/src/player/assets/mx` | собранный интерфейс плеера. Его код: [movixioApp/movixio](https://github.com/movixioApp/movixio/tree/main/tools/player-ui), обновляется скриптом `movixio/ui.mjs` |
| `app/src/mxbrand` | иконки и картинки |
| `tools/mxvideo` | код и сборка запасного видеодекодера `libmxvideo.so` |

В файлах LAMPA изменения небольшие, их видно в сравнении с `lampa-app/LAMPA`.
