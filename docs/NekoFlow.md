# NekoFlow — описание проекта и журнал разработки

**Статус:** [форк NekoFlow](https://github.com/Susiska1/NekoFlow) собран. На Waydroid проверены SOCKS5 и AmneziaWG 1.0. На ПК проверены обмен и повторное подключение WireGuard и AWG 1.0, 1.5 и 2.0. На телефоне ARM64 проверены импорт, миграция, редактор и DNS через ядро без смены активного VPN. Релизов пока нет.

NekoFlow — рабочее название Android-клиента VPN и прокси на базе [NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid). Целевой репозиторий — `Susiska1/NekoFlow`, идентификатор приложения — `io.github.susiska1.nekoflow`. Задача: выбирать профиль и DNS, направлять приложения через разные выходы и видеть, куда и сколько данных они передают. Основной язык интерфейса — русский, второй — английский.

## Первый проверяемый результат

Собрать отладочный APK `x86_64`, установить рядом с оригиналом и открыть главный экран на Waydroid. Затем импортировать тестовый профиль, выдать разрешение Android на VPN, проверить подключение, DNS и отключение через плитку быстрых настроек. Наличие устройства TUN само по себе не подтверждает работоспособность туннеля.

## Журнал — 20 декабря 2026 (дата среды Android)

| Проверка | Результат |
|---|---|
| GitHub | `gh` авторизован как `Susiska1`. Оригинал архивирован, форки разрешены. Право изменять workflows через текущую авторизацию не подтверждено. |
| Базовая версия | Ветка `main`, [коммит 5768494](https://github.com/MatsuriDayo/NekoBoxForAndroid/tree/5768494d8ae3c74a057bb6d46c0f8dc071b0d821), версия `1.4.2` (46), `PACKAGE_NAME=moe.nb4a`. В `LICENSE` указана GPL-3.0-or-later. |
| Сборка Android | `buildSrc/src/main/kotlin/Helpers.kt`: compile/target SDK 35, min SDK 21, предусмотрен x86_64. Gradle Wrapper 8.10.2. Скрипт `buildScript/init/env_ndk.sh` сначала ищет NDK `25.0.8775105`. Android 10+ — предложенная цель форка, не текущее ограничение исходников. |
| Зависимости ядра | Проверены через GitHub API обе ревизии из `buildScript/lib/core/get_source_env.sh`: [sing-box](https://github.com/MatsuriDayo/sing-box/commit/aed32ee3066cdbc7d471e3e0415c5134088962df), [libneko](https://github.com/MatsuriDayo/libneko/commit/1c47a3af71990a7b2192e03292b4d246c308ef0b). `./run lib core` вызывает `get_source.sh`, который делает checkout в **соседних** каталогах. Использовать отдельный родительский каталог без чужих рабочих копий. Ожидаемый артефакт — `app/libs/libcore.aar`. |
| Локальные инструменты | Go 1.27.5, rustc 1.100.1. Установлена только цель `x86_64-unknown-linux-gnu`. `java` и `cargo-ndk` не найдены в PATH. `ANDROID_HOME`, `ANDROID_SDK_ROOT`, `ANDROID_NDK_HOME`, `JAVA_HOME` не заданы. SDK не обнаружен в `~/Android/Sdk`, `~/.local/lib/android/sdk`, `/opt/android-sdk`. |
| ADB | Сначала `adb devices -l` показывал `device`, но `getprop` зависал при `waydroid status` → `FROZEN`. После перехода контейнера в `RUNNING` повторная проверка успешна. Android 13, API 33, ABI `x86_64,x86`. `/dev/net/tun` ссылается на `/dev/tun`, `service check vpn_management` → `found`. |
| Точки интеграции | `bg/TileService.kt` уже переключает соединение и принимает имя профиля. `fmt/ConfigBuilder.kt` берёт `remoteDns` и `directDns` из глобального `DataStore`. В `fmt/wireguard/WireGuardBean.java` версия сериализации 2, отдельных полей AWG нет. |

Проверенные команды диагностики в Bash (подставить текущий серийный номер из `adb devices -l`):

```bash
waydroid status
adb devices -l
adb -s "$SERIAL" shell getprop ro.build.version.sdk
adb -s "$SERIAL" shell getprop ro.product.cpu.abilist
adb -s "$SERIAL" shell service check vpn_management
adb -s "$SERIAL" shell ls -l /dev/tun /dev/net/tun
```

## Этапы и критерии приёмки

Пути Kotlin и Java ниже указаны относительно `app/src/main/java/io/nekohasekai/sagernet/`. Каждый этап оформлять отдельным коммитом. Откат изменений кода — `git revert` соответствующего коммита. Перед миграцией БД сохранять тестовую копию исходной базы; откат кода не откатывает формат данных.

1. **Базовая сборка.** Создать форк и отдельный каталог проекта. Сохранить `LICENSE` и `AUTHORS`, перенести этот документ в `docs/`. Подготовить JDK 17, Android SDK 35 и NDK. Проверить `./run lib core`, затем `./gradlew :app:tasks --all` и выбрать существующий debug-вариант. Сначала проверить сборку оригинала; после смены `nb4a.properties` и ресурсов проверить итоговый application ID, запуск приложения и отсутствие конфликта с оригиналом. Использовать локальную debug-подпись. Откат установки — удаление только тестового пакета.
2. **DNS профиля** (после 1). `database/ProxyEntity.kt`, `database/SagerDatabase.kt`, редактор профиля и `fmt/ConfigBuilder.kt`. Режим по умолчанию — наследовать глобальные настройки. Добавить DNS из импорта, системный, готовые провайдеры и собственный адрес. Проверить переключение двух профилей, сохранение после перезапуска и обработку ошибочного адреса. Проверить отдельно прямой DNS и DNS через VPN. Старые профили должны работать без ручного редактирования.
3. **AmneziaWG** (после 1, импорт DNS зависит от 2). `fmt/wireguard/`, `ui/profile/WireGuardSettingsActivity.kt`, `libcore/`. Выбрать совместимый движок и проверить AWG 1.0, 1.5 и 2.0 отдельно. Импорт `.conf` должен сохранять параметры соответствующей версии и отклонять неподдерживаемые варианты с понятной ошибкой. Критерий для каждой версии — обмен данными с совместимым тестовым сервером и повторное подключение. Отдельно проверить обычный WireGuard и чтение старых профилей.
4. **Прокси и раздельная маршрутизация** (после 1; AWG-маршруты после 3). `bg/VpnService.kt`, `ui/AppManagerActivity.kt`, `fmt/ConfigBuilder.kt`. Различать исключение приложения из VPN и выбор выхода внутри туннеля. Проверить на двух приложениях и тестовых доменах действия direct, proxy, block, выбор профиля, приоритеты доменных правил и CIDR. Для каждого протокола фиксировать отдельно импорт, запуск и передачу данных.
5. **Rust и учёт трафика** (после 1; проверка выходов после 4). Подготовить `cargo-ndk` и Android-цели Rust, модуль агрегации, JNI и источник событий из `libcore`. Проверить, что источник возвращает UID и байты соединения. Сравнить счётчики двух приложений на контролируемых загрузках, проверить повторную доставку событий и неизвестный UID. Показывать домен только при наличии достоверной привязки, иначе IP. Не считать соединения HTTP-запросами. Приложения вне VPN не входят в эти счётчики. Журнал адресов — локальный, с отключением, очисткой и ограничением срока хранения.
6. **Интерфейс и управление** (после 1, данные экранов после 2–5). Kotlin, Compose, Material 3 Expressive: главный экран, профили, трафик, правила и настройки. Расширить `bg/TileService.kt`, проверить включение и выключение из шторки, отказ в разрешении, имя профиля, смену состояния из приложения и после перезапуска процесса. Проверить светлую и тёмную темы, крупный шрифт, русскую и английскую локализации. Виджет рабочего стола — отдельная задача.
7. **Публикация** (после проверок). Проверить `.github/workflows/preview.yml` и `release.yml`, сборку x86_64 и ARM, исходники и лицензии зависимостей. Для релиза нужна собственная подпись. Waydroid проверяет x86_64; запуск на ARM проверять отдельно.

### Матрица протоколов для проверки

Помимо AWG и WireGuard: SOCKS4/5, HTTP(S), VLESS/Reality, VMess, Trojan, Shadowsocks/2022, Hysteria 1/2, TUIC, SSH, AnyTLS, NaiveProxy и OpenVPN. Уточнить для каждого наличие движка или необходимость плагина. Проверить отдельно локальный HTTP/SOCKS-прокси, цепочки, импорт QR/буфера обмена и подписки. Этот перечень описывает цель, а не подтверждённую совместимость.

## Формат следующих записей

Дата · коммит · изменённые файлы · выполненная команда или сценарий · результат · оставшееся препятствие. Не публиковать приватные ключи, токены, содержимое реальных профилей или журнал пользовательских адресов.

## Журнал реализации

### 20 декабря 2026 · этап 1 · база `5768494`

- Создан `Susiska1/NekoFlow`, сохранены история `main`, `LICENSE` и `AUTHORS`. План скопирован в `docs/NekoFlow.md`. Для сравнения с оригиналом создана отдельная рабочая копия через `git worktree add --detach ../baseline 5768494`.
- Вне репозитория подготовлены Temurin 17, Android SDK 35 и NDK 25.0.8775105. Контрольные суммы архивов сверены с метаданными поставщиков. Для сборки выделен отдельный `GOPATH`: скрипт ядра переименовывает исполняемые файлы в `$GOPATH/bin`.
- `./run init action gradle` загрузил базы GeoIP `20261212` и Geosite `20261220040742`. Для повторной сборки учитывать, что скрипт загружает последние версии.
- `adb devices -l`: доступны два устройства. Для этапа 1 выбран Waydroid (API 33); перед тестом на нём отсутствовали оба пакета. Все команды ADB адресуются конкретному устройству через `-s`.
- `./run lib core` (Go 1.25.6) создал `app/libs/libcore.aar` с библиотеками для четырёх ABI. `./gradlew :app:tasks --all` подтвердил `assembleOssDebug`. С одним и тем же AAR и базами обе рабочие копии прошли `./gradlew --max-workers=3 :app:assembleOssDebug`.
- `nb4a.properties`, `Helpers.kt`, ресурсы, уведомление и экран «О приложении»: изменены имя, идентификатор, ярлыки, адреса обновлений. У debug только локальная подпись; ID совпадает с будущим release. Переход на другую подпись потребует экспорта данных и удаления debug перед установкой release.
- `aapt dump badging`, `adb install`, `pm list packages`: на Waydroid установлены `moe.nb4a.debug` (исходная debug-сборка) и `io.github.susiska1.nekoflow` (NekoFlow), оба x86_64. `am start -W` и дерево интерфейса подтвердили запуск `MainActivity` и заголовок NekoFlow.
- Импорт синтетического SOCKS5 через `ACTION_VIEW`, разрешение VPN через системный диалог. Локальный тестовый сервер подключён через `adb reverse`. При потере перенаправления соединение не работало; после восстановления `curl` из Waydroid без явного прокси получил `NekoFlow-OK` по IP и по имени, HTTPS к `example.com` вернул 200. Это проверка разрешения имени; путь каждого DNS-запроса предстоит проверить отдельно. Временный сервер остановлен.
- `cmd statusbar click-tile` при закрытой шторке не дал подтверждённого отключения. После `expand-settings` и нажатия плитки `dumpsys connectivity` показал 0 сетей VPN, кнопка вернулась в `Connect`. ARM и физический телефон пока не проверялись.

### 20 декабря 2026 · этап 3, часть 1 · база `90088e2`

- По предоставленному для теста профилю проверена независимая от этапа 2 часть AWG 1.0. Для тестирования на одном ПК в копии в памяти заменялся только хост Endpoint: loopback для Go и шлюз хоста для Waydroid. Доступность исходного публичного Endpoint не проверялась.
- `libcore/awg`, `box_include.go`, `go.mod`: отдельный выход `amneziawg` на [amneziawg-go/v3](https://github.com/amnezia-vpn/amneziawg-go) `v3.1.20261116`, Go ≥ 1.25.0. Лицензия включена в `assets/licenses/`. Используется userspace-стек sing-box, UDP через защищённый dialer без перезаписи заголовков. `ProxyInstance` и `TestInstance` больше не печатают полный конфиг и настройки плагинов.
- `RawUpdater`, `fmt/wireguard`, `WireGuardSettingsActivity`: импорт `.conf` и `.conf.txt`, сохранение Jc/Jmin/Jmax, S1/S2, H1–H4, AllowedIPs, keepalive и DNS. Параметры AWG в редакторе доступны для просмотра. Лимиты клиента: Jc ≤ 128, Jmin/Jmax и S1/S2 ≤ 1280. DNS пока берётся из глобальных настроек. Формат WireGuardBean v3 читает v2, схема Room осталась v6. До записи тестового профиля через `VACUUM INTO` создана проверенная копия БД `noBackupFilesDir/before-awg-v6.db` внутри тестового приложения. При откате к v2 использовать исходную копию БД.
- В `libcore`: `go test -tags=with_gvisor,with_wireguard -count=1 ./awg`. `TestIPC` прошёл. `TestPeer` запускается только с `NEKOFLOW_TEST_AWG` (путь к приватному JSON типа `awg.Options` вне проекта). При двух независимых запусках выхода получен HTTPS 200 через сервер.
- `./run lib core`, `./gradlew --max-workers=3 :app:assembleOssDebug :app:assembleOssDebugAndroidTest` прошли. `WireGuardTest` на Waydroid: сначала воспроизведён приём Jmin > Jmax, затем все три теста прошли, включая клонирование, некорректные параметры и чтение v2 с обычным WireGuard. Обмен с реальным стандартным WireGuard-сервером пока не проверен.
- Временный instrumentation-тест получил профиль по `adb reverse`, вызвал `parseRaw` и сохранил профиль через `ProfileManager`. После перезапуска и обновления APK данные сверены с повторным импортом, `TestInstance` успешно выполнил HTTPS-тесты. В двух сеансах Android VPN через плитку HTTPS по IP и имени вернул 200; после отключения `dumpsys connectivity` не показал подключённых VPN. Тестовый профиль удалён, прежний выбор восстановлен, временный тест и ADB-перенаправления удалены.
- Остаются DNS профиля, тест редактирования, AWG 1.5/2.0 и ARM. Параметры новых версий (I1–I5, S3/S4, диапазоны H) отклоняются при импорте.

### 20 декабря 2026 · этап 2 · база `fd9e049`

- `ProxyEntity`, `ProfileManager`, `SagerDatabase`, схема `7.json`: Room 6 → 7 добавляет `remoteDns` и `directDns`. Оба по умолчанию наследуют глобальные значения. Убрано автоматическое удаление основной БД при отсутствии миграции. Сериализация профиля v1 читает v0.
- До обновления на телефоне (API 37, arm64-v8a) через `VACUUM INTO` получена и проверена резервная копия `noBackupFilesDir/before-dns-v6.db` в приложении. Для отката понадобится база v6. Во временной БД проверены миграция двух SOCKS-профилей, сохранение имён и счётчиков, наследование DNS и запись своих значений. В новом процессе проверено переключение 1 → 2 → 1 по конфигурации ядра. Временная БД и тест миграции удалены.
- `ProfileDns`, `ProfileDnsPreferences`, `ProfileSettingsActivity`, `ConfigSettingActivity`, `ConfigBuilder`, строки RU/EN: откройте профиль → «DNS профиля». Для основного и прямого DNS доступны общие настройки, системный DNS (напрямую), Cloudflare, Google Public DNS, Quad9 и свой IP или URL (`udp://`, `tcp://`, `tls://`, `https://`). Для WireGuard/AWG можно явно выбрать первый IP из импортированного DNS. Полный JSON управляет DNS сам. Для группы с разными настройками DNS или DNS из импорта отключено быстрое переключение выходов без пересборки конфигурации.
- `./gradlew --max-workers=3 :app:assembleOssDebug :app:assembleOssDebugAndroidTest`, установка обоих APK через `adb -s "$SERIAL" install -r`, запуск `AndroidJUnitRunner`: 12 тестов прошли (`ProfileDnsTest`, `ProfileEditorTest`, `WireGuardTest`). Воспроизведены и исправлены приём лишних символов после IPv6, блокировка сохранения полного JSON из-за скрытого поля и потеря признака изменений при пересоздании экрана. Проверено сохранение параметров и DNS синтетического AWG-профиля. Черновик хранится в памяти до завершения процесса.
- Проверен реальный обмен DNS через sing-box с локальными TCP- и SOCKS5-серверами, включая ответ NXDOMAIN. Использовались тестовые правила и входящий UDP на loopback. На телефоне уже работал сторонний VPN: NekoFlow не запускал TUN, приватный профиль не переносился. Остаётся проверить DNS через Android VPN с обычными правилами.

### 20 декабря 2026 · этап 3, часть 2 · база `660a953`

- `libcore/awg/parameters.go`, `awg_android.go`, `RawUpdater`, редактор и строки RU/EN: при импорте `.conf` и `.conf.txt` и запуске движка используется общая проверка. AWG с одним пиром: добавлены S3/S4 (до 1280), непересекающиеся диапазоны H1–H4, I1–I5 с тегами `<b 0x…>`, `<r N>`, `<rd N>`, `<rc N>`, `<t>` (до 1280 байт на пакет). Формат профиля не изменился. Неизвестные поля интерфейса и пира отклоняются, в том числе в расширениях обычного WireGuard.
- `libcore/awg/local_test.go`, `outbound_test.go`: из `libcore` запустить `go test -race -tags=with_gvisor,with_wireguard -timeout 90s -count=5 ./awg`. До изменений AWG 1.5 и 2.0 не проходили проверку параметров. После изменений прошли пять прогонов. Для каждой из четырёх версий проверены UDP-запрос и ответ, повторное подключение к тому же серверу на loopback, для AWG 1.5 и 2.0 также получение сигнатуры I1. Ключи временные. Тест внешнего сервера `TestPeer` пропущен.
- `bash build.sh` из `libcore` обновил четыре ABI. Оба APK собраны и обновлены как на этапе 2. На ARM64 воспроизведены отказ старого импортера и объединение двух секций `[Peer]` библиотекой ini4j. После включения раздельного чтения AWG отклоняет несколько пиров, обычный WireGuard импортирует их отдельно. `WireGuardTest` — 4/4, с `ProfileDnsTest` и `ProfileEditorTest` — 13/13. Проверены клонирование, генерация выхода, сохранение полей и старый формат. Обмен AWG 1.5/2.0 через Android TUN пока не проверен.

### 21 декабря 2026 · этап 4 · база `1e3b039`

- `database/AppRoutes.kt`: маршрут приложения хранится отдельным правилом с единственным фильтром пакета. `isDedicatedRule` не считает обычное правило с тем же пакетом app-маршрутом, поэтому доменные и IP-правила не перезаписываются. `setRoute` создаёт, обновляет или удаляет только такое правило; повторный выбор выхода не плодит дубликаты.
- `fmt/ConfigBuilder.kt`: включённые правила делятся на обычные и app-маршруты. Обычные правила всегда идут первыми, app-маршруты добавляются последними независимо от `userOrder`. Так домен, CIDR, порт и протокол срабатывают раньше выхода приложения. В `extraProxies` учитываются выходы всех включённых правил, включая app-маршруты.
- `moe/matsuri/nb4a/SingBoxOptionsUtil.kt`: `Rule_DefaultOptions.checkEmpty()` теперь учитывает `source_port`, `source_port_range`, `network`, `protocol`, `inbound`, `ip_version`, `auth_user`, `source_ip_is_private`, `ip_is_private`, `process_name`, `process_path`, `package_name`, `user` и `clash_mode`. Раньше правило только с таким условием могло быть пропущено как пустое.
- `ui/AppManagerActivity.kt`, `layout_apps.xml`, `layout_apps_item.xml`, строки RU/EN: режим «В VPN / Вне VPN» и пояснение к нему разделены с выбором выхода внутри туннеля. В карточке приложения появилась строка «Выход», диалог предлагает «По правилам / Прокси / Напрямую / Блокировать / Профиль…». Для приложения вне VPN показывается «Вне VPN», изменение маршрута блокируется с пояснением. Выбор профиля возвращается через `ProfileSelectActivity`; после сохранения показывается просьба переподключить VPN.
- `SplitRoutingTest`: тестовая реализация `BoxPlatformInterface`/`NB4AInterface` подменяет `findConnectionOwner` на карту `sourcePort → uid`; UID берутся из `PackageCache` для `io.github.susiska1.nekoflow` и `com.android.shell`. Это позволило проверить UID-маршрутизацию без TUN и без стороннего VPN. После класса восстанавливается `NativeInterface()` и прежний уровень логов.
- `SplitRoutingTest.emptyRuleConditions` проверяет каждое новое условие `checkEmpty()`. `configOrderAndConditions` проверяет порядок обычных правил и app-маршрутов, `user_id` для двух UID, домен, CIDR, порт, протокол, source port, CRUD и сохранность обычного правила с тем же пакетом. `twoAppsAndOutboundActions` на локальных HTTP- и SOCKS5-серверах проверяет direct, proxy, block и выбор профиля для двух приложений. `domainAndCidrRulesBeatAppRoute` проверяет приоритет домена и CIDR над block-маршрутом приложения, включая `127.0.0.2` вне CIDR.
- `AppManagerUiTest` открывает `AppManagerActivity`, проверяет подпись «Напрямую» для приложения в VPN и «Вне VPN» после переключения режима.
- Сборка: `./gradlew --max-workers=3 :app:assembleOssDebug :app:assembleOssDebugAndroidTest`. На телефоне ARM64 установлены оба APK; совместный прогон `ProfileDnsTest`, `ProfileEditorTest`, `WireGuardTest`, `SplitRoutingTest`, `AppManagerUiTest` — `OK (18 tests)` за 8,591 с.
- Ограничение: на телефоне активен сторонний VPN, поэтому TUN NekoFlow не запускался. Проверки выполнены через локальный mixed-вход sing-box. Матрица протоколов (SOCKS4/5, HTTP(S), VLESS/Reality, VMess, Trojan, Shadowsocks/2022, Hysteria, TUIC, SSH, AnyTLS, NaiveProxy, OpenVPN) и отдельные записи импорта, запуска и передачи данных для каждого протокола остаются на следующий этап проверок.

### Повторная сборка (Linux)

Использовать отдельный родительский каталог для проекта и соседних `sing-box`, `libneko`. Нужны Git, curl, xz, JDK 17, Go с поддержкой загрузки toolchain, Android SDK Platform 35, Build Tools 35.0.1 и NDK 25.0.8775105. Задать `JAVA_HOME` и `ANDROID_HOME`, затем в корне проекта:

```bash
export GOPATH="$(realpath ..)/go-nekoflow" GOTOOLCHAIN=go1.25.6
export PATH="$JAVA_HOME/bin:$GOPATH/bin:$ANDROID_HOME/build-tools/35.0.1:$PATH"
./run lib core
./run init action gradle
./gradlew --max-workers=3 :app:assembleOssDebug
aapt dump badging app/build/outputs/apk/oss/debug/*x86_64*.apk
```

Для отката установки на тестовом устройстве удалить только `io.github.susiska1.nekoflow` через `adb -s "$SERIAL" uninstall io.github.susiska1.nekoflow`. Это удаляет данные приложения.
