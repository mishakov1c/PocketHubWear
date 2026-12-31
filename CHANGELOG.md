## 1.1.0

- Стабильный выпуск принятой версии 1.1.0-beta.3: модуль «Медиа ПК», управление воспроизведением, выбор сопряжённого ПК и тихое обновление раз в 5 секунд только на открытом экране.
- Настройка получения бета-версий, сохранение явного выбора канала и существующих данных при обновлении.

## 1.1.0-beta.3

- Медиа ПК: тихое обновление раз в 5 секунд только на открытом интерактивном экране, без мигания текста и блокировки кнопок при обычной проверке, остановка опроса при сне, AOD и уходе с экрана.
- Одно осознанное нажатие может дождаться свежего состояния; команда выполняется максимум один раз только для того же ПК, сеанса и ревизии. Прежняя защита 5-секундного токена и проверка ПК сохранены.

## 1.1.0-beta.2

- В разделе «Обновления» добавлен локальный переключатель «Получать бета-версии». Стабильная установка по умолчанию отключает беты; прежняя beta по умолчанию включает их. Явный выбор сохраняется после обновления, понижение версии исключено.
- Смена канала сбрасывает прежний результат проверки. Подписанный APK по-прежнему проверяется штатным установщиком.

## 1.1.0-beta.1 (PW-010)

- Новый отключаемый модуль «Медиа ПК»: управление текущей сессией Windows через авторизованный телефон PocketHub.
- Выбор сохранённого ПК, текущий трек, предыдущий/следующий и воспроизведение/пауза. Без фонового опроса и повторов команд. Требует совместимых приложений.

## 1.0.0

- Стабильный выпуск на основе принятой 0.2.0-beta.3 без изменений поведения.
- В настройках часов можно отключать неиспользуемые модули; хотя бы один модуль остаётся доступен. Активный таймер защищён от скрытия.
- Сброс таймера защищён от случайного нажатия. Существующие настройки и карты сохраняются при обновлении.
- Удалены ссылки GitHub и диагностика звука из меню «О приложении»; сохранена проверка обновлений.
- Код версии 19; обновление поверх 0.1.0 и 0.2.0-beta.3, затем используется стабильный канал.

## 0.2.0-beta.1

- Removed “Open GitHub” and “Audio diagnostics” from About. Update checks and manual installation instructions remain available.
- Updating stops diagnostic capture. Existing logs stay in private storage. Export any reports you need before installing this beta.

## 0.1.0

- First stable Wear OS release following manual acceptance of 0.1.0-beta.14. The app retains the tested Tabata cues, Pomodoro, wallet and optional workout diagnostics.
- Version code 15 supports an in-place update from beta.14. After installation, update checks follow the stable channel.

## 0.1.0-beta.14

- Tabata now plays one short double beep three seconds before each transition. Keep going until the next cue.
- With sound and Russian voice enabled, a single «Работа» or «Отдых» announces the new phase at the transition. With voice off, the longer tone marks the transition. Three rising notes mark the end of the workout.
- The optional workout log follows the new cue schedule. Screen-off delivery and audibility on a physical OnePlus Watch 4 still need a workout test.

## 0.1.0-beta.13 diagnostic

- Opt-in workout diagnostics retain separate recent runs and correlate expected cues, timer callbacks and audio attempts. Select one workout for a compact QR summary, further QR details, or a local text report.
- The previous QR export remains available. This beta does not intentionally change playback or replay missed countdown cues. The OnePlus Watch 4 screen-off issue still needs a controlled physical retest.

## 0.1.0-beta.12 diagnostic

- Experimental: a time-bounded partial wake lock keeps the CPU awake during an active Tabata (preparation, work and rest), without keeping the display on. It is released on pause, reset, finish or service destruction; resuming obtains a new bounded lease.
- Pomodoro's alarm-driven scheduling and short boundary wake lease remain unchanged. Offline voice, cue selection and local diagnostic capture/QR export are preserved.
- Physical OnePlus Watch 4 cue delivery and battery impact still need manual acceptance; this is an experiment, not a confirmed hardware fix.

## 0.1.0-beta.11 diagnostic

- The audio-diagnostics QR is fitted inside the round screen, with integer-sized modules and a quiet zone. The first page alone includes a compact scheduling/playback diagnostic summary.
- Captured beta.10 traces remain in place. Do not start a fresh capture or clear the log before exporting the trace already collected. Timer cues and log contents did not change.

## 0.1.0-beta.10 diagnostic

- Adds a local, optional Tabata/watch audio trace to diagnose missed cues on real devices. Playback timing is unchanged from beta.9; no hardware fix is claimed.

## 0.1.0-beta.9

- Tabata voice now replaces the final-second beep, announces the actual next phase each round and does not repeat at the phase boundary. At finish, no extra Rest announcement.

# Изменения PocketHubWear

## 0.1.0-beta.6

- При паузе Табаты или Помодоро остаётся системный индикатор активного сеанса. Он помогает Wear OS оставаться на экране таймера при поднятии запястья и позволяет открыть именно этот таймер одним нажатием после выхода на циферблат.
- Пауза не запускает таймер и не удерживает экран. Если пользователь открыл циферблат или другое приложение, PocketHubWear сам не появляется поверх них. После сброса или завершения индикатор исчезает.
- Реальное поведение подъёма запястья зависит от системных настроек и прошивки. Приёмка на OnePlus Watch 4 ожидается.

## 0.1.0-beta.5

- Системные пробуждения у Табаты и Помодоро при выключенном экране; экран
  не включается, сон процессора откладывается только около сигнала.
- После паузы или сброса старый сигнал не срабатывает, а после сна
  пропущенные сигналы не повторяются пачкой.
- У обоих таймеров можно сохранить свои интервалы. У Табаты настраиваются
  подготовка, работа, отдых и раунды, у Помодоро — работа и оба перерыва.
- «Кошелек» и проверка обновлений не менялись. Звук и вибрацию на
  OnePlus Watch 4 нужно перепроверить на реальном устройстве.

## 0.1.0-beta.4

- Версия для проверки штатного обновления поверх beta.3. Код приложения
  не менялся.

## 0.1.0-beta.3

- «Кошелек» принимает более новую версию избранного, даже если телефон
  пропустил номера после неудачных попыток. Устаревшая или неверная
  передача не заменяет список.
- На часах остаётся зашифрованное избранное после выхода и обновления.
  Из beta.1/beta.2 его нужно один раз отправить снова. Выбранное пустое
  избранное очищает копию, но не трогает карты на телефоне.
- В разделе «О приложении» появилась проверка обновлений GitHub.
  На совместимых часах обновление скачивается после нажатия,
  проверяется и передаётся системному установщику. Автообновления нет.

## 0.1.0-beta.2

- Сигналы больше не зависят от фокуса окна. Для Помодоро и Табаты
  можно независимо включать звук будильника и вибрацию.
- У Табаты появился отсчёт 3–2–1–0 на каждом этапе, включая подготовку
  и последний рабочий интервал. У Помодоро есть системное пробуждение.
- Таймеры продолжают отсчёт на циферблате. Чтобы остановить, нажмите
  сброс. Пауза отменяет ближайший сигнал.
- Активный отсчёт получил системный индикатор Wear OS и быстрый возврат.
  На паузе остаётся обычное уведомление с оставшимся временем.
- На тусклом экране виден срок окончания этапа Помодоро или всей Табаты.
  При пробуждении возвращается кольцо. Намеренный выход не отменяется.
- Реальные громкость, вибрация и поведение конкретной прошивки требуют
  ручной проверки. «Кошелек» в этой версии не менялся.

## 0.1.0-beta.1

- Табата на 4 или 8 раундов и два режима Помодоро, независимые друг от друга.
- Крупное кольцо отсчёта с кнопками паузы, продолжения и сброса внутри.
- «Кошелек»: согласие на получение избранных карт с одного связанного телефона
  на 2 минуты. Обновление заменяет весь список. Принимаются QR, EAN-13,
  EAN-8, UPC-A и Code 128. После выгрузки из памяти нужно отправить карты заново.
- Русский и английский интерфейс по языку часов.

Ограничения: нужна версия PocketHub с отправкой на часы. Сквозная передача
между устройствами и считывание кодов на кассе пока не подтверждены.
При выключенном экране сигналы таймеров не гарантированы.
