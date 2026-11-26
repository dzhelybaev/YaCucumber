# YaCucumber для Android

YaCucumber управляет ригами через Яндекс Диск. В приложении доступны вход через Яндекс ID, проверка доступа к Диску, выбор темы и просмотр журнала рига.

Чтобы найти этот файл в Android Studio, переключите режим левой панели с **Android** на **Project** и откройте `README.md` в корне открытого проекта. Для просмотра форматированного текста выберите **Preview** в редакторе.

## Сборка в Windows

1. Откройте папку `android` в Android Studio. Установите Android SDK Platform 36 и Build Tools 36.0.0 через **SDK Manager**.
2. Для тестовой сборки выполните в PowerShell из папки `android`:

   ```powershell
   .\gradlew.bat :app:assembleDebug
   ```

Готовый файл находится в `app/build/outputs/apk/debug/app-debug.apk`.

[Основной README](../README.md) содержит настройку Яндекс ID, сборку ISO и ссылки на версии проекта.
