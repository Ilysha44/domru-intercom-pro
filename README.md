<div align="center">

# 🏠 Дом.ру Интерком Pro

**Быстрый, лёгкий и современный клиент для умного домофона Дом.ру / ЭР-Телеком (`myhome.proptech.ru`) для Windows 10/11 и Android.**

[![Release](https://img.shields.io/github/v/release/Ilysha44/domru-intercom-pro?style=for-the-badge&color=3b82f6&label=Release)](https://github.com/Ilysha44/domru-intercom-pro/releases/latest)
[![Windows EXE](https://img.shields.io/badge/Windows_EXE-Standalone-0284c7?style=for-the-badge&logo=windows11&logoColor=white)](https://github.com/Ilysha44/domru-intercom-pro/releases/latest/download/DomruIntercomPro-Windows.exe)
[![Android APK](https://img.shields.io/badge/Android_APK-~119_KB-10b981?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Ilysha44/domru-intercom-pro/releases/latest/download/DomruIntercomPro.apk)
[![SIP Latency](https://img.shields.io/badge/SIP_Вызов-~0.1_сек-e11d48?style=for-the-badge)](#возможности)
[![CI](https://img.shields.io/github/actions/workflow/status/Ilysha44/domru-intercom-pro/ci.yml?style=for-the-badge&label=CI)](https://github.com/Ilysha44/domru-intercom-pro/actions)

[**⬇ Скачать Windows EXE**](https://github.com/Ilysha44/domru-intercom-pro/releases/latest/download/DomruIntercomPro-Windows.exe) · [**⬇ Скачать Android APK**](https://github.com/Ilysha44/domru-intercom-pro/releases/latest/download/DomruIntercomPro.apk) · [**📦 Все релизы**](https://github.com/Ilysha44/domru-intercom-pro/releases) · [**🛠 Сборка APK**](#сборка-android-apk-из-исходников)

</div>

---

## 📱 Нативный Android-клиент (~119 КБ, ноль сторонних зависимостей)

Написан на чистом Android SDK (Java + `MediaCodec` + прямой TCP SIP) — без рекламы, трекеров и тяжёлых фреймворков. Запускается мгновенно, держит видео ~200 мс и **отключает вибрацию и рингтон за 0 мс** в момент открытия двери.

<div align="center">
  <img src="docs/images/android-showcase.png" alt="Android-приложение Дом.ру Интерком Pro: главный экран, входящий SIP-звонок и 2D IMU-радар" width="100%" />
</div>

<br />

<div align="center">
  <img src="docs/images/android-fullscreen.png" alt="Полноэкранный плеер Android с таймлайном архива, ограниченным квотой хранения" width="96%" />
</div>

---

## 💻 Windows 11 Desktop-клиент

Тёмный интерфейс в стиле **UniFi Protect / Windows 11** (`CustomTkinter` + `libVLC` + `ffmpeg` + `pywin32`), прямой RTSP/FLV-поток с минимальной задержкой, режим мультикамеры, YouTube-превью на таймлайне и «умный сон» в системном трее (0% CPU в фоне).

<div align="center">
  <img src="docs/images/desktop-showcase.png" alt="Windows 11 Desktop клиент Дом.ру Интерком Pro" width="100%" />
</div>

---

## ✨ Возможности

| Функция | 💻 Windows Desktop | 📱 Android APK |
|---|:---:|:---:|
| **Мгновенные входящие вызовы по прямому TCP SIP (~0.1 сек)** | ✅ | ✅ |
| **0 мс стоп вибрации/рингтона + `486 Busy` при открытии двери** | ✅ | ✅ |
| **Встроенный видеоплеер низкой задержки (H.264 + звук)** | ✅ `libVLC` | ✅ `MediaCodec` (~200 мс) |
| **Полноэкранный архив с жёстким лимитом квоты камеры + `1x/2x/4x`** | ✅ + YouTube-превью | ✅ + таймлайн |
| **Мультиаккаунт (несколько подъездов/договоров)** | ✅ + Мульти 2–4 камеры (`G`) | ✅ быстрый переключатель |
| **Вход по номеру телефона и SMS с автоопределением всех ID** | ✅ | ✅ |
| **Режим курьера (автооткрытие следующего звонка на 5–60 мин)** | ✅ | ✅ |
| **Защита от случайного открытия двери (2 клика) и «Не беспокоить»** | ✅ | ✅ |
| **Настройки по разделам + живой поиск** | ✅ 7 разделов | ✅ 5 вкладок |
| **Обновления с GitHub прямо внутри приложения** | ✅ самообновление | ✅ `PackageInstaller` + автоочистка |
| **🧪 Внутренние датчики телефона `(X, Y, Z)` + 2D-радар возврата** | — | ✅ (компас + шаги + барометр) |
| **Скриншоты, клипы MP4 (`ffmpeg`), встроенная Галерея и PiP** | ✅ | — |

---

## 📱 Установка на Android

1. Скачайте последний готовый [**DomruIntercomPro.apk**](https://github.com/Ilysha44/domru-intercom-pro/releases/latest/download/DomruIntercomPro.apk) из GitHub Releases.
2. Установите APK на телефон (Android 8.0+).
3. Войдите через **Настройки → Вход по SMS** (телефон → выбор адреса → код из SMS) — все ID домофона, камеры и квота архива определятся автоматически.
4. Все следующие версии можно скачивать и устанавливать **прямо внутри приложения** — временный пакет удаляется автоматически, папка «Загрузки» остаётся чистой.

> **Про Google Play Protect:** так как приложение распространяется напрямую (не через Google Play) и поддерживает встроенную установку обновлений (`REQUEST_INSTALL_PACKAGES`), Play Protect может показать предупреждение о неизвестном разработчике. Исходный код полностью открыт в папке [`android/`](android/) — при желании можно за 3 секунды собрать и подписать APK самостоятельно своим ключом.

---

## 💻 Быстрый старт (Windows)

### Вариант 1 — Готовый EXE (рекомендуется, Python не нужен!)
1. Убедитесь, что установлен **[VLC Media Player (64-bit)](https://www.videolan.org/vlc/)** (нужен для воспроизведения видеопотока).
2. Скачайте [**DomruIntercomPro-Windows.exe**](https://github.com/Ilysha44/domru-intercom-pro/releases/latest/download/DomruIntercomPro-Windows.exe) из последнего релиза и запустите.
3. Все настройки (`config.json`) и записи (`captures/`) хранятся портабельно рядом с `.exe`. *(Опционально: [FFmpeg](https://ffmpeg.org/) в `PATH` добавляет скачивание MP4-клипов и кадров из архива.)*

### Вариант 2 — Запуск из исходников Python
1. **Windows 10 / 11**, **Python 3.10+**, **[VLC Media Player (64-bit)](https://www.videolan.org/vlc/)** и **[FFmpeg](https://ffmpeg.org/)** в `PATH`.

```bash
git clone https://github.com/Ilysha44/domru-intercom-pro.git
cd domru-intercom-pro
pip install -r requirements.txt
python domru.py
```

При первом запуске создастся локальный `config.json` (добавлен в `.gitignore`) и откроется окно **Настроек**:

- **Способ 1 — Вход по SMS (30 секунд):** введите номер телефона (`+7...`) → **«Найти аккаунт»** → выберите адрес → **«Получить SMS»** → введите код → **«Войти»**. Токен, `Place ID`, `Door ID` и `Camera ID` подтянутся сами.
- **Способ 2 — Bearer Token вручную:** вставьте токен из заголовка `Authorization: Bearer ...` к `myhome.proptech.ru` и нажмите **«Автоопределить ID»**.

Для запуска без консольного окна используйте `start.bat` или `pythonw domru.py` (флаг `--tray` запускает тихо в системном трее).

> ⚠️ **Безопасность:** никогда не передавайте свой `Bearer Token` и файл `config.json` — токен даёт доступ к просмотру камеры и открытию двери вашего подъезда.

---

<details>
<summary><b>⌨️ Горячие клавиши (Windows Desktop)</b></summary>

<br />

| Клавиша | Действие |
|---|---|
| `O` | Открыть дверь подъезда |
| `Space` | Пауза / Продолжить |
| `M` | Включить / Выключить звук |
| `Z` | Цифровой зум видео (`1x / 1.5x / 2.5x / 4x`) |
| `S` | Скриншот (сохраняется в Галерею) |
| `R` | Запись HD-видео в MP4 (`ffmpeg`) |
| `L` | Вернуться в прямой эфир (`LIVE`) |
| `←` / `→` | Перемотка архива `-15с` / `+15с` |
| `P` | Мини-режим (PiP) в углу экрана |
| `T` | Закрепить поверх всех окон |
| `E` | Показать / Скрыть боковую панель |
| `G` | Режим Мультикамера (2–4 камеры / 1x) |
| `F` / `Esc` | Полный экран / Выход |
| `Ctrl+,` | Открыть настройки |
| `Ctrl+Q` | Полный выход из приложения и трея |

</details>

<details id="сборка-android-apk-из-исходников">
<summary><b>🛠 Сборка Android APK из исходников (без Gradle, ~3 сек)</b></summary>

<br />

Сборка использует только стандартные инструменты Android SDK (`aapt2`, `javac --release 11`, `d8`, `zipalign`, `apksigner`):

```powershell
cd android
powershell -ExecutionPolicy Bypass -File .\build_apk.ps1
```

Готовый подписанный (v2+v3) файл появится в `android/DomruIntercomPro.apk`.

</details>

<details>
<summary><b>📂 Структура проекта</b></summary>

<br />

```text
domru-intercom-pro/
├── domru.py                     # Desktop UI, VLC-плеер, таймлайн с YouTube-превью, Галерея
├── api.py                       # REST API Дом.ру (SMS-вход, автоопределение, архив, SIP)
├── modals.py                    # Настройки с поиском, зум-просмотрщик фото, справка
├── sip_client.py                # Прямой TCP SIP-клиент (~0.1с оповещение, 486 Busy)
├── tray.py                      # Иконка системного трея Windows и автозапуск
├── updater.py                   # Проверка и установка обновлений с GitHub
├── icons.py                     # Векторные иконки и превью
├── android/                     # Нативный Android-клиент (~119 КБ APK, 0 зависимостей)
│   ├── src/.../MainActivity.java
│   ├── src/.../FullscreenPlayerActivity.java
│   ├── src/.../FlvHardwarePlayer.java
│   ├── src/.../DomruSipClient.java
│   ├── src/.../SipForegroundService.java
│   ├── src/.../IncomingCallActivity.java
│   ├── src/.../ProximityGyroController.java
│   ├── src/.../ImuRadarView.java
│   ├── src/.../InAppUpdater.java
│   ├── src/.../SettingsActivity.java
│   └── build_apk.ps1
├── docs/images/                 # Превью-скриншоты в рамках устройств для README
└── .github/workflows/           # CI-проверка и автоматическая публикация GitHub Releases
```

</details>

---

## ⚖️ Отказ от ответственности

Проект использует неофициальное API мобильного клиента и предназначен исключительно для личного использования с собственным аккаунтом. Никакие личные учётные данные, токены или адреса в репозитории не хранятся.
