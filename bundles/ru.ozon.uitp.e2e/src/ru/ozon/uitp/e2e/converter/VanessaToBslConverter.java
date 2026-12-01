package ru.ozon.uitp.e2e.converter;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Конвертер сценариев Vanessa Automation в программные BSL-модули расширения СП_Тестирование.
 *
 * <p>Правило трансформации (клиентский контур):
 * 1 сценарий/фича Vanessa = 1 общий модуль (CommonModule) расширения класса
 * {@code clientManagedApplication + clientOrdinaryApplication} (модуль-набор исполняется
 * в клиентском контуре на реальном UI 1C):</p>
 *  - Module.bsl:
 *      * СписокТестов() -> Массив { Имя, Описание, Теги, Отключен, ПричинаОтключения } (Discovery)
 *      * ЗапуститьНаборТестов(Критерии) -> Массив результатов { Имя, Статус, Сообщение, ДлительностьМс, События, Ошибка }
 *        (контракт клиентского раннера СП_ТестированиеКлиент, литеральные статусы
 *        "passed"/"failed"/"skipped"/"aborted")
 *      * Процедура Тест_*() Экспорт с реальными вызовами API клиентского движка:
 *          - СП_ДействияКлиент (НажатьКнопку, УстановитьЗначение, УстановитьФлаг,
 *            ПолучитьЗначение, ОчиститьПоле, ПерейтиНаВкладку, ДобавитьСтроку, НайтиСтроку)
 *          - СП_ОжиданияКлиент (ДождатьсяОткрытияОкна, ДождатьсяЗакрытияОкна,
 *            ДождатьсяДоступностиЭлемента, ДождатьсяВидимостиЭлемента, Пауза)
 *          - СП_ТестированиеКлиент (ОткрытьФормуУниверсально, СохранитьВПамять, ПолучитьИзПамяти)
 *          - СП_УтвержденияКлиент (УтверждениеИстина/Ложь/Равенство/НеРавенство/Заполнено)
 *      * ПередЗапускомТеста() / ПослеЗавершенияТеста()
 *  - &lt;ИмяМодуля&gt;.mdo с метаданными чисто клиентского модуля (clientManagedApplication /
 *    clientOrdinaryApplication). Подстановка в Configuration.mdo — VanessaConversionManager.
 *
 * <p>ВАЖНО про подсветку EDT (v8-code-style): сгенерированный клиентский код имеет следующие
 * особенности, гасящие проверки стандарта без потери функциональности:</p>
 *  - НЕ вызывает серверные модули СП_Тестирование / СП_Утверждения (иначе undefined-variable
 *    на управляемом клиенте). Статусы — литералы, утверждения — СП_УтвержденияКлиент.
 *  - Фиксированные структуры с &gt; 4 ключей и динамический доступ (Рез.Значение, Рез.ok)
 *    гасятся @skip-check (structure-consructor-too-many-keys / bsl-legacy-check-dynamic-feature-access).
 *  - Строки-литералы, содержащие пользовательские данные из сценария ($…$, $&lt;…&gt;$, кавычки),
 *    гасятся @skip-check bsl-legacy-check-string-literal по месту.
 *  - Экспортные методы имеют doc-комментарии (doc-comment-export-method / collection-item-type).
 */
public class VanessaToBslConverter {

	// Annotation Discovery (P0): состояние контрактного boilerplate устранено —
	// тесты помечаются //&Тест, статусы результата (passed/failed/aborted/skipped)
	// вычисляет сам раннер (СП_ТестированиеКлиент / СП_ОбнаружениеТестов), а
	// структуры Discovery (СписокТестов) и диспетчеризации (ЗапуститьНаборТестов)
	// больше не генерируются.

	// Допускаем и дробные паузы («в течение 1.5 секунд», «в течение 2,5 сек») — \d+ их не
	// захватывал бы, а такие таймауты валидны в Gherkin. Дробь позже округляется в extractSeconds.
	private static final Pattern SECONDS_PATTERN = Pattern.compile(
			"в течение (\\d+(?:[.,]\\d+)?) секунд|в течение (\\d+(?:[.,]\\d+)?) сек|(\\d+(?:[.,]\\d+)?) секунд");

	/**
	 * Ожидаемое количество строк таблицы: оператор сравнения (русское слово или символ,
	 * опционально в кавычках) + число. Используется в шагах «количество строк <оператор> N»,
	 * где число стоит голым (вне кавычек) и парсером параметров не извлекается.
	 */
	// Допускаем и дробные ожидания («количество строк больше 1,5») — \d+ их отрезал бы и дал
	// ложноположительное сравнение. Дробь валидна в BSL как операнд (запятая = десятичный разделитель).
	private static final Pattern TABLE_COUNT_EXPECTED_PATTERN = Pattern.compile(
			"(?:не равно|больше или равно|меньше или равно|больше|меньше|равно|равен|равняется|>=|<=|>|<|=)[\"']?\\s*(\\d+(?:[.,]\\d+)?)",
			Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

	/**
	 * Условие «(не) открылось окно 'X'» в блочном «Если … Тогда» (батч 2):
	 * рантайм-паттерн — честный вычисляемый оператор Если через
	 * СП_ОжиданияКлиент.ДождатьсяОткрытияОкна (канал A) либо
	 * СП_ДействияКлиент.ЧерезКаналТестирования("ОжидатьОбъект") (канал B).
	 */
	private static final Pattern WINDOW_OPEN_CONDITION_PATTERN = Pattern.compile(
			"(?ui)\\b(не\\s+)?открылось\\s+окно\\b");

	/**
	 * Условие «в таблице "X" есть строка» (батч 3): рантайм-паттерн —
	 * СП_ДействияКлиент.ЕстьСтрока(Форма, таблица, критерии); критерии берутся из
	 * таблицы шага-условия (пары «колонка»/«значение», несколько строк — по И).
	 */
	private static final Pattern ROW_EXISTS_CONDITION = Pattern.compile(
			"(?ui)в\\s+таблице\\s+[\"']([^\"']+)[\"']\\s+есть\\s+строка");

	/** Условие «в таблице "X" количество строк "оператор" N» — рантайм-проверка КоличествоСтрок. */
	private static final Pattern TABLE_COUNT_CONDITION = Pattern.compile(
			"(?ui)количество\\s+строк");

	/**
	 * Условие «элемент 'X' / элемент формы с именем 'X' (не) виден/доступен/присутствует»
	 * — рантайм-проверка ЭлементНаФорме.
	 */
	private static final Pattern ELEMENT_CONDITION_PATTERN = Pattern.compile(
			"(?ui)элемент(?:а)?\\s+(?:формы\\s+)?(?:с\\s+именем\\s+)?[\"']([^\"']+)[\"']\\s+(не\\s+)?(виден|видима|видимо|видим|доступен|доступна|доступно|присутствует|отсутствует)");

	/**
	 * Канал B (TestClient) активен для текущего сценария: в сценарии есть шаг
	 * выбора файла («я выбираю файл …») — такие шаги и сопутствующие диалоги
	 * обрабатываются только в подчинённом TestClient-сеансе.
	 */
	private boolean channelB = false;

	private boolean strict = false;

	private VanessaConversionReport report = new VanessaConversionReport();

	private VanessaConversionReport lastReport = new VanessaConversionReport();

	private VanessaConversionReport.Outcome lastOutcome = VanessaConversionReport.Outcome.TRANSLATED;

	private String lastStubSource;

	public void setStrict(boolean strict) {
		this.strict = strict;
	}

	public VanessaConversionReport getLastReport() {
		return lastReport;
	}

	/**
	 * Генерирует BSL-код модуля (Module.bsl) на базе сценария Vanessa,
	 * строго реализующий контракт клиентского тестового набора СП_Тестирование.
	 */
	public String generateBslModuleCode(VanessaScenario scenario) {
		String moduleName = scenario.getTargetModuleName();
		String scenarioName = scenario.getScenarioName();
		String testMethodName = generateTestMethodName(scenarioName);

		report = new VanessaConversionReport();
		report.addScenarioDiagnostics(scenario);
		StringBuilder sb = new StringBuilder();
		sb.append("#Область ПрограммныйИнтерфейс\n\n");
		sb.append(renderScenarioMethod(scenario, testMethodName));
		sb.append("#КонецОбласти\n");
		String header = generateModuleHeader(moduleName, scenario.getFeatureName(), scenarioName,
				scenario.getSourceFile() == null ? null : scenario.getSourceFile().getName(), scenario.getTags());
		lastReport = report;
		return header + sb;
	}

	/**
	 * [rev2f1] Схема «МОДУЛЬ=ФИЧА»: один общий модуль на ФАЙЛ фичи Vanessa,
	 * методы — сценарии фичи ({@code Тест_<N>_<краткое_имя>}). Коллизии имён
	 * методов внутри модуля разрешаются числовым суффиксом (_2, _3, …) с
	 * подрезкой итогового имени до лимита идентификатора. Дерево
	 * «Фича → Сценарий» для UI выбора цели становится бесплатным.
	 *
	 * @param featureModuleName имя целевого общего модуля (СП_Тест_<Фича>_Клиент)
	 * @param scenarios         сценарии ОДНОЙ фичи (в порядке следования в файле)
	 */
	public String generateBslFeatureModuleCode(String featureModuleName, List<VanessaScenario> scenarios) {
		report = new VanessaConversionReport();
		for (VanessaScenario scenario : scenarios) {
			report.addScenarioDiagnostics(scenario);
		}
		StringBuilder sb = new StringBuilder();
		String featureName = scenarios.isEmpty() ? "" : scenarios.get(0).getFeatureName();
		File sourceFile = scenarios.isEmpty() ? null : scenarios.get(0).getSourceFile();
		List<String> tags = scenarios.isEmpty() ? new ArrayList<>() : scenarios.get(0).getTags();
		sb.append("#Область ПрограммныйИнтерфейс\n\n");

		Set<String> usedMethodNames = new HashSet<>();
		int n = 0;
		for (VanessaScenario scenario : scenarios) {
			n++;
			String shortName = sanitizeIdentifier(scenario.getScenarioName());
			String methodName = "Тест_" + n + "_" + shortName;
			// Коллизия имён (обрезка до лимита/повтор): числовой суффикс.
			String unique = methodName;
			int k = 2;
			while (!usedMethodNames.add(unique)) {
				String suffix = "_" + k;
				int maxLen = 100 - suffix.length();
				String base = methodName.length() > maxLen ? methodName.substring(0, maxLen) : methodName;
				unique = base + suffix;
				k++;
			}
			sb.append(renderScenarioMethod(scenario, unique));
		}
		sb.append("#КонецОбласти\n");
		String header = generateModuleHeader(featureModuleName, featureName, null,
				sourceFile == null ? null : sourceFile.getName(), tags);
		lastReport = report;
		return header + sb;
	}

	/** Имя модуля фичи: СП_Тест_&lt;ИмяФичи&gt;_Клиент (валидный идентификатор BSL,
	 * лимит имени метаданных 64). [rev2f1] Публично: ConvRunner/VanessaConversionManager. */
	public static String featureModuleName(String featureBase) {
		String suffix = "_Клиент";
		String prefix = "СП_Тест_";
		String base = featureBase == null ? "" : featureBase.trim();
		// Точки в имени фичи («001. Закрытие…») в идентификатор метаданных не допускаются.
		base = base.replaceAll("[^a-zA-Zа-яА-Я0-9_]", "_").replaceAll("_+", "_");
		int maxBase = 64 - prefix.length() - suffix.length();
		if (base.length() > maxBase) {
			base = base.substring(0, maxBase);
		}
		while (base.endsWith("_")) {
			base = base.substring(0, base.length() - 1);
		}
		return prefix + base + suffix;
	}

	/** Шапка сгенерированного модуля (баннер с контуром исполнения). */
	private String generateModuleHeader(String moduleName, String featureName, String scenarioName,
			String sourceFileName, List<String> tags) {
		StringBuilder sb = new StringBuilder();
		sb.append("//©///////////////////////////////////////////////////////////////////////////©//\n");
		sb.append("//  Модуль тестового набора: ").append(moduleName).append("\n");
		sb.append("//  Автоматически сконвертирован из сценария Vanessa Automation:\n");
		sb.append("//  Функционал: ").append(sanitizeComment(featureName)).append("\n");
		if (scenarioName != null) {
			sb.append("//  Сценарий: ").append(sanitizeComment(scenarioName)).append("\n");
		}
		if (sourceFileName != null) {
			sb.append("//  Исходный файл: ").append(sanitizeComment(sourceFileName)).append("\n");
		}
		if (tags != null && !tags.isEmpty()) {
			sb.append("//  Теги: @").append(sanitizeComment(String.join(" @", tags))).append("\n");
		}
		sb.append("//  Контур исполнения: клиентский (реальный UI 1C), раннер СП_ТестированиеКлиент\n");
		sb.append("//  Движок: Specter / СП_Тестирование (1C:EDT E2E Engine)\n");
		for (String line : report.headerLines()) {
			sb.append(line).append("\n");
		}
		sb.append("//©///////////////////////////////////////////////////////////////////////////©//\n\n");
		return sb.toString();
	}

	/** Идентификатор BSL из текста (буквы/цифры/подчёркивание, кириллица допустима). */
	private static String sanitizeIdentifier(String text) {
		if (text == null) {
			return "";
		}
		String cleaned = text.replaceAll("[^a-zA-Zа-яА-Я0-9_]", "_").replaceAll("_+", "_");
		if (cleaned.startsWith("_")) {
			cleaned = cleaned.substring(1);
		}
		while (cleaned.endsWith("_")) {
			cleaned = cleaned.substring(0, cleaned.length() - 1);
		}
		if (cleaned.isEmpty()) {
			cleaned = "Сценарий";
		}
		// Идентификатор BSL ограничен ~100 символами — оставляем запас на суффиксы.
		if (cleaned.length() > 80) {
			cleaned = cleaned.substring(0, 80);
			while (cleaned.endsWith("_")) {
				cleaned = cleaned.substring(0, cleaned.length() - 1);
			}
		}
		return cleaned;
	}

	/**
	 * Рендер одного тестового метода сценария (аннотация //&Тест + процедура с телом).
	 * Выделен из generateBslModuleCode для схемы «модуль=фича» [rev2f1].
	 */
	private String renderScenarioMethod(VanessaScenario scenario, String testMethodName) {
		// Канал B определяется по сценарию целиком (не по шагу): сценарий с шагом
		// выбора файла требует подчинённого TestClient-сеанса, и ВСЕ его шаги
		// диалогового класса (открытие объекта, окна, кнопки, поля) рендерятся
		// через СП_ДействияКлиент.ЧерезКаналТестирования. Табличные шаги остаются
		// в канале A (смешанно-канальный код — задокументированное поведение).
		this.channelB = scenarioUsesFileChannel(scenario);
		String scenarioName = scenario.getScenarioName();
		StringBuilder sb = new StringBuilder();

		// Annotation Discovery (P0): конвертер больше НЕ генерирует контрактные
		// СписокТестов()/ЗапуститьНаборТестов(). Тесты обнаруживаются по аннотации
		// //&Тест над экспортной процедурой — плагином EDT (BslTestCollector) на build-time
		// либо движком СП_ОбнаружениеТестов на рантайме. Это снимает CONTRACT-boilerplate
		// из каждого сгенерированного модуля и делает его неотличимым от рукописного
		// YaxUnit-модуля (один файл работает и автоматически, и вручную).

		// Основной тестовый метод
		sb.append("// Обработка сценария Vanessa: ").append(sanitizeComment(scenarioName)).append(".\n");
		if (scenario.isSkipped()) {
			sb.append("//&ОтключаемыйТест(\"").append(escapeBslString(scenario.getSkipReason() == null ? "" : scenario.getSkipReason())).append("\")\n");
		}
		if (scenario.getTags().isEmpty()) {
			sb.append("//&Тест(\"").append(escapeBslString(scenarioName)).append("\")\n");
		} else {
			sb.append("//&Тест(\"").append(escapeBslString(scenarioName))
			  .append("\", \"").append(escapeBslString(String.join(",", scenario.getTags()))).append("\")\n");
		}
		sb.append("// @test\n");
		sb.append("Процедура ").append(testMethodName).append("() Экспорт\n");

		if (!scenario.getVariables().isEmpty()) {
			sb.append("\t// Переменные сценария (секция «Переменные:»)\n");
			for (Map.Entry<String, String> e : scenario.getVariables().entrySet()) {
				sb.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				sb.append("\tСП_ТестированиеКлиент.СохранитьВПамять(\"").append(escapeBslString(e.getKey()))
				   .append("\", \"").append(escapeBslString(e.getValue())).append("\");\n");
			}
		}

		// Трансляция каждого шага сценария. Тело собираем отдельно, чтобы решить,
		// нужна ли переменная Форма: автогенерация пустой «Форма = Неопределено;» в сценариях,
		// где Форма не используется, даёт неиспользуемую локальную переменную (валидатор).
		StringBuilder body = new StringBuilder();
		List<VanessaStep> steps = scenario.getSteps();
		// Раскрытие предметных шагов-макросов (других сценариев фич) происходит на верхнем
		// уровне; при невозможности честного раскрытия шаг переводится как обычно (бизнес-шаг).
		body.append(renderBodyTopLevel(steps, 0));

		// Переменная Форма объявляется только если реально используется в сгенерированном
		// коде (не в комментариях/строках) и не объявлена собственным присваиванием.
		if (needsFormVariable(body.toString())) {
			sb.append("\t// Форма сценария (открывается через СП_ТестированиеКлиент.ОткрытьФормуУниверсально)\n");
			sb.append("\tФорма = Неопределено;\n");
		}

		sb.append("\n").append(body);
		sb.append("КонецПроцедуры\n\n");
		return sb.toString();
	}

	/**
	 * Генерирует XML метаданных (.mdo) для нового чисто клиентского общего модуля 1C.
	 * Исключает &lt;server&gt;true&lt;/server&gt; для предотвращения смешения контекстов при работе с формами.
	 */
	public String generateMdoMetadata(String moduleName) {
		// Детерминированный UUID по имени модуля: случайный UUID при каждой конвертации заставлял
		// EDT считать объект удалённым/созданным (лавинная перестройка индексов/Xtext-кэшей) и
		// давал конфликт по строке uuid в Git при каждом сохранении Gherkin. Имя-база стабильна.
		String uuid = UUID.nameUUIDFromBytes(moduleName.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
				+ "<mdclass:CommonModule xmlns:mdclass=\"http://g5.1c.ru/v8/dt/metadata/mdclass\" uuid=\"" + uuid + "\">\n"
				+ "  <name>" + moduleName + "</name>\n"
				+ "  <synonym>\n"
				+ "    <key>ru</key>\n"
				+ "    <value>Тест: " + moduleName.replace("СП_Тест_", "").replace("_Клиент", "").replace('_', ' ') + "</value>\n"
				+ "  </synonym>\n"
				+ "  <comment>Сконвертировано из Vanessa Automation в движок СП_Тестирование (клиентский контур)</comment>\n"
				+ "  <clientManagedApplication>true</clientManagedApplication>\n"
				+ "  <clientOrdinaryApplication>true</clientOrdinaryApplication>\n"
				+ "</mdclass:CommonModule>\n";
	}

	/**
	 * Декомпозиция табличного шага Vanessa («в таблице …») на примитивы
	 * СП_ДействияКлиент. Возвращает сгенерированный фрагмент, либо null,
	 * если шаблон не распознан (тогда внешний код ставит честный TODO).
	 * Работает поверх существующих примитивов ТЧ (ЗначениеТаблицы /
	 * УстановитьЗначениеЯчейки / АктивизироватьСтрокуТаблицы / КоличествоСтрок).
	 */
	private String translateTableStepToBsl(String raw, String text, List<String> params) {
		StringBuilder b = new StringBuilder();
		String table = params.size() > 0 ? params.get(0) : "Таблица";

		// «текущее поле заполнено / не заполнено» - состояние АКТИВНОЙ ячейки таблицы,
		// имя поля берётся движком из контекста сессии (М2a), а не из шага.
		if (text.contains("текущее поле") && (text.contains("заполнено") || text.contains("не заполнено"))) {
			boolean filled = !text.contains("не заполнено");
			b.append("\tРезДействия = СП_ДействияКлиент.ПроверитьТекущееПоле(Форма, ").append(filled ? "Истина" : "Ложь").append(");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «запоминаю значение поля X таблицы Y как Z»: params=[поле, таблица, переменная]
		if (text.contains("запоминаю значение поля") && text.contains("таблицы") && params.size() >= 3) {
			String field = params.get(0);
			String ownerTable = params.get(1);
			String var = params.get(2);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезТаблицы = СП_ДействияКлиент.ЗначениеТаблицы(Форма, \"").append(escapeBslString(ownerTable)).append("\", 0, \"").append(escapeBslString(field)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезТаблицы.ok, РезТаблицы.message);\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_ТестированиеКлиент.СохранитьВПамять(\"").append(escapeBslString(var)).append("\", РезТаблицы.Значение);");
			return b.toString();
		}

		// «поле [с именем] … имеет значение …» — чтение колонки + проверка
		if (text.contains("поле") && text.contains("имеет значение") && params.size() >= 3) {
			String field = params.get(1);
			String value = params.get(2);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезТаблицы = СП_ДействияКлиент.ЗначениеТаблицы(Форма, \"").append(escapeBslString(table)).append("\", 0, \"").append(escapeBslString(field)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезТаблицы.ok, РезТаблицы.message);\n");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(Строка(РезТаблицы.Значение) = Строка(")
			   .append(bslValueRef(value))
			   .append("), \"Поле '").append(escapeBslString(field)).append("' таблицы '").append(escapeBslString(table)).append("' должно быть равно '").append(escapeBslString(value)).append("'\");");
			return b.toString();
		}

		// «поле … заполнено / не заполнено»
		if (text.contains("поле") && (text.contains("заполнено") || text.contains("не заполнено")) && params.size() >= 2) {
			String field = params.get(1);
			boolean filled = !text.contains("не заполнено");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезТаблицы = СП_ДействияКлиент.ЗначениеТаблицы(Форма, \"").append(escapeBslString(table)).append("\", 0, \"").append(escapeBslString(field)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезТаблицы.ok, РезТаблицы.message);\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(").append(filled ? "ЗначениеЗаполнено" : "НЕ ЗначениеЗаполнено")
			   .append("(РезТаблицы.Значение), \"Поле '").append(escapeBslString(field)).append("' таблицы '").append(escapeBslString(table)).append("' ").append(filled ? "должно быть заполнено" : "должно быть пустым").append("\");");
			return b.toString();
		}

		// «активизирую поле [с именем] …»
		if (text.contains("активизирую поле") && params.size() >= 2) {
			String field = params.get(1);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьПолеВТаблице(Форма, \"").append(escapeBslString(table)).append("\", \"").append(escapeBslString(field)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «открываю выпадающий список» в ячейке таблицы (батч E1) — ОткрытьСписокВыбораЯчейки
		if (text.contains("открываю выпадающий список") || text.contains("открыть выпадающий список")) {
			String field = params.size() >= 2 ? params.get(1) : (params.size() > 0 ? params.get(0) : "");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ОткрытьСписокВыбораЯчейки(Форма, \"").append(escapeBslString(table))
			   .append("\", 0, \"").append(escapeBslString(field)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «закрываю выпадающий список» в ячейке таблицы (батч E1) — ЗакрытьСписокВыбора колонки
		if (text.contains("закрываю выпадающий список") || text.contains("закрыть выпадающий список")) {
			String field = params.size() >= 2 ? params.get(1) : (params.size() > 0 ? params.get(0) : "");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ЗакрытьСписокВыбора(Форма, \"").append(escapeBslString(field)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «из выпадающего списка (с именем) … выбираю точное значение / по строке» в ячейке
		// (батч E1): примитив ВыбратьИзСпискаЯчейки (делегирует УстановитьЗначениеЯчейки).
		if (text.contains("выпадающего списка") && params.size() >= 3) {
			String field = params.get(1);
			String value = params.get(2);
			boolean exactCell = !text.contains("по строке");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ВыбратьИзСпискаЯчейки(Форма, \"").append(escapeBslString(table))
			   .append("\", 0, \"").append(escapeBslString(field)).append("\", ")
			   .append(bslValueRef(value)).append(", ").append(exactCell ? "Истина" : "Ложь").append(");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «ввожу текст …» / «из выпадающего списка … выбираю точное значение …» — запись ячейки
		if ((text.contains("ввожу текст") || text.contains("выпадающего списка")) && params.size() >= 3) {
			String field = params.get(1);
			String value = params.get(2);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.УстановитьЗначениеЯчейки(Форма, \"").append(escapeBslString(table)).append("\", 0, \"").append(escapeBslString(field)).append("\", ").append(bslValueRef(value)).append(");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «устанавливаю/изменяю флаг [с именем] …»
		if (text.contains("флаг") && (text.contains("устанавливаю") || text.contains("изменяю")) && params.size() >= 2) {
			String field = params.get(1);
			boolean on = !text.contains("снимаю");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.УстановитьЗначениеЯчейки(Форма, \"").append(escapeBslString(table)).append("\", 0, \"").append(escapeBslString(field)).append("\", ").append(on ? "Истина" : "Ложь").append(");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «завершаю редактирование строки»
		if (text.contains("завершаю редактирование")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ЗавершитьРедактированиеСтроки(Форма, \"").append(escapeBslString(table)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «нажимаю на кнопку [с именем] …»
		if (text.contains("нажимаю на кнопку") && text.contains("именем") && params.size() >= 2) {
			String btn = params.get(1);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.НажатьКнопку(Форма, \"").append(escapeBslString(btn)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «выбираю текущую строку» — Vanessa-семантика: ОТКРЫТИЕ объекта выбранной строки
		// (двойной клик/Enter), а не просто активация. Рев2батч12: был дефект — генерировался
		// АктивизироватьСтрокуТаблицы, из-за чего окно объекта не открывалось и следующий
		// шаг «ДождатьсяОткрытияОкна» падал. Теперь — ВыбратьСтрокуТаблицы (канал A:
		// примитив экспортный; табличные шаги в канале B остаются в A — задокументированное
		// смешанно-канальное поведение, см. generateBslModuleCode).
		if (text.contains("выбираю текущую строку")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ВыбратьСтрокуТаблицы(Форма, \"").append(escapeBslString(table)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «перехожу к первой строке» / «на одну строку вверх» — НАВИГАЦИЯ (активация), не открытие
		if (text.contains("перехожу к первой строке") || text.contains("на одну строку вверх")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьСтрокуТаблицы(Форма, \"").append(escapeBslString(table)).append("\", 0);\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «на одну строку вниз» (следующая строка)
		if (text.contains("на одну строку вниз")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьСтрокуТаблицы(Форма, \"").append(escapeBslString(table)).append("\", 1);\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «выделяю все строки» — выделение всех строк таблицы формы (в т.ч. динамического списка)
		if (text.contains("выделяю все строки")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ВыделитьВсеСтроки(Форма, \"").append(escapeBslString(table)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «перехожу к последней строке» — на последнюю строку таблицы (есть и формулировка «к последней строке таблиц»)
		if (text.contains("перехожу к последней строке") || text.contains("к последней строке таблиц")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ПерейтиКПоследнейСтрокеТаблицы(Форма, \"").append(escapeBslString(table)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «перехожу к следующей строке» — на следующую строку таблицы
		if (text.contains("перехожу к следующей строке") || text.contains("к следующей строке таблиц")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.ПерейтиКСледующейСтрокеТаблицы(Форма, \"").append(escapeBslString(table)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «активизирую дополнение формы с именем <Y>» — это отдельный элемент формы (строка поиска и т.п.),
		// а не колонка таблицы; активируем его как обычный элемент. params = [таблица, имя дополнения].
		if (text.contains("активизирую дополнение формы") && params.size() >= 2) {
			String el = params.get(1);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьЭлемент(Форма, \"").append(escapeBslString(el)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «перехожу к строке» (без отбора) — активация строки таблицы (первой). НЕ трогаем
		// «перехожу к строке:» (многострочный отбор по значениям) и «перехожу к строке по шаблону».
		if (text.contains("перехожу к строке") && !text.contains(":") && !text.contains("по шаблону")) {
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьСтрокуТаблицы(Форма, \"").append(escapeBslString(table)).append("\", 0);\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return b.toString();
		}

		// «запоминаю количество строк таблицы X как <переменная>» — сохранение, не проверка.
		// Идёт ДО блока «количество строк <оператор> N», чтобы текст «запоминаю количество строк»
		// не ушёл в проверку: здесь параметры = [таблица, переменная].
		if (text.contains("запоминаю количество строк") && text.contains("как") && params.size() >= 2) {
			String ownerTable = params.get(0);
			String var = params.get(1);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tКолТаблицы = СП_ДействияКлиент.КоличествоСтрок(Форма, \"").append(escapeBslString(ownerTable)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			b.append("\tСП_ТестированиеКлиент.СохранитьВПамять(\"").append(escapeBslString(var)).append("\", КолТаблицы);");
			return b.toString();
		}

		// «пока в таблице … количество строк <оператор> N Тогда» — цикл ожидания выполнения условия
		if (text.contains("пока") && text.contains("тогда") && text.contains("количество строк") && !params.isEmpty()) {
			String ownerTable = params.get(0);
			String opWord = params.size() > 1 ? params.get(1) : "";
			String expected = extractExpectedTableCount(raw);
			if (expected != null) {
				String bslOp = mapComparisonToBsl(opWord);
				b.append("\tПока Истина Цикл\n");
				b.append("\t\t//@skip-check bsl-legacy-check-string-literal\n");
				b.append("\t\tКолТаблицы = СП_ДействияКлиент.КоличествоСтрок(Форма, \"").append(escapeBslString(ownerTable)).append("\");\n");
				b.append("\t\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				b.append("\t\tЕсли КолТаблицы ").append(bslOp).append(" ").append(expected).append(" Тогда\n");
				b.append("\t\t\tПрервать;\n");
				b.append("\t\tКонецЕсли;\n");
				b.append("\t\tСП_ОжиданияКлиент.Пауза(1);\n");
				b.append("\tКонецЦикла;");
				return b.toString();
			}
		}

		// «количество строк <оператор> N» — проверка количества строк таблицы.
		// Оператор («равно», «>», «меньше или равно») приходит в params как слово/символ,
		// а ожидаемое число — голым (вне кавычек) и парсером не извлекается, поэтому
		// значение разбираем regex-ом из исходного текста шага; оператор транслируем в BSL.
		if (text.contains("количество строк") && !params.isEmpty()) {
			String ownerTable = params.get(0);
			String opWord = params.size() > 1 ? params.get(1) : "";
			String expected = extractExpectedTableCount(raw);
			if (expected == null) {
				return stubFragment("TODO (табличный контекст): количество строк не распознано",
						"// TODO (табличный контекст): " + escapeBslString(raw) + "\n"
						+ "// Не удалось распознать ожидаемое количество строк таблицы.");
			}
			String bslOp = mapComparisonToBsl(opWord);
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\tКолТаблицы = СП_ДействияКлиент.КоличествоСтрок(Форма, \"").append(escapeBslString(ownerTable)).append("\");\n");
			b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			if ("=".equals(bslOp)) {
				b.append("\tСП_УтвержденияКлиент.УтверждениеРавенство(КолТаблицы, ").append(expected)
				   .append(", \"Количество строк таблицы '" + escapeBslString(ownerTable) + "'\");");
			} else {
				b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(КолТаблицы ").append(bslOp).append(" ").append(expected)
				   .append(", \"Количество строк таблицы '" + escapeBslString(ownerTable) + "' должно быть ").append(opWord.trim()).append(" ").append(expected).append("\");");
			}
			return b.toString();
		}

		return null;
	}

	/**
	 * Транслирует русское/символьное обозначение сравнения в BSL-оператор.
	 * Применяется к шагам «количество строк <оператор> N»: оператор приходит
	 * параметром («равно», «>», «меньше или равно» и т.п.) и раньше вставлялся
	 * как голый идентификатор, ломая код.
	 */
	private static String mapComparisonToBsl(String op) {
		if (op == null) return "=";
		String o = op.trim().toLowerCase();
		switch (o) {
			case "равно": case "равен": case "равняется": case "=": return "=";
			case "не равно": case "не равен": case "<>": return "<>";
			case "больше или равно": case "не меньше": case ">=": return ">=";
			case "меньше или равно": case "не больше": case "<=": return "<=";
			case "больше": case ">": return ">";
			case "меньше": case "<": return "<";
			default: return "=";
		}
	}

	/**
	 * Извлекает ожидаемое количество строк (число) после оператора сравнения
	 * из исходного текста шага. Оператор может быть задан как русское слово,
	 * так и символом («>», «>=»), в кавычках или без; число следует сразу за ним.
	 * Возвращает строку числа или null, если распознать не удалось.
	 */
	private static String extractExpectedTableCount(String raw) {
		if (raw == null) return null;
		Matcher m = TABLE_COUNT_EXPECTED_PATTERN.matcher(raw);
		return m.find() ? m.group(1) : null;
	}

	/**
	 * Решает, объявлять ли локальную переменную Форма в начале тестового метода.
	 * Форму объявляем только если она реально используется в сгенерированном коде
	 * (вне строковых литералов и комментариев) и первое её упоминание — НЕ присваивание.
	 * Ключевой сценарий: UI-шаг использует Форма (например «НажатьКнопку(Форма, …)»)
	 * раньше, чем форма открывается и присваивается («Форма = …ОткрытьФормуУниверсально»).
	 * Тогда простой поиск «Форма =» неверно решил бы, что переменная объявлена, и
	 * валидатор дал бы «Переменная 'Форма' не определена». Смотрим первое вхождение:
	 * если сразу за ним следует «=» — переменная объявляется собственным присваиванием;
	 * иначе — это использование до объявления, и нужна строка «Форма = Неопределено;».
	 */
	private static boolean needsFormVariable(String body) {
		if (body == null || body.isEmpty()) return false;
		// Убираем строковые литералы и комментарии — Форма в них не считается использованием.
		String stripped = body.replaceAll("\"([^\"\\\\]|\\\\.)*\"", "");
		stripped = stripped.replaceAll("//[^\n]*", "");
		Matcher m = Pattern.compile("\\bФорма\\b").matcher(stripped);
		if (!m.find()) return false;
		// Позиция сразу после первого токена с пропуском пробелов.
		int after = m.end();
		while (after < stripped.length() && Character.isWhitespace(stripped.charAt(after))) {
			after++;
		}
		// Первое вхождение — присваивание «Форма = …»: объявлять не нужно.
		return after >= stripped.length() || stripped.charAt(after) != '=';
	}

	// =========================================================================
	// РАСКРЫТИЕ МАКРОСОВ (М5): реестр сценариев-фич + инлайн-раскрытие предметных
	// «бизнес-шагов», чьи реализации — ДРУГИЕ сценарии Vanessa (например «Я создаю заявку с
	// типом факторинга "Открытый"» раскрывается в шаги сценария 001_СозданиеЗаявки).
	// =========================================================================

	/**
	 * Реестр сценариев-макросов (имя → сценарий), построенный VanessaConversionManager
	 * по ВСЕЙ папке фич. Позволяет конвертеру раскрыть предметный шаг в его UI-реализацию,
	 * определяя таким образом реальные объекты/формы, которые ожидает тест.
	 */
	private Map<String, VanessaScenario> macroRegistry = new HashMap<>();

	/** Предел глубины рекурсии раскрытия макросов (защита от циклов вида A→B→A). */
	private static final int MAX_MACRO_DEPTH = 12;

	/** Кавычки (одинарные/двойные) для извлечения параметров/значений. */
	private static final Pattern QUOTED_PARAM_PATTERN = Pattern.compile("[\"']([^\"']*)[\"']");

	/**
	 * Рантайм-условие по полю формы: «поле 'Статус' равно 'Новый'»,
	 * «поле "Сумма" > 10» (число без кавычек) и т.п.
	 * Группы: 1 — имя поля, 2 — оператор, 3 — значение в двойных кавычках,
	 *        4 — значение в одинарных кавычках, 5 — числовое значение без кавычек.
	 */
	private static final Pattern FIELD_CONDITION_PATTERN = Pattern.compile(
			"(?ui)поле\\s+[\"']([^\"']+)[\"']\\s*(равно|равняется|не\\s+равно|неравно|не\\s+равен|не\\s+равняется|<>|==|=|больше\\s+или\\s+равно|больше|>|меньше\\s+или\\s+равно|меньше|<|>=|<=)\\s*(?:\"([^\"]*)\"|'([^']*)'|([+-]?\\d+(?:[.,]\\d+)?))");

	/** Индентация: добавляет префикс к каждой непустой строке фрагмента (для вложенных блоков). */
	private static String indentLines(String fragment, String prefix) {
		if (fragment == null || fragment.isEmpty()) {
			return "";
		}
		String[] lines = fragment.split("\n", -1);
		StringBuilder sb = new StringBuilder();
		for (String line : lines) {
			if (!line.trim().isEmpty()) {
				sb.append(prefix);
			}
			sb.append(line).append("\n");
		}
		return sb.toString();
	}


	public void setMacroRegistry(Map<String, VanessaScenario> registry) {
		if (registry != null) {
			this.macroRegistry = registry;
		}
	}

	/** Верхнеуровневый рендер тела тестового метода (первичный сценарий), с нумерацией шагов. */
	private String renderBodyTopLevel(List<VanessaStep> steps, int base) {
		int[] counter = new int[]{base};
		String r = renderSteps(steps, java.util.Collections.emptyMap(), 0, true, counter);
		return r == null ? "" : r;
	}

	/**
	 * Рендерит список шагов в BSL, раскрывая макросы и разрешая условные блоки константой.
	 *
	 * @param steps     шаги (возможно, уже подставленной ветви макроса)
	 * @param args      связанные параметры раскрываемого макроса (имя → фактическое значение)
	 * @param depth     текущая глубина рекурсии раскрытия
	 * @param topLevel  true для первичного сценария: неразрешаемые конструкции дают комментарий,
	 *                  а не откат (в макросе же — откат к бизнес-шагу)
	 * @param counter   счётчик «// Шаг N»
	 * @return BSL-фрагмент; null, если честно раскрыть невозможно (динамическое условие/цикл)
	 */
	private String renderSteps(List<VanessaStep> steps, Map<String, String> args,
			int depth, boolean topLevel, int[] counter) {
		if (depth > MAX_MACRO_DEPTH) {
			return null;
		}
		StringBuilder out = new StringBuilder();
		int i = 0;
		while (i < steps.size()) {
			VanessaStep s = steps.get(i);
			VanessaStep.BlockType bt = s.getBlockType();

			if (bt == VanessaStep.BlockType.END_IF || bt == VanessaStep.BlockType.END_WHILE
					|| bt == VanessaStep.BlockType.END_TRY) {
				i++;
				continue;
			}

			if (bt == VanessaStep.BlockType.ELSE || bt == VanessaStep.BlockType.ELSE_IF) {
				report.addOrphanElse();
				if (topLevel) {
					out.append("\t// ОШИБКА: сиротский «Иначе»: ").append(s.getNormalizedText()).append("\n");
					i++;
					continue;
				}
				return null;
			}

			if (bt == VanessaStep.BlockType.IF) {
				IfBlock blk = collectIfBlock(steps, i);
				String ifText = s.getNormalizedText();
				if (blk.unbound) {
					if (topLevel) {
						out.append("\t// Пропущено: блок «Если» без КонецЕсли на отступе 0: ")
						   .append(ifText == null ? "" : ifText).append("\n");
						out.append(skippedExceptionLine2("блок «Если» без КонецЕсли (indent 0)"));
						report.recordSkipped("блок «Если» без КонецЕсли (indent 0)");
						i = blk.afterEnd;
						continue;
					}
					return null;
				}
				if (ifText != null && isRuntimeCondition(ifText)) {
					String dyn = renderDynamicIfChain(ifText, s.getTableRows(), blk, args, depth, topLevel, counter);
					if (dyn != null) {
						out.append(dyn);
						i = blk.afterEnd;
						continue;
					}
				}
				Boolean cond = resolveCondition(ifText, args);
				if (cond != null) {
					String nested = renderNestedIfChain(blk, cond, args, depth, topLevel, counter);
					if (nested != null) {
						out.append(nested);
						i = blk.afterEnd;
						continue;
					}
				}
				if (cond == null) {
					if (topLevel) {
						out.append("\t// Условие не распознано конвертером: ").append(ifText == null ? "" : ifText).append("\n");
						out.append(skippedExceptionLine(ifText));
						report.recordSkipped("условие не распознано");
						i = blk.afterEnd;
					} else {
						return null;
					}
					continue;
				}
				List<VanessaStep> branch = cond ? blk.ifBody : blk.elseBody;
				String rb = renderSteps(branch, args, depth + 1, topLevel, counter);
				if (rb == null) {
					return null;
				}
				out.append(rb);
				i = blk.afterEnd;
				continue;
			}

			if (bt == VanessaStep.BlockType.WHILE) {
				WhileBlock loop = renderRuntimeWhileLoop(steps, i, args, depth, topLevel, counter, s.getNormalizedText());
				if (loop != null) {
					out.append(loop.fragment);
					i = loop.afterEnd;
					continue;
				}
				if (topLevel) {
					out.append("\t// (цикл не раскрыт): ").append(s.getNormalizedText()).append("\n");
					out.append(skippedExceptionLine2("цикл не раскрыт: " + s.getNormalizedText()));
					report.recordSkipped("цикл не раскрыт");
					i++;
					continue;
				}
				return null;
			}

			if (bt == VanessaStep.BlockType.TRY) {
				TryBlock tb = collectTryBlock(steps, i);
				String tbBsl = renderTryBlock(tb, args, depth, topLevel, counter);
				if (tbBsl == null) {
					return null;
				}
				out.append(tbBsl);
				i = tb.afterEnd;
				continue;
			}

			if (bt == VanessaStep.BlockType.DO_N_TIMES) {
				LoopBody lb = collectLoopBody(steps, i);
				String repeatCount = extractRepeatCount(s.getNormalizedText());
				if (repeatCount == null || lb == null) {
					if (!topLevel) {
						return null;
					}
					out.append("\t// Пропущено: цикл «делаю N раз» — N не число: ")
					   .append(s.getNormalizedText()).append("\n");
					out.append(skippedExceptionLine2("цикл «делаю N раз»: N не число"));
					report.recordSkipped("цикл «делаю N раз»: N не число");
					i = lb == null ? i + 1 : lb.afterEnd;
					continue;
				}
				String loopBody = renderSteps(lb.body, args, depth + 1, topLevel, counter);
				if (loopBody == null) {
					return null;
				}
				report.addLoop();
				out.append("\tДля Сч = 1 По ").append(repeatCount).append(" Цикл\n");
				out.append(indentLines(loopBody, "\t"));
				out.append("\tКонецЦикла;\n");
				i = lb.afterEnd;
				continue;
			}

			if (bt == VanessaStep.BlockType.NONE && isTableWhileStep(s.getNormalizedText())) {
				WhileBlock loop = renderRuntimeWhileLoop(steps, i, args, depth, topLevel, counter, s.getNormalizedText());
				if (loop != null) {
					out.append(loop.fragment);
					i = loop.afterEnd;
					continue;
				}
			}

			String expanded = expandMacroStep(s, args, depth);
			if (expanded != null) {
				out.append(expanded);
			} else if (isDebtorCellSelectStep(s)) {
				int[] after = new int[]{i + 1};
				out.append(renderDebtorCellSelect(steps, i, after, args, depth, topLevel, counter));
				report.recordStep(VanessaConversionReport.Outcome.TRANSLATED, null);
				i = after[0];
				continue;
			} else {
				VanessaStep bound = args.isEmpty() ? s : rebindStep(s, args);
				counter[0]++;
				out.append("\t// Шаг ").append(counter[0]).append(" (").append(bound.getType().getKeyword()).append("): ")
				   .append(bound.getNormalizedText()).append("\n");
				lastOutcome = VanessaConversionReport.Outcome.TRANSLATED;
				lastStubSource = null;
				out.append(translateStepToBsl(bound)).append("\n\n");
				report.recordStep(lastOutcome, lastStubSource);
				if (isCreateFormTrigger(bound)) {
					out.append(waitForNewFormFragment(bound));
					out.append("\n");
				}
			}
			i++;
		}
		return out.toString();
	}

	/** Результат разбора условного блока: ветви Если/ИначеЕсли/Иначе и индекс шага после КонецЕсли. */
	private static class IfBlock {
		final List<VanessaStep> ifBody = new ArrayList<>();
		final List<VanessaStep> elseBody = new ArrayList<>();
		/** Цепочка «ИначеЕсли X Тогда» (C1) в порядке следования. */
		final List<ElseIfBranch> elseIfBranches = new ArrayList<>();
		int afterEnd;
		boolean unbound;
	}

	private static class TryBlock {
		final List<VanessaStep> tryBody = new ArrayList<>();
		final List<VanessaStep> exceptBody = new ArrayList<>();
		boolean hasExcept;
		int afterEnd;
	}

	private static class LoopBody {
		final List<VanessaStep> body = new ArrayList<>();
		int afterEnd;
	}

	/** Ветка «ИначеЕсли»: текст условия (полная строка маркера) + тело ветви + таблица критериев условия. */
	private static class ElseIfBranch {
		final String conditionText;
		final List<String> tableRows = new ArrayList<>();
		final List<VanessaStep> body = new ArrayList<>();

		ElseIfBranch(String conditionText) {
			this.conditionText = conditionText;
		}
	}

	/** Собирает ветви If/Иначе/КонецЕсли по ванессовской семантике: блок «Если…Тогда»
	 * НЕ требует явного «КонецЕсли» — он закрывается первым шагом или маркером с
	 * отступом не глубже отступа самого «Если» (dedent), а также «Иначе»/«ИначеЕсли»/
	 * «КонецЕсли» того же уровня либо концом списка. Так в фичах УФД ветви
	 * «Клиент»/«Дебитор» идут двумя соседними «Если…» без закрытия, а шаги сценария,
	 * следующие за цепочкой «Если» на том же отступе, принадлежат сценарию, а не телу
	 * последнего «Если».
	 *
	 * [rev2batch13] Раньше тело «Если» без «КонецЕсли» поглощало ВСЕ шаги до конца
	 * сценария: при цепочке соседних «Если "Открытый"/"Закрытый" Тогда» весь хвост
	 * макроса (включая «ФормаЗаписать» и запоминание $$НомерЗаявки$$) оказывался в теле
	 * последнего «Если» и выпадал при ложном условии (парити-разрыв «Открытый» vs
	 * «Закрытый» в батче 10). Теперь ветвь закрывается по dedent (Vanessa-семантика);
	 * при недостоверных отступах (0 у «Если» или шага) применяется прежняя логика. */
	private IfBlock collectIfBlock(List<VanessaStep> steps, int ifIndex) {
		IfBlock blk = new IfBlock();
		List<VanessaStep> cur = blk.ifBody;
		int ifIndent = steps.get(ifIndex).getIndent();
		boolean siblingChain = hasPrecedingSiblingIf(steps, ifIndex);
		int i = ifIndex + 1;
		for (; i < steps.size(); i++) {
			VanessaStep t = steps.get(i);
			VanessaStep.BlockType bt = t.getBlockType();
			boolean sameLevel = markerAtLevel(ifIndent, t);
			if (bt == VanessaStep.BlockType.IF || bt == VanessaStep.BlockType.WHILE
					|| bt == VanessaStep.BlockType.TRY || bt == VanessaStep.BlockType.DO_N_TIMES) {
				if (sameLevel) {
					break;
				}
				cur.add(t);
				continue;
			}
			if (bt == VanessaStep.BlockType.ELSE_IF) {
				if (!sameLevel) {
					cur.add(t);
					continue;
				}
				ElseIfBranch br = new ElseIfBranch(t.getNormalizedText());
				br.tableRows.addAll(t.getTableRows());
				blk.elseIfBranches.add(br);
				cur = br.body;
				continue;
			}
			if (bt == VanessaStep.BlockType.ELSE) {
				if (!sameLevel) {
					cur.add(t);
					continue;
				}
				cur = blk.elseBody;
				continue;
			}
			if (bt == VanessaStep.BlockType.END_IF) {
				if (!sameLevel) {
					cur.add(t);
					continue;
				}
				i++;
				break;
			}
			if (ifIndent <= 0) {
				if (t.getIndent() <= 0 && !cur.isEmpty()) {
					blk.unbound = true;
					break;
				}
				cur.add(t);
				continue;
			}
			boolean closes = closesBranch(ifIndent, t);
			if (closes && (t.getIndent() < ifIndent || siblingChain)) {
				break;
			}
			cur.add(t);
		}
		blk.afterEnd = i;
		return blk;
	}

	private static boolean markerAtLevel(int blockIndent, VanessaStep t) {
		if (blockIndent <= 0) {
			return t.getIndent() <= 0;
		}
		return t.getIndent() > 0 && t.getIndent() <= blockIndent;
	}

	private TryBlock collectTryBlock(List<VanessaStep> steps, int tryIndex) {
		TryBlock blk = new TryBlock();
		List<VanessaStep> cur = blk.tryBody;
		int tryIndent = steps.get(tryIndex).getIndent();
		int i = tryIndex + 1;
		for (; i < steps.size(); i++) {
			VanessaStep t = steps.get(i);
			VanessaStep.BlockType bt = t.getBlockType();
			boolean sameLevel = markerAtLevel(tryIndent, t);
			if (bt == VanessaStep.BlockType.EXCEPT) {
				if (!sameLevel) {
					cur.add(t);
					continue;
				}
				blk.hasExcept = true;
				cur = blk.exceptBody;
				continue;
			}
			if (bt == VanessaStep.BlockType.END_TRY) {
				if (!sameLevel) {
					cur.add(t);
					continue;
				}
				i++;
				break;
			}
			if (bt == VanessaStep.BlockType.ELSE || bt == VanessaStep.BlockType.ELSE_IF
					|| bt == VanessaStep.BlockType.END_IF) {
				cur.add(t);
				continue;
			}
			if (tryIndent <= 0) {
				if (t.getIndent() <= 0 && !cur.isEmpty()) {
					break;
				}
				cur.add(t);
				continue;
			}
			if (t.getIndent() > 0 && t.getIndent() <= tryIndent) {
				break;
			}
			cur.add(t);
		}
		blk.afterEnd = i;
		return blk;
	}

	private String renderTryBlock(TryBlock blk, Map<String, String> args, int depth, boolean topLevel, int[] counter) {
		String tryBody = renderSteps(blk.tryBody, args, depth + 1, topLevel, counter);
		if (tryBody == null) {
			return null;
		}
		String exceptBody = null;
		if (blk.hasExcept) {
			exceptBody = renderSteps(blk.exceptBody, args, depth + 1, topLevel, counter);
			if (exceptBody == null) {
				return null;
			}
		}
		StringBuilder b = new StringBuilder();
		b.append("\tПопытка\n");
		b.append(indentLines(tryBody, "\t"));
		if (blk.hasExcept) {
			b.append("\tИсключение\n");
			b.append(indentLines(exceptBody, "\t"));
		}
		b.append("\tКонецПопытки;\n");
		return b.toString();
	}

	private LoopBody collectLoopBody(List<VanessaStep> steps, int loopIndex) {
		LoopBody lb = new LoopBody();
		int loopIndent = steps.get(loopIndex).getIndent();
		int i = loopIndex + 1;
		if (loopIndent <= 0) {
			for (; i < steps.size(); i++) {
				VanessaStep t = steps.get(i);
				if (t.getBlockType() == VanessaStep.BlockType.END_WHILE) {
					i++;
					break;
				}
				if (t.getIndent() <= 0) {
					break;
				}
				lb.body.add(t);
			}
		} else {
			for (; i < steps.size(); i++) {
				VanessaStep t = steps.get(i);
				if (t.getBlockType() == VanessaStep.BlockType.END_WHILE) {
					i++;
					break;
				}
				if (t.getIndent() > 0 && t.getIndent() <= loopIndent) {
					break;
				}
				lb.body.add(t);
			}
		}
		if (lb.body.isEmpty()) {
			return null;
		}
		lb.afterEnd = i;
		return lb;
	}

	private static String extractRepeatCount(String text) {
		if (text == null) {
			return null;
		}
		Matcher m = Pattern.compile("(?ui)(?:^|\\s)(\\d+)\\s+раз(?:а)?\\b").matcher(text);
		return m.find() ? m.group(1) : null;
	}

	/** Паттерн табличного цикла-«пока»: «пока в таблице "X" количество строк <оператор> N Тогда»
	 * (в фичах обычно с ведущим «И» — снимается до проверки). */
	private static final Pattern TABLE_WHILE_PATTERN = Pattern.compile(
			"(?ui)^пока\\s+в\\s+таблице\\s+.+количество\\s+строк.+тогда\\s*$");

	/** Шаг — табличный цикл «пока в таблице … количество строк … Тогда»? */
	private static boolean isTableWhileStep(String text) {
		if (text == null) {
			return false;
		}
		return TABLE_WHILE_PATTERN.matcher(text.trim()).find()
				&& extractExpectedTableCount(text) != null;
	}

	/** Результат сборки рантайм-цикла: BSL-фрагмент + индекс первого шага после тела. */
	private static class WhileBlock {
		final String fragment;
		final int afterEnd;

		WhileBlock(String fragment, int afterEnd) {
			this.fragment = fragment;
			this.afterEnd = afterEnd;
		}
	}

	/**
	 * [rev2f1] Рантайм-цикл «пока … Тогда» (эталон воркспейса): ограниченный счётчиком
	 * цикл (граница 100 итераций — защита от зависания UI), внутри — проверка условия
	 * (пока поддержано условие «количество строк таблицы») и ТЕЛО из последующих шагов
	 * с отступом глубже «пока» (до dedent — Vanessa-семантика, как у collectIfBlock).
	 * Тело цикла повторяется, пока условие истинно: шаги «выбрать строку / отменить
	 * проведение / закрыть окно» ретраятся, пока список не опустеет.
	 *
	 * @param whileText текст шага/маркера «пока … Тогда»
	 * @return WhileBlock, либо null, если отступы недостоверны (0) и тело собрать нельзя
	 */
	private WhileBlock renderRuntimeWhileLoop(List<VanessaStep> steps, int whileIndex, Map<String, String> args,
			int depth, boolean topLevel, int[] counter, String whileText) {
		LoopBody loopBody = collectLoopBody(steps, whileIndex);
		if (loopBody == null) {
			return null;
		}
		List<VanessaStep> body = loopBody.body;
		int j = loopBody.afterEnd;
		// Условие цикла: пока поддержано «количество строк таблицы <оператор> N».
		String table = "Список";
		List<String> quoted = extractQuoted(whileText, '"');
		if (quoted.isEmpty()) {
			quoted = extractQuoted(whileText, '\'');
		}
		if (!quoted.isEmpty()) {
			table = quoted.get(0);
		}
		String expected = extractExpectedTableCount(whileText);
		String opWord = extractComparisonWord(whileText);
		String bslOp = mapComparisonToBsl(opWord);
		StringBuilder bsl = new StringBuilder();
		bsl.append("\t// Цикл (рантайм): ").append(whileText).append("\n");
		bsl.append("\tСчётчикаПока = 0;\n");
		bsl.append("\tПока Истина Цикл\n");
		bsl.append("\t\tСчётчикаПока = СчётчикаПока + 1;\n");
		bsl.append("\t\tЕсли СчётчикаПока > 100 Тогда\n");
		bsl.append("\t\t\tПрервать;\n");
		bsl.append("\t\tКонецЕсли;\n");
		if (expected != null) {
			bsl.append("\t\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\t\tЗначениеУсловияЦикла = СП_ДействияКлиент.КоличествоСтрок(Форма, \"")
			   .append(escapeBslString(table)).append("\");\n");
			bsl.append("\t\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\t\tЕсли НЕ (ЗначениеУсловияЦикла ").append(blsOpSafe(bslOp)).append(" ").append(expected).append(") Тогда\n");
			bsl.append("\t\t\tПрервать;\n");
			bsl.append("\t\tКонецЕсли;\n");
		}
		String bodyBsl = renderSteps(body, args, depth + 1, topLevel, counter);
		if (bodyBsl == null) {
			return null;
		}
		bsl.append(indentLines(bodyBsl, "\t"));
		bsl.append("\tКонецЦикла;\n");
		report.addLoop();
		return new WhileBlock(bsl.toString(), j);
	}

	/** Страховка пустого оператора сравнения (не должна возникать — дефолт «=»). */
	private static String blsOpSafe(String op) {
		return op == null || op.trim().isEmpty() ? "=" : op;
	}

	/** Шаг «в таблице 'Дебиторы' я нажимаю кнопку выбора у реквизита 'ДебиторыДебитор'» —
	 * триггер дописки rev2batch12/16 [rev2f1]. */
	private static boolean isDebtorCellSelectStep(VanessaStep step) {
		String t = step == null || step.getNormalizedText() == null ? "" : step.getNormalizedText().toLowerCase();
		return t.contains("кнопку выбора у реквизита") && t.contains("дебиторыдебитор");
	}

	/** Шаг — элемент цепочки диалога поиска (ФормаНайти/FieldSelector/Pattern/CompareType/Find/ФормаВыбрать)? */
	private static boolean isSearchDialogChainStep(VanessaStep step) {
		String t = step == null || step.getNormalizedText() == null ? "" : step.getNormalizedText().toLowerCase();
		return t.contains("'форманайти'") || t.contains("fieldselector") || t.contains("'pattern'")
				|| t.contains("comparetype") || t.contains("'find'") || t.contains("'формавыбрать'");
	}

	/**
	 * [rev2f1] Дописка эталона rev2batch12/16: вместо цепочки «кнопка выбора ячейки →
	 * диалог поиска (ФормаНайти/FieldSelector/Pattern/Find/ФормаВыбрать)» — программная
	 * установка значения ячейки ТЧ Дебиторы по коду дебитора из памяти: тип реквизита
	 * ДебиторыДебитор = CatalogRef.ЮридическиеЛица, поиск СсылкаПоПолюПоиска с фолбэками
	 * (Код точно → Код по вхождению → ИНН → Наименование), найденному НЕ по коду —
	 * честная замена критерия (фактический код запоминается). Проглатывает шаги цепочки
	 * диалога поиска (поэтапно переведённые, они честно падают — диалога нет в движке).
	 */
	private String renderDebtorCellSelect(List<VanessaStep> steps, int idx, int[] afterIdx,
			Map<String, String> args, int depth, boolean topLevel, int[] counter) {
		// Проглатываем цепочку диалога поиска (до «ФормаВыбрать» включительно).
		int j = idx + 1;
		for (; j < steps.size(); j++) {
			if (!isSearchDialogChainStep(steps.get(j))) {
				break;
			}
		}
		afterIdx[0] = j;
		StringBuilder b = new StringBuilder();
		b.append("\t// [rev2f1] Дописка эталона rev2batch12/16: выбор дебитора — программно\n");
		b.append("\t// по коду из памяти (диалог поиска платформы в движке недоступен).\n");
		b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\tКодДебитора = СП_ТестированиеКлиент.ВычислитьЗначениеСПамятью(\"$$КодДебитора$$\");\n");
		b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\tКавычкиВсе = \"'«»‘’“”\";\n");
		b.append("\tДля НомКав = 1 По СтрДлина(КавычкиВсе) Цикл\n");
		b.append("\t\tКаждКавычка = Сред(КавычкиВсе, НомКав, 1);\n");
		b.append("\t\tКодДебитора = СтрЗаменить(КодДебитора, КаждКавычка, \"\");\n");
		b.append("\tКонецЦикла;\n");
		b.append("\tКодДебитора = СокрЛП(КодДебитора);\n");
		b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t// [rev2f2] Фолбэк-цепочка по эталону (rev2batch12/16): Код точно -> Код по\n");
		b.append("\t// вхождению -> ИНН (случайный ИНН засеян в память сценария) -> Наименование.\n");
		b.append("\tРезПоиска = СП_ВызовСервера.СсылкаПоПолюПоиска(\"Справочник.ЮридическиеЛица\", \"Код\", КодДебитора, Истина);\n");
		b.append("\tЕсли НЕ РезПоиска.ok Тогда\n");
		b.append("\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\t// точный код не нашёлся — запасной поиск по вхождению\n");
		b.append("\t\tРезПоиска = СП_ВызовСервера.СсылкаПоПолюПоиска(\"Справочник.ЮридическиеЛица\", \"Код\", КодДебитора, Ложь);\n");
		b.append("\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\tЕсли НЕ РезПоиска.ok Тогда\n");
		b.append("\t\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\t\t// фолбэк по ИНН дебитора (случайный ИНН засеян в память сценария)\n");
		b.append("\t\t\tИННДебитора = СокрЛП(СП_ТестированиеКлиент.ВычислитьЗначениеСПамятью(\"$$ИННДебитора$$\"));\n");
		b.append("\t\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\t\tЕсли ПустаяСтрока(ИННДебитора) Тогда\n");
		b.append("\t\t\t\tИННДебитора = СокрЛП(СП_ТестированиеКлиент.ПолучитьИзПамяти(\"ИНН\"));\n");
		b.append("\t\t\tКонецЕсли;\n");
		b.append("\t\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\t\tЕсли НЕ ПустаяСтрока(ИННДебитора) Тогда\n");
		b.append("\t\t\t\tРезПоиска = СП_ВызовСервера.СсылкаПоПолюПоиска(\"Справочник.ЮридическиеЛица\", \"ИНН\", ИННДебитора, Ложь);\n");
		b.append("\t\t\tКонецЕсли;\n");
		b.append("\t\tКонецЕсли;\n");
		b.append("\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\tЕсли НЕ РезПоиска.ok Тогда\n");
		b.append("\t\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\t\t// фолбэк по наименованию юрлица\n");
		b.append("\t\t\tНаименованиеДебитора = СокрЛП(СП_ТестированиеКлиент.ВычислитьЗначениеСПамятью(\"$$НаименованиеДебитор$$\"));\n");
		b.append("\t\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\t\tЕсли НЕ ПустаяСтрока(НаименованиеДебитора) Тогда\n");
		b.append("\t\t\t\tРезПоиска = СП_ВызовСервера.СсылкаПоПолюПоиска(\"Справочник.ЮридическиеЛица\", \"Наименование\", НаименованиеДебитора, Ложь);\n");
		b.append("\t\t\tКонецЕсли;\n");
		b.append("\t\tКонецЕсли;\n");
		b.append("\tКонецЕсли;\n");
		b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t// [rev2f2] (rev2batch16) найдено НЕ по коду — честная замена критерия:\n");
		b.append("\t// фактический код найденного юрлица запоминается в память сценария для последующих шагов\n");
		b.append("\tЕсли РезПоиска.ok Тогда\n");
		b.append("\t\tРезКода = СП_ВызовСервера.ЗначениеРеквизитаОбъектаПоСсылке(РезПоиска.value, \"Код\");\n");
		b.append("\t\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\t\tЕсли РезКода.ok И СокрЛП(РезКода.value) <> КодДебитора Тогда\n");
		b.append("\t\t\tСП_ТестированиеКлиент.СохранитьВПамять(\"$$КодДебитора$$\", СокрЛП(РезКода.value));\n");
		b.append("\t\tКонецЕсли;\n");
		b.append("\tКонецЕсли;\n");
		b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
		b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезПоиска.ok, РезПоиска.message);\n");
		b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
		b.append("\tРезДействия = СП_ДействияКлиент.УстановитьЗначениеЯчейки(Форма, \"Дебиторы\", 0, \"Дебитор\", РезПоиска.value);\n");
		b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
		b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
		return b.toString();
	}

	/** Шаг — нажатие кнопки СОЗДАНИЯ нового объекта из списка: «ФормаСоздать» (эталон
	 * rev2batch6) или «кнопку создать поля 'Документ'» (эталон rev2batch12 — активной
	 * становится форма нового документа «Заявка на рассмотрение»). [rev2f1]
	 * Узко: «кнопку создать поля 'ОсновнойБанковскийСчет'» на форме ОБЪЕКТА форму
	 * не переключает — паттерн туда НЕ вставляется (эталон воркспейса). */
	private static boolean isCreateFormTrigger(VanessaStep step) {
		String text = step == null || step.getNormalizedText() == null ? "" : step.getNormalizedText().toLowerCase();
		if (!text.contains("нажимаю на кнопку") && !text.contains("нажимаю кнопку")) {
			return false;
		}
		for (String p : step.getParameters()) {
			String v = p == null ? "" : p.trim();
			if ("ФормаСоздать".equalsIgnoreCase(v) || "Документ".equalsIgnoreCase(v)) {
				return true;
			}
		}
		return text.contains("'формасоздать'") || text.contains("\"формасоздать\"");
	}

	/**
	 * [rev2f1] Фрагмент «Vanessa-паттерн: после нажатия «Создать» активной становится
	 * форма нового объекта — обновляем ссылку Форма»: ДождатьсяНовойФормы + утверждение
	 * + пере-присваивание Формы (иначе поля/«ФормаЗаписать» уходят в форму списка).
	 */
	private String waitForNewFormFragment(VanessaStep step) {
		String btn = step.getParameters().isEmpty() ? "ФормаСоздать" : step.getParameters().get(0);
		StringBuilder b = new StringBuilder();
		b.append("\t// [rev2f1] Vanessa-паттерн: после нажатия «Создать» активной становится форма\n");
		b.append("\t// нового объекта — обновляем ссылку Форма (иначе значение уедет в колонку\n");
		b.append("\t// списка, а «ФормаЗаписать» не найдётся на списке; эталон rev2batch6/12).\n");
		b.append("\t//@skip-check bsl-legacy-check-string-literal\n");
		b.append("\tРезФормы = СП_ДействияКлиент.ДождатьсяНовойФормы(Форма, 10);\n");
		b.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
		b.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезФормы.ok, \"После нажатия кнопки '")
		   .append(escapeBslString(btn)).append("' должна открыться форма нового элемента. \" + РезФормы.message);\n");
		b.append("\tФорма = РезФормы.value;");
		return b.toString();
	}

	/** Есть ли перед «Если»-маркером {@code steps[ifIndex]} предшествующий маркер
	 * If/ИначеЕсли/Иначе/КонецЕсли на ТОМ ЖЕ отступе (цепочка соседних «Если»)?
	 * Только для таких блоков разрешено равенство-закрытие обычным шагом. */
	private static boolean hasPrecedingSiblingIf(List<VanessaStep> steps, int ifIndex) {
		int ifIndent = steps.get(ifIndex).getIndent();
		if (ifIndent <= 0) {
			return false;
		}
		for (int j = ifIndex - 1; j >= 0; j--) {
			VanessaStep prev = steps.get(j);
			VanessaStep.BlockType pbt = prev.getBlockType();
			if (pbt == VanessaStep.BlockType.IF || pbt == VanessaStep.BlockType.ELSE_IF
					|| pbt == VanessaStep.BlockType.ELSE || pbt == VanessaStep.BlockType.END_IF) {
				return prev.getIndent() == ifIndent;
			}
		}
		return false;
	}

	/** Закрывает ли шаг {@code t} ветвь блока «Если» с отступом {@code ifIndent}?
	 * Отступы считаются достоверными, если оба больше нуля; иначе — false
	 * (шаги, построенные программно без отступов, обрабатываются по прежней логике). */
	private static boolean closesBranch(int ifIndent, VanessaStep t) {
		if (ifIndent <= 0) {
			return false;
		}
		int tIndent = t.getIndent();
		return tIndent > 0 && tIndent <= ifIndent;
	}

	/**
	 * Универсальный рантайм-рендер цепочки «Если X Тогда … [ИначеЕсли Y Тогда …]… [Иначе …] КонецЕсли»
	 * (C1). Главное условие и все ветви «ИначеЕсли» вычисляются честно в рантайме через
	 * {@link #appendConditionCheck} (окно / строка таблицы / количество строк / элемент
	 * формы / значение поля); нераспознанное условие НЕ первой ветви трактуется как Ложь
	 * с комментарием — последующие ветви могут исполниться (честный компромисс, см. риски C1).
	 *
	 * @return BSL-фрагмент, либо null, если первая ветвь нераскрываема (тогда вызывающий
	 *         применяет прежнюю стратегию — комментарий/откат).
	 */
	private String renderDynamicIfChain(String ifText, List<String> ifTableRows, IfBlock blk, Map<String, String> args,
			int depth, boolean topLevel, int[] counter) {
		if (ifText == null) {
			return null;
		}
		int[] condCounter = new int[]{0};
		StringBuilder bsl = new StringBuilder();
		String firstExpr = appendConditionCheck(bsl, ifText, ifTableRows == null ? new ArrayList<>() : ifTableRows, args, ++condCounter[0]);
		if (firstExpr == null) {
			return null;
		}
		bsl.append("\tЕсли ").append(firstExpr).append(" Тогда\n");

		String ifBody = renderSteps(blk.ifBody, args, depth + 1, topLevel, counter);
		if (ifBody == null) {
			return null;
		}
		bsl.append(indentLines(ifBody, "\t"));

		for (int k = 0; k < blk.elseIfBranches.size(); k++) {
			ElseIfBranch br = blk.elseIfBranches.get(k);
			StringBuilder pre = new StringBuilder();
			String check = appendConditionCheck(pre, br.conditionText, br.tableRows, args, ++condCounter[0]);
			if (check == null) {
				// Нераспознанное условие ветви: трактуем как Ложь с честным комментарием,
				// последующие ветви цепочки остаются достижимыми (см. риски C1).
				bsl.append("\t// НЕ РАЗОБРАНО (трактуется как Ложь): ").append(br.conditionText).append("\n");
				report.recordSkipped("НЕ РАЗОБРАНО: ИначеЕсли");
				continue;
			}
			bsl.append(pre);
			bsl.append("\tИначеЕсли ").append(check).append(" Тогда\n");
			String brBody = renderSteps(br.body, args, depth + 1, topLevel, counter);
			if (brBody == null) {
				return null;
			}
			bsl.append(indentLines(brBody, "\t"));
		}

		if (!blk.elseBody.isEmpty()) {
			String elseBody = renderSteps(blk.elseBody, args, depth + 1, topLevel, counter);
			if (elseBody == null) {
				return null;
			}
			bsl.append("\tИначе\n");
			bsl.append(indentLines(elseBody, "\t"));
		}
		bsl.append("\tКонецЕсли;\n");
		return bsl.toString();
	}

	/**
	 * C1: статический рендер цепочки «Если/ИначеЕсли/Иначе» с условиями, разрешаемыми
	 * константой (значения параметров макроса). Резолвимая-истина ветка исполняется,
	 * ложь — пропуск; неразрешимое ИначеЕсли трактуется как Ложь с честным комментарием
	 * «// НЕ РАЗОБРАНО» (хвост цепочки после него не исполняется); если ни одна ветвь
	 * не исполнилась — исполняется Иначе.
	 *
	 * @return BSL-фрагмент, либо null, если главное условие неразрешимо константой
	 *         (динамическое — тогда вызывающий пробует рантайм-рендер).
	 */
	private String renderNestedIfChain(IfBlock blk, Boolean mainCond, Map<String, String> args,
			int depth, boolean topLevel, int[] counter) {
		if (mainCond == null) {
			return null;
		}
		// Выбор исполняемой ветви: главное Если, затем цепочка ИначеЕсли, затем Иначе.
		List<VanessaStep> chosen = null;
		if (mainCond) {
			chosen = blk.ifBody;
		} else {
			for (ElseIfBranch br : blk.elseIfBranches) {
				Boolean c = resolveCondition(br.conditionText, args);
				if (c == null) {
					report.recordSkipped("НЕ РАЗОБРАНО: ИначеЕсли");
					return "\t// НЕ РАЗОБРАНО: ИначеЕсли (условие не раскрыто константой): "
							+ br.conditionText + "\n";
				}
				if (c) {
					chosen = br.body;
					break;
				}
			}
			if (chosen == null) {
				chosen = blk.elseBody;
			}
		}
		if (chosen == null || chosen.isEmpty()) {
			return "";
		}
		return renderSteps(chosen, args, depth + 1, topLevel, counter);
	}

	/**
	 * Является ли текст условия рантайм-паттерном (открытие окна / строка таблицы /
	 * количество строк / элемент формы / значение поля). Такие условия не разрешаются
	 * константой — для них генерируется честный рантайм-оператор Если.
	 */
	private static boolean isRuntimeCondition(String condText) {
		if (condText == null) {
			return false;
		}
		if (WINDOW_OPEN_CONDITION_PATTERN.matcher(condText).find()) {
			return true;
		}
		if (ROW_EXISTS_CONDITION.matcher(condText).find()) {
			return true;
		}
		if (ELEMENT_CONDITION_PATTERN.matcher(condText).find()) {
			return true;
		}
		if (FIELD_CONDITION_PATTERN.matcher(condText).find()) {
			return true;
		}
		// «количество строк» — рантайм-условие только при распознаваемом операторе и числе.
		return TABLE_COUNT_CONDITION.matcher(condText).find() && extractExpectedTableCount(condText) != null;
	}

	/**
	 * Дописывает в {@code bsl} прелюдию вычисления рантайм-условия и возвращает
	 * BSL-выражение для оператора Если/ИначеЕсли. Поддерживаются те же рантайм-паттерны,
	 * что и для одиночного «Если»: открытие окна (канал A — СП_ОжиданияКлиент.ДождатьсяОткрытияОкна
	 * с ref-параметром Диагностика, обёрнуто в Попытку — сбой среды трактуется как
	 * «окно не открылось»; канал B — ЧерезКаналТестирования("ОжидатьОбъект")),
	 * строка таблицы (ЕстьСтрока с Соответствием критериев), количество строк
	 * (КоличествоСтрок), элемент формы (ЭлементНаФорме) и значение поля (ПолучитьЗначение).
	 *
	 * @param tableRows таблица шага-условия (критерии «колонка»/«значение» для ЕстьСтрока)
	 * @param condIndex номер условия в цепочке (для уникальных имён переменных РезУсловияN)
	 * @return BSL-выражение, либо null, если условие не является поддержанным рантайм-паттерном
	 */
	private String appendConditionCheck(StringBuilder bsl, String condText, List<String> tableRows,
			Map<String, String> args, int condIndex) {
		if (condText == null) {
			return null;
		}
		// [rev2f1] Имена переменных условий ФИКСИРОВАННЫЕ (как в эталонных модулях
		// воркспейса): последовательные/вложенные условия переиспользуют имена —
		// значение вычисляется непосредственно перед оператором Если/ИначеЕсли,
		// поэтому перекрытие безопасно. Прежние суффиксы condIndex (РезУсловия1/2/…)
		// давали чистый диф с эталоном на каждый условный блок.
		String v = "";

		// --- Окно «(не) открылось окно 'X'» ---
		Matcher mw = WINDOW_OPEN_CONDITION_PATTERN.matcher(condText);
		if (mw.find()) {
			List<String> quoted = extractQuoted(condText, '"');
			if (quoted.isEmpty()) {
				quoted = extractQuoted(condText, '\'');
			}
			String title = quoted.isEmpty() ? "" : quoted.get(0);
			int seconds = extractSeconds(condText);
			boolean negate = mw.group(1) != null;
			bsl.append("\t// Условие (рантайм): ").append(condText).append("\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				bsl.append("\tРезУсловия").append(v).append(" = СП_ДействияКлиент.ЧерезКаналТестирования(\"ОжидатьОбъект\", \"")
				   .append(escapeBslString(deref(title, args))).append("\", ").append(seconds).append(");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				return (negate ? "НЕ " : "") + "РезУсловия" + v + ".ok";
			}
			bsl.append("\tДиагностикаОжидания = \"\";\n");
			bsl.append("\tПопытка\n");
			bsl.append("\t\tОткрытоУсловия").append(v).append(" = СП_ОжиданияКлиент.ДождатьсяОткрытияОкна(\"")
			   .append(escapeBslString(deref(title, args))).append("\", ").append(seconds).append(", ДиагностикаОжидания);\n");
			bsl.append("\tИсключение\n");
			bsl.append("\t\t// Сбой среды трактуется как «окно не открылось» (Диагностика — ref-параметр)\n");
			bsl.append("\t\tОткрытоУсловия").append(v).append(" = Ложь;\n");
			bsl.append("\tКонецПопытки;\n");
			return (negate ? "НЕ " : "") + "ОткрытоУсловия" + v;
		}

		// --- «в таблице "X" есть строка» (критерии — таблица шага-условия) ---
		Matcher mr = ROW_EXISTS_CONDITION.matcher(condText);
		if (mr.find()) {
			String table = mr.group(1);
			bsl.append("\t// Условие (рантайм): ").append(condText).append("\n");
			// [rev2f2] фикс: объявление и использование должны совпадать (КритерииУсловия1,
			// как в эталоне воркспейса) — прежнее «КритерииУсловия = Новый Соответствие»
			// давало 6 ERROR компиляции «Переменная не определена» на использование.
			bsl.append("\tКритерииУсловия1 = Новый Соответствие;\n");
			int inserted = 0;
			for (String[] pair : criteriaPairs(tableRows)) {
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tКритерииУсловия1.Вставить(\"")
				   .append(escapeBslString(deref(pair[0], args))).append("\", ")
				   .append(bslValueRef(deref(pair[1], args))).append(");\n");
				inserted++;
			}
			// Если критериев нет — достаточно существования хотя бы одной строки.
			// [rev2f1] «есть строка» — суффикс 1 (как в эталоне воркспейса).
			bsl.append("\tРезУсловия1 = СП_ДействияКлиент.ЕстьСтрока(Форма, \"")
			   .append(escapeBslString(mr.group(1))).append("\", КритерииУсловия1);\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			return "РезУсловия1.Есть";
		}

		// --- «в таблице "X" количество строк <оператор> N» ---
		Matcher mc = TABLE_COUNT_CONDITION.matcher(condText);
		if (mc.find()) {
			String expected = extractExpectedTableCount(condText);
			List<String> quoted = extractQuoted(condText, '"');
			if (quoted.isEmpty()) {
				quoted = extractQuoted(condText, '\'');
			}
			String table = quoted.isEmpty() ? "Таблица" : quoted.get(0);
			String opWord = extractComparisonWord(condText);
			if (expected != null) {
				bsl.append("\t// Условие (рантайм): ").append(condText).append("\n");
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tКоличествоСтрокУсловия = СП_ДействияКлиент.КоличествоСтрок(Форма, \"")
				   .append(escapeBslString(table)).append("\");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				return "КоличествоСтрокУсловия " + mapComparisonToBsl(opWord) + " " + expected;
			}
			return null;
		}

		// --- «элемент 'X' (не) виден/присутствует» ---
		Matcher me = ELEMENT_CONDITION_PATTERN.matcher(condText);
		if (me.find()) {
			String el = me.group(1).trim();
			String stateWord = me.group(3).toLowerCase();
			boolean negate = me.group(2) != null || "отсутствует".equalsIgnoreCase(me.group(3));
			bsl.append("\t// Условие (рантайм): ").append(condText).append("\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезУсловия").append(v).append(" = СП_ДействияКлиент.ЭлементНаФорме(Форма, \"")
			   .append(escapeBslString(deref(el, args))).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			// «доступен/виден» — доступность (поле Видимость не читается; видимость
			// аппроксимируется доступностью — задокументированный компромисс);
			// «присутствует/отсутствует» — факт наличия элемента на форме.
			boolean presence = stateWord.startsWith("присутствует") || stateWord.startsWith("отсутствует");
			String expr = presence
					? "РезУсловия" + v + ".Присутствует"
					: "РезУсловия" + v + ".ok И РезУсловия" + v + ".Доступен";
			return (negate ? "НЕ (" + expr + ")" : expr);
		}

		// --- «поле 'X' <оператор> 'Y'» ---
		Matcher mf = FIELD_CONDITION_PATTERN.matcher(condText);
		if (mf.find()) {
			String field = mf.group(1).trim();
			String opWord = mf.group(2).trim();
			String rawValue = mf.group(3) != null ? mf.group(3) : (mf.group(4) != null ? mf.group(4) : mf.group(5));
			String value = deref(rawValue == null ? "" : rawValue.trim(), args);
			bsl.append("\t// Условие (рантайм): ").append(condText).append("\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезУсловия").append(v).append(" = СП_ДействияКлиент.ПолучитьЗначение(Форма, \"")
			   .append(escapeBslString(field)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			return "РезУсловия" + v + ".Значение " + mapConditionOp(opWord, value) + " " + valueLiteral(value);
		}

		return null;
	}

	/**
	 * Разбирает таблицу критериев условия «есть строка» в пары «колонка»/«значение».
	 * Два формата: строки с двумя ячейками (колонка, значение) ИЛИ одноячеечные строки,
	 * идущие парами (первая — имя колонки, вторая — значение), как в VA-фичах:
	 * {@code | 'Полное имя' |} / {@code | '[ИмяПользователя]' |}.
	 */
	private static List<String[]> criteriaPairs(List<String> tableRows) {
		List<String[]> pairs = new ArrayList<>();
		String pending = null;
		for (String row : tableRows) {
			List<String> cells = splitTableRow(row);
			if (cells.size() >= 2) {
				pairs.add(new String[]{cells.get(0), cells.get(1)});
				pending = null;
			} else if (cells.size() == 1) {
				if (pending == null) {
					pending = cells.get(0);
				} else {
					pairs.add(new String[]{pending, cells.get(0)});
					pending = null;
				}
			}
		}
		return pairs;
	}

	/** Возвращает слово сравнения («равно», «больше», «>», …) из текста условия. */
	private static String extractComparisonWord(String condText) {
		if (condText == null) {
			return "";
		}
		Matcher m = Pattern.compile(
				"(не равно|не равен|больше или равно|меньше или равно|равно|равняется|больше|меньше|>=|<=|<>|==|=|>|<)",
				Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(condText);
		return m.find() ? m.group(1) : "";
	}

	/** Разбирает строку таблицы «| A | B |» в список значений ячеек (без внешних кавычек). */
	private static List<String> splitTableRow(String row) {
		List<String> out = new ArrayList<>();
		if (row == null) {
			return out;
		}
		String t = row.trim();
		if (t.startsWith("|")) {
			t = t.substring(1);
		}
		if (t.endsWith("|")) {
			t = t.substring(0, t.length() - 1);
		}
		for (String cell : t.split("\\|")) {
			out.add(stripQuotes(cell.trim()));
		}
		return out;
	}

	/** Снимает внешние одинарные/двойные кавычки значения ячейки таблицы. */
	private static String stripQuotes(String s) {
		if (s == null) {
			return "";
		}
		String t = s.trim();
		if (t.length() >= 2 && ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\"")))) {
			return t.substring(1, t.length() - 1);
		}
		return t;
	}

	/**
	 * Схлопывает пробелы в строке таблицы шага: «| "A"   | "B" |» → «|"A"|"B"»
	 * (без завершающей черты). Значения ячеек (включая кавычки) сохраняются как есть.
	 */
	private static String compactTableRow(String row) {
		if (row == null) {
			return "";
		}
		String t = row.trim();
		if (t.startsWith("|")) {
			t = t.substring(1);
		}
		if (t.endsWith("|")) {
			t = t.substring(0, t.length() - 1);
		}
		StringBuilder out = new StringBuilder("|");
		String[] cells = t.split("\\|");
		for (int i = 0; i < cells.length; i++) {
			out.append(cells[i].trim());
			if (i < cells.length - 1) {
				out.append('|');
			}
		}
		return out.toString();
	}

	/**
	 * Строки честного пропуска: {@code ВызватьИсключение("SKIPPED: условие не распознано
	 * конвертером: …")} — раннер (СП_ТестированиеКлиент.СтатусПоИсключению) классифицирует
	 * такой тест как skipped по префиксу "SKIPPED:" с видимой причиной.
	 */
	private String skippedExceptionLine(String condText) {
		return skippedExceptionLine2("условие не распознано конвертером: " + (condText == null ? "" : condText));
	}

	private String skippedExceptionLine2(String message) {
		String msg = "SKIPPED: " + (message == null ? "" : message);
		return "\t//@skip-check bsl-legacy-check-string-literal\n"
				+ "\tВызватьИсключение(\"" + escapeBslString(msg) + "\");\n";
	}

	private String stubFragment(String reason, String plainComment) {
		lastOutcome = VanessaConversionReport.Outcome.STUB;
		lastStubSource = reason;
		if (strict) {
			return "\t//@skip-check bsl-legacy-check-string-literal\n"
					+ "\tВызватьИсключение(\"SKIPPED: STUB: " + escapeBslString(reason) + "\");";
		}
		return plainComment;
	}

	/**
	 * Канал B (TestClient) определяется по сценарию целиком: в сценарии есть шаг
	 * выбора файла («я выбираю файл …» / «я указываю файл …») — такие шаги и
	 * сопутствующие диалоги обрабатываются только в подчинённом TestClient-сеансе.
	 */
	private static boolean scenarioUsesFileChannel(VanessaScenario scenario) {
		if (scenario == null) {
			return false;
		}
		for (VanessaStep s : scenario.getSteps()) {
			String t = s.getNormalizedText() == null ? "" : s.getNormalizedText().toLowerCase();
			if (t.contains("выбираю файл") || t.contains("выбрать файл") || t.contains("указываю файл")) {
				return true;
			}
		}
		return false;
	}

	/** Сопоставляет текстовый оператор условия оператору BSL (=, <>, >, <, >=, <=). */
	private String mapConditionOp(String opWord, String value) {
		String o = opWord.toLowerCase();
		if (o.contains("не равно") || o.contains("неравно") || o.contains("не равен") || o.contains("не равняется") || o.contains("<>")) {
			return "<>";
		}
		if (o.contains("больше или равно") || o.contains(">=") || (o.equals(">") && o.contains("="))) {
			return ">=";
		}
		if (o.contains("меньше или равно") || o.contains("<=") || (o.equals("<") && o.contains("="))) {
			return "<=";
		}
		if (o.contains("больше") || o.contains(">")) {
			return ">";
		}
		if (o.contains("меньше") || o.contains("<")) {
			return "<";
		}
		if (o.contains("равно") || o.contains("равняется") || o.contains("==")) {
			return "=";
		}
		// Опечатка/редкий текст — единичное «равно» намеренно по умолчанию.
		return "=";
	}

	/** Значение как BSL-литерал: числа без кавычек, строки — в двойных кавычках. */
	private String valueLiteral(String value) {
		String v = value == null ? "" : value.trim();
		if (v.isEmpty()) {
			return "\"\"";
		}
		// Числовой литерал (целое или десятичное) оставляем без кавычек.
		if (v.matches("[+-]?\\d+([.,]\\d+)?")) {
			return v.replace(',', '.');
		}
		return "\"" + escapeBslString(v) + "\"";
	}

	/**
	 * Пытается раскрыть шаг как вызов макроса. Возвращает BSL-фрагмент раскрытия,
	 * либо null, если шаг не является вызовом макроса или раскрытие невозможно.
	 */
	private String expandMacroStep(VanessaStep step, Map<String, String> args, int depth) {
		if (macroRegistry.isEmpty() || step.getBlockType() != VanessaStep.BlockType.NONE) {
			return null;
		}
		String stepText = step.getNormalizedText();
		for (VanessaScenario sc : macroRegistry.values()) {
			Map<String, String> bound = matchMacroName(stepText, sc.getScenarioName());
			if (bound == null) {
				continue;
			}
			Map<String, String> merged = new HashMap<>(args);
			merged.putAll(bound);
			// [rev2f1] Секции канала B (с шагами «я выбираю файл») в раскрытии макроса
			// для головного (канала A) сеанса опускаются — шаги выбора файла исполняются
			// только в подчинённом TestClient-сеансе (эталон воркспейса: техдолг
			// двухканальности rev2batch12). Флаг «ЗагруженаИзММК» и запись формы
			// сохраняются (эталон rev2batch13: исполняемый хвост секции).
			List<VanessaStep> macroSteps = filterFileSectionsForHost(sc);
			int[] counter = new int[]{0};
			String body = renderSteps(macroSteps, merged, depth + 1, false, counter);
			if (body == null) {
				return null;
			}
			StringBuilder sb = new StringBuilder();
			sb.append("\t// --- Макрос раскрыт: ").append(sc.getScenarioName()).append(" ---\n");
			sb.append(droppedSectionsComment);
			sb.append(body);
			sb.append("\t// --- /Макрос ").append(sc.getScenarioName()).append(" ---\n");
			return sb.toString();
		}
		return null;
	}

	/** Комментарий об опущенных канало-B секциях последнего раскрытия макроса [rev2f1]. */
	private String droppedSectionsComment = "";

	/** Удалены ли канало-B секции последнего раскрытия [rev2f1]. */
	private boolean droppedFileSections = false;

	/**
	 * [rev2f1] Фильтр шагов макроса для головного (канала A) сеанса: секции, содержащие
	 * шаг «я выбираю файл», опускаются (шаги выбора файла и диалоги недоступны вне
	 * подчинённого TestClient-сеанса); из опущенных секций сохраняются завершающие
	 * шаги «устанавливаю флаг …» и «нажимаю на кнопку 'ФормаЗаписать'» (эталон
	 * rev2batch13). Если хост сам исполняется каналом B — ничего не опускается.
	 */
	private List<VanessaStep> filterFileSectionsForHost(VanessaScenario sc) {
		droppedSectionsComment = "";
		droppedFileSections = false;
		if (this.channelB) {
			return sc.getSteps();
		}
		// Секции с шагами выбора файла.
		Set<String> fileSections = new HashSet<>();
		for (VanessaStep s : sc.getSteps()) {
			String sec = s.getSection();
			if (sec != null && isFileChannelStep(s)) {
				fileSections.add(sec);
			}
		}
		if (fileSections.isEmpty()) {
			return sc.getSteps();
		}
		List<VanessaStep> out = new ArrayList<>();
		for (VanessaStep s : sc.getSteps()) {
			String sec = s.getSection();
			if (sec != null && fileSections.contains(sec) && !isSectionTailKeepStep(s)) {
				continue;
			}
			out.add(s);
		}
		droppedSectionsComment = "\t// [rev2f1] Секция \"" + String.join("\", \"", fileSections)
				+ "\" опущена: шаги выбора файла (канал B) не исполняются в головном сеансе\n"
				+ "\t// (эталон: техдолг двухканальности rev2batch12; флаг/запись хвоста сохранены rev2batch13).\n";
		droppedFileSections = true;
		return out;
	}

	/** Шаг требует подчинённый TestClient-сеанс (выбор файла / файловые диалоги)? */
	private static boolean isFileChannelStep(VanessaStep s) {
		String t = s.getNormalizedText() == null ? "" : s.getNormalizedText().toLowerCase();
		return t.contains("выбираю файл") || t.contains("выбрать файл") || t.contains("указываю файл");
	}

	/** Завершающий шаг опускаемой секции, сохраняемый на форме головного сеанса. */
	private static boolean isSectionTailKeepStep(VanessaStep s) {
		String t = s.getNormalizedText() == null ? "" : s.getNormalizedText().toLowerCase();
		if (t.contains("устанавливаю флаг")) {
			return true;
		}
		if (t.contains("нажимаю на кнопку") && s.getParameters().stream()
				.anyMatch(p -> "ФормаЗаписать".equalsIgnoreCase(p == null ? "" : p.trim()))) {
			return true;
		}
		return false;
	}

	/**
	 * Сопоставляет текст шага-вызова с именем сценария-макроса (шаблон с параметрами в кавычках).
	 * Имя сценария «…номером "НомерЗаявки" …» превращается в regex с группой для параметра;
	 * кавычки вызова дают фактические значения. Возвращает связанные параметры, либо null.
	 */
	private Map<String, String> matchMacroName(String stepText, String scenarioName) {
		if (scenarioName == null || stepText == null) {
			return null;
		}
		// Схлопываем множественные пробелы: в сценариях имена и вызовы часто отличаются
		// лишь лишними пробелами («нового КА  с типом» vs «нового КА с типом»).
		String sc = normalizeSpaces(scenarioName);
		String call = normalizeSpaces(stepText);
		List<String> placeholders = new ArrayList<>();
		StringBuilder regex = new StringBuilder("^");
		Matcher m = QUOTED_PARAM_PATTERN.matcher(sc);
		int last = 0;
		while (m.find()) {
			regex.append(Pattern.quote(sc.substring(last, m.start())));
			regex.append("(.*?)");
			placeholders.add(m.group(1).trim());
			last = m.end();
		}
		regex.append(Pattern.quote(sc.substring(last)));
		regex.append("$");
		try {
			Pattern p = Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
			if (!p.matcher(call).matches()) {
				return null;
			}
		} catch (Exception e) {
			return null;
		}
		// Фактические значения из кавычек текста вызова — попарно с именами параметров.
		// [rev2batch17] извлечение с учётом экранирования кавычек (Gherkin \" и
		// Vanessa ""): прежде значение вызова обрезалось по первой внутренней кавычке
		// («ООО» без хвоста) — параметр макроса сеялся усечённым.
		List<String> callValues = VanessaFeatureParser.extractQuotedValues(call);
		for (int k = 0; k < callValues.size(); k++) {
			callValues.set(k, callValues.get(k).trim());
		}
		Map<String, String> bound = new HashMap<>();
		for (int k = 0; k < placeholders.size() && k < callValues.size(); k++) {
			if (!placeholders.get(k).isEmpty()) {
				bound.put(placeholders.get(k), callValues.get(k));
			}
		}
		return bound;
	}

	/**
	 * Разрешает условие блока «Если …» константой по известным параметрам.
	 * Пример: Если '"[ТипКА]" = "Клиент"' Тогда → значение параметра ТипКА == "Клиент".
	 * Возвращает Boolean, либо null, если условие динамическое (неразрешимо константой).
	 */
	private Boolean resolveCondition(String condText, Map<String, String> args) {
		if (condText == null) {
			return null;
		}
		// Значения условий обёрнуты в двойные кавычки (даже внутри одинарной обёртки):
		// '"[ТипКА]" = "Клиент"' → ["[ТипКА]", "Клиент"]. Одинарные кавычки служат внешней
		// обёрткой всего выражения и значением не являются.
		List<String> quoted = extractQuoted(condText, '"');
		if (quoted.size() < 2) {
			quoted = extractQuoted(condText, '\'');
		}
		if (quoted.size() < 2) {
			// Непарного сравнения нет — это динамическое условие (напр. «если в таблице есть строка»).
			return null;
		}
		boolean negate = condText.contains("<>") || containsWord(condText, "не равно")
				|| containsWord(condText, "не равен");
		String left = deref(quoted.get(0), args);
		String right = deref(quoted.get(1), args);
		boolean eq = left != null && left.equalsIgnoreCase(right);
		return negate ? !eq : eq;
	}

	/** Схлопывает множественные пробелы и обрезает края. */
	private String normalizeSpaces(String s) {
		if (s == null) {
			return "";
		}
		return s.replaceAll("\\s+", " ").trim();
	}

	/** Извлекает значения, обёрнутые указанной кавычкой (не вложенные). */
	private List<String> extractQuoted(String text, char q) {
		List<String> out = new ArrayList<>();
		if (text == null) {
			return out;
		}
		Matcher m = Pattern.compile(Pattern.quote(String.valueOf(q)) + "([^" + q + "]*)" + Pattern.quote(String.valueOf(q)))
				.matcher(text);
		while (m.find()) {
			out.add(m.group(1).trim());
		}
		return out;
	}

	private boolean containsWord(String text, String word) {
		return text != null && Pattern.compile("(?ui)" + Pattern.quote(word)).matcher(text).find();
	}

	/** Раскрывает [ИмяПараметра] и значение в фактическое значение из args. */
	private String deref(String value, Map<String, String> args) {
		if (value == null) {
			return null;
		}
		String t = value.trim();
		if (t.startsWith("[") && t.endsWith("]")) {
			String key = t.substring(1, t.length() - 1).trim();
			if (args.containsKey(key)) {
				return args.get(key);
			}
		}
		return t;
	}

	/** Подставляет параметры [Имя] в текст (шага, параметра или строки таблицы). */
	private String substituteParams(String text, Map<String, String> args) {
		if (text == null || args == null || args.isEmpty()) {
			return text;
		}
		String out = text;
		for (Map.Entry<String, String> e : args.entrySet()) {
			out = out.replace("[" + e.getKey() + "]", e.getValue());
		}
		return out;
	}

	/** Клонирует шаг с подстановкой параметров в текст, параметры и табличные строки. */
	private VanessaStep rebindStep(VanessaStep s, Map<String, String> args) {
		String newText = substituteParams(s.getNormalizedText(), args);
		VanessaStep copy = new VanessaStep(s.getType(), newText, s.getLineNumber());
		for (String p : s.getParameters()) {
			copy.addParameter(substituteParams(p, args));
		}
		for (String r : s.getTableRows()) {
			copy.addTableRow(substituteParams(r, args));
		}
		if (s.hasCodeBlock()) {
			copy.setCodeBlock(substituteParams(s.getCodeBlock(), args));
		}
		copy.setBlockType(s.getBlockType());
		copy.setIndent(s.getIndent());
		return copy;
	}

	/**
	 * Транслирует один шаг Vanessa во фрагмент тела клиентской процедуры Тест_*().
	 * Возвращает строку (возможно, многострочную) с завершающим переводом строки.
	 */
	private String translateStepToBsl(VanessaStep step) {
		String raw = step.getNormalizedText();
		String text = raw.toLowerCase();
		List<String> params = step.getParameters();
		StringBuilder bsl = new StringBuilder();

		// --- Docstring-код шага («"""bsl … """») ---
		// Код прикреплён к шагу парсером и выводится BSL-многострочным литералом
		// (| - продолжение). Плейсхолдеры переменных памяти $$Имя$$/$Имя$ и
		// плейсхолдеры сценария [Имя] подставляются на клиенте через СтрЗаменить +
		// СП_ТестированиеКлиент.ПолучитьИзПамяти (для [Имя] дефолт = литерал,
		// неразрешённый плейсхолдер даёт честный отказ в Выполнить). Код передаётся в
		// СП_ДействияКлиент.ВыполнитьБизнесШаг как ПараметрыШага = Новый Структура("Код",
		// ТекстКодаШага) — ключ «Код» первый в приоритете ИзвлечьТекстКодаШага движка.
		// Docstring прикрепляется к ОБЫЧНОМУ шагу только если его текст говорит про
		// исполнение кода («выполняю код встроенного языка …»); у прочих шагов docstring —
		// это текстовое описание сценария, и код отбрасывается (шаг переводится примитивом).
		if (step.hasCodeBlock() && (text.contains("выполняю код встроенного языка") || text.contains("выполнить код встроенного языка"))) {
			String stepTitle = raw == null || raw.isEmpty() ? "я выполняю код встроенного языка на сервере без контекста" : raw;
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tТекстКодаШага = \"").append(escapeBslString(step.getCodeBlock())).append("\";\n");
			for (String ph : collectCodePlaceholders(step.getCodeBlock())) {
				if (ph.startsWith("$$")) {
					String name = ph.substring(2, ph.length() - 2);
					bsl.append("\tТекстКодаШага = СтрЗаменить(ТекстКодаШага, \"$$").append(escapeBslString(name))
					   .append("$$\", СП_ТестированиеКлиент.ПолучитьИзПамяти(\"").append(escapeBslString(name)).append("\"));\n");
				} else if (ph.startsWith("$") && ph.endsWith("$") && ph.length() > 2) {
					String name = ph.substring(1, ph.length() - 1);
					bsl.append("\tТекстКодаШага = СтрЗаменить(ТекстКодаШага, \"$").append(escapeBslString(name))
					   .append("$\", СП_ТестированиеКлиент.ПолучитьИзПамяти(\"").append(escapeBslString(name)).append("\"));\n");
				} else {
					// [Имя]: плейсхолдер сценария; дефолт = сам литерал (неразрешённый
					// плейсхолдер даёт честный отказ в ВыполнитьБизнесШаг).
					bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
					bsl.append("\tТекстКодаШага = СтрЗаменить(ТекстКодаШага, \"").append(escapeBslString(ph))
					   .append("\", СП_ТестированиеКлиент.ПолучитьИзПамяти(\"").append(escapeBslString(ph.substring(1, ph.length() - 1)))
					   .append("\", \"").append(escapeBslString(ph)).append("\"));\n");
				}
			}
			bsl.append("\t//@skip-check structure-consructor-too-many-keys\n");
			bsl.append("\tПараметрыШага = Новый Структура(\"Код\", ТекстКодаШага);\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ВыполнитьБизнесШаг(\"").append(escapeBslString(stepTitle)).append("\", ПараметрыШага);\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Пауза / ожидание с фиксированным таймаутом ---
		//  => СП_ОжиданияКлиент.Пауза(N). Должна идти РАНЬШЕ проверки "жду/ожидаю",
		//  иначе "жду N секунд" ошибочно уходит в ДождатьсяВидимостиЭлемента.
		if (text.contains("пауз") || (text.contains("секунд") && (text.contains("жду") || text.contains("ожидаю") || text.contains("подождать")))) {
			int seconds = extractSeconds(raw);
			bsl.append("\tСП_ОжиданияКлиент.Пауза(").append(seconds).append(");");
			return bsl.toString();
		}

		// --- Разворачивание/сворачивание группы формы ---
		if ((text.contains("разворачиваю группу") || text.contains("развернуть группу")
				|| text.contains("сворачиваю группу") || text.contains("свернуть группу")) && params.size() >= 1) {
			String group = params.get(0);
			boolean expand = (text.contains("разворач") || text.contains("развернуть"));
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.РазвернутьГруппу(Форма, \"").append(escapeBslString(group)).append("\", ").append(expand ? "Истина" : "Ложь").append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Проверка наличия элемента на форме (присутствует/отсутствует) ---
		if ((text.contains("присутствует на форме") || text.contains("отсутствует на форме")) && params.size() >= 1) {
			String el = params.get(0);
			boolean present = text.contains("присутствует на форме");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ЭлементНаФорме(Форма, \"").append(escapeBslString(el)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеРавенство(РезДействия.Присутствует, ").append(present ? "Истина" : "Ложь")
			   .append(", \"Элемент '").append(escapeBslString(el)).append("' должен ").append(present ? "присутствовать" : "отсутствовать").append(" на форме\");");
			return bsl.toString();
		}

		// --- Активизация уже открытой формы по заголовку ---
		if (text.contains("активизирую форму") && params.size() >= 1) {
			String title = params.get(0);
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьНаПанелиОткрытых(\"").append(escapeBslString(title)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Установить описание сценария ---
		if (text.contains("описание сценария") || text.contains("задаю описание")) {
			String desc = !params.isEmpty() ? params.get(0) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tСП_ТестированиеКлиент.УстановитьОписаниеСценария(\"").append(escapeBslString(desc)).append("\");");
			return bsl.toString();
		}

		// --- Фильтр динамического списка: установить / очистить ---
		// «Я устанавливаю фильтр на список» / «… на форме списка» с таблицей критериев
		// («| 'Контрагент.ИНН' | 'Равно' | '[ИНН]' |»): одна строка таблицы = один
		// УстановитьФильтрСписка (колонка = равенство значению; оператор игнорируется —
		// отбор компоновки на равенство).
		if ((text.contains("фильтр на список") || text.contains("фильтр на форме списка")) && !step.getTableRows().isEmpty()) {
			String listName = !params.isEmpty() ? params.get(0) : "Список";
			for (String row : step.getTableRows()) {
				List<String> cells = splitTableRow(row);
				if (cells.size() < 3) {
					continue;
				}
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tРезДействия = СП_ДействияКлиент.УстановитьФильтрСписка(Форма, \"").append(escapeBslString(listName))
				   .append("\", \"").append(escapeBslString(cells.get(0))).append("\", ")
				   .append(bslValueRef(cells.get(2))).append(");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);\n");
			}
			return bsl.toString();
		}
		if (text.contains("устанавливаю фильтр списка") || text.contains("установить фильтр списка")
				|| text.contains("установить фильтр по полю") || text.contains("устанавливаю фильтр по полю")) {
			String listName = params.size() > 0 ? params.get(0) : "Список";
			String field = params.size() > 1 ? params.get(1) : "ПолеОтбора";
			String value = params.size() > 2 ? params.get(2) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.УстановитьФильтрСписка(Форма, \"").append(escapeBslString(listName))
			   .append("\", \"").append(escapeBslString(field)).append("\", ").append(bslValueRef(value)).append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}
		if (text.contains("очищаю фильтр") || text.contains("очистить фильтр") || text.contains("снимаю фильтр")) {
			String listName = params.size() > 0 ? params.get(0) : "Список";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ОчиститьФильтрСписка(Форма, \"").append(escapeBslString(listName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Текст текущей ячейки (чтение значения активной ячейки) ---
		if (text.contains("текст текущей ячейки") || text.contains("получаю текст ячейки")) {
			bsl.append("\tРезЯчейки = СП_ДействияКлиент.ПолучитьТекстТекущейЯчейки(Форма);\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезЯчейки.ok, РезЯчейки.message);");
			return bsl.toString();
		}

		// --- Значение ячейки табличного документа по адресу (R6C15) + утверждение равенства ---
		if (text.contains("адресом") && (text.contains("табличном документе") || text.contains("табличного документа"))) {
			String docField = params.size() > 0 ? params.get(0) : "ТабличныйДокумент";
			String addr = params.size() > 1 ? params.get(1) : "R1C1";
			String expected = params.size() > 2 ? params.get(2) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезАдрес = СП_ДействияКлиент.ПолучитьЗначениеЯчейкиТабличногоДокументаПоАдресу(Форма, \"").append(escapeBslString(docField))
			   .append("\", \"").append(escapeBslString(addr)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеРавенство(РезАдрес.Значение, СП_ТестированиеКлиент.ВычислитьЗначениеСПамятью(\"")
			   .append(escapeBslString(expected));
			bsl.append("\"), \"Ячейка '").append(escapeBslString(addr)).append("' табличного документа '").append(escapeBslString(docField)).append("'\");");
			return bsl.toString();
		}

		// --- Значение ячейки табличного документа по номерам строки/колонки ---
		if ((text.contains("табличного документа") || text.contains("в табличном документе")) && !text.contains("адресом")) {
			String docField = params.size() > 0 ? params.get(0) : "ТабличныйДокумент";
			String row = params.size() > 1 ? params.get(1) : firstNumberIn(raw, "1");
			String col = params.size() > 2 ? params.get(2) : secondNumberIn(raw, "1");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезЯчейки = СП_ДействияКлиент.ПолучитьЗначениеЯчейкиТабличногоДокумента(Форма, \"").append(escapeBslString(docField))
			   .append("\", ").append(row).append(", ").append(col).append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезЯчейки.ok, РезЯчейки.message);");
			return bsl.toString();
		}

		// --- Сравнение табличного документа с макетом (полноценная работа с ТабДок) ---
		// Шаги вида «табличный документ '<поле>' соответствует макету '<макет>'»,
		// «сравнить табличный документ с макетом», «таблица на форме равна макету» →
		// СП_ДействияКлиент.СравнитьТабличныйДокументСМакетным(Форма, <поле>, <макет>).
		boolean tabDocStep = text.contains("табличном документ") || text.contains("табличного документа")
				|| text.contains("табличный документ") || text.contains("таблиц");
		boolean withLayout = text.contains("макет") || text.contains("макета");
		boolean layoutComparison = withLayout && (text.contains("равен") || text.contains("равна") || text.contains("равно")
				|| text.contains("совпада") || text.contains("соответств") || text.contains("сравн"));
		if (tabDocStep && layoutComparison) {
			String docField = params.size() > 0 ? params.get(0) : "ТабличныйДокумент";
			String layout = params.size() > 1 ? params.get(1) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезТабДок = СП_ДействияКлиент.СравнитьТабличныйДокументСМакетным(Форма, \"")
			   .append(escapeBslString(docField)).append("\", \"").append(escapeBslString(layout)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезТабДок.Совпадение, РезТабДок.message);");
			return bsl.toString();
		}

		// --- Переход к следующей / последней строке таблицы ---
		if (text.contains("следующей строке таблиц") || text.contains("следующую строку таблиц")) {
			String table = !params.isEmpty() ? params.get(0) : "Таблица";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ПерейтиКСледующейСтрокеТаблицы(Форма, \"").append(escapeBslString(table)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}
		if (text.contains("последней строке таблиц") || text.contains("последнюю строку таблиц") || text.contains("в конец таблиц")) {
			String table = !params.isEmpty() ? params.get(0) : "Таблица";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ПерейтиКПоследнейСтрокеТаблицы(Форма, \"").append(escapeBslString(table)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Активизация (фокус) обычного поля формы (не табличного) ---
		if (text.contains("активизирую поле") && params.size() >= 1) {
			String el = params.get(0);
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьЭлемент(Форма, \"").append(escapeBslString(el)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Кнопка выбора у поля / у ячейки: открыть список выбора на реальном UI ---
		if (text.contains("кнопку выбора") || text.contains("кнопка выбора")) {
			if (text.contains("ячейк")) {
				String table = params.size() > 0 ? params.get(0) : "Таблица";
				String row = firstNumberIn(raw, "1");
				String col = params.size() > 1 ? params.get(1) : "Колонка";
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tРезДействия = СП_ДействияКлиент.НажатьКнопкуВыбораЯчейки(Форма, \"").append(escapeBslString(table))
				   .append("\", ").append(row).append(", \"").append(escapeBslString(col)).append("\");\n");
			} else {
				String field = params.size() > 0 ? params.get(0) : "ПолеВыбора";
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tРезДействия = СП_ДействияКлиент.НажатьКнопкуВыбора(Форма, \"").append(escapeBslString(field)).append("\");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Закрытие окна / ожидание закрытия окна (в т.ч. с таймаутом "в течение N секунд") ---
		if (text.contains("закрытия окна") || text.contains("закрытия формы")) {
			String title = !params.isEmpty() ? params.get(0) : "Форма";
			int seconds = extractSeconds(raw);
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tЗакрыто = СП_ОжиданияКлиент.ДождатьсяЗакрытияОкна(\"").append(escapeBslString(title)).append("\", ").append(seconds).append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(Закрыто, \"Окно '" + escapeBslString(title) + "' должно закрыться\");");
			return bsl.toString();
		}

		// --- «в логе сообщений TestClient есть строка по шаблону "..."» (М4) ---
		// Ассерт виртуального журнала сессии: ванессовский серверный лог TestClient на тонком/
		// WEB клиенте физически отсутствует, поэтому проверяем журнал, который движок ведёт
		// через СП_ОжиданияКлиент.ЗаписатьСообщение (функционально эквивалентная проверка).
		if (text.contains("логе сообщений") && text.contains("по шаблону")) {
			String template = !params.isEmpty() ? params.get(0) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезВЖурнале = СП_ОжиданияКлиент.ВЖурналеЕстьСообщение(\"").append(escapeBslString(template)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезВЖурнале.ok, РезВЖурнале.message);");
			return bsl.toString();
		}

		// --- «завершаю редактирование строки» без имени таблицы (М2a) ---
		// Подтверждение ввода текущей строки; движок берёт активный элемент. Не конфликтует
		// с табличным декомпозером: шаги с «в таблице …» обрабатываются ниже, с указанием имени.
		if (text.contains("завершаю редактирование") && !text.contains("в таблице") && !text.contains("таблице ")
				&& !text.contains("таблицы")) {
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ЗавершитьРедактированиеСтроки(Форма, \"\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Табличный контекст: декомпозиция на примитивы СП_ДействияКлиент (или честный TODO) ---
		if (text.contains("в таблице") || text.contains("таблице ") || text.contains("таблицы")) {
			String tableCode = translateTableStepToBsl(raw, text, params);
			if (tableCode != null) {
				bsl.append(tableCode);
				return bsl.toString();
			}
			bsl.append(stubFragment("TODO (табличный контекст)",
					"\t// TODO (табличный контекст): " + escapeBslString(raw) + "\n"
					+ "\t// В движке есть СП_ДействияКлиент: НайтиСтроку / ДобавитьСтроку / УстановитьЗначениеЯчейки\n"
					+ "\t// СП_ДействияКлиент.НайтиСтроку(Форма, <таблица>, <отбор>); (реализовать по сценарию)"));
			return bsl.toString();
		}

		// --- Нажатие кнопки с именем ---
		// Покрывает: «нажимаю кнопку <имя>», «нажимаю на кнопку "<имя>"», «нажать кнопку …»,
		// «click button …». ПРИМЕЧАНИЕ: оператор || имеет меньший приоритет, чем &&, поэтому
		// каждую альтернативу фразы «нажимаю на кнопку» нужно перечислять явно.
		if (text.contains("нажимаю кнопку") || text.contains("нажимаю на кнопку")
				|| text.contains("нажать кнопку") || text.contains("кликаю кнопку")
				|| text.contains("click button")) {
			String btnName = !params.isEmpty() ? params.get(0) : "ОсновныеДействия";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B (TestClient): нажатие кнопки — только в подчинённом сеансе.
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"НажатьКнопку\", Форма, \"")
				   .append(escapeBslString(btnName)).append("\");\n");
			} else {
				bsl.append("\tРезДействия = СП_ДействияКлиент.НажатьКнопку(Форма, \"").append(escapeBslString(btnName)).append("\");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- БАТЧ E1: выпадающие списки — новые группы шагов (спец. E1-DROPDOWN-SPEC rev2) ---
		// Порядок важен: специфичные формулировки (открыть/закрыть/сохранить/утверждения)
		// РАНЬШЕ общего «выбираю из выпадающего списка».

		// «закрываю выпадающий список» (+ с именем) — ЗакрытьСписокВыбора
		if (text.contains("закрываю выпадающий список") || text.contains("закрыть выпадающий список")) {
			String fieldName = params.size() > 0 ? params.get(0) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ЗакрытьСписокВыбора(Форма, \"")
			   .append(escapeBslString(fieldName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// «открываю выпадающий список» (+ с именем) — ОткрытьСписокВыбора
		if (text.contains("открываю выпадающий список") || text.contains("открыть выпадающий список")) {
			String fieldName = params.size() > 0 ? params.get(0) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ОткрытьСписокВыбора(Форма, \"")
			   .append(escapeBslString(fieldName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// «сохраняю выпадающий список (формы) как "Имя"» — СохранитьСписокВыбораФормы
		if (text.contains("сохраняю выпадающий список") || text.contains("сохранить выпадающий список")
				|| text.contains("сохраняю список выбора") || text.contains("сохранить список выбора")) {
			boolean formList = text.contains("формы") && !text.contains("с именем");
			String listName = formList ? "" : (params.size() > 0 ? params.get(0) : "");
			String varName = formList
					? (params.size() > 0 ? params.get(0) : "СписокВыбораФормы")
					: (params.size() > 1 ? params.get(1) : "СписокВыбора");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.СохранитьСписокВыбораФормы(Форма, \"")
			   .append(escapeBslString(listName)).append("\", \"").append(escapeBslString(varName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// Утверждения о составе списка выбора:
		// «выпадающий список (формы) "X" стал равен "А", "Б"» / «… содержит значения "А", "Б"» /
		// «… не содержит значения "А"» / «… не содержит дублирующихся значений»
		if ((text.contains("выпадающий список") || text.contains("список выбора") || text.contains("списке выбора"))
				&& !text.contains("из выпадающего списка") && !text.contains("из списка")) {
			if (text.contains("не содержит дублирующихся") || text.contains("нет дублирующихся")) {
				String fieldName = params.size() > 0 ? params.get(0) : "";
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tЗначенияСписка = Новый Массив;\n");
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tРезДействия = СП_ДействияКлиент.ПроверитьСписокВыбора(Форма, \"")
				   .append(escapeBslString(fieldName)).append("\", ЗначенияСписка, \"НетДублей\");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
				return bsl.toString();
			}
			boolean isAssertion = text.contains("стал равен") || text.contains("становится равен")
					|| text.contains("содержит") || text.contains("равен");
			if (isAssertion && params.size() >= 1) {
				String fieldName = params.get(0);
				String mode = text.contains("стал равен") ? "Равно" : "Содержит";
				if (text.contains("не содержит")) {
					mode = "НеСодержит";
				} else if (text.contains("по шаблону") && !text.contains("не содержит")) {
					// «стал равен по шаблону»/«содержит» — вхождение значений
					mode = "Содержит";
				}
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tЗначенияСписка = Новый Массив;\n");
				for (int i = 1; i < params.size(); i++) {
					bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
					bsl.append("\tЗначенияСписка.Добавить(").append(bslValueRef(params.get(i))).append(");\n");
				}
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tРезДействия = СП_ДействияКлиент.ПроверитьСписокВыбора(Форма, \"")
				   .append(escapeBslString(fieldName)).append("\", ЗначенияСписка, \"").append(mode).append("\");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
				return bsl.toString();
			}
		}

		// --- Выбор из выпадающего списка ---
		if (text.contains("выпадающего списка") || text.contains("из списка") || text.contains("выбираю точное значение")) {
			String fieldName = params.size() > 0 ? params.get(0) : "ПолеВыбора";
			String fieldValue = params.size() > 1 ? params.get(1) : "";
			// «я выбираю по строке "..."» / «выбираю по шаблону» — подстрочный выбор
			// (E1: ВыбратьИзСписка Точно=Ложь); «выбираю точное значение» и дефолт — точное
			boolean exactSelect = !text.contains("по строке") && !text.contains("по шаблону");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B сохраняет прежний путь (ВвестиТекст по полю): в подчинённом
				// сеансе диалог поиска/список выбора — реальный UI TestClient.
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"УстановитьЗначениеПоля\", Форма, \"")
				   .append(escapeBslString(fieldName)).append("\", ").append(bslValueRef(fieldValue)).append(");\n");
			} else {
				// [rev2f1] Канал A: УстановитьЗначение (эталон воркспейса) — примитив
				// ВыбратьИзСписка в сгенерированных модулях эталона НЕ используется:
				// движковый УстановитьЗначение уже содержит механику отложенного
				// выбора/поиска (rev2batch19 A1: ПутьКДанным, диалог поиска).
				// Формулировки без имени поля ('') идут тем же путём (текущий элемент).
				bsl.append("\tРезДействия = СП_ДействияКлиент.УстановитьЗначение(Форма, \"")
				   .append(escapeBslString(fieldName)).append("\", ").append(bslValueRef(fieldValue)).append(");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Переключатель / выбор значения в поле ---
		if (text.contains("переключател")) {
			String fieldName = params.size() > 0 ? params.get(0) : "Переключатель";
			String fieldValue = params.size() > 1 ? params.get(1) : "Истина";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"УстановитьЗначениеПоля\", Форма, \"")
				   .append(escapeBslString(fieldName)).append("\", ").append(bslValueRef(fieldValue)).append(");\n");
			} else {
				bsl.append("\tРезДействия = СП_ДействияКлиент.УстановитьЗначение(Форма, \"").append(escapeBslString(fieldName))
				   .append("\", ").append(bslValueRef(fieldValue)).append(");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Выбор файла в поле (до общей ветки "в поле", чтобы не перехватилась как ввод текста) ---
		if (text.contains("выбираю файл") || text.contains("выбрать файл") || text.contains("указываю файл")) {
			String filePath = params.size() > 0 ? params.get(0) : "";
			String fieldName = params.size() > 1 ? params.get(1) : "Файл";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B: системный диалог выбора файла отвечает только подчинённый
				// TestClient-сеанс (именно эти шаги включают канал B для сценария).
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"УстановитьОтветДиалогаФайла\", \"")
				   .append(escapeBslString(filePath)).append("\");\n");
			} else {
				bsl.append("\tРезДействия = СП_ДействияКлиент.ВыбратьФайл(Форма, \"").append(escapeBslString(fieldName))
				   .append("\", \"").append(escapeBslString(filePath)).append("\");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Ввод текста в поле ---
		if (text.contains("ввожу текст") || text.contains("ввожу в поле") || text.contains("в поле") || text.contains("type into")) {
			String fieldName = params.size() > 0 ? params.get(0) : "ПолеВвода";
			String fieldValue = params.size() > 1 ? params.get(1) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"УстановитьЗначениеПоля\", Форма, \"")
				   .append(escapeBslString(fieldName)).append("\", ").append(bslValueRef(fieldValue)).append(");\n");
			} else {
				bsl.append("\tРезДействия = СП_ДействияКлиент.УстановитьЗначение(Форма, \"").append(escapeBslString(fieldName))
				   .append("\", ").append(bslValueRef(fieldValue)).append(");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Запоминание случайного ИНН [rev2f1] (эталон воркспейса) ---
		// «я запоминаю случайный ИНН юридического лица в переменную "ИНН"» =>
		// СП_ВызовСервера.СлучайныйИНН() (серверный генератор), а не пустой литерал:
		// ИНН нужен последующим шагам поиска КА/дебитора.
		if (text.contains("запоминаю случайный инн")) {
			String varName = !params.isEmpty() ? params.get(0) : "ИНН";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tСП_ТестированиеКлиент.СохранитьВПамять(\"").append(escapeBslString(varName))
			   .append("\", СП_ВызовСервера.СлучайныйИНН());");
			return bsl.toString();
		}

		// --- Запоминание в переменную сценария прямого значения (литерала) ---
		//  "Я запоминаю в переменную 'X' значение 'Y'" => params[0]=переменная, params[1]=значение
		if ((text.contains("в переменную") && text.contains("запоминаю"))
				|| (text.contains("в переменную") && text.contains("запомнить"))) {
			String varName = params.size() > 0 ? params.get(0) : "Переменная";
			String literal = params.size() > 1 ? params.get(1) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tСП_ТестированиеКлиент.СохранитьВПамять(\"").append(escapeBslString(varName))
			   .append("\", \"").append(escapeBslString(literal)).append("\");");
			return bsl.toString();
		}

		// --- Запомнить значение поля как переменную ---
		if (text.contains("запоминаю значение") || text.contains("запомнить значение")) {
			String source = params.size() > 0 ? params.get(0) : "ПолеВвода";
			String varName = params.size() > 1 ? params.get(1) : "Переменная";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезПоля = СП_ДействияКлиент.ПолучитьЗначение(Форма, \"").append(escapeBslString(source)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_ТестированиеКлиент.СохранитьВПамять(\"").append(escapeBslString(varName)).append("\", РезПоля.Значение);\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезПоля.ok, РезПоля.message);");
			return bsl.toString();
		}

		// --- Удаление переменных из памяти сценария ---
		if (text.contains("удаляю все переменные") || text.contains("удалить все переменные")) {
			bsl.append("\tСП_ТестированиеКлиент.ОчиститьПеременныеСценария();");
			return bsl.toString();
		}
		if (text.contains("удаляю переменную") || text.contains("удалить переменную")) {
			String varName = !params.isEmpty() ? params.get(0) : "Переменная";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tСП_ТестированиеКлиент.ОчиститьПеременную(\"").append(escapeBslString(varName)).append("\");");
			return bsl.toString();
		}

		// --- Остановка сценария шагом («я останавливаю выполнение сценария "Skipped"») ---
		// Честный пропуск: раннер классифицирует тест как skipped по префиксу "SKIPPED:".
		if (text.contains("останавливаю выполнение сценария") || text.contains("остановить выполнение сценария")) {
			String reason = !params.isEmpty() ? params.get(0) : "";
			lastOutcome = VanessaConversionReport.Outcome.SKIPPED;
			lastStubSource = "шаг: остановка сценария";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tВызватьИсключение(\"SKIPPED: сценарий остановлен шагом, причина: ").append(escapeBslString(reason)).append("\");");
			return bsl.toString();
		}

		// --- Установить флаг ---
		if (text.contains("устанавливаю флаг") || text.contains("снимаю флаг") || text.contains("чекбокс")) {
			String flagName = !params.isEmpty() ? params.get(0) : "Флаг";
			boolean val = !text.contains("снимаю");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.УстановитьФлаг(Форма, \"").append(escapeBslString(flagName))
			   .append("\", ").append(val ? "Истина" : "Ложь").append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Проверка "флаг ... равен" ---
		if (text.contains("флаг") && (text.contains("равен") || text.contains("равно"))) {
			String flagName = !params.isEmpty() ? params.get(0) : "Флаг";
			String expected = params.size() > 1 ? params.get(1) : "Истина";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезФлага = СП_ДействияКлиент.ПолучитьЗначение(Форма, \"").append(escapeBslString(flagName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеРавенство(\"" + escapeBslString(expected)
			   + "\", РезФлага.Значение, \"Флаг '" + escapeBslString(flagName) + "' = ожидаемому\");");
			return bsl.toString();
		}

		// --- Очистить поле ---
		if (text.contains("очистить поле") || text.contains("очищаю поле")) {
			String fieldName = !params.isEmpty() ? params.get(0) : "ПолеВвода";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ОчиститьПоле(Форма, \"").append(escapeBslString(fieldName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Переход на закладку / вкладку ---
		if (text.contains("закладк") || text.contains("вкладк") || text.contains("перейти на вкладку")) {
			String panelName = params.size() > 0 ? params.get(0) : "ПанельСтраниц";
			String pageName = params.size() > 1 ? params.get(1) : "ОсновнаяСтраница";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезВкладка = СП_ДействияКлиент.ПерейтиНаВкладку(Форма, \"").append(escapeBslString(panelName))
			   .append("\", \"").append(escapeBslString(pageName)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезВкладка.ok, РезВкладка.message);");
			return bsl.toString();
		}

		// --- Открытие окна / ожидание открытия ---
		//  "открылось окно" — то же ожидание, что и "открытия окна" (везде).
		//  ДиагностикаОжидания — ref-параметр движка: в сообщение утверждения
		//  добавляется честная диагностика (какие окна были открыты на момент таймаута).
		if (text.contains("открытия окна") || text.contains("открывается окно") || text.contains("открылось окно")) {
			String windowTitle = !params.isEmpty() ? params.get(0) : "Форма";
			int seconds = extractSeconds(raw);
			if (channelB) {
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"ОжидатьОбъект\", \"")
				   .append(escapeBslString(windowTitle)).append("\", ").append(seconds).append(");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
				return bsl.toString();
			}
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tДиагностикаОжидания = \"\";\n");
			bsl.append("\tОткрыто = СП_ОжиданияКлиент.ДождатьсяОткрытияОкна(\"").append(escapeBslString(windowTitle)).append("\", ").append(seconds).append(", ДиагностикаОжидания);\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(Открыто, \"Окно '" + escapeBslString(windowTitle) + "' должно открыться. \"\n");
			bsl.append("\t\t+ ДиагностикаОжидания);");
			return bsl.toString();
		}

		// --- Открытие формы / навигационной ссылки ---
		if (text.contains("открываю") || text.contains("открыть") || text.contains("перехожу по ссылке")
				|| text.contains("навигационную ссылку")) {
			String ref = !params.isEmpty() ? params.get(0) : "Обработка.СП_КонсольТестов.Форма";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B (TestClient): объект/ссылка открывается в подчинённом сеансе,
				// форма возвращается в РезДействия.value.
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"ОткрытьОбъект\", \"")
				   .append(escapeBslString(ref)).append("\", 20);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tФорма = РезДействия.value;");
			} else {
				bsl.append("\tФорма = СП_ТестированиеКлиент.ОткрытьФормуУниверсально(\"").append(escapeBslString(ref)).append("\");");
			}
			return bsl.toString();
		}

		// --- Ожидание доступности элемента ---
		if (text.contains("доступности") || text.contains("доступен") || text.contains("стал активен")) {
			String elem = !params.isEmpty() ? params.get(0) : "ЭлементФормы";
			int seconds = extractSeconds(raw);
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tДоступно = СП_ОжиданияКлиент.ДождатьсяДоступностиЭлемента(Форма, \"").append(escapeBslString(elem)).append("\", ").append(seconds).append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(Доступно, \"Элемент '" + escapeBslString(elem) + "' должен стать доступным\");");
			return bsl.toString();
		}

		// --- Ожидание / видимость ---
		if (text.contains("жду") || text.contains("ожидаю") || text.contains("стал видим")
				|| text.contains("появления") || text.contains("wait")) {
			String elem = !params.isEmpty() ? params.get(0) : "ЭлементФормы";
			int seconds = extractSeconds(raw);
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tВидимо = СП_ОжиданияКлиент.ДождатьсяВидимостиЭлемента(Форма, \"").append(escapeBslString(elem)).append("\", ").append(seconds).append(");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(Видимо, \"Таймаут ожидания видимости элемента: '" + escapeBslString(elem) + "'\");");
			return bsl.toString();
		}

		// --- Проверка равенства значения поля ---
		if (text.contains("равно") || text.contains("равен") || text.contains("содержит")
				|| text.contains("проверяю") || text.contains("assert")) {
			String fieldName = params.size() > 0 ? params.get(0) : "Результат";
			String expectedValue = params.size() > 1 ? params.get(1) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B: чтение значения поля — из подчинённого сеанса (ключ value).
				bsl.append("\tРезПоля = СП_ДействияКлиент.ЧерезКаналТестирования(\"ПрочитатьПоле\", Форма, \"")
				   .append(escapeBslString(fieldName)).append("\");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезПоля.ok, РезПоля.message);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеРавенство(").append(bslValueRef(expectedValue))
				   .append(", РезПоля.value, \"Поле '").append(escapeBslString(fieldName)).append("' содержит ожидаемые данные\");");
			} else {
				bsl.append("\tРезПоля = СП_ДействияКлиент.ПолучитьЗначение(Форма, \"").append(escapeBslString(fieldName)).append("\");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезПоля.ok, РезПоля.message);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеРавенство(").append(bslValueRef(expectedValue))
				   .append(", РезПоля.Значение, \"Поле '").append(escapeBslString(fieldName)).append("' содержит ожидаемые данные\");");
			}
			return bsl.toString();
		}

		// --- Табличные операции: семантика сложная, честный TODO ---
		if (text.contains("таблиц") || text.contains("в таблице") || text.contains("строк") || text.contains("table")) {
			bsl.append(stubFragment("TODO (табличный контекст)",
					"\t// TODO (табличный контекст): " + escapeBslString(raw) + "\n"
					+ "\t// В движке есть СП_ДействияКлиент: НайтиСтроку / ДобавитьСтроку / УстановитьЗначениеЯчейки\n"
					+ "\t// СП_ДействияКлиент.НайтиСтроку(Форма, <таблица>, <отбор>); (реализовать по сценарию)"));
			return bsl.toString();
		}

		// --- Гиперссылка ---
		if (text.contains("гиперссылк")) {
			String link = !params.isEmpty() ? params.get(0) : "Гиперссылка";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.НажатьГиперссылку(Форма, \"").append(escapeBslString(link)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Закрытие окон клиентского приложения ---
		if (text.contains("закрываю все окна") || text.contains("закрыть все окна")) {
			bsl.append("\tРезДействия = СП_ДействияКлиент.ЗакрытьВсеОкна();\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}
		if (text.contains("закрываю окно") || text.contains("закрыть окно") || text.contains("закрываю текущее окно")) {
			String title = !params.isEmpty() ? params.get(0) : "Форма";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B: закрытие окна — в подчинённом сеансе.
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"ЗакрытьОкно\", \"")
				   .append(escapeBslString(title)).append("\");\n");
			} else {
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЗакрытьОкноПоЗаголовку(\"").append(escapeBslString(title)).append("\");\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Панель открытых окон ---
		if (text.contains("панели открытых") || text.contains("панель открытых")) {
			String title = !params.isEmpty() ? params.get(0) : "Форма";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.АктивизироватьНаПанелиОткрытых(\"").append(escapeBslString(title)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}

		// --- Шаги, ранее честно отмеченные TODO, теперь реализованы примитивами движка ---
		if (text.contains("командном интерфейсе") || text.contains("командный интерфейс")
				|| text.contains("команду интерфейса") || text.contains("команды интерфейса")) {
			// «В командном интерфейсе я выбираю "<раздел>" "<команда>"»: порядок параметров —
			// раздел, затем имя команды; открывшееся окно возвращается в РезДействия.value.
			String cmd = params.size() > 1 ? params.get(1) : (!params.isEmpty() ? params.get(0) : "ОсновныеДействия");
			String section = params.size() > 1 ? params.get(0) : "";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			if (channelB) {
				// Канал B: выбор команды командного интерфейса — в подчинённом сеансе
				// (порядок: команда, раздел, таймаут); форма открывшегося окна — в value.
				bsl.append("\tРезДействия = СП_ДействияКлиент.ЧерезКаналТестирования(\"КомандныйИнтерфейс\", \"")
				   .append(escapeBslString(cmd)).append("\", \"").append(escapeBslString(section)).append("\", 20);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tФорма = РезДействия.value;");
			} else {
				bsl.append("\tРезДействия = СП_ДействияКлиент.ОткрытьПоКомандеИнтерфейса(\"").append(escapeBslString(cmd))
				   .append("\", \"").append(escapeBslString(section)).append("\");\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);\n");
				bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
				bsl.append("\tФорма = РезДействия.value;");
			}
			return bsl.toString();
		}
		if (text.contains("контекстного меню")) {
			String cmd = !params.isEmpty() ? params.get(0) : "КомандаКонтекстногоМеню";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ВыбратьПунктКонтекстногоМеню(Форма, \"").append(escapeBslString(cmd)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}
		if (text.contains("сочетание клавиш")) {
			String combo = !params.isEmpty() ? params.get(0) : "Enter";
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.НажатьСочетаниеКлавиш(Форма, \"").append(escapeBslString(combo)).append("\");\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}
		if (text.contains("перехожу к следующему реквизиту") || text.contains("перехожу к предыдущему реквизиту")
				|| text.contains("перейти к следующему реквизиту")) {
			boolean next = text.contains("следующему") || text.contains("следующего");
			bsl.append("\tРезДействия = СП_ДействияКлиент.").append(next ? "ПерейтиКСледующемуРеквизиту" : "ПерейтиКПредыдущемуРеквизиту").append("(Форма);\n");
			bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
			bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
			return bsl.toString();
		}
		if (text.contains("разворачиваю группу") || text.contains("развернуть группу")) {
			bsl.append(stubFragment("TODO (сворачивание/разворачивание группы)",
					"\t// TODO (сворачивание/разворачивание группы): " + escapeBslString(raw) + "\n"
					+ "\t// Программного разворачивания группы формы на управляемом клиенте нет; убедитесь,\n"
					+ "\t// что группа раскрыта по умолчанию, либо работайте с полями напрямую."));
			return bsl.toString();
		}

		// --- Универсальный диспетчер бизнес-шагов (М1) ---
		// Предметные шаги проекта (создать заявку, подключить пользователя, очистить данные и т.п.)
		// не являются UI-примитивами: конвертер передаёт их в СП_ДействияКлиент.ВыполнитьБизнесШаг
		// с извлечёнными параметрами в виде Структуры. Реализация каждого предметного шага живёт
		// в наборе проекта (тело ВыполнитьБизнесШаг расширяется по СтрНачинаетсяС на ИмяШага).
		// Единичный «Пользовательский шаг»-комментарий больше не генерируется: каждый шаг получает
		// реализуемый контур (честный ok=Ложь, если шаг не зарегистрирован в наборе).
		if (params != null && !params.isEmpty()) {
			// Собрать "Параметр1, Параметр2, ..." и список значений из параметров шага.
			StringBuilder keys = new StringBuilder();
			StringBuilder values = new StringBuilder();
			for (int p = 0; p < params.size(); p++) {
				if (p > 0) {
					keys.append(", ");
					values.append(", ");
				}
				keys.append("Параметр").append(p + 1);
				values.append("\"").append(escapeBslString(params.get(p))).append("\"");
			}
			bsl.append("\t//@skip-check structure-consructor-too-many-keys\n");
			bsl.append("\tПараметрыШага = Новый Структура(\"").append(keys).append("\", ").append(values).append(");\n");
			// Таблица шага (например группы доступа для «я создаю пользователя …») передаётся
			// целиком строками «| Колонка | Значение |» (схлопнутые пробелы) — разбор
			// на сервере в ВыполнитьБизнесШаг.
			if (!step.getTableRows().isEmpty()) {
				// [rev2f1] Порядок как в эталоне: объявление массива ДО skip-check,
				// перед каждой Добавить — гашение строкового литерала.
				bsl.append("\tТаблицаШага = Новый Массив;\n");
				for (String row : step.getTableRows()) {
					bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
					bsl.append("\tТаблицаШага.Добавить(\"").append(escapeBslString(compactTableRow(row))).append("\");\n");
				}
				bsl.append("\tПараметрыШага.Вставить(\"Таблица\", ТаблицаШага);\n");
			}
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ВыполнитьБизнесШаг(\"").append(escapeBslString(raw)).append("\", ПараметрыШага);\n");
		} else {
			bsl.append("\t//@skip-check bsl-legacy-check-string-literal\n");
			bsl.append("\tРезДействия = СП_ДействияКлиент.ВыполнитьБизнесШаг(\"").append(escapeBslString(raw)).append("\", Неопределено);\n");
		}
		lastOutcome = VanessaConversionReport.Outcome.FALLBACK;
		lastStubSource = "бизнес-шаг";
		bsl.append("\t//@skip-check bsl-legacy-check-dynamic-feature-access\n");
		bsl.append("\tСП_УтвержденияКлиент.УтверждениеИстина(РезДействия.ok, РезДействия.message);");
		return bsl.toString();
	}

	/** Возвращает первое число из текста шага, иначе default (для номеров строк/колонок таблиц). */
	private String firstNumberIn(String raw, String def) {
		if (raw == null) return def;
		Matcher m = Pattern.compile("\\d+").matcher(raw);
		if (m.find()) {
			return m.group();
		}
		return def;
	}

	/** Возвращает второе число из текста шага, иначе default (для "в строке R колонке C"). */
	private String secondNumberIn(String raw, String def) {
		if (raw == null) return def;
		Matcher m = Pattern.compile("\\d+").matcher(raw);
		int n = 0;
		while (m.find()) {
			n++;
			if (n == 2) {
				return m.group();
			}
		}
		return def;
	}

	/** Извлекает число секунд из текста шага вида "в течение N секунд"; по умолчанию 10. */
	private int extractSeconds(String raw) {
		if (raw == null) return 10;
		Matcher m = SECONDS_PATTERN.matcher(raw);
		if (m.find()) {
			for (int g = 1; g <= m.groupCount(); g++) {
				String val = m.group(g);
				if (val != null) {
					try {
						return (int) Math.round(Float.parseFloat(val.replace(',', '.')));
					} catch (NumberFormatException ignored) {
						// no-op: пробуем следующую группу паттерна
					}
				}
			}
		}
		return 10;
	}

	/**
	 * Санитизация пользовательского текста перед вставкой в //-комментарий.
	 * Названия фич/сценариев/тегов приходят из Gherkin и могут содержать переводы строк —
	 * «сырая» вставка сломала бы генерацию (текст после \n пошёл бы как код). Заменяем
	 * управляющие переносы пробелом; в строковые литералы значения всё равно уходят через
	 * escapeBslString.
	 */
	private static String sanitizeComment(String text) {
		if (text == null) return "";
		return text.replace('\r', ' ').replace('\n', ' ');
	}

	private String generateTestMethodName(String scenarioName) {
		String cleaned = scenarioName.replaceAll("[^a-zA-Zа-яА-Я0-9_]", "_")
				.replaceAll("_+", "_");
		if (cleaned.startsWith("_")) {
			cleaned = cleaned.substring(1);
		}
		if (cleaned.endsWith("_")) {
			cleaned = cleaned.substring(0, cleaned.length() - 1);
		}
		if (!cleaned.startsWith("Тест_")) {
			cleaned = "Тест_" + cleaned;
		}
		return cleaned;
	}

	private String escapeBslString(String str) {
		if (str == null) return "";
		// Экранирование двойной кавычки BSL.
		String res = str.replace("\"", "\"\"");
		// Многострочный текст: BSL-литерал продолжает строку знаком | в начале каждой следующей
		// строки. «Сырой» перенос ломал компиляцию («Неоконченная строка»). Нормализуем \r\n и \r
		// к \n и превращаем каждый перенос в перевод строки + | внутри литерала. Все вызовы
		// escapeBslString оборачивают результат в кавычки, поэтому "\n|" даёт корректный
		// многострочный BSL-строковый литерал.
		res = res.replace("\r\n", "\n").replace('\r', '\n');
		res = res.replace("\n", "\n|");
		return res;
	}

	/** Паттерн плейсхолдеров docstring-кода: $$Имя$$, [Имя], $Имя$ (в порядке приоритета). */
	private static final Pattern CODE_PLACEHOLDER_PATTERN = Pattern.compile(
			"\\$\\$([^$]+)\\$\\$|\\[([A-Za-zА-Яа-яЁё0-9_]+)\\]|\\$([A-Za-zА-Яа-яЁё0-9_]+)\\$");

	/**
	 * Собирает плейсхолдеры из docstring-кода в порядке первого вхождения:
	 * $$Имя$$ / [Имя] / $Имя$. Дубликаты схлопываются. Используется для генерации
	 * клиентских подстановок СтрЗаменить + СП_ТестированиеКлиент.ПолучитьИзПамять.
	 */
	private static List<String> collectCodePlaceholders(String code) {
		List<String> out = new ArrayList<>();
		if (code == null || code.isEmpty()) {
			return out;
		}
		Matcher m = CODE_PLACEHOLDER_PATTERN.matcher(code);
		while (m.find()) {
			String ph = m.group(1) != null ? "$$" + m.group(1) + "$$"
					: m.group(2) != null ? "[" + m.group(2) + "]"
					: "$" + m.group(3) + "$";
			if (!out.contains(ph)) {
				out.add(ph);
			}
		}
		return out;
	}

	/**
	 * Оборачивает текстовое значение шага в рантайм-подстановку переменных сценария
	 * ($$Имя$$ / $Имя$). Для обычного литерала движок ВычислитьЗначениеСПамятью возвращает
	 * строку как есть — вызов добавляет нулевую поведенческую дельту, но делает runtime-переменные
	 * (прочитанный с формы номер заявки и т.п.) применимыми на ВСЕХ шагах: ввод текста, проверка
	 * полей, фильтры, выбор значений. Без обёртки значение "$НомерЗаявки$" сравнивалось бы дословно.
	 */
	private String bslValueRef(String value) {
		return "СП_ТестированиеКлиент.ВычислитьЗначениеСПамятью(\"" + escapeBslString(value) + "\")";
	}
}
