# Сборка KinoCraft

Проект использует Java 25 и Python 3.13. Для сборки нужны Windows x64, .NET Framework 4.8 с компилятором csc.exe, MSVC x64 (Visual Studio или Build Tools, C++20), компоненты CMake и Ninja из Visual Studio, Windows SDK с C++/WinRT. Проверено с MSVC 14.52 и SDK 10.0.26100.0. Серверный компьютер для запуска мода в этом компиляторе не нуждается.

В каталоге `../.dev/clientcheck/libraries` нужны библиотеки подготовленного клиента Minecraft 26.4 с NeoForge 26.4.0.34-beta, включая minecraft-client-patched. Можно указать переменной KINO_CLIENT каталог клиента с подпапкой libraries.

```powershell
python -B build.py
```

Команда компилирует мод и отдельный Windows-процесс WebView2, собирает универсальный JAR, проверяет архив и JSON. Первая сборка скачивает Microsoft.Web.WebView2 версии 1.0.3537.50 из NuGet с проверкой SHA-256. Загруженный SDK хранится в `.dev/sdk.nupkg`. В JAR входят только игровые классы, ресурсы, помощник, его библиотеки и сопроводительные уведомления. Помощник KinoVideo.exe собирается из native/video.cpp. При первой сборке скрипт native/compile.py скачивает заголовок nvEncodeAPI.h из FFmpeg/nv-codec-headers n12.1.14.0 и сверяет SHA-256. Для повторной сборки подходит копия .dev/native/nvEncodeAPI.h. В ту же папку скачиваются AMD AMF 1.4.36 (используются заголовки), Intel oneVPL 2.16.0 (статический диспетчер) и libopus 1.6.1 (статическая библиотека). Архивы проверяются по SHA-256. Сборка Intel и Opus использует генератор Ninja. В JAR включены тексты лицензий. Видеодрайверы в комплект не входят.
