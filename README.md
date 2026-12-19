<div align="center">

<img src=".github/images/byebyedpi-plus-icon.png" alt="ByeByeDPI+" width="144" />

# ByeByeDPI+

**Независимый открытый форк ByeDPIAndroid для локального обхода DPI на Android без прав root — со встроенным Telegram WS прокси, отказоустойчивым DoH и кастомизацией Material 3**

<br/>

**🇷🇺 Русский** &nbsp;|&nbsp; **[ 🇬🇧 English ](README-en.md)**

<br/>

[![Release](https://img.shields.io/badge/release-v0.1.0-0F7E68?style=flat-square)](https://github.com/FershAni/ByeByeDPI-Plus/releases)
[![License: GPL v3](https://img.shields.io/badge/license-GPL--3.0-0C4C6A?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-5.0%2B%20(API%2021)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/FershAni/ByeByeDPI-Plus/releases)
[![Telegram Channel](https://img.shields.io/badge/Канал-%40byebyedpi__plus__news-26A5E4?style=flat-square&logo=telegram&logoColor=white)](https://t.me/byebyedpi_plus_news)
[![Telegram Group](https://img.shields.io/badge/Группа-%40byebyedpi__plus-229ED9?style=flat-square&logo=telegram&logoColor=white)](https://t.me/byebyedpi_plus)
[![CloudTips](https://img.shields.io/badge/Поддержать-CloudTips-10B981?style=flat-square)](https://pay.cloudtips.ru/p/dbcd455b)

</div>

---

Приложение запускает локальный движок `ciadpi` и локальный VPN-туннель (`hev-socks5-tunnel`) прямо на устройстве. Обычный интернет-трафик не перенаправляется через сторонние VPN-серверы и не теряет скорость канала.

> 📣 **Канал новостей и релизов:** [t.me/byebyedpi_plus_news](https://t.me/byebyedpi_plus_news)  
> 💬 **Группа сообщества и стратегий:** [t.me/byebyedpi_plus](https://t.me/byebyedpi_plus)  
> ☕ **Сказать спасибо (добровольно):** [CloudTips](https://pay.cloudtips.ru/p/dbcd455b)

---

## Основные возможности

- **Доработанный C-движок (`ciadpi 0.17.6-max`)**
  - Параллельная гонка стратегий (Happy Eyeballs) с автообучением по доменам (*Host Autolearn*).
  - Полная скорость YouTube без принудительного сжатия TCP-окна (`wscale=0`) и с таймерами, ограниченными фазой рукопожатия (`-T1.5:16384 -W0.8:2:16384`), чтобы видеопоток не обрывался при паузе и перемотке.
  - Полное отсечение QUIC на UDP:443 (`-Kq --drop-quic` + `-Ku -V443 --rst`) для быстрого переключения на TCP и авто-фоллбек при 0-байтном `FIN` для совместимости с SNI-прокси.
  - Встроенные бинарные `.bin`-блобы и ручное обновление актуальных списков доменов Flowseal.
- **Встроенный Telegram Прокси (MTProto WS)**
  - Локальный MTProto-to-WebSocket мост на `127.0.0.1:1443` (с автоматическим подбором свободного порта при конфликте) на базе Rust-ядра `libtgwsproxy` (`tg-ws-proxy-android`).
  - Автовыбор рабочих Cloudflare WebSocket-доменов (порт 80/443), подключение в Telegram в 1 клик (`tg://proxy`), отдельный экран настроек и просмотр живых логов.
  - Встроенный watchdog: автоматическое восстановление при переключении Wi-Fi ↔ 4G/5G и обрывах сокета, адаптивный фоновый опрос для экономии заряда батареи.
- **Отказоустойчивый DoH и Умный DNS для AI**
  - Встроенный DNS-over-HTTPS через локальный прокси с фильтрацией `AAAA` / `HTTPS` / `SVCB` при отключённых IPv6/QUIC и автоматическим переключением (failover) между провайдерами (`Cloudflare`, `Google`, `Quad9`, `AdGuard`) при сбоях.
  - Выборочная маршрутизация только AI-доменов через Smart-DNS (ChatGPT веб, мобильное приложение Gemini, Google AI Studio, Claude) без влияния на скорость YouTube, плюс поле под собственный DoH/DoT сервер.
- **Автообход российских банков, маркетплейсов и госсервисов**
  - Сбер, Т-Банк, Альфа-Банк, ВТБ, Ozon, Wildberries, Авито, Госуслуги и другие приложения РФ автоматически исключаются из локального VPN и работают напрямую.
- **Умный подбор стратегий и профили сетей**
  - 3-фазный «Умный подбор» (~30 сек): проверяет YouTube (включая детектор 16 КБ-троттлинга), Discord/сайты и QUIC/STUN, затем собирает оптимальную стратегию под текущего провайдера.
  - Раздельные профили стратегий для **Wi-Fi** и **мобильной сети** с автопереключением, а также экран Live-статистики.
- **Гибкая кастомизация интерфейса (Material 3)**
  - Светлая, тёмная и системная темы + режим **AMOLED** (чистый чёрный `#000000`).
  - **Material You** (Android 12+) и **7 встроенных цветовых палитр** (`Индиго`, `Изумруд`, `Лазурь`, `Янтарь`, `Рубин`, `Фиолет`, `Графит`).
  - **3 формы кнопки питания** (`Круг`, `Сквиркл`, `Капсула`), **3 стиля карточек** (`С контуром`, `Тональные`, `С тенью`), настройка статус-чипов и пульсации.
  - Быстрый доступ к экрану **«Внешний вид»** прямо из панели главного экрана — тему можно менять **без остановки VPN**.

---

## Установка и проверка подлинности

Скачайте APK из раздела [Releases](https://github.com/FershAni/ByeByeDPI-Plus/releases), из [Telegram-канала](https://t.me/byebyedpi_plus_news) или из [группы сообщества](https://t.me/byebyedpi_plus):

| Файл | Для каких устройств |
| --- | --- |
| `ByeByeDPI-Plus-0.1.0-arm64-v8a.apk` | Большинство современных смартфонов Android (**рекомендуется**) |
| `ByeByeDPI-Plus-0.1.0-armeabi-v7a.apk` | Старые 32-битные ARM-устройства |
| `ByeByeDPI-Plus-0.1.0-universal.apk` | Универсальный пакет для всех архитектур (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) |

- Минимальная версия Android: **5.0 (API 21)**.
- Идентификатор пакета: `io.github.fershani.byebyedpi.plus` (ставится рядом с оригинальным ByeDPI / ByeByeDPI без конфликтов).
- Подлинность официальных сборок можно проверить по файлу `SHA256SUMS.txt` из релиза и отпечатку сертификата подписи (подробнее в [SECURITY.md](SECURITY.md)):
  ```text
  SHA-256: b65847862be6077eb9c83544704448bf971fd67f75d340fb8ca7d53b33b43ed1
  ```

---

## Приватность и прозрачность

- **Нет телеметрии, аналитики, трекеров и рекламы.** Приложение не собирает и не отправляет персональные данные.
- **Локальная работа.** `VpnService` используется исключительно для перехвата и локальной обработки пакетов на устройстве через `ciadpi` и `hev-socks5-tunnel`.
- **Полный исходный код в репозитории.** Включая исходники C-движка (`app/src/main/cpp/byedpi`), туннеля (`app/src/main/jni/hev-socks5-tunnel`) и Rust-библиотеки Telegram-прокси (`third-party/tg-ws-proxy-android`).
- Подробности о сетевых обращениях и сообщении об уязвимостях — в [SECURITY.md](SECURITY.md).

---

## Сборка из исходного кода

Требования: **JDK 21**, **Android SDK (API 36)**, **NDK `27.2.12479018`**, **CMake `3.22.1`**.

```bash
./gradlew :app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease
```

Для пересборки нативной Rust-библиотеки `libtgwsproxy.so` из исходного кода в [`third-party/tg-ws-proxy-android`](third-party/tg-ws-proxy-android) требуются `Rust` (toolchain 1.70+), Android targets (`aarch64-linux-android`, `armv7-linux-androideabi`) и `cargo-ndk`.

---

## Лицензии и первоисточники

Проект распространяется под лицензией **[GNU General Public License v3.0](LICENSE)** (GPL-3.0).  
В соответствии с п. 5(a) GNU GPL v3 уведомляем, что данный репозиторий является модифицированным форком `ByeDPIAndroid` / `ByeByeDPI`, изменённым и дополненным `FershAni` в 2026 году.

Полный реестр использованных открытых компонентов, правообладателей и лицензий приведён в **[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)**. Основные первоисточники:

| Компонент | Авторы / Репозиторий | Лицензия |
| --- | --- | --- |
| **ByeDPIAndroid** | [`dovecoteescapee/ByeDPIAndroid`](https://github.com/dovecoteescapee/ByeDPIAndroid) | GPL-3.0 |
| **ByeByeDPI** | [`romanvht/ByeByeDPI`](https://github.com/romanvht/ByeByeDPI) | GPL-3.0 |
| **ByeByeDPI-x-tg** | [`EwenLoy/ByeByeDPI-x-tg`](https://github.com/EwenLoy/ByeByeDPI-x-tg) | GPL-3.0 |
| **tg-ws-proxy-android (`libtgwsproxy`)** | [`amurcanov/tg-ws-proxy-android`](https://github.com/amurcanov/tg-ws-proxy-android) | [GPL-3.0](third-party/tg-ws-proxy-android/LICENSE) |
| **tg-ws-proxy** | [`Flowseal/tg-ws-proxy`](https://github.com/Flowseal/tg-ws-proxy) | [MIT](third-party/licenses/Flowseal-tg-ws-proxy-MIT.txt) |
| **zapret-discord-youtube** и **zapret** *(списки и `.bin`)* | [`Flowseal/zapret-discord-youtube`](https://github.com/Flowseal/zapret-discord-youtube), [`bol-van/zapret`](https://github.com/bol-van/zapret) | [MIT](third-party/licenses/zapret-discord-youtube-MIT.txt) |
| **byedpi / ciadpi** | [`hufrea/byedpi`](https://github.com/hufrea/byedpi) | [MIT](app/src/main/cpp/byedpi/LICENSE) |
| **hev-socks5-tunnel** | [`heiher/hev-socks5-tunnel`](https://github.com/heiher/hev-socks5-tunnel) | [MIT](app/src/main/jni/hev-socks5-tunnel/LICENSE) |
| **lwIP** | [Swedish Institute of Computer Science](https://savannah.nongnu.org/projects/lwip/) | [BSD-3-Clause](app/src/main/jni/hev-socks5-tunnel/third-part/lwip/LICENSE) |

---

## Благодарности

Отдельное спасибо авторам открытых проектов и участникам сообщества, чьи наработки и идеи помогли создать **ByeByeDPI+**:

- **[`dovecoteescapee`](https://github.com/dovecoteescapee)** и **[`romanvht`](https://github.com/romanvht)** — за открытую Android-базу `ByeDPIAndroid` и `ByeByeDPI`.
- **[`hufrea`](https://github.com/hufrea)** и **[`heiher`](https://github.com/heiher)** — за движок `byedpi` (`ciadpi`) и локальный TUN-туннель `hev-socks5-tunnel`.
- **[`EwenLoy`](https://github.com/EwenLoy)**, **[`Flowseal`](https://github.com/Flowseal)** и **[`amurcanov`](https://github.com/amurcanov)** — за развитие экосистемы локального MTProto WS прокси для Telegram и актуальные списки обхода.
- **[`R1Xern` (`joycecurcirt539-dot`)](https://github.com/joycecurcirt539-dot)** — автор **[Mirrly-TG-Proxy](https://github.com/joycecurcirt539-dot/Mirrly-TG-Proxy)**, за вдохновение, идеи по развитию нативного Telegram WS прокси и подходу к оформлению проекта.
- **Участникам сообщества [@byebyedpi_plus](https://t.me/byebyedpi_plus)** — за тестирование сборок, обратную связь и помощь в поиске ошибок.

---

## Отказ от ответственности

- **ByeByeDPI+** — независимый проект сообщества. Он не аффилирован и не связан с авторами оригинальных проектов `ByeDPI` / `ByeDPIAndroid` / `ByeByeDPI`, а также с компаниями Telegram, Google, Cloudflare и любыми другими упомянутыми сервисами; все товарные знаки принадлежат их законным владельцам.
- Программное обеспечение предоставляется **«как есть» (AS IS)**, без каких-либо явных или подразумеваемых гарантий, в соответствии с разделами 15 и 16 лицензии GNU GPL v3.
- Проект предназначен для сетевой диагностики, исследований, тестирования устойчивости соединений и повышения приватности. Ответственность за соблюдение местного законодательства и условий использования сторонних сервисов целиком лежит на конечном пользователе.
