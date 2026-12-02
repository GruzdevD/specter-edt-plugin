# Автотесты Specter (stdlib Python 3)

Каталог содержит проверки без живой ИБ и отдельный живой харнесс. Зависимостей нет:
только стандартная библиотека Python 3 (`unittest`, `subprocess`, `tempfile`, `importlib`).

## Запуск

```sh
python3 -m unittest discover -s tools/tests -v
```

Отдельный модуль:

```sh
python3 -m unittest discover -s tools/tests -p 'test_cli_units.py' -v
```

## Что проверяется

| Файл | Сценарии | Содержание |
| --- | --- | --- |
| `test_repo_consistency.py` | С1/С14, A17 | `Configuration.mdo` против каталогов `CommonModules`, версии `pom.xml`/`mdo`/`package.json`/README, пути из README |
| `test_ci_gate.py` | С6, A3/A18 | `FEATURES_DIR` и наличие Gherkin, подключение `tools/converter-golden` к CI, ветки workflow против `origin/HEAD` |
| `test_golden.py` | С3, A1/A2/A6 | прогон `tools/converter-golden/run_golden.py`, strict-матрица и счётчики отчёта |
| `test_cli_units.py` | С5, A7/A8/A9 | `status_bucket`, `count_results`, JUnit, Smart Retry (`read_json_safe`/`atomic_write_json`), состав команды `1cv8c` |

## `expectedFailure` и `skipTest`

`expectedFailure` — зафиксированный дефект продукта: тест описывает правильный инвариант,
но сейчас он нарушен. Такой тест не валит прогон и остаётся диагностическим: фактические
значения печатаются в выводе (`-v`). Когда дефект исправят, тест станет «unexpected success»
— декоратор надо снять и оставить обычную проверку.

`skipTest` — проверка неприменима в текущем окружении: нет Java (`test_golden.py`),
нет `origin/HEAD` (`test_ci_gate.py`), нет README/`Configuration.mdo`.

Найденные дефекты (02.12.2026):

- 48 модулей из `Configuration.mdo` не имеют каталогов в `src/CommonModules` (68 ссылок против 20 каталогов);
- версии расходятся: `pom.xml` 0.3.4-SNAPSHOT, `Configuration.mdo` 0.4.0, `package.json` 0.3.4, README расширения 0.2.0;
- `scripts/sync-afm-ozon-ui.sh` упомянут в README расширения, но отсутствует в репозитории;
- `FEATURES_DIR: "features"` указывает на Eclipse-фичу без Gherkin `.feature` — strict-гейт проходит на нуле фич;
- `tools/converter-golden/run_golden.py` не подключён ни к GitLab-шаблону, ни к GitHub workflow.

## Живой харнесс

`live/run_live_matrix.sh` в `unittest discover` не входит — запускается вручную на стенде:

```sh
SPECTER_USER=<пользователь> SPECTER_PASSWORD=<пароль> \
  tools/tests/live/run_live_matrix.sh <каталог-обмена> <путь-к-ИБ> [1cv8c] [макс-секунд]
```

Предусловия: тонкий клиент 1С в PATH (или третьим аргументом), ИБ с подключённым
расширением `СП_Тестирование`, доступный на запись каталог обмена. Учётные данные
передаются только переменными окружения и не печатаются.

Проверки: битый `bridge-commands.json` даёт `bridge-error-*.log` и `status=aborted`;
несуществующий модуль в `targets` не даёт `passed`; после прогона не остаётся висящего
клиента (`pgrep -f "Documents/<basename ИБ>"`). Любой провал — exit code 1.
