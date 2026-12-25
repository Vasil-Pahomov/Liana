# Проект Liana: световая анимация на ESP8266/WS2812 
## Как быстро запустить
1. Подключите плату ESP, светодиодную ленту (гирлянду) и источник питания как показано ниже (подключение)
1. Загрузите в ESP файлы: [основную прошивку](https://github.com/Vasil-Pahomov/Liana/releases/latest/download/firmware.bin) по адресу 0x000000 и [файловую систему](https://github.com/Vasil-Pahomov/Liana/releases/latest/download/littlefs.bin) по адресу 0x100000 (файловая система LittleFS; старый образ spiffs.bin с новой прошивкой не работает). Настройки при обновлении сохраняются (см. "Настройки при обновлении прошивки" ниже), кроме первого перехода со старой версии, которая этого не умела: чтобы не вводить их заново и тогда, прошейте сначала только основную прошивку, дайте модулю запуститься, затем прошейте файловую систему. Нужно соответствующим образом выставить настройки: номер COM-порта, размер flash-памяти, режим SPI. Я использовал официальный инструмент Flash download tools (скачать можно [здесь](https://www.espressif.com/en/support/download/other-tools)), и работающие настройки для платы NodeMCU выглядили так:
![Настройки Flash download tools для NodeMCU](https://raw.githubusercontent.com/Vasil-Pahomov/Liana/master/pics/Download_tool_settings.png)

1. После запуска подключитесь к беспроводной сети под названием "Liana-XXXXXX" (XXXXXX - последние 6 цифр MAC-адреса модуля, чтобы несколько модулей не мешали друг другу) и нажмите на всплывающую панель с требованием авторизации - откроется web-интерфейс Liana. Если панель не появляется, перейдите по адресу http://192.168.4.1/ в браузере. В интерфейсе можно подключиться к домашней сети WiFi.
1. После подключения Liana к сети WiFi, откройте "http://liana-xxxxxx.local" (xxxxxx - те же 6 цифр, что и в названии точки доступа, строчными буквами; имя также выводится в COM-порт при старте) в браузере на устройстве с iOS, MacOS or Windows, находящимися в той же сети. 
К большому сожалению, это не работает для Android - нужно знать IP-адрес Liana (в админской консоли роутера, посмотрев вывод Liana в COM-порт после старта, либо используя клиент mDNS вроде https://play.google.com/store/apps/details?id=com.dokoden.dotlocalfinder). Потом подключайтесь браузером к "http://<IP_ADDRESS>".

## Подключение
![Wiring diagram](https://raw.githubusercontent.com/Vasil-Pahomov/Liana/master/pics/Diagram.png)

В качестве примера показана плата NodeMCU, но можно использовать любую плату с ESP8266. Нужно иметь в виду, что для других плат возможно потребуется перекомпиляция кода.
Достаточно просто подвести питание к плате, ленте/гирлянде светодиодов WS2812, и подключить выход GPIO2 модуля ESP ко входу данных первого WS2812 в цепочке.
Будьте внимательны при выборе блока питания - большинство плат с ESP8266 имеют стабилизатор напряжения, но голая ESP8266 требует точно 3,3 В. Ленты/гирлянды WS2812 требуют 5 В или 12В. 
Можно использовать разные блоки питания для светодиодов и для ESP; в этом случае у них объединяются "земли". Также убедитесь, что блок питания достаточно мощный для светодиодов и модуля ESP. Слишком слабый блок может вызвать нежелательные побочные эффекты вроде спонтанных перезагрузок, искажения цветов и т.п.
Модулю ESP обычно хватает 500 мА, каждый светодиод WS2812 может потреблять до 60 мА.

## Как собрать
1. Сейчас проект собран для PlatformIO (https://platformio.org/) и Visual Studio Code (https://code.visualstudio.com/)
1. Настройки PlatformIO и Visual Studio code хорошо описаны, например, здесь: https://docs.platformio.org/en/latest/integration/ide/vscode.html
1. Все зависимости прописаны в файле platformio.ini и загружаются автоматически.
1. Параметры конкретного устройства (пароль и адрес для OTA-загрузки, кнопка и индикаторный светодиод, пин ленты, имя точки доступа, часовой пояс) задаются в файле `platformio_local.ini`, который не хранится в репозитории. Скопируйте `platformio_local.ini.example` и поправьте под себя; список флагов есть в `src/config.h`.
1. Не забудьте при прошивке также загрузить образ файловой системы LittleFS (выполнить задачу "Upload Filesystem Image"). Настройки и карту гирлянды он не сотрёт (см. "Настройки при обновлении прошивки" ниже)
1. Логика без привязки к железу (цвета, палитры, маски, выбор эффекта) покрыта тестами на хосте: `pio test -e native`.
1. Релиз с готовыми файлами для раздела "Как быстро запустить" выпускается тегом: `git tag v2.0 && git push origin v2.0`. GitHub Actions собирает прошивку и образ LittleFS для NodeMCU (`nodemcuv2`, настройки по умолчанию, без `platformio_local.ini`) и выкладывает их в релиз под именами `firmware.bin` и `littlefs.bin`, если все проверки прошли.

## Настройки при обновлении прошивки
Настройки (`config.json`) и 3D-карта гирлянды (`ledmap.bin`) лежат в файловой системе вместе с web-страницами, и загрузка её образа их стирает. Поэтому прошивка держит их копию в области flash-памяти, которую не трогает ни одна загрузка: в секторе EEPROM на ESP8266, в разделе NVS на ESP32. Копия обновляется при каждом сохранении и при запуске, а если после загрузки образа `config.json` не нашлось, настройки и карта восстанавливаются из неё.

1. На ESP8266 под копию есть 4 КБ: это настройки и 3D-карта примерно до 440 светодиодов. Карта большего размера в копию не попадает, её после загрузки образа надо положить в модуль заново из приложения.
1. Не кладите `config.json` в каталог `data/`: настройки из образа заменят настройки модуля.
1. Полное стирание flash-памяти (`pio run -t erase`, "Erase" в Flash download tools) удаляет и копию. Это же способ вернуть настройки по умолчанию; WiFi после него тоже надо настроить заново.

## Управление модулем
После подачи питания модуль начинает проигрывать эффекты в случайном порядке со сменой каждые 30 секунд (интервал задаётся на странице "Лента", 5..3600 секунд). В web-интерфейсе можно вручную переключать анимации и палитры, а также включать и выключать ленту.
Пока открыта основная страница web-интерфейса, автоматической смены эффектов не происходит.
Длительным нажатием на кнопку эффекта или палитры можно исключить их из случайного перебора - в том интервале расписания, который идёт сейчас (он подписан над кнопками). Так можно оставить только понравившиеся эффекты и палитры.
В конце списка находится особенный эффект (Магия), разработанный преимущественно для новогодних ёлок. Когда он выбран, можно управлять светом при помощи наклонов устройства, на котором открыт web-интерфейс. Пример показан в этом видео: https://youtu.be/ZXqNeq31DUs. Наклоняйте устройство для смены "целевой точки", поворачивайте его для смены цвета и делайте выпад для подсветки.
ВАЖНО: Этот эффект не показывается, если браузер устройства запрещает доступ к датчикам (https://w3c.github.io/deviceorientation/#security-and-privacy). К сожалению это ограничение распространяется на все сайты, работающие не по HTTPS. Т.к. настройка HTTPS в локальной сети ни разу не тривиальная, известный мне простой способ заставить эффект работать - использовать браузер Chrome, включить опцию `--unsafely-treat-insecure-origin-as-secure` на странице chrome://flags и указать IP-адрес модуля в этой опции.
Под "Магией" находится второй интерактивный эффект - "Сплошной цвет": вся гирлянда светит одним цветом. Пока он выбран, на странице показан цветовой круг (оттенок по кругу, от белого в центре к насыщенному цвету по краю) и два переключателя для дополнительных эффектов. Цвет меняется плавно. Яркость - та, что задана в расписании для текущего интервала. Цвет и переключатели запоминаются до перезагрузки модуля.
Выше них - кнопка "Рисование": она открывает страницу с трёхмерной моделью ёлки, построенной по 3D-карте гирлянды. Слайдер со стрелками под ней поворачивает её вокруг оси. Красится ёлка пальцем по её изображению, всё нарисованное сразу же отражается на реальной гирлянде. Можно выбирать толщину "кисти" и цвет. Рисунок остаётся на ёлке и после закрытия страницы, пока не выбран другой эффект или не наступила граница интервала расписания, и хранится в памяти модуля до перезагрузки; кнопка "Очистить" стирает его целиком. Подробности - в разделе 9.5 `docs/mapping.md`.
"Магия" и "Сплошной цвет" работают, пока открыта страница: выйти из них можно, выбрав любой другой эффект, а если страница закрыта (или связь с ней пропала), по истечении интервала смены модуль сам вернётся к случайному перебору.

Расписание: сутки делятся моментами времени на интервалы, и для каждого интервала задаётся, включена ли гирлянда, с какой яркостью, какие эффекты и палитры участвуют в переборе. Настраивается на странице "Расписание".
1. Моментов может быть от 2 до 5, интервалов получается столько же: последний идёт через полночь до первого момента. Без моментов интервал один - весь день.
1. Моменты двигаются на ленте суток или задаются в полях "с" и "до". 
1. Всё, что сделано вручную или по MQTT (эффект, включение и выключение, яркость), действует до следующей границы. Если интервал один, границ нет, и изменение действует до перезагрузки или следующей команды.
1. Если в интервале остались только эффекты, рисующие по 3D-карте гирлянды (помечены "3D"), а модуль карту не использует, играют "Звёзды".
1. Время берётся по NTP, часовой пояс задаётся флагом `TIMEZONE_POSIX` при сборке. Пока время неизвестно (после включения без интернета), действует самый длинный интервал с включённой гирляндой.

## Трёхмерная карта гирлянды
Новая фича - возможность построения 3D-карты гирлянды и активации использующих её эффектов. Не работает на ESP01S из-за малого объёма памяти.

Для построения карты используется приложение-компаньон Liana Mapper для Android (каталог `android/`). Оно по WiFi показывает на гирлянде серии двоичных картинок, снимает их камерой телефона с нескольких точек вокруг гирлянды и вычисляет положение каждого светодиода в пространстве. Протокол, формат файла карты и алгоритмы описаны в [docs/mapping.md](docs/mapping.md).

Готовый APK лежит на [странице релизов](https://github.com/Vasil-Pahomov/Liana/releases), в релизе "Liana Mapper". Как пользоваться приложением и как собрать его самому, написано в [android/README.md](android/README.md).

После снятия карты и загрузки её в ESP становятся доступными дополнительные эффекты. Некоторым из них нужно, чтобы гирлянда была на ёлке, при других конфигурациях они будут недоступны. Также несколько старых эффектов умеют использовать карту для более точного отображения; если карты нет, они работают как и раньше.

## Управление по MQTT
Соединение с брокером MQTT настраивается через web-интерфейс. Liana работает только как клиент MQTT.
Команды отправляются простым текстом. Ниже перечислены эти команды. Выражения в фигурных скобках **{XXX}** должны быть заменены на соответствующие значения
В конце команд, содержащих параметры, рекомендуется добавлять пробел или символы CR/LF.
1. **on** - включить
1. **off** - выключить
1. **palette={номер палитры}** - выбрать палитру, номера начинаются с 0
1. **animation={номер эффекта}** - выбрать анимацию, номера начинаются с 0. Эффекты 10-16 рисуют по 3D-карте гирлянды: пока модуль карту не использует, команда с таким номером ничего не меняет
1. **duration={секунды}** - устанавливает длительность текущего эффекта; после истечения времени возобновляется случайный перебор
1. **brightness={яркость}** - устанавливается яркость (0..255); как и остальные команды, действует до следующей границы расписания
1. **brightness up** - увеличивает яркость 
1. **brightness down** - уменьшает яркость


# Project Liana: ESP8266/WS2812 LIght ANimation
## How to start
1. Connect your ESP, LED strip and power source as shown below (Wiring)
1. Upload binary files: [program file](https://github.com/Vasil-Pahomov/Liana/releases/latest/download/firmware.bin) at 0x000000, and [LittleFS file](https://github.com/Vasil-Pahomov/Liana/releases/latest/download/littlefs.bin) at 0x100000 (the old spiffs.bin image does not work with the new firmware). An upgrade keeps the settings (see "Settings and firmware upgrades" below), except for the first one from an old version that could not do this: to keep them then as well, flash the program file alone, let the unit start, and flash the LittleFS file after that. You should adjust settings for your board, particuarly COM port number, flash size, and SPI mode. I used official Flash download tools (can be found [here](https://www.espressif.com/en/support/download/other-tools)), and my working settings for NodeMCU board looked like this:

![Flash download tools settings](https://raw.githubusercontent.com/Vasil-Pahomov/Liana/master/pics/Download_tool_settings.png)

1. Connect to the "Liana-XXXXXX" wireless network (XXXXXX is the last 6 hex digits of the unit's MAC address, so that several units don't clash) and tap on pop-up authorization panel. You'll be brought directly to the Liana web interface. If the panel didn't open, go to http://192.168.4.1/ in the browser. You can configure connection to your WiFi network there.
1. Once you have connected Liana to your WiFi, open "http://liana-xxxxxx.local" (xxxxxx being the same 6 digits as in the access point name, in lowercase; the name is also printed to the COM port at startup) in web browser of any iOS, MacOS or Windows device on the same network. This does not work for Android however, you should find IP address of the Liana (e.g. in your router admin console, seeing Liana COM port output after startup, or using mDNS client like https://play.google.com/store/apps/details?id=com.dokoden.dotlocalfinder). Then type "http://<IP_ADDRESS>" in Android browser.

## Wiring
![Wiring diagram](https://raw.githubusercontent.com/Vasil-Pahomov/Liana/master/pics/Diagram.png)

Here example of NodeMCU is shown, but you can use any ESP8266 board. But note you may have to recompile the code.
You power the board, power the WS2812 chain, and connect GPIO2 output of ESP to the data input of the firsh WS2812 in chain, that's all.
Be sure you use appropriate power source; most of ESP8266 board have voltage stabilizer but "raw" ESP8266 require 3.3V while WS2812 strips require 5V or 12V. You can use different power sources for ESP and the strip, you connect grounds then. Also, be sure that there's enough power for your LEDs and ESP; too weak power source can cause unintended side effects like random rebooting, wrong coloring etc.
500 mA is typically enough for ESP board. Each WS2812 LED draws up to 60 mA.

## How to compile 
1. Currently the project is built with PlatformIO (https://platformio.org/) and Visual Studio Code (https://code.visualstudio.com/)
1. Setting up PlatformIO and Visual Studio Code is described here: https://docs.platformio.org/en/latest/integration/ide/vscode.html
1. All library dependencies are enumerated in platformio.ini file and should be downloaded automatically.
1. Device-specific settings (OTA password and upload address, button and indicator LED, strip pin, access point name, time zone) go to `platformio_local.ini`, which is not committed. Copy `platformio_local.ini.example` and adjust it; the flags are listed in `src/config.h`.
1. Don't forget to upload the LittleFS image (Run task "Upload Filesystem Image"). It does not erase the settings and the LED map (see "Settings and firmware upgrades" below)
1. The hardware-independent logic (colors, palettes, masks, effect choice) has host-side tests: `pio test -e native`.
1. A release with the ready-made files for the quick start is published by a tag: `git tag v2.0 && git push origin v2.0`. GitHub Actions builds the firmware and the LittleFS image for NodeMCU (`nodemcuv2`, default settings, no `platformio_local.ini`) and attaches them to the release as `firmware.bin` and `littlefs.bin` once all checks have passed.

## Settings and firmware upgrades
The settings (`config.json`) and the 3D map of the garland (`ledmap.bin`) share the file system with the web pages, and uploading its image erases them. So the firmware keeps a copy of both in a part of the flash memory that no upload touches: the EEPROM sector on ESP8266, the NVS partition on ESP32. The copy is updated by every save and at every start; when there is no `config.json` after an upload, the settings and the map are restored from it.

1. On ESP8266 the copy has 4 KB: the settings and a 3D map of about 440 LEDs. A larger map is left out of the copy and has to be stored in the unit again from the app after an upload of the image.
1. Do not put a `config.json` into `data/`: the settings of the image would replace those of the unit.
1. Erasing the whole flash memory (`pio run -t erase`, "Erase" of the Flash download tools) removes the copy too. This is also the way back to the default settings; WiFi has to be set up again after it as well.

## Controlling the unit
When the unit is powered on, it starts to play animations in random order, changing every 30 seconds (the interval is set on the "Strip" settings page, 5..3600 seconds). With web browser, you can control animations and palettes manually. Also you can switch the strip on and off.
While main web page is open, no automatic change occurs.
Long tapping on an animation or a palette excludes it from random cycling in the interval of the schedule it is now (the interval is shown above the buttons). This way you can leave only the animations and palettes you like.
There's special animation at the end of the list (called 'Magic'), designed for New Year trees mainly. When it's selected, you can control the lights with your device accelerometer (as shown in this video: https://youtu.be/ZXqNeq31DUs). You tilt the device to alter "target point", roll it to change color and lunge to highlight.
IMPORTANT NOTE: the Magic animation is hidden when browser restricts access to mobile device sensors (https://w3c.github.io/deviceorientation/#security-and-privacy). Unfortunately the restriction applies to all non-HTTPS sites. Since setting up proper HTTPS on local devices is cumbersome, the simple way I know to make this animation work is using Chrome and enable `--unsafely-treat-insecure-origin-as-secure` option in chrome://flags and specify your IP address in the option value textbox.
Below 'Magic' there is the second interactive animation, 'Solid color': the whole strip has one color. While it is selected, the page shows a color wheel (hue around, from white in the center to the saturated color at the rim) and two switches for additional effects. The color changes with a crossfade. The brightness is the one the schedule has for the current interval. The color and the switches are remembered until the unit restarts.
Above them is the 'Painting' button: it opens a page with a 3D model of the tree made of the 3D map of the garland. The slider with arrows below it turns the tree about its axis. You paint the tree with a finger on its picture, and whatever is painted shows on the real garland at once. The width of the "brush" and the color can be chosen. The picture stays on the tree after the page is closed, until another animation is selected or a border of the schedule comes, and is kept in the memory of the unit until it restarts; the 'Clear' button wipes it all. See section 9.5 of `docs/mapping.md`.
'Magic' and 'Solid color' work while the page is open: you leave them by selecting any other animation, and if the page is closed (or the connection is lost), the unit returns to random cycling by itself once the cycling interval elapses.

Schedule: times of day cut the day into intervals, and each interval has its own settings: whether the garland is on, how bright it is, which animations and palettes take part in random cycling. It is set up on the "Schedule" page.
1. There can be 2 to 5 times, which make as many intervals: the last one goes over midnight to the first time. Without times there is one interval, the whole day.
1. The times are dragged along the strip of the day or set in the "from" and "to" fields.
1. Whatever is done by hand or over MQTT (an animation, on and off, the brightness) lasts until the next border. With a single interval there are no borders, so it lasts until a restart or the next command.
1. If only animations that draw by the 3D map of the garland (marked "3D") are left in an interval and the unit does not use a map, "Stars" play.
1. The time comes from NTP, the time zone is the `TIMEZONE_POSIX` build flag. While the time is not known (after a start without internet), the longest interval with the garland on is in force.

## 3D map of the garland
A new feature: a 3D map of the garland can be built, which enables the animations that use it. It does not work on ESP-01S, which has too little memory.

The map is built with Liana Mapper, a companion app for Android (the `android/` directory). Over WiFi it shows series of binary patterns on the garland, films them with the phone camera from several points around the garland and computes the position of every LED in space. The protocol, the map file format and the algorithms are described in [docs/mapping.md](docs/mapping.md) (in Russian).

A ready APK is on the [releases page](https://github.com/Vasil-Pahomov/Liana/releases), in a "Liana Mapper" release. How to use the app and how to build it yourself is described in [android/README.md](android/README.md) (in Russian).

Once the map is made and stored in the ESP, additional animations become available. Some of them need the garland to be on a tree and are not available with other shapes. A few of the old animations can also use the map to look more accurate; without a map they work as before.

## MQTT operation
MQTT broker connection is set up in web interface. Liana works as MQTT client only.
Commands are sent in plain text. Below description of commands goes. **{XXX}** is replaced with actual value of parameter.
It's recommended to add a space or CR/LF chars to the end of parametrized commands.
1. **on** - turn on
1. **off** - turn off
1. **palette={palette index}** - set palette, index numbering starts from 0
1. **animation={animation index}** - set animation, index numbering starts from 0. Animations 10-16 draw by the 3D map of the garland: while the unit does not use a map, a command with such an index changes nothing
1. **duration={seconds}** - sets current effect (palette/animation) duration; random cycling starts after specified time elapses
1. **brightness={brightness}** - sets brightness (0..255); like the other commands, it lasts until the next border of the schedule
1. **brightness up** - increases brightness (exponential)
1. **brightness down** - decreases brightness (exponential)
