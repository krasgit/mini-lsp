# mini-lsp

Language server за Java кода в [Rio IDE](https://github.com/krasgit/mini-rio). Изграден е
върху Eclipse JDT (ECJ) за AST и типове и говори стандартен LSP по stdio, така че
може да се ползва от всеки LSP клиент, не само от Rio.

Сървърът е малък и без състояние извън паметта: държи отворените документи,
кеширан индекс на типовете и пуска diagnostics върху променения файл.

## Възможности

- **Completion** — типове, членове и ключови думи. След `.` се показват само
  достъпните членове; static контекст филтрира instance методите. Приемане на
  тип добавя и `import` чрез `additionalTextEdits` (auto-import).
- **Diagnostics** — грешки и предупреждения от ECJ за променения файл,
  публикувани с debounce (180 ms), за да не се пуска компилация на всяко
  натискане.
- **Hover** — тип/подпис на символа под курсора.
- **Definition** — `textDocument/definition` за типове, методи, полета и
  локални променливи. При едноименни типове в няколко source root-а се избира
  декларацията, най-близка до отворения файл.
- **Implementation** — `textDocument/implementation` за типове и методи;
  връща директните имплементации/override-и в индексираните файлове.
- **References** — всички употреби на символ, включително в неотворени файлове.
- **Rename** — `textDocument/prepareRename` + `textDocument/rename` с
  `WorkspaceEdit` върху всички засегнати файлове.
- **Call hierarchy** — `textDocument/prepareCallHierarchy` плюс
  `callHierarchy/incomingCalls` и `callHierarchy/outgoingCalls` за методи и
  конструктори. Item-ите носят JDT binding key в `data`, така че
  извикванията се сравняват между файловете без повторно резолвване.
- **Type hierarchy** — `textDocument/prepareTypeHierarchy` плюс
  `typeHierarchy/supertypes` и `typeHierarchy/subtypes` за класове,
  интерфейси, enum-и и records. Item-ите носят JDT type key в `data`; subtype
  търсенето обхожда индексираните файлове и сравнява binding-и по ключ.
- **Semantic tokens** — `textDocument/semanticTokens/full` връща
  delta-кодирани токени за типове, класове, интерфейси, enum-и и техните
  членове, методи, параметри, полета и локални променливи, с `static`
  modifier. Клиентът запазва лексерните цветове за коментари, низове и
  ключови думи и наслагва само идентификаторите.
- **Code lens** — `textDocument/codeLens` връща броя референции за методите
  и типовете в текущия файл. Всички индексирани файлове се обхождат веднъж
  и binding-ите се сравняват по JDT key, така че overload-ите и едноименните
  методи се броят отделно. Конструктори не се показват.
- **Inlay hints** — `textDocument/inlayHint` връща имената на параметрите при
  извиквания на методи и конструктори, включително varargs. Имената идват от
  JDT binding-а на декларацията, а аргумент, чието име съвпада с параметъра,
  се пропуска. Заявеният range се спазва.
- **Document symbols** — типове и методи в текущия файл (outline).
- **Workspace symbols** — търсене на типове в целия workspace; типовете от
  проекта се връщат преди тези от corelib.
- **Signature help** — подписи с активен параметър при `(` и `,`.
- **Document highlight** — всички употреби на символа под курсора в текущия
  файл, с отделен вид за четене и запис.
- **Import completion** — в `import ` ред се предлагат пакети и типове
  (`import java.util.Arr` → `java.util.ArrayList`) с text edit, който заменя
  написаното.
- **Formatting** — `textDocument/formatting` през JDT formatter-а, който
  вече е в ECJ зависимостта. Приема `tabSize`/`insertSpaces` от клиента.
- **Organize imports** — source action `source.organizeImports`: сортира
  импортите и маха тези, които ECJ е маркирал като неизползвани.
- **Quick fixes** (`quickfix`):
  - добавяне на липсващ import (вкл. типове от workspace-а);
  - създаване на липсващ метод/конструктор/поле, getter/setter;
  - премахване на неизползван import/локална променлива;
  - `@SuppressWarnings("unused")` за неизползвано private поле;
  - смяна на типа или cast при type mismatch;
  - `Add return statement` за метод с недовършен return път;
  - `Make 'x' public` за private member, достъпен от друг тип.

## Build

Изисква JDK 17 и `mini-mvn` (или Maven с локалния `third-party/repository`).
Зависимостите са vendored в `third-party/repository`, така че build-ът работи
офлайн.

```sh
cd mini-lsp
MINI_MVN=/path/to/mini-mvn/mini-mvn sh "$MINI_MVN" build
```

Резултатът е uber jar:

```
target/lsp-server/mini-lsp.jar
```

`lsp-server/module.xml` описва зависимостите и артефакта; `kava.xml` е
проектният файл за mini-mvn.

## Стартиране

Сървърът говори LSP през stdin/stdout:

```sh
java -jar target/lsp-server/mini-lsp.jar
```

Всяко LSP клиентско съобщение се framing-ва с `Content-Length`, както е по
спецификация. Логовете отиват на stderr.

### Интеграция с Rio

Rio отваря втори WebSocket към `/lsp`; native bridge-ът (`LspBridge`) стартира
този jar и само релейва съобщенията. Браузърът е LSP клиентът: праща
`initialize`, `didOpen`/`didChange` и обработва `publishDiagnostics`.

Понеже браузърът не може да открие пътищата, bridge-ът изпраща кратка
нотификация `rio/workspace` с абсолютния root и намерения corelib. След това
каналът е чист LSP.

Jar-ът се търси в:

1. `RIO_LSP_JAR`
2. `$MINI_HOME/bin/mini-lsp.jar`
3. съседен checkout (`../mini-lsp` или `mini-lsp/` под workspace-а)

## Initialization options

`initialize.params.initializationOptions` е JSON обект. Поддържани ключове:

| ключ          | значение                                                        |
|---------------|-----------------------------------------------------------------|
| `corelib`     | път до corelib (директория с `.java` файлове на платформата)     |
| `sourcePaths` | допълнителни source root-ове (масив или relative path)          |
| `classpath`   | допълнителни jar-ове/директории за classpath                   |

Без `corelib` сървърът го търси по `MINI_CORELIB` и в родителските
директории на workspace root-а (`corelib/src`, `src/java`).

Source root-овете по подразбиране: `src`, `src/main/java`, `src/test/java`, и
същите под всяка поддиректория с `module.xml` или `src/`.

## Индекс и diagnostics

- Индексът на типовете се строи веднъж, асинхронно, при `initialize`, за да не
  блокира първата заявка. Съдържанието на отворените документи не го
  инвалидира — той е от файловете на диска.
- `workspace/didChangeWatchedFiles` инвалидира индекса, така че нови/променени
  файлове се виждат без рестарт.
- Diagnostics се изчисляват за конкретния URI върху текущото съдържание и се
  публикуват след кратък debounce; еднакви резултати не се пращат повторно.
- Позициите са `utf-16` (LSP default), sync-ът е `Full`.

## Структура

```
lsp-server/src/main/java/mini/lsp/
  MiniLanguageServer.java        entry point / launcher
  protocol/                      LSP wiring, capabilities, services
  workspace/                     documents, index, analysis, diagnostics
  completion/                    completion и import completion
  hover/                         hover
  navigation/                    definition, references, call/type hierarchy
  tokens/                        semantic tokens
  lens/                          code lens reference counts
  hints/                         parameter-name inlay hints
  symbols/                       document symbols
  signature/                     signature help
  codeaction/                    quick fixes и organize imports
  format/                        JDT formatter -> LSP text edits
  diagnostics/                   ECJ problem -> LSP diagnostic
  workspace/SourceIndex.java     типове по име, файлове, corelib
```

## Ограничения

- Поддържа се само Java (`.java`); други езици се игнорират.
- Inlay hints показват само имена на параметри; няма изведени типове.
- Rename и references работят върху индексираните source файлове; компилирани
  зависимости не се преименуват.
- Индексът е in-memory и се строи наново при рестарт/инвалидация; за големи
  workspace-и първото търсене може да отнеме секунда-две.
