# DP Dokument Tracker

Java-приложение для периодической проверки доступности дат записи и отправки
уведомлений в Telegram.

## Требования

- JDK 17 или новее;
- Apache Maven 3.9 или новее;
- переменные окружения `TELEGRAM_BOT_TOKEN` и `TELEGRAM_CHAT_ID` для отправки
  уведомлений.

Проект компилируется с параметром `--release 17`, поэтому полученный JAR
совместим с Java 17. По умолчанию приложение использует HTTP-клиент.
Свойство JVM `-Ddp.site.client=playwright` включает браузерный клиент.

## Сборка

```bash
mvn clean verify
```

Исполняемый JAR со всеми Java-зависимостями будет создан по пути:

```text
target/dp-dokument-tracker-1.0.0-SNAPSHOT.jar
```

## Запуск приложения

```bash
export TELEGRAM_BOT_TOKEN="<token>"
export TELEGRAM_CHAT_ID="<chat-id>"
java -jar target/dp-dokument-tracker-1.0.0-SNAPSHOT.jar
```

После запуска приложение сразу начинает выполнять периодические запросы к
реальному сайту. При изменении состояния оно может отправить уведомление в
Telegram. Для остановки используйте `Ctrl+C`.

### Однократная диагностика

Запустите локальный тестовый HTTP-сервер и укажите адрес его страницы через
`dp.site.url`. Примеры для сервера на порту 8080:

```shell
java "-Ddp.run.once=true" "-Ddp.site.client=http" "-Ddp.site.url=http://127.0.0.1:8080/queue" -jar target/dp-dokument-tracker-1.0.0-SNAPSHOT.jar
java "-Ddp.run.once=true" "-Ddp.site.client=playwright" "-Ddp.browser.channel=chrome" "-Ddp.browser.headless=true" "-Ddp.site.url=http://127.0.0.1:8080/queue" -jar target/dp-dokument-tracker-1.0.0-SNAPSHOT.jar
```

Диагностика выполняет одну проверку, печатает статус и количество дат, пишет
результат в лог и завершает процесс. Сравнение с предыдущим результатом,
сохранение snapshot и отправка Telegram работают только при мониторинге.
Без `dp.site.url` обе реализации используют штатный адрес DP Dokument.

Чтобы рассмотреть страницу и адресную строку после проверки, запустите Chrome с окном:

```shell
java "-Ddp.run.once=true" "-Ddp.site.client=playwright" "-Ddp.browser.channel=chrome" "-Ddp.diagnostic.keepOpenSeconds=30" "-Ddp.site.url=http://127.0.0.1:8080/queue" -jar target/dp-dokument-tracker-1.0.0-SNAPSHOT.jar
```

`dp.diagnostic.keepOpenSeconds` принимает целое количество секунд от нуля.
По умолчанию это `0`: браузер закрывается сразу. При положительном значении
после вывода результата контекст переходит в автономный режим, а Chrome
обрабатывает события до конца паузы или закрытия вкладки пользователем.
Свойство применяется только к однократной диагностике Playwright.

## Установка Chromium для Playwright

Установка только браузерного бинарника Chromium:

```bash
mvn exec:java \
  -Dexec.mainClass=com.microsoft.playwright.CLI \
  -Dexec.args="install chromium"
```

На Linux при наличии прав администратора можно одновременно установить
необходимые системные библиотеки:

```bash
mvn exec:java \
  -Dexec.mainClass=com.microsoft.playwright.CLI \
  -Dexec.args="install --with-deps chromium"
```

Установка Chromium не запускает браузер и не обращается к проверяемому сайту.

## Запуск тестов

Для unit-тестов выполните `mvn test`. Обычная сборка `mvn clean verify`
также выполняет эти тесты. Установка браузера для обеих команд необязательна.

Профиль Maven `browser-it` дополнительно запускает браузерные тесты через
Failsafe и проверяет результат в фазе `verify`. После установки Chromium
выполните из корня проекта одну из команд. Первая открывает окно браузера
(режим по умолчанию), вторая запускает его без окна.

```shell
mvn -Pbrowser-it verify
mvn -Pbrowser-it "-Ddp.browser.headless=true" verify
```

По умолчанию используется Chromium из комплекта Playwright. Для проверки
через установленный Google Chrome добавьте `"-Ddp.browser.channel=chrome"`.

Свойство JVM `dp.browser.sandbox=true` включает Chromium Sandbox для
браузера Playwright. По умолчанию сохраняется прежнее значение `false`.
Для проверки с окном Google Chrome и отдельными временными профилями:

```shell
mvn -Pbrowser-it "-Ddp.browser.channel=chrome" "-Ddp.browser.headless=false" "-Ddp.browser.sandbox=true" verify
```

Каждый браузерный тест использует отдельный временный профиль. Тест cookie
дважды открывает один и тот же профиль и проверяет, получил ли локальный
HTTP-сервер на `127.0.0.1` сохранённую cookie при втором запуске.
Отчёты браузерных тестов находятся в `target/failsafe-reports/`.

Создавайте и закрывайте `ChromiumSession` в одном потоке Java с помощью
`try-with-resources`. Вызывайте `session.page()` и все методы полученных
`Page`, `BrowserContext` и `Locator` только из этого потока. При вызове
`session.page()` или `session.close()` из другого потока сессия выбрасывает
`IllegalStateException`.

Сессия повторно использует одну вкладку и сохраняет данные в отдельном,
доступном для записи каталоге `browser-profile/` относительно рабочего
каталога. Этот путь исключён из Git. Используйте профиль приложения отдельно
от личного профиля браузера. Открывайте его только одной сессией одновременно
и закрывайте её перед повторным запуском с тем же профилем.
Если браузер или вкладка закрылись во время проверки, завершите блок и
создайте новую сессию. Повторный вызов `close()` из потока-владельца
безопасен. При выходе из `try-with-resources` исходное исключение проверки
сохраняется, а дополнительные ошибки очистки доступны через `getSuppressed()`.

### Получение дат в режиме Playwright

Свойство JVM `-Ddp.browser.daysStrategy=fetch` выбирает существующий способ отправки
POST и действует по умолчанию. При `-Ddp.browser.daysStrategy=ui` клиент один раз
выбирает услугу `4` в `#service` и ожидает ответ на запрос обработчика страницы.
Если услуга уже выбрана, клиент выполняет ту же операцию выбора. При отсутствии
запроса или ответа проверка завершается технической ошибкой. Автоматического
перехода на другую стратегию после ошибки нет.

## Импорт в Eclipse

1. Выберите `File` → `Import` → `Maven` → `Existing Maven Projects`.
2. Укажите корневой каталог проекта.
3. Выберите найденный `pom.xml` и завершите импорт.

Eclipse с установленным m2e распознает `src/main/java` как каталог исходного
кода, загрузит Maven-зависимости и применит уровень языка Java 17.
