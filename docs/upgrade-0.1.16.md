# Обновление aiClient до 0.1.16

Проверено 30 декабря 2026 года. На Terra и Sol прошли четыре пятиходовые проверки инструментов в `generate` и `stream`. В полной матрице прошли 110 из 113 запущенных проверок. Все 22 модели каталога с поддержкой внешних инструментов успешно вернули вызов и приняли его результат.

## Публичный API

- `AiRequest.includeReasoning: Boolean = false` сохраняет доступные элементы продолжения в `output`, в том числе в запросах без инструментов. Приложение добавляет весь список в историю один раз, выполняет вызовы и возвращает результаты с исходными ID.
- `AiReasoningItem` — новый вариант `AiConversationItem`. Публично доступны `provider` и `model`. Элемент передаётся только в явно включённом режиме для той же пары. В этом режиме `AiResponse.toString()` скрывает оба HTTP-тела. Прямое чтение `request` и `response` возвращает исходные данные.
- `AiRequest.parallelToolCalls: Boolean? = null` управляет параллельными вызовами в OpenAI и xAI. Поле отправляется только при наличии объявленных инструментов в текущем запросе, в том числе при продолжении старой истории. `AiProviderConfig.store: Boolean? = null` задаёт хранение для OpenAI, xAI и Perplexity. Явное неподдерживаемое значение даёт ошибку до обращения к API.
- `AiClient.capabilities(provider, model)` работает без сети и ключей. Возвращает `AiToolCapabilities` с новым полем `parallelToolCalls`. Для модели вне каталога все признаки равны false. [Таблица по моделям](api-reference.md#model-capabilities)

## Эталон и тесты

Эталон снят с кода 0.1.15 (`f719e6b`). После него до начала работы менялся только workflow CI. Тесты на Ktor MockEngine сверяют точные исходящие JSON, разбор фиксированных HTTP- и SSE-ответов, порядок событий и их индексы, ошибки, изображения и повторные запросы MCP. Для MCP сохранены 30 тел модельных запросов в 14 файлах JSONL.

До изменения библиотеки прошли 93 прежних теста и 25 эталонных случаев. Команда `./gradlew --offline build` собрала JVM, Android, iOS arm64 и iOS Simulator arm64. **136 из 136 JVM-тестов прошли**, включая четыре комбинации Terra/Sol и generate/stream через MockEngine, пустые tools с историей, ответы из одного reasoning-элемента, запрет повторной отправки и остановку перед исчерпанием бюджета. Все 25 эталонов совпали. Контрольные суммы SHA-256 пяти исходников эталонных тестов и 14 файлов запросов проверены. Ожидания прежних тестов сохранены. Выполнение на устройствах Android и iOS не проверялось.

В OpenAI 0.1.15 обычный запрос без инструментов и схемы мог вернуть пустой `AiResponse`, если в ответе было только reasoning. При `includeReasoning=false` этот случай сохранил прежнее поведение. При `true` все шесть текстовых адаптеров считают такой ответ ошибкой в обоих режимах.

Новые тесты охватывают два раунда внешних инструментов в generate и stream для шести текстовых адаптеров, несколько вызовов за ход, связь результатов по ID, продолжение с reasoning и без него, изоляцию модели и провайдера, финальную схему, отказ, HTTP-ошибки и обрыв ответа. Проверены локальные сессии и ограничения расходов матрицы. Native-вызовы адаптера Perplexity проверены на модели с поддержкой внешних функций. Для каталожного Sonar проверен JSON-планировщик MCP.

## Совместимость с 0.1.15

Прежние вызовы используют те же параметры по умолчанию. Если Kotlin-код применяет исчерпывающий `when` к `AiConversationItem`, при пересборке добавьте ветку `is AiReasoningItem`. Для продолжения диалога оставьте элемент на его исходной позиции в истории. Если достаточно показать текст пользователю, используйте `AiResponse.content`.

Старые JVM-сигнатуры конструкторов, `copy` и `copy$default` расширенных классов данных проверены через `javap`. Версии Kotlin, Gradle, Ktor и остальных зависимостей сохранились. [Инструкция по обновлению](../README.md#upgrading-from-0115)

## Смета проверки последовательных вызовов OpenAI

Модели `gpt-6.1-terra` и `gpt-6.2-sol` проходят один сценарий в двух режимах. В каждом до пяти POST. Первые два ответа запрашивают инструмент с зависимыми аргументами. Третий даёт ответ после второго результата. Четвёртый отвечает на новый вопрос по полной истории. Пятый использует ту же историю с пустым списком инструментов. На всех ходах заданы `includeReasoning=true` и `parallelToolCalls=false`. В пятом HTTP-запросе поля `tools` и `parallel_tool_calls` отсутствуют.

| Модель | Максимум POST | Ориентир, USD | Верхняя оценка с запасом 1024 входных токена, USD |
| --- | ---: | ---: | ---: |
| `gpt-6.1-terra` | 10 | 0.00896 | 0.1408 |
| `gpt-6.2-sol` | 10 | 0.01792 | 0.2816 |
| **Всего** | **20** | **0.02688** | **0.4224** |

Ориентир предполагает 256 входных и 128 выходных токенов на запрос. Верхняя оценка учитывает до 9216 входных токенов на запрос по ставке короткой записи кеша и все 512 выходных токенов. Тест ограничивает тело запроса до 8192 байт и выставляет `reasoningEffort=LOW`. Тарифицируемое число входных токенов определяет сервер. Разрешённый бюджет отдельного прогона составляет $0.50. [Terra](https://developers.openai.com/api/docs/models/gpt-6.1-terra) · [Sol](https://developers.openai.com/api/docs/models/gpt-6.2-sol)

### Результат проверки OpenAI

Все четыре живых сценария с `reasoningEffort=LOW` прошли. В каждом модель дважды вызвала инструмент с правильными аргументами, использовала оба результата и ответила на оба последующих вопроса по истории.

| Модель | Режим | Выполнено ходов | Вызовы инструмента | Элементы reasoning | Входные / выходные токены |
| --- | --- | ---: | ---: | ---: | ---: |
| `gpt-6.1-terra` | generate | 5/5 | 2 | 0 | 1013 / 61 |
| `gpt-6.1-terra` | stream | 5/5 | 2 | 0 | 1013 / 61 |
| `gpt-6.2-sol` | generate | 5/5 | 2 | 0 | 1013 / 61 |
| `gpt-6.2-sol` | stream | 5/5 | 2 | 0 | 1013 / 61 |

Получено 20 ответов на 20 POST. Из usage по тарифу Standard получается $0.002636 для Terra и $0.005272 для Sol, всего **$0.007908** до налогов и корректировок биллинга. Во всех 20 ответах с `LOW` модели обошлись без reasoning-элементов. Этот прогон подтвердил, что при их отсутствии приложение может продолжить диалог с полной историей в обоих режимах.

### Повторная передача непустого reasoning в OpenAI

В отдельном живом прогоне с `reasoningEffort=HIGH` обе модели вернули по два reasoning-элемента с непустым `encrypted_content`. Проверка использовала `generate`, `includeReasoning=true`, `parallelToolCalls=false`, `store=false` и лимит в 4096 выходных токенов. Для каждой модели первые два ответа запросили инструмент с зависимыми аргументами. Третий ответ использовал результат второго вызова, четвёртый ответил на новый вопрос по полной истории.

В первых двух ответах каждой модели reasoning-элемент находился в `output[0]`. После первого вызова он появился в `input[1]` второго запроса, после второго вызова соответствующий элемент появился в `input[4]` третьего запроса. Проверка сравнила каждый JSON-объект целиком и проверила его позицию. Провайдер принял оба продолжения.

| Модель | Ответы HTTP 200 | Непустые элементы, возвращённые в запрос | Входные / выходные токены |
| --- | ---: | ---: | ---: |
| `gpt-6.1-terra` | 4/4 | 2 | 1792 / 159 |
| `gpt-6.2-sol` | 4/4 | 2 | 1829 / 167 |

Расчёт для восьми POST по тарифу Standard составил **$0.007915**. Этот прогон подтвердил перенос непустого элемента в `generate` на Terra и Sol. Для `stream` и остальных моделей соответствующие механизмы адаптеров проверялись офлайн.

## Смета полной матрицы

Смета включает 23 текстовые модели и одно изображение BFL. Каждый поддерживаемый сценарий выполняется один раз. Для изображения отдельно нужны опрос статуса и загрузка результата.

| Провайдер | Максимум POST | Ориентир, USD | Верхняя оценка, USD |
| --- | ---: | ---: | ---: |
| OpenAI | 42 | 0.09292 | 1.09169 |
| DeepSeek | 14 | 0.00753 | 0.11140 |
| xAI | 14 | 0.01792 | 0.27239 |
| Z.ai | 60 | 0.03589 | 0.52516 |
| Kimi | 21 | 0.05645 | 0.67738 |
| Perplexity | 6 | 0.00230 | 0.01997 |
| BFL | 1 | 0.00800 | 0.00800 |
| **Всего** | **158** | **0.22101** | **2.70599** |

Разрешённый бюджет матрицы составляет $2.71. Из них $0.008 отведено на изображение. Перед каждым текстовым POST тест резервирует сумму исходя из фактического размера запроса, запаса в 1024 входных токена, максимума в 512 выходных и надбавки 25%. Ошибка и тайм-аут сохраняют резерв. Исчерпание резерва останавливает отправку. Столбец верхней оценки отражает исходную согласованную смету, итоговое списание определяют провайдеры.

## Результаты полной матрицы

23 текстовые модели проверены в пяти режимах с учётом их возможностей. У BFL проверена одна генерация `flux-3-image-klein`. Из 116 сочетаний прошли **110**, завершились ошибкой **3**, ещё **3** пропущены как неподдерживаемые. Поддерживаемые сценарии запускались по одному разу. [Результаты по моделям](api-reference.md#live-verification-in-0116)

| Провайдер | Прошли | Ошибки | Не поддерживается | Попыток POST | Зарезервировано тестом, USD |
| --- | ---: | ---: | ---: | ---: | ---: |
| OpenAI | 30 | 0 | 0 | 42 | 0.763436 |
| DeepSeek | 10 | 0 | 0 | 14 | 0.088639 |
| xAI | 10 | 0 | 0 | 14 | 0.157727 |
| Z.ai | 41 | 2 | 2 | 60 | 0.422103 |
| Kimi | 15 | 0 | 0 | 21 | 0.446781 |
| Perplexity | 3 | 1 | 1 | 5 | 0.093739 |
| BFL | 1 | 0 | 0 | 1 | 0.008000 |
| **Всего** | **110** | **3** | **3** | **157** | **1.980425** |

Резерв включает неудачные попытки. Он остался в пределах $2.71. Полная матрица не сохраняет совокупный usage по текстовым запросам, фактическая сумма по счетам провайдеров неизвестна. У BFL получен PNG после одного POST и трёх GET, включая загрузку изображения. Провайдер сообщил 0.8 кредита. [Тариф BFL для 768 × 768](https://bfl.ai/pricing)

| Модель | Сценарий | Что произошло |
| --- | --- | --- |
| `glm-5.3` | Structured output | Соединение не установилось за отведённое время (`ConnectTimeoutException`). Ответ для проверки схемы не получен. |
| `glm-5` | Structured output | HTTP 200 с причиной окончания `length` при лимите выхода 512 токенов. Полный структурированный ответ не получен. |
| `perplexity/sonar` | MCP | После двух POST к модели счётчик вызовов локального MCP-инструмента остался равен нулю. Сценарий требовал один вызов с результатом. |

Три неподдерживаемых сочетания пропущены до HTTP. `glm-5v-turbo` пропускает structured output и MCP, `perplexity/sonar` пропускает внешний инструмент. В самой матрице модельные API и BFL были живыми, сервер MCP работал на локальном тестовом транспорте. Внешние инструменты выполнились и вернули результат на всех 22 поддерживаемых текстовых моделях. Каждая из 23 текстовых моделей прошла проверки простого и потокового ответа.

## Изменённые файлы

### API, адаптеры и версия

- [AiMessage.kt](../core/src/commonMain/kotlin/in/hrup/aiclient/model/conversation/AiMessage.kt)
- [AiRequest.kt](../core/src/commonMain/kotlin/in/hrup/aiclient/model/generation/AiRequest.kt)
- [AiResponse.kt](../core/src/commonMain/kotlin/in/hrup/aiclient/model/generation/AiResponse.kt)
- [AiToolCapabilities.kt](../core/src/commonMain/kotlin/in/hrup/aiclient/provider/AiToolCapabilities.kt)
- [gradle.properties](../gradle.properties)
- [AiClient.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/AiClient.kt)
- [AiClientConfig.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/AiClientConfig.kt)
- [ModelCapabilities.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/catalog/ModelCapabilities.kt)
- [McpContext.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/mcp/McpContext.kt)
- [McpSizeBudget.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/mcp/McpSizeBudget.kt)
- [DeepSeekResponsesProvider.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/deepseek/DeepSeekResponsesProvider.kt)
- [KimiChatProvider.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/kimi/KimiChatProvider.kt)
- [OpenAiResponsesProvider.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/openai/OpenAiResponsesProvider.kt)
- [ResponsesDto.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/openai/ResponsesDto.kt)
- [PerplexityAgentProvider.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/perplexity/PerplexityAgentProvider.kt)
- [ChatCompletionsText.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/text/ChatCompletionsText.kt)
- [ChatToolCalling.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/text/ChatToolCalling.kt)
- [ProviderReasoning.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/text/ProviderReasoning.kt)
- [ResponsesToolCalling.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/text/ResponsesToolCalling.kt)
- [TextProviderHttp.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/text/TextProviderHttp.kt)
- [XaiResponsesProvider.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/xai/XaiResponsesProvider.kt)
- [ZaiChatProvider.kt](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/providers/zai/ZaiChatProvider.kt)

### Тесты и скрипт матрицы

- [LiveEnv.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/LiveEnv.kt)
- [McpToolsIntegrationTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/mcp/McpToolsIntegrationTest.kt)
- [OpenAiRemoteMcpIntegrationTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/openai/OpenAiRemoteMcpIntegrationTest.kt)
- [Регистрация отдельного теста OpenAI в Gradle](../infrastructure/build.gradle.kts)
- [OpenAiSequentialToolsIntegrationTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/openai/OpenAiSequentialToolsIntegrationTest.kt)
- [OpenAiSequentialToolsFixtureTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/openai/OpenAiSequentialToolsFixtureTest.kt)
- [ClientOptionsTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/ClientOptionsTest.kt)
- [Response015BaselineTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/Response015BaselineTest.kt)
- [Mcp015BaselineTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/mcp/Mcp015BaselineTest.kt)
- [Chat015BaselineTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/Chat015BaselineTest.kt)
- [ChatReasoningTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/ChatReasoningTest.kt)
- [Image015BaselineTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/Image015BaselineTest.kt)
- [ProviderMatrixBudgetTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/ProviderMatrixBudgetTest.kt)
- [ProviderMatrixIntegrationTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/ProviderMatrixIntegrationTest.kt)
- [Responses015BaselineTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/Responses015BaselineTest.kt)
- [ResponsesReasoningTest.kt](../infrastructure/src/jvmTest/kotlin/in/hrup/aiclient/infrastructure/providers/ResponsesReasoningTest.kt)
- [report-provider-matrix.py](../scripts/report-provider-matrix.py)

### Эталонные запросы MCP

- [deepseek-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/deepseek-generate.jsonl)
- [deepseek-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/deepseek-stream.jsonl)
- [kimi-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/kimi-generate.jsonl)
- [kimi-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/kimi-stream.jsonl)
- [openai-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/openai-generate.jsonl)
- [openai-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/openai-stream.jsonl)
- [perplexity-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/perplexity-generate.jsonl)
- [perplexity-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/perplexity-stream.jsonl)
- [sonar-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/sonar-generate.jsonl)
- [sonar-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/sonar-stream.jsonl)
- [xai-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/xai-generate.jsonl)
- [xai-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/xai-stream.jsonl)
- [zai-generate.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/zai-generate.jsonl)
- [zai-stream.jsonl](../infrastructure/src/jvmTest/resources/baseline-0.1.15/mcp/zai-stream.jsonl)

### Документация

- [README.md](../README.md)
- [api-reference.md](../docs/api-reference.md)
- [upgrade-0.1.16.md](../docs/upgrade-0.1.16.md)
