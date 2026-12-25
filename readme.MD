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

В качестве примера показана плата NodeMCU, но можно использовать любую плату с ESP8266. Нужно иметь в виду, что для других плат возможно потребуется перекомпиляция кода!
Т.е. достаточно просто подвести питание к плате, ленте/гирлянде светодиодов WS2812, и подключить выход GPIO2 модуля ESP ко входу данных первого WS2812 в цепочке.
Будьте внимательны при выборе блока питания - большинство плат с ESP8266 имеют стабилизатор напряжения, но голая ESP8266 требует точно 3,3 В. Ленты/гирлянды WS2812 требуют 5 В или 12В. 
Можно использовать разные блоки питания для светодиодов и для ESP; в этом случае у них объединяются "земли".
Также убедитесь, что блок питания достаточно мощный для светодиодов и модуля ESP. Слишком слабый блок может вызвать нежелательные побочные эффекты вроде спонтанных перезагрузок, искажения цветов и т.п.
Модулю ESP обычно хватает 500 мА, каждый светодиод WS2812 может кушать до 60 мА.

## Как собрать
1. Сейчас проект собран для PlatformIO (https://platformio.org/) и Visual Studio Code (https://code.visualstudio.com/)
1. Настройки PlatformIO и Visual Studio code хорошо описаны, например, здесь: https://docs.platformio.org/en/latest/integration/ide/vscode.html
1. Все зависимости прописаны в файле platformio.ini и загружаются автоматически.
1. Параметры конкретного устройства (пароль и адрес для OTA-загрузки, кнопка и индикаторный светодиод, пин ленты, имя точки доступа, часовой пояс) задаются в файле `platformio_local.ini`, который не хранится в репозитории. Скопируйте `platformio_local.ini.example` и поправьте под себя; список флагов есть в `src/config.h`.
1. Не забудьте при прошивке также загрузить образ файловой системы LittleFS (выполнить задачу "Upload Filesystem Image"). Настройки и карту гирлянды он не сотрёт (см. "Настройки при обновлении прошивки" ниже)
1. Логика без привязки к железу (цвета, палитры, маски, выбор эффекта) покрыта тестами на хосте: `pio test -e native`.

## Настройки при обновлении прошивки
Настройки (`config.json`) и 3D-карта гирлянды (`ledmap.bin`) лежат в файловой системе вместе с web-страницами, и загрузка её образа их стирает. Поэтому прошивка держит их копию в области flash-памяти, которую не трогает ни одна загрузка: в секторе EEPROM на ESP8266, в разделе NVS на ESP32. Копия обновляется при каждом сохранении и при запуске, а если после загрузки образа `config.json` не нашлось, настройки и карта восстанавливаются из неё.

1. На ESP8266 под копию есть 4 КБ: это настройки и карта примерно до 440 светодиодов. Карта большего размера в копию не попадает, её после загрузки образа надо положить в модуль заново из приложения.
1. Не кладите `config.json` в каталог `data/`: настройки из образа заменят настройки модуля.
1. Полное стирание flash-памяти (`pio run -t erase`, "Erase" в Flash download tools) удаляет и копию. Это же способ вернуть настройки по умолчанию; WiFi после него тоже надо настроить заново.

## Управление модулем
Web-интерфейс и приложение Liana Mapper говорят по-русски и по-английски. Язык - первый из этих двух в списке предпочитаемых языков браузера или телефона; если там нет ни того, ни другого, - английский.

Сейчас после подачи питания модуль начинает проигрывать эффекты в случайном порядке со сменой каждые 30 секунд (интервал задаётся на странице "Лента", 5..3600 секунд). В web-интерфейсе можно вручную переключать анимации и палитры, а также включать и выключать ленту.
Пока открыта основная страница web-интерфейса, автоматической смены эффектов не происходит!
Длительным нажатием на кнопку эффекта или палитры можно исключить их из случайного перебора при закрытом web-интерфейсе - в том интервале расписания, который идёт сейчас (он подписан над кнопками). Так можно оставить только понравившиеся эффекты и палитры.
В конце списка находится особенный эффект (Магия), разработанный преимущественно для новогодних ёлок. Когда он выбран, можно управлять светом при помощи наклонов устройства, на котором открыт web-интерфейс. Пример показан в этом видео: https://youtu.be/ZXqNeq31DUs. Наклоняйте устройство для смены "целевой точки", поворачивайте его для смены цвета и делайте выпад для подсветки.
ВАЖНО: Этот эффект не показывается, если браузер устройства запрещает доступ к датчикам (https://w3c.github.io/deviceorientation/#security-and-privacy). К сожалению это ограничение распространяется на все сайты, работающие не по HTTPS. Т.к. настройка HTTPS в локальной сети ни разу не тривиальная, единственный известный мне способ заставить эффект работать - использовать браузер Chrome, включить опцию `--unsafely-treat-insecure-origin-as-secure` на странице chrome://flags и указать IP-адрес модуля в этой опции.
Под "Магией" находится второй интерактивный эффект - "Сплошной цвет": вся гирлянда светит одним цветом. Пока он выбран, на странице показан цветовой круг (оттенок по кругу, от белого в центре к насыщенному цвету по краю) и два переключателя: "Мерцание" (лёгкое "плавание" яркости отдельных светодиодов) и "Вспышки" (случайные белые вспышки) - то же самое, что в "Статике". Цвет меняется плавно. Яркость - та, что задана в расписании для текущего интервала. Цвет и переключатели запоминаются до перезагрузки модуля.
Выше них - кнопка "Рисование": она открывает страницу с трёхмерной моделью ёлки, построенной по 3D-карте гирлянды (без карты кнопка серая). Ёлка полупрозрачная, так что видна и дальняя сторона. Слайдер под ней поворачивает её вокруг оси; стрелки по его краям крутят её, пока их держат. Красят ёлку кистью шириной 10% её высоты одним из 16 цветов; чёрный стирает. Краска ложится на светодиоды: середина кисти замещает прежний цвет, по краям цвета смешиваются. Всё нарисованное сразу появляется на ёлке. Рисунок остаётся на ёлке и после закрытия страницы, пока не выбран другой эффект или не наступила граница интервала расписания, и хранится в памяти модуля до перезагрузки; кнопка "Очистить" стирает его целиком. Подробности - в разделе 9.5 `docs/mapping.md`.
"Магия" и "Сплошной цвет" работают, пока открыта страница: выйти из них можно, выбрав любой другой эффект, а если страница закрыта (или связь с ней пропала), по истечении интервала смены модуль сам вернётся к случайному перебору.

Расписание: сутки делятся моментами времени на интервалы, и для каждого интервала задаётся, включена ли гирлянда, с какой яркостью, какие эффекты и палитры участвуют в переборе. Настраивается на странице "Расписание".
1. Моментов может быть от 2 до 5, интервалов получается столько же: последний идёт через полночь до первого момента. Без моментов интервал один - весь день. Первые два момента добавляются сразу вместе (6:00 и 21:00, потом их можно сдвинуть), и последние два так же вместе удаляются.
1. Моменты двигаются на ленте суток пальцем с шагом 5 минут или задаются точно, до минуты, в полях "с" и "до". Время на страницах всегда в 24-часовом формате; окно выбора времени рисует телефон, и формат в нём - из настроек телефона.
1. Когда наступает граница, гирлянда доигрывает текущий эффект - не дольше интервала смены, даже если открыта страница модуля, - и дальше живёт по новому интервалу: его яркость, его эффекты и палитры, или выключается. Выключенной гирлянде доигрывать нечего, она включается сразу.
1. Всё, что сделано вручную или по MQTT (эффект, включение и выключение, яркость), действует до следующей границы. Если интервал один, границ нет, и изменение действует до перезагрузки или следующей команды.
1. Если в интервале остались только эффекты, рисующие по 3D-карте гирлянды (помечены "3D"), а модуль карту не использует, играют "Звёзды".
1. Время берётся по NTP, часовой пояс задаётся флагом `TIMEZONE_POSIX` при сборке. Пока время неизвестно (после включения без интернета), действует самый длинный интервал с включённой гирляндой.

По умолчанию с 21:00 до 6:00 играют "Звёзды" с яркостью 50, остальное время - все эффекты с яркостью 100. Прежние настройки ночного режима и яркости превращаются в такие же два интервала сами при обновлении прошивки.

Список эффектов и палитр прошивка отдаёт по адресу `GET /api/catalog` (названия русские, с параметром `?lang=en` - английские), текущее состояние - `GET /api/state`. Web-интерфейс строит кнопки из этого каталога и общается с модулем по WebSocket (порт 81) JSON-сообщениями, описание в `src/websocket.cpp`.

## Трёхмерная карта гирлянды
В каталоге `android/` лежит приложение-компаньон Liana Mapper для Android. Оно по WiFi показывает на гирлянде серии двоичных картинок, снимает их камерой телефона с нескольких точек вокруг гирлянды и вычисляет положение каждого светодиода в пространстве. Протокол, формат файла карты и алгоритмы описаны в [docs/mapping.md](docs/mapping.md).

Готовый APK лежит на [странице релизов](https://github.com/Vasil-Pahomov/Liana/releases), в релизе "Liana Mapper". Как пользоваться приложением и как собрать его самому, написано в [android/README.md](android/README.md).

ВАЖНО: на железе это не проверялось - ни эта часть прошивки на модуле ESP, ни приложение на телефоне, ни съёмка настоящей гирлянды. Есть только сборка, тесты на хосте (`pio test -e native`) и моделирование.

Что для этого умеет прошивка:
1. Режим картографирования. Приложение включает его по WebSocket (порт 81) командой `{"cmd":"map","op":"begin"}` и дальше само задаёт, какие светодиоды горят (`frame`), продлевает режим (`hold`) и выключает его (`end`); все команды и ответы перечислены в `docs/mapping.md` и в `src/websocket.cpp`. Пока режим включён, эффекты не играют, а на главной странице висит сообщение "Идёт съёмка карты гирлянды". Режим заканчивается по команде приложения, через 15 секунд его молчания, при разрыве связи с ним, а также как только кто-то выберет эффект или выключит гирлянду (страница, MQTT, кнопка), запустит OTA или сохранит настройки на странице "Лента". После этого возвращается то, что играло до съёмки.
1. Светодиоды в этом режиме горят белым без гамма-коррекции, каждый не ярче самой большой яркости в расписании. Суммарный ток прошивка не ограничивает - это делает приложение, а картинки "горят все" и "горит половина" для блока питания тяжелее обычных эффектов.
1. Хранение карты: `GET /api/ledmap` отдаёт файл карты, `POST /api/ledmap` принимает его (`multipart/form-data`, поле `map`), `DELETE /api/ledmap` удаляет. `GET /api/info` сообщает имя модуля, число светодиодов, наибольшую яркость расписания, порт WebSocket, есть ли карта и на сколько светодиодов хватит места. Карта лежит в файловой системе LittleFS (`/ledmap.bin`), и после загрузки образа файловой системы прошивка восстанавливает её из своей копии. На ESP8266 в копию помещается карта примерно до 440 светодиодов; большую надо положить в модуль заново (приложение хранит свою копию) - иначе эффекты по карте выпадут из перебора. На ESP-01S (файловая система 64 КБ) места под карту нет: приложение работает, но карту в модуль не кладёт, а эффектов по карте в прошивке для ESP-01S нет вовсе.
1. Обнаружение: модуль объявляет mDNS-службу `_liana._tcp` (порт 80, TXT-записи `ws=81` и `api=1`), по ней приложение находит модули в сети. В режиме точки доступа адрес модуля - `192.168.4.1`.
1. Положения светодиодов для эффектов: прошивка читает карту (если она того же числа светодиодов, что и лента) и отдаёт эффектам по 4 байта на светодиод - `x`, `y`, `z` и азимут вокруг оси. Используется ли карта, сообщают `mapUsable` в состоянии и `map.usable` в `GET /api/info`. Подробности - в разделе 9 `docs/mapping.md`.

Семи эффектам карта необходима (номера 10-16):
1. "Круги" - на тёмной гирлянде в случайных местах, около пяти раз в секунду, появляются цветные пятна, расходятся и гаснут; чем выше пятно, тем оно меньше. Цвета - из выбранной палитры; там, где пятна перекрываются, их цвета складываются.
1. "Волна" - палитра вертикальными полосами, полосы идут вправо или влево.
1. "Вращение" - палитра вращается вокруг гирлянды, прямыми полосами или спиралью; на стене - в её плоскости, на линии идёт вдоль неё.
1. "Подъём" - по тёмной гирлянде снизу вверх пробегают кольца цветов палитры.
1. "Огонь" - языки пламени поднимаются от подножия к вершине и по пути гаснут; цвета берутся из выбранной палитры, цвета настоящего огня даёт палитра "Огонь".
1. "Капли" - от вершины к подножию, разгоняясь, сбегают капли цветов палитры, около трёх в секунду; там, где капли перекрываются, их цвета складываются.
1. "Прожектор" - два или три пятна света (сколько - решается случайно при запуске) бродят по поверхности ёлки, как пятна прожекторов по стене: каждое гонится за своей целью, которая идёт вокруг ствола и вверх-вниз. Цвет пятна - случайная точка градиента палитры, за 10 секунд он плавно переходит в следующую; там, где пятна перекрываются, их цвета складываются. Эффект играет только на гирлянде, намотанной на ёлку (по карте она обходит ось и имеет высоту): на стене, сети или линии его кнопка серая.

Эти эффекты доступны, только пока модуль использует карту: без неё их кнопки на странице серые, случайный перебор их пропускает, а команда выбора ничего не меняет. С картой они участвуют в переборе наравне с остальными (после обновления прошивки - сразу; исключить эффект можно долгим нажатием). Если в переборе оставлены только эффекты по карте, а карта не используется, играют "Звёзды". Ещё карту используют "Бег" (с картой палитра идёт горизонтальными полосами вверх или вниз по высоте гирлянды, без карты - вдоль провода), "Статика" (берёт из неё высоту светодиодов) и "Проверка карты", которая показывает карту на самой гирлянде - красная полоса идёт слева направо, зелёная от зрителя вглубь, синяя снизу вверх, затем белый луч обходит гирлянду; по ней сразу видно неточную, зеркальную или повёрнутую карту. Подробности - в разделах 9.2-9.4 `docs/mapping.md`.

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

Here example of NodeMCU is shown, but you can use any ESP8266 board. But note you may have to recompile the code! 
You power the board, power the WS2812 chain, and connect GPIO2 output of ESP to the data input of the firsh WS2812 in chain, that's all.
Be sure you use appropriate power source; most of ESP8266 board have voltage stabilizer but "raw" ESP8266 require 3.3V while WS2812 strips require 5V or 12V. You can use different power sources for ESP and the strip, you connect grounds then. Also, be sure that there's enough power for your LEDs and ESP; too weak power source can cause unintended side effects like random rebooting, wrong coloring etc.
500 mA is typically enough for ESP board. Each WS2812 LED eats up to 60 mA.

## How to compile 
1. Currently the project is built with PlatformIO (https://platformio.org/) and Visual Studio Code (https://code.visualstudio.com/)
1. Setting up PlatformIO and Visual Studio Code is described here: https://docs.platformio.org/en/latest/integration/ide/vscode.html
1. All library dependencies are enumerated in platformio.ini file and should be downloaded automatically.
1. Device-specific settings (OTA password and upload address, button and indicator LED, strip pin, access point name, time zone) go to `platformio_local.ini`, which is not committed. Copy `platformio_local.ini.example` and adjust it; the flags are listed in `src/config.h`.
1. Don't forget to upload the LittleFS image (Run task "Upload Filesystem Image"). It does not erase the settings and the LED map (see "Settings and firmware upgrades" below)
1. The hardware-independent logic (colors, palettes, masks, effect choice) has host-side tests: `pio test -e native`.

## Settings and firmware upgrades
The settings (`config.json`) and the 3D map of the garland (`ledmap.bin`) share the file system with the web pages, and uploading its image erases them. So the firmware keeps a copy of both in a part of the flash memory that no upload touches: the EEPROM sector on ESP8266, the NVS partition on ESP32. The copy is updated by every save and at every start; when there is no `config.json` after an upload, the settings and the map are restored from it.

1. On ESP8266 the copy has 4 KB: the settings and a map of about 440 LEDs. A larger map is left out of the copy and has to be stored in the unit again from the app after an upload of the image.
1. Do not put a `config.json` into `data/`: the settings of the image would replace those of the unit.
1. Erasing the whole flash memory (`pio run -t erase`, "Erase" of the Flash download tools) removes the copy too. This is also the way back to the default settings; WiFi has to be set up again after it as well.

## Controlling the unit
The web interface and the Liana Mapper app speak Russian and English. The language is whichever of the two comes first among the preferred languages of the browser or the phone, and English if neither is there.

Currently, when unit is powered on, it starts to play animations in random order, changing every 30 seconds (the interval is set on the "Strip" settings page, 5..3600 seconds). With web browser, you can control animations and palettes manually. Also you can switch the strip on and off.
While main web page is open, no automatic change occurs.
Long tapping on animation or palette disables it (excludes from random enumeration when web interface is closed) in the interval of the schedule it is now; the interval is shown above the buttons.
There's special animation at the end of the list (called 'Magic'), designed for New Year trees mainly. When it's selected, you can control the lights with your device accelerometer (as shown in this video: https://youtu.be/ZXqNeq31DUs). You tilt the device to alter "target point", roll it to change color and lunge to highlight.
IMPORTANT NOTE: the Magic animation is hidden when browser restricts access to mobile device sensors (https://w3c.github.io/deviceorientation/#security-and-privacy). Unfortunately the restriction applies to all non-HTTPS sites. Since setting up proper HTTPS on local devices is cumbersome, the only way I know to make this animation work is using Chrome and enable `--unsafely-treat-insecure-origin-as-secure` option in chrome://flags and specify your IP address in the option value textbox.
Below 'Magic' there is the second interactive animation, 'Solid color': the whole strip has one color. While it is selected, the page shows a color wheel (hue around, from white in the center to the saturated color at the rim) and two switches: 'Flicker' (the brightness of individual LEDs gently floats) and 'Sparks' (random white sparks), both the same as in the 'Static' animation. The color changes with a crossfade. The brightness is the one the schedule has for the current interval. The color and the switches are remembered until the unit restarts.
Above them is the 'Painting' button: it opens a page with a 3D model of the tree made of the 3D map of the garland (without a map the button is grey). The tree is half transparent, so its far side is seen too. The slider below turns it about its axis; the arrows at the ends of the slider spin it while they are held down. You paint the tree in one of 16 colors with one of three brushes, 10, 20 or 40% of its height wide; black wipes the paint off. After a stroke the paint flows down the tree for 3 seconds, by about half the width of the brush. The paint goes on the LEDs: the middle of the brush replaces the color, at the edges the colors mix. Whatever is painted shows on the tree at once. The picture stays on the tree after the page is closed, until another animation is selected or a border of the schedule comes, and is kept in the memory of the unit until it restarts; the 'Clear' button wipes it all. See section 9.5 of `docs/mapping.md`.
'Magic' and 'Solid color' work while the page is open: you leave them by selecting any other animation, and if the page is closed (or the connection is lost), the unit returns to random cycling by itself once the cycling interval elapses.

Schedule: times of day cut the day into intervals, and each interval has its own settings: whether the garland is on, how bright it is, which animations and palettes take part in random cycling. It is set up on the "Schedule" page.
1. There can be 2 to 5 times, which make as many intervals: the last one goes over midnight to the first time. Without times there is one interval, the whole day. The first two times are added together (6:00 and 21:00, move them as you like), and the last two are removed together.
1. Drag the times along the strip of the day in steps of 5 minutes, or set them to the minute in the "from" and "to" fields. The pages always show the time in 24 hours; the popup that picks it belongs to the phone and goes by the settings of the phone.
1. When a border comes, the garland finishes the current animation - for no longer than the cycling interval, even if a page of the unit is open - and then goes by the new interval: its brightness, its animations and palettes, or it switches off. A garland that is off has nothing to finish and switches on at once.
1. Whatever is done by hand or over MQTT (an animation, on and off, the brightness) lasts until the next border. With a single interval there are no borders, so it lasts until a restart or the next command.
1. If only animations that draw by the 3D map of the garland (marked "3D") are left in an interval and the unit does not use a map, "Stars" play.
1. The time comes from NTP, the time zone is the `TIMEZONE_POSIX` build flag. While the time is not known (after a start without internet), the longest interval with the garland on is in force.

By default "Stars" play with brightness 50 from 21:00 to 6:00, and all the animations with brightness 100 the rest of the time. The former settings of the night mode and the brightness turn into the same two intervals by themselves when the firmware is updated.

The firmware lists its effects and palettes at `GET /api/catalog` (with Russian titles, or English ones with `?lang=en`) and the current state at `GET /api/state`. The web interface builds its buttons from the catalog and talks to the unit over WebSocket (port 81) with JSON messages described in `src/websocket.cpp`.

## 3D map of the garland
The `android/` directory holds Liana Mapper, a companion app for Android. Over WiFi it shows series of binary patterns on the garland, films them with the phone camera from several points around the garland and computes the position of every LED in space. The protocol, the map file format and the algorithms are described in [docs/mapping.md](docs/mapping.md) (in Russian).

A ready APK is on the [releases page](https://github.com/Vasil-Pahomov/Liana/releases), in a "Liana Mapper" release. How to use the app and how to build it yourself is described in [android/README.md](android/README.md) (in Russian).

IMPORTANT NOTE: none of this has been tested on hardware - neither this part of the firmware on an ESP board, nor the app on a phone, nor a capture of a real garland. There are only builds, host-side tests (`pio test -e native`) and simulation.

What the firmware does for it:
1. Mapping mode. The app enters it over WebSocket (port 81) with `{"cmd":"map","op":"begin"}`, then tells which LEDs are lit (`frame`), keeps the mode alive (`hold`) and leaves it (`end`); all commands and replies are listed in `docs/mapping.md` and in `src/websocket.cpp`. While the mode is on, no animation plays and the main web page shows a banner saying the garland is being mapped. The mode ends on the app's command, after 15 seconds of its silence, when the connection to it is lost, and also as soon as somebody selects an animation or switches the strip off (web page, MQTT, button), starts OTA or saves the "Strip" settings page. Whatever was playing before returns then.
1. In this mode the LEDs are white without gamma correction, each one no brighter than the highest brightness of the schedule. The firmware does not limit the total current - the app does, and the "all on" and "half on" patterns are harder on a power supply than regular animations.
1. Map storage: `GET /api/ledmap` returns the map file, `POST /api/ledmap` accepts it (`multipart/form-data`, field `map`), `DELETE /api/ledmap` removes it. `GET /api/info` tells the unit name, the number of LEDs, the highest brightness of the schedule, the WebSocket port, whether a map is stored and how many LEDs there is room for. The map lives in the LittleFS file system (`/ledmap.bin`), and after an upload of the file system image the firmware restores it from its own copy. On ESP8266 the copy has room for a map of about 440 LEDs; a larger one has to be stored in the unit again (the app keeps its own copy) - otherwise the animations that draw by the map drop out of cycling. ESP-01S (64 KB file system) has no room for a map: the app works, but does not store the map in the unit, and the firmware for ESP-01S has no map animations at all.
1. Discovery: the unit announces the mDNS service `_liana._tcp` (port 80, TXT records `ws=81` and `api=1`), which is how the app finds units on the network. In access point mode the unit is at `192.168.4.1`.
1. LED positions for the animations: the firmware reads the map (if it is of as many LEDs as the strip) and gives the animations 4 bytes per LED - `x`, `y`, `z` and the azimuth about the axis. Whether the map is in use is told by `mapUsable` of the state and `map.usable` of `GET /api/info`. See section 9 of `docs/mapping.md` for details.

Seven animations need the map (indices 10-16):
1. "Circles" - spots of color appear at random places of a dark garland, about five a second, spread and fade; the higher a spot, the smaller it is. The colors are those of the selected palette; where spots overlap, their colors add up.
1. "Wave" - the palette in upright bands that go to the right or to the left.
1. "Spin" - the palette turns round the garland, in straight bands or as a helix; on a wall it turns in the wall's plane, on a line it goes along it.
1. "Rise" - rings of the palette colors run up a dark garland.
1. "Fire" - tongues of flame climb from the foot to the top and die out on the way, in the colors of the selected palette; the palette "Fire" gives those of a real fire.
1. "Drops" - drops of the palette colors run from the top to the foot, faster and faster, about three a second; where drops overlap, their colors add up.
1. "Searchlight" - two or three spots of light (how many is decided by chance at the start) wander over the side of the tree, as the spots of searchlights do over a wall: each runs after an aim of its own, which goes round the trunk and up and down. The color of a spot is a random place of the palette gradient and goes smoothly to the next one in 10 seconds; where spots overlap, their colors add up. The animation plays only on a garland wound round a tree (by the map it goes round the axis and has a height): on a wall, a net or a line its button is grey.

These animations are available only while the unit uses the map: without it their buttons on the page are grey, random cycling skips them and a command that selects one changes nothing. With the map they take part in cycling like the others (right after a firmware update, too; a long press excludes an animation). If only map animations are left in cycling and the map is not in use, "Stars" play. The map is also used by "Chase" (with the map the palette goes up or down the height of the garland in horizontal bands, without it along the wire), by "Static" (it takes the height of the LEDs from it) and by "Map test", which shows the map on the garland itself - a red band goes from left to right, a green one from the viewer to the back, a blue one from the bottom to the top, then a white beam goes round the garland; an inaccurate, mirrored or turned map shows at once. See sections 9.2-9.4 of `docs/mapping.md` for details.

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
